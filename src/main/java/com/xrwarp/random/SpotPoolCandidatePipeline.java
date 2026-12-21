package com.xrwarp.random;

import com.xrwarp.model.ClaimRef;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.Biome;

import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 点池候选点生成流水线：采样、区块异步加载、区块线程物理/群系检查、异步领地检查、入池。
 *
 * <p>从 {@link SpotPoolManager} 拆出，避免管理器同时承担队列/定时器与区块流水线两套职责。
 * 线程约束保持不变：采样与入队只在全局线程，方块读取只在区块线程，领地查询只在异步线程；
 * 这里不直接调度线程，全部经由管理器暴露的调度与跟踪入口。</p>
 */
final class SpotPoolCandidatePipeline {

    private final SpotPoolManager manager;

    SpotPoolCandidatePipeline(SpotPoolManager manager) {
        this.manager = manager;
    }

    /** 生成一个候选点，失败只计数。 */
    void generate(SpotPool pool) {
        try {
            generateInternal(pool);
        } catch (Throwable t) {
            if (pool != null) {
                pool.fail(SpotPool.Reason.OTHER);
                pool.finishAttempt();
            }
        }
    }

    private void generateInternal(SpotPool pool) {
        // reload/关服后旧 tick 仍可能调用；必须结算 beginAttempt，否则旧池 inFlight 永远不归零。
        if (manager.isClosed() || pool == null || pool.isClosed()) {
            if (pool != null) {
                pool.fail(SpotPool.Reason.OTHER);
                pool.finishAttempt();
            }
            return;
        }
        RegionSpec spec = pool.spec();
        World world = Bukkit.getWorld(spec.world());
        if (world == null) { pool.fail(SpotPool.Reason.OTHER); pool.finishAttempt(); return; }
        int[] point = manager.sampleBuffer();
        if (!spec.sampleInto(ThreadLocalRandom.current(), point)) {
            pool.fail(SpotPool.Reason.OTHER); pool.finishAttempt(); return;
        }
        int x = clampCoord(point[0]);
        int z = clampCoord(point[1]);
        // 采样后的四舍五入/截断可能越过区域边界；区域约束必须先于坏点记忆与区块加载。
        if (!spec.contains(x, z)) { pool.fail(SpotPool.Reason.TERRAIN); pool.finishAttempt(); return; }
        // 世界边界在区块加载前就检查；边界配置异常时失败关闭，避免白加载区块。
        if (!SafetyGate.insideBorder(world, x, z, manager.config().search().borderMargin())) {
            pool.fail(SpotPool.Reason.TERRAIN); pool.finishAttempt(); return;
        }
        if (manager.ledger().isBad(spec.world(), x, z)) {
            pool.fail(SpotPool.Reason.TERRAIN); pool.finishAttempt(); return;
        }
        long chunkKey = chunkKey(x, z);
        // 捕获当前信号量：reload 会替换 chunkLoads，旧任务必须释放自己借用的那一个。
        final Semaphore loads = manager.chunkLoads();
        if (!pool.reserve(chunkKey)) {
            pool.fail(SpotPool.Reason.DUPLICATE); pool.finishAttempt(); return;
        }
        final PoolAttempt attempt = new PoolAttempt(pool, chunkKey, manager);
        manager.activeAttempts.add(attempt);
        try {
            manager.runAsyncTracked(() -> prepareLoad(pool, world, x, z, attempt, loads, 0));
        } catch (Throwable t) {
            // 调度器在关服/重载时可能拒绝任务：release 由 Attempt.finish 统一完成。
            attempt.finish(SpotPool.Reason.OTHER);
        }
    }

    /** 最多等待许可约 2 秒（40 tick 重试），避免长期占住在途名额。 */
    private static final int MAX_LOAD_RETRIES = 40;

