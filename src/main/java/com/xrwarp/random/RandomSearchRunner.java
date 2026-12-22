package com.xrwarp.random;

import com.xrwarp.claim.ClaimRegistry;
import com.xrwarp.config.XrConfig;
import com.xrwarp.model.SearchTicket;
import com.xrwarp.scheduler.ChunkTicketLease;
import com.xrwarp.scheduler.SchedulerAdapter;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.Biome;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 实时搜索的候选批处理与区块检查执行器。
 *
 * <p>从 {@link RandomEngine} 拆出后，引擎只保留对外入口、票据与线程池生命周期；
 * 这里集中处理“采样一批候选 → 并行异步加载 → 谁先就绪先检查 → 区块线程物理/群系
 * 检查 → 异步领地查询”。线程模型与原实现一致：Folia 不跨区域并行，区块加载许可在
 * 任何提前结束路径都必须归还。</p>
 */
final class RandomSearchRunner {

    private final XrConfig config;
    private final ClaimRegistry registry;
    private final SchedulerAdapter scheduler;
    private final SafetyGate safety;
    private final BadSpotLedger ledger;
    private final ChunkLoadLimiter limiter;
    private final SearchDiagnostics diagnostics;

    RandomSearchRunner(XrConfig config, ClaimRegistry registry, SchedulerAdapter scheduler,
                       SafetyGate safety, BadSpotLedger ledger, ChunkLoadLimiter limiter,
                       SearchDiagnostics diagnostics) {
        this.config = config;
        this.registry = registry;
        this.scheduler = scheduler;
        this.safety = safety;
        this.ledger = ledger;
        this.limiter = limiter;
        this.diagnostics = diagnostics;
    }