    /**
     * 异步线程：间距检查后获取共享加载许可；并发已满时延迟重试，而不是立即丢弃候选。
     * 立即返回 PRESSURE 会让多区域同时预热时靠前的区域抢光全部许可，靠后的区域长期挨饿。
     */
    private void prepareLoad(SpotPool pool, World world, int x, int z,
                             PoolAttempt attempt, Semaphore loads, int retry) {
        if (manager.isClosed() || pool.isClosed() || attempt.settled.get()) {
            attempt.finish(SpotPool.Reason.OTHER);
            return;
        }
        RegionSpec spec = pool.spec();
        if (tooClose(spec.world(), x, z)) {
            attempt.finish(SpotPool.Reason.SPACING);
            return;
        }
        if (!loads.tryAcquire()) {
            scheduleLoadRetry(pool, world, x, z, attempt, loads, retry);
            return;
        }
        if (!manager.limiter().tryAcquire()) {
            loads.release();
            scheduleLoadRetry(pool, world, x, z, attempt, loads, retry);
            return;
        }
        final int chunkX = x >> 4;
        final int chunkZ = z >> 4;
        final CompletableFuture<Chunk> chunkFuture;
        try {
            chunkFuture = loadChunk(world, chunkX, chunkZ);
        } catch (Throwable t) {
            loads.release();
            manager.limiter().release();
            attempt.finish(SpotPool.Reason.OTHER);
            return;
        }
        if (chunkFuture == null) {
            loads.release();
            manager.limiter().release();
            scheduleLoadRetry(pool, world, x, z, attempt, loads, retry);
            return;
        }
        attempt.attachChunkFuture(chunkFuture);
        chunkFuture.whenComplete((chunk, error) -> {
            try {
                if (error != null || chunk == null || manager.isClosed()
                        || attempt.settled.get()) {
                    attempt.finish(SpotPool.Reason.TERRAIN);
                    return;
                }
                // getChunkAtAsync 的 future 在个别 Paper 版本上会早于
                // Chunk#isLoaded() 翻转完成；此时立刻读方块会被 SafetyGate
                // 的“区块必须已加载”保护判成 TERRAIN，表现为点池一直
                // 填不满、terrain fail 暴涨。这里必须和实时搜索一样先确认。
                if (!chunk.isLoaded()) {
                    attempt.finish(SpotPool.Reason.TERRAIN);
                    return;
                }
                // Folia 的区域任务通常排到下一个 tick，若没有票据，
                // 刚异步加载完的区块会在检查前被卸载。future 已完成时区块
                // 已在内存中，此时补票据不会触发同步读盘，但能挡住卸载。
                attempt.holdChunk(world, chunkX, chunkZ);
                try {
                    scheduleLocalCheck(pool, world, x, z, attempt);
                } catch (Throwable t) {
                    attempt.finish(SpotPool.Reason.OTHER);
                }
            } finally {
                loads.release();
                manager.limiter().release();
            }
        });
    }

    private void scheduleLoadRetry(SpotPool pool, World world, int x, int z,
                                   PoolAttempt attempt, Semaphore loads, int retry) {
        if (retry >= MAX_LOAD_RETRIES) {
            attempt.finish(SpotPool.Reason.PRESSURE);
            return;
        }
        try {
            manager.scheduler.runLater(() -> {
                if (manager.isClosed() || pool.isClosed() || attempt.settled.get()) {
                    attempt.finish(SpotPool.Reason.OTHER);
                    return;
                }
                try {
                    manager.runAsyncTracked(
                            () -> prepareLoad(pool, world, x, z, attempt, loads, retry + 1));
                } catch (Throwable t) {
                    attempt.finish(SpotPool.Reason.OTHER);
                }
            }, 1L);
        } catch (Throwable t) {
            attempt.finish(SpotPool.Reason.OTHER);
        }
    }

    /**
     * 区块 Future 的回调线程因服务端实现而异：Paper 常在主线程完成，Folia 常在区域线程完成。
     * Paper 主线程已完成区块加载时直接检查，少一次 runAtChunk 排队；Folia 始终交给区域线程，
     * 绝不在错误的区域线程上读取方块。Spigot 的同步回退本来就在主线程，也会命中直接路径。
     */
    private void scheduleLocalCheck(SpotPool pool, World world, int x, int z, PoolAttempt attempt) {
        if (!manager.scheduler.isFolia() && Bukkit.isPrimaryThread()) {
            checkLocal(pool, world, x, z, attempt);
            return;
        }
        manager.scheduler.runAtChunk(world, x >> 4, z >> 4,
                () -> checkLocal(pool, world, x, z, attempt));
    }