    void runSearch(float yaw, float pitch, World world, SearchWorldSnapshot snapshot,
                           int centerX, int centerZ,
                           int minDistance, int maxDistance, int minYInput, int maxYInput,
                           RegionSpec region, CompletableFuture<SearchTicket.LocationHolder> future,
                           long budgetMillis) {
        XrConfig.SearchSettings settings = config.search();
        long deadline = System.currentTimeMillis() + Math.max(1L, budgetMillis);
        int chunksLoaded = 0;
        ThreadLocalRandom random = ThreadLocalRandom.current();
        int centerXClamped = clamp(centerX, -30_000_000, 30_000_000);
        int centerZClamped = clamp(centerZ, -30_000_000, 30_000_000);
        int minRadius = clamp(minDistance, 0, 30_000_000);
        int maxRadius = clamp(maxDistance, 0, 30_000_000);
        if (maxRadius <= minRadius) {
            maxRadius = minRadius == 30_000_000 ? 30_000_000 : minRadius + 1;
        }
        int minY = clamp(minYInput, -4096, 4096);
        int maxY = clamp(maxYInput, -4096, 4097);
        if (maxY <= minY) maxY = minY == 4097 ? 4097 : minY + 1;
        final int maxYLimit = maxY;
        // 一个搜索线程复用一个二元数组，避免每个候选点都分配 int[2]。
        final int[] samplePoint = new int[2];

        // 候选区块并行加载 + 并发检查：Paper 与 Folia 都一次预取多个候选，
        // 物理检查固定在各自区块所属线程执行；任一批候选命中安全点立即返回。
        final int batchSize = settings.probeParallelism() > 1
                ? Math.max(1, Math.min(settings.probeParallelism(), settings.maxChunkLoads()))
                : 1;
        final List<Candidate> batch = new ArrayList<>(batchSize);
        int attempt = 0;
        while (attempt < settings.maxCandidates()) {
            if (future.isDone()) return;
            long remaining = deadline - System.currentTimeMillis();
            if (remaining <= 0 || chunksLoaded >= settings.maxChunkLoads()) {
                future.complete(null);
                return;
            }

            batch.clear();
            while (batch.size() < batchSize
                    && attempt < settings.maxCandidates()
                    && chunksLoaded < settings.maxChunkLoads()
                    && System.currentTimeMillis() < deadline) {
                attempt++;
                int x;
                int z;
                if (region != null) {
                    if (!region.sampleInto(random, samplePoint)) continue;
                    x = clamp(samplePoint[0], -30_000_000, 30_000_000);
                    z = clamp(samplePoint[1], -30_000_000, 30_000_000);
                    if (!region.contains(x, z)) continue;
                } else {
                    // 面积均匀环形采样：sqrt 保证不往圆心堆；先转 double，避免大半径平方溢出。
                    double radius = minRadius == maxRadius ? minRadius
                            : Math.sqrt(random.nextDouble((double) minRadius * minRadius,
                            (double) maxRadius * maxRadius));
                    double angle = random.nextDouble(0, Math.PI * 2);
                    x = clamp(centerXClamped + (int) Math.round(Math.cos(angle) * radius),
                            -30_000_000, 30_000_000);
                    z = clamp(centerZClamped + (int) Math.round(Math.sin(angle) * radius),
                            -30_000_000, 30_000_000);
                }

                // 边界必须在加载区块前检查：非法/零边界不允许被当成无限制，也不能先白加载区块。
                if (!snapshot.insideBorder(x, z, settings.borderMargin())) continue;
                // 坏点记忆同样放在加载前：已知的海洋/空洞区块不再支付一次异步加载成本。
                if (ledger != null && ledger.isBad(snapshot.worldName(), x, z)) continue;
                batch.add(new Candidate(x, z));
            }
            if (batch.isEmpty()) {
                if (attempt >= settings.maxCandidates()
                        || chunksLoaded >= settings.maxChunkLoads()
                        || System.currentTimeMillis() >= deadline) {
                    break;
                }
                continue;
            }

            // 先把整批区块的异步加载全部发出去；谁先生成完就先检查谁，
            // 不再被批内第一个慢区块拖住。批量上限很小（默认 4），
            // anyOf 只创建轻量 future，不会按候选数量持续分配。
            final List<PendingLoad> pendingLoads = new ArrayList<>(batch.size());
            try {
                for (Candidate candidate : batch) {
                    if (chunksLoaded >= settings.maxChunkLoads()) break;
                    // 全服背压：拿不到许可时最多等 100ms，避免瞬间把服务器区块生成打满；
                    // 拿不到就放弃本批剩余候选，由外层预算自然结束，而不是无限重试。
                    if (!limiter.tryAcquire(100L)) {
                        diagnostics.backpressureSkip();
                        break;
                    }
                    CompletableFuture<Chunk> load;
                    try {
                        load = loadChunk(world, candidate.x() >> 4, candidate.z() >> 4);
                    } catch (Throwable t) {
                        limiter.release();
                        continue;
                    }
                    if (load == null) {
                        limiter.release();
                        continue;
                    }
                    chunksLoaded++;
                    diagnostics.chunkLoad();
                    PendingLoad pending = new PendingLoad(candidate, load, limiter);
                    load.whenComplete((chunk, error) -> pending.release());
                    pendingLoads.add(pending);
                }
                if (pendingLoads.isEmpty()) {
                    if (attempt >= settings.maxCandidates()
                            || chunksLoaded >= settings.maxChunkLoads()
                            || System.currentTimeMillis() >= deadline) {
                        break;
                    }
                    continue;
                }
                final List<PendingProbe> activeProbes = new ArrayList<>(batch.size());
                while (!pendingLoads.isEmpty() || !activeProbes.isEmpty()) {
                    if (future.isDone()) return;
                    long left = deadline - System.currentTimeMillis();
                    if (left <= 0) {
                        future.complete(null);
                        return;
                    }
                    // 已就绪的区块立刻异步发起物理检查，不等同批慢区块。
                    for (int i = pendingLoads.size() - 1; i >= 0; i--) {
                        PendingLoad pending = pendingLoads.get(i);
                        if (!pending.future.isDone()) continue;
                        pendingLoads.remove(i);
                        Chunk chunk;
                        try {
                            chunk = pending.future.getNow(null);
                        } catch (Throwable t) {
                            pending.release();
                            continue;
                        }
                        // 区块加载已结束，无论成功失败都立刻归还全局许可，不等到下一批。
                        pending.release();
                        if (chunk == null) continue;
                        Candidate candidate = pending.candidate;
                        activeProbes.add(startProbe(world, snapshot, candidate.x(), candidate.z(),
                                minY, maxYLimit, region, centerXClamped, centerZClamped,
                                minRadius, maxRadius, future, deadline));
                    }
                    // 收集已完成的检查结果；任一列命中立即返回。
                    for (int i = activeProbes.size() - 1; i >= 0; i--) {
                        PendingProbe probe = activeProbes.get(i);
                        if (!probe.future.isDone()) continue;
                        activeProbes.remove(i);
                        ProbeOutcome outcome;
                        try {
                            outcome = probe.future.getNow(
                                    ProbeOutcome.none(SearchDiagnostics.Reason.OTHER));
                        } catch (Throwable t) {
                            outcome = ProbeOutcome.none(SearchDiagnostics.Reason.OTHER);
                        }
                        if (outcome == null) continue;
                        if (future.isDone()) return;
                        diagnostics.candidate(outcome.reason());
                        if (outcome.found()) {
                            future.complete(new SearchTicket.LocationHolder(
                                    snapshot.worldName(), outcome.x() + 0.5, outcome.groundY() + 1.0,
                                    outcome.z() + 0.5, yaw, pitch));
                            return;
                        }
                    }
                    if (pendingLoads.isEmpty() && activeProbes.isEmpty()) break;
                    long waitLeft = deadline - System.currentTimeMillis();
                    if (waitLeft <= 0) {
                        future.complete(null);
                        return;
                    }
                    List<CompletableFuture<?>> waiters = new ArrayList<>(
                            pendingLoads.size() + activeProbes.size());
                    for (PendingLoad pending : pendingLoads) waiters.add(pending.future);
                    for (PendingProbe probe : activeProbes) waiters.add(probe.future);
                    try {
                        await(CompletableFuture.anyOf(waiters.toArray(new CompletableFuture<?>[0])),
                                future, Math.min(waitLeft, 25L));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        future.complete(null);
                        return;
                    } catch (TimeoutException | ExecutionException e) {
                        // 25ms 分段等待或单个候选失败：回到循环检查 owner/截止时间与其它候选。
                    }
                }
            } finally {
                // 搜索提前结束时尚未完成的区块加载许可必须立即归还，否则会永久耗尽全局上限。
                for (PendingLoad pending : pendingLoads) pending.release();
            }
        }
        future.complete(null);
    }

    /**
     * 异步发起单候选区块检查：物理检查固定在区块所属线程，同区块多列并发推进，
     * 领地查询在异步线程完成。返回的 future 不阻塞搜索线程，可并行观察多个候选。
     */
    private PendingProbe startProbe(World world, SearchWorldSnapshot snapshot, int x, int z, int minY, int maxYLimit,
                                    RegionSpec region, int centerX, int centerZ,
                                    int minRadius, int maxRadius,
                                    CompletableFuture<?> owner, long deadline) {
        CompletableFuture<ProbeOutcome> check = new CompletableFuture<>();
        PendingProbe probe = new PendingProbe(check);
        if (owner.isDone() || System.currentTimeMillis() >= deadline) {
            check.complete(ProbeOutcome.none(owner.isDone()
                    ? SearchDiagnostics.Reason.CANCELLED : SearchDiagnostics.Reason.TIMEOUT));
            return probe;
        }
        owner.whenComplete((value, error) -> check.complete(
                ProbeOutcome.none(SearchDiagnostics.Reason.CANCELLED)));
        try {
            scheduler.runAtChunk(world, x >> 4, z >> 4, () -> {
                try {
                    if (owner.isDone() || check.isDone()) return;
                    // 票据在目标区块所属区域线程申请：Folia 只允许区域线程安全持票，
                    // 同时覆盖从区块加载完成到多列物理检查结束的整个窗口。
                    ChunkTicketLease lease = ChunkTicketLease.acquire(
                            scheduler, world, x >> 4, z >> 4);
                    AtomicBoolean leaseClosed = new AtomicBoolean();
                    check.whenComplete((outcome, error) -> {
                        if (leaseClosed.compareAndSet(false, true)) lease.close();
                    });
                    runProbeChunk(world, snapshot, x, z, minY, maxYLimit, region, centerX, centerZ,
                            minRadius, maxRadius, owner, check);
                } catch (Throwable t) {
                    check.complete(ProbeOutcome.none(SearchDiagnostics.Reason.OTHER));
                }
            });
        } catch (Throwable t) {
            check.complete(ProbeOutcome.none(SearchDiagnostics.Reason.OTHER));
        }
        return probe;
    }