    /** 区块线程：物理检查 + 群系过滤；同区块多试几列，然后进异步领地检查。 */
    private void checkLocal(SpotPool pool, World world, int x, int z, PoolAttempt attempt) {
        RegionSpec spec = pool.spec();
        try {
            if (manager.isClosed() || pool.isClosed() || attempt.settled.get()) {
                attempt.finish(SpotPool.Reason.OTHER);
                return;
            }
            int columns = Math.max(1, manager.config().search().columnsPerChunk());
            int chunkX = x >> 4;
            int chunkZ = z >> 4;
            int start = ThreadLocalRandom.current().nextInt(256);
            java.util.List<int[]> candidates = new java.util.ArrayList<>(columns);
            int tried = 0;
            for (int step = 0; step < 256 && tried < columns; step++) {
                int cx;
                int cz;
                if (step == 0) {
                    cx = x;
                    cz = z;
                } else {
                    int index = ColumnSampler.cellIndex(start, step);
                    cx = ColumnSampler.blockX(chunkX, index);
                    cz = ColumnSampler.blockZ(chunkZ, index);
                    if (cx == x && cz == z) continue;
                    if (!spec.contains(cx, cz)) continue;
                    if (!SafetyGate.insideBorder(world, cx, cz,
                            manager.config().search().borderMargin())) continue;
                }
                tried++;
                candidates.add(new int[]{cx, cz});
            }
            if (candidates.isEmpty()) {
                attempt.finish(SpotPool.Reason.TERRAIN);
                return;
            }
            new ColumnSearch(pool, world, spec, attempt, candidates).advance();
        } catch (Throwable t) {
            attempt.finish(SpotPool.Reason.OTHER);
        }
    }

    /**
     * 同区块多列并发检查：所有候选列同时投递到所属区域线程，哪一列先通过本地规则就先查领地，
     * 第一列成功入池即结算本次尝试；全部失败时才按原因统一结算。
     */
    private final class ColumnSearch {
        private final SpotPool pool;
        private final World world;
        private final RegionSpec spec;
        private final PoolAttempt attempt;
        private final java.util.List<int[]> candidates;
        private final BiomeRules rules;
        private final java.util.concurrent.atomic.AtomicInteger remaining;
        private final java.util.concurrent.atomic.AtomicBoolean terrainFailed =
                new java.util.concurrent.atomic.AtomicBoolean();
        private final java.util.concurrent.atomic.AtomicBoolean biomeFailed =
                new java.util.concurrent.atomic.AtomicBoolean();
        private final java.util.concurrent.atomic.AtomicBoolean spacingFailed =
                new java.util.concurrent.atomic.AtomicBoolean();
        private final java.util.concurrent.atomic.AtomicBoolean allDone =
                new java.util.concurrent.atomic.AtomicBoolean();

        private ColumnSearch(SpotPool pool, World world, RegionSpec spec, PoolAttempt attempt,
                             java.util.List<int[]> candidates) {
            this.pool = pool;
            this.world = world;
            this.spec = spec;
            this.attempt = attempt;
            this.candidates = candidates;
            this.rules = manager.config().biomeRules(spec.id());
            this.remaining = new java.util.concurrent.atomic.AtomicInteger(candidates.size());
        }

        void advance() {
            if (manager.isClosed() || pool.isClosed() || attempt.settled.get()) {
                attempt.finish(SpotPool.Reason.OTHER);
                return;
            }
            for (int[] col : candidates) {
                startColumn(col[0], col[1]);
            }
        }

        private void startColumn(int cx, int cz) {
            if (isDone()) {
                columnDone();
                return;
            }
            manager.safety().inspectLocalAsync(world, cx, cz, spec.minY(), spec.maxY(),
                    manager.scheduler).whenComplete((check, error) -> {
                if (isDone()) {
                    columnDone();
                    return;
                }
                if (error != null || check == null || !check.safe()) {
                    terrainFailed.set(true);
                    columnDone();
                    return;
                }
                final int groundY = check.groundY();
                Runnable evaluate = () -> evaluateColumn(cx, cz, groundY);
                try {
                    if (!manager.scheduler.isFolia() && Bukkit.isPrimaryThread()) {
                        evaluate.run();
                    } else {
                        manager.scheduler.runAtChunk(world, cx >> 4, cz >> 4, evaluate);
                    }
                } catch (Throwable t) {
                    attempt.finish(SpotPool.Reason.OTHER);
                }
            });
        }

        private void evaluateColumn(int cx, int cz, int groundY) {
            if (isDone()) {
                columnDone();
                return;
            }
            try {
                String biomeKey = biomeKey(world.getBiome(cx, groundY + 1, cz));
                if (rules.filterEnabled() && !rules.allows(biomeKey)) {
                    biomeFailed.set(true);
                    columnDone();
                    return;
                }
                if (rules.weightEnabled()
                        && ThreadLocalRandom.current().nextDouble()
                        > rules.acceptance(biomeKey)) {
                    biomeFailed.set(true);
                    columnDone();
                    return;
                }
                if (tooClose(spec.world(), cx, cz)) {
                    spacingFailed.set(true);
                    columnDone();
                    return;
                }
                try {
                    manager.runAsyncTracked(
                            () -> checkClaim(pool, world, cx, groundY, cz, attempt));
                } catch (Throwable t) {
                    attempt.finish(SpotPool.Reason.OTHER);
                }
            } catch (Throwable t) {
                attempt.finish(SpotPool.Reason.OTHER);
            }
        }