    /** 区块线程内执行的多列物理检查与异步领地查询；异常由调用方兜底结算。 */
    private void runProbeChunk(World world, SearchWorldSnapshot snapshot, int x, int z, int minY, int maxYLimit,
                               RegionSpec region, int centerX, int centerZ,
                               int minRadius, int maxRadius,
                               CompletableFuture<?> owner, CompletableFuture<ProbeOutcome> check) {
        int columns = Math.max(1, config.search().columnsPerChunk());
        int start = ThreadLocalRandom.current().nextInt(256);
        int chunkX = x >> 4;
        int chunkZ = z >> 4;
        BiomeRules biomeRules = config.biomeRules(region == null ? null : region.id());
        int[][] candidates = new int[columns][];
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
                if (region != null) {
                    if (!region.contains(cx, cz)) continue;
                } else if (!ColumnSampler.inRing(cx, cz, centerX, centerZ, minRadius, maxRadius)) {
                    continue;
                }
                if (!snapshot.insideBorder(cx, cz, config.search().borderMargin())) continue;
                if (ledger != null && ledger.isBad(snapshot.worldName(), cx, cz)) continue;
            }
            candidates[tried++] = new int[]{cx, cz};
        }
        new ProbeChunk(config, safety, registry, ledger, scheduler, diagnostics,
                world, snapshot, x, z, minY, maxYLimit, biomeRules, candidates, tried,
                owner, check).advance();
    }

    /**
     * 分段等待异步结果，同时观察搜索票据是否已经结束。
     * 只使用 JDK CompletableFuture，不额外提交服务端任务；50ms 的轮询粒度用来
     * 让玩家退出后的搜索线程尽快归还，而不是阻塞到搜索总超时。
     */
    private static <T> T await(CompletableFuture<T> task, CompletableFuture<?> owner,
                               long timeoutMs) throws InterruptedException, ExecutionException,
            TimeoutException {
        long deadline = System.nanoTime()
                + TimeUnit.MILLISECONDS.toNanos(Math.max(1L, timeoutMs));
        while (true) {
            if (owner.isDone()) return null;
            long remainingNanos = deadline - System.nanoTime();
            if (remainingNanos <= 0) throw new TimeoutException();
            try {
                return task.get(Math.min(remainingNanos, TimeUnit.MILLISECONDS.toNanos(50L)),
                        TimeUnit.NANOSECONDS);
            } catch (TimeoutException e) {
                // 分段超时不是最终超时；继续检查 owner，直到真正的截止时间。
            }
        }
    }

    private static int clamp(int value, int lo, int hi) {
        return Math.max(lo, Math.min(hi, value));
    }

    /**
     * 加载候选区块。Paper/Folia 走异步接口；Spigot 没有该 API 时，
     * 回退到区块所属线程同步加载，保证功能可用而不是让所有候选点直接失败。
     */
    private record Candidate(int x, int z) {
    }

    /** 一个正在异步检查的候选区块；owner 结束或检查完成时自动释放区块票据。 */
    private record PendingProbe(CompletableFuture<ProbeOutcome> future) {
    }

    /** 一次已拿到全局许可的区块加载；release 幂等，避免回调与提前放弃重复归还。 */
    private static final class PendingLoad {
        private final Candidate candidate;
        private final CompletableFuture<Chunk> future;
        private final ChunkLoadLimiter limiter;
        private final AtomicBoolean released = new AtomicBoolean();

        private PendingLoad(Candidate candidate, CompletableFuture<Chunk> future,
                            ChunkLoadLimiter limiter) {
            this.candidate = candidate;
            this.future = future;
            this.limiter = limiter;
        }

        private void release() {
            if (released.compareAndSet(false, true)) limiter.release();
        }
    }

    private CompletableFuture<Chunk> loadChunk(World world, int chunkX, int chunkZ) {
        // 区块 API 只能在目标区块所属线程调用；搜索线程只等待返回的 Future。
        CompletableFuture<Chunk> future = new CompletableFuture<>();
        try {
            scheduler.runAtChunk(world, chunkX, chunkZ, () -> {
                try {
                    CompletableFuture<Chunk> async = world.getChunkAtAsync(chunkX, chunkZ, true);
                    if (async == null) {
                        future.completeExceptionally(new IllegalStateException("getChunkAtAsync returned null"));
                        return;
                    }
                    async.whenComplete((chunk, error) -> {
                        if (error != null) future.completeExceptionally(error);
                        else future.complete(chunk);
                    });
                } catch (Throwable unsupported) {
                    // 旧服务端没有异步区块 API 时，在执行本任务的区块线程同步加载。
                    try {
                        future.complete(world.getChunkAt(chunkX, chunkZ));
                    } catch (Throwable error) {
                        future.completeExceptionally(error);
                    }
                }
            });
        } catch (Throwable error) {
            future.completeExceptionally(error);
        }
        return future;
    }
}