        private boolean isDone() {
            return manager.isClosed() || pool.isClosed() || attempt.settled.get();
        }

        private void columnDone() {
            if (remaining.decrementAndGet() == 0) finishAll();
        }

        private void finishAll() {
            if (!allDone.compareAndSet(false, true)) return;
            if (attempt.settled.get()) return;
            if (terrainFailed.get()) {
                manager.ledger().recordFailure(spec.world(), candidates.get(0)[0],
                        candidates.get(0)[1],
                        manager.config().pool().badTtlSeconds(),
                        manager.config().pool().badFailureThreshold());
                attempt.finish(SpotPool.Reason.TERRAIN);
            } else if (biomeFailed.get()) {
                attempt.finish(SpotPool.Reason.BIOME);
            } else if (spacingFailed.get()) {
                attempt.finish(SpotPool.Reason.SPACING);
            } else {
                attempt.finish(SpotPool.Reason.TERRAIN);
            }
        }
    }

    /** 异步线程：WorldGuard + 领地检查，只有明确没有 claim 才入池。 */
    private void checkClaim(SpotPool pool, World world, int x, int groundY, int z,
                            PoolAttempt attempt) {
        RegionSpec spec = pool.spec();
        boolean ok = false;
        try {
            if (manager.isClosed() || pool.isClosed() || attempt.settled.get()) {
                attempt.finish(SpotPool.Reason.OTHER);
                return;
            }
            Location loc = new Location(world, x + 0.5, groundY + 1.0, z + 0.5);
            if (!manager.safety().wgAllows(manager.registry(), loc)) {
                attempt.finish(SpotPool.Reason.TERRAIN);
                return;
            }
            Optional<ClaimRef> claim = manager.registry().claimAtNonRegion(loc);
            // provider 查询异常的哨兵不是可用落点；claim 内的点也一律丢弃。
            if (claim.isPresent()) {
                attempt.finish(SpotPool.Reason.TERRAIN);
                return;
            }
            // “检查未结算 + 入池”必须是一个不可分割动作：45 秒超时线程可能在领地查询
            // 返回后、offer 前完成结算，若只做 settled.get() 检查，队列会多出一个幽灵点。
            if (!attempt.commit(() -> pool.offer(new PoolSpot(spec.world(), x + 0.5,
                    groundY + 1.0, z + 0.5, ThreadLocalRandom.current().nextFloat() * 360f,
                    0f, System.currentTimeMillis())))) {
                // 队列已满（管理扫描常把库存灌到上限）或池正在关闭：这是容量压力，
                // 不是世界/调度器故障；归到 PRESSURE 才不会触发系统故障退避和误导告警。
                attempt.finish(SpotPool.Reason.PRESSURE);
                return;
            }
            // 只有地形、群系、边界与领地全部通过才清零连续失败计数。
            manager.ledger().recordSuccess(spec.world(), x, z);
            ok = true;
        } catch (Throwable t) {
            attempt.finish(SpotPool.Reason.OTHER);
        } finally {
            if (ok) attempt.finish(null);
        }
    }

    boolean tooClose(String worldName, int x, int z) {
        int min = manager.config().pool().spacingBlocks();
        if (min <= 0) return false;
        var deque = manager.recent(worldName);
        if (deque == null) return false;
        double min2 = (double) min * min;
        long now = System.currentTimeMillis();
        synchronized (deque) {
            for (SpotPoolManager.RecentSpot spot : deque) {
                if (spot.expireAt() <= now) continue;
                double dx = spot.x() - x;
                double dz = spot.z() - z;
                if (dx * dx + dz * dz < min2) return true;
            }
        }
        return false;
    }

    private static int clampCoord(int value) {
        return Math.max(-30_000_000, Math.min(30_000_000, value));
    }

    private CompletableFuture<Chunk> loadChunk(World world, int chunkX, int chunkZ) {
        return PoolChunkLoader.load(manager.scheduler, world, chunkX, chunkZ);
    }

    private static long chunkKey(int x, int z) {
        return ((long) (x >> 4) << 32) ^ ((z >> 4) & 0xFFFFFFFFL);
    }

    private static String biomeKey(Biome biome) {
        return biome == null ? "" : biome.getKey().getKey();
    }
}