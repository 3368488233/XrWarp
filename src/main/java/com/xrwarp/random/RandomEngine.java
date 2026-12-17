package com.xrwarp.random;

import com.xrwarp.claim.ClaimRegistry;
import com.xrwarp.config.XrConfig;
import com.xrwarp.model.ClaimRef;
import com.xrwarp.model.SearchTicket;
import com.xrwarp.scheduler.ChunkTicketLease;
import com.xrwarp.scheduler.SchedulerAdapter;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.Biome;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 实时采样 + 候选点预算；不预生成静态点池。
 * 候选点用坐标参与计算，最终通过后才构造 Location；claim 查询在本地物理检查通过后执行。
 *
 * <p>首次进服与 RTP 使用同一套规则：任何 claim / WorldGuard 禁区都拒绝，
 * 没有“自己的领地可以落”的例外。</p>
 */
public final class RandomEngine {

    private final XrConfig config;
    private final ClaimRegistry registry;
    private final SchedulerAdapter scheduler;
    private final SafetyGate safety;
    private final BadSpotLedger ledger;
    private final ChunkLoadLimiter limiter;
    private final SearchDiagnostics diagnostics;
    private volatile Semaphore concurrency;
    private final AtomicInteger queued = new AtomicInteger();
    private final ConcurrentHashMap<UUID, SearchTicket> tickets = new ConcurrentHashMap<>();
    /** 票据表的短临界区锁；不在 ConcurrentHashMap 实例上同步，避免与其他代码的锁顺序耦合。 */
    private final Object ticketLock = new Object();
    /**
     * 实时搜索专用线程池。搜索需要按候选点顺序等待区块加载与区块线程检查；
     * 这些等待绝不能占用 Paper/Folia 的公共异步调度线程，否则池补货和首登确认会被饿死。
     */
    private volatile ExecutorService searchExecutor;

    public RandomEngine(XrConfig config, ClaimRegistry registry,
                        SchedulerAdapter scheduler, SafetyGate safety) {
        this(config, registry, scheduler, safety, null);
    }

    /**
     * @param ledger 坏点记忆；实时搜索在加载区块前先跳过已知坏区块，
     *               并在物理检查失败后写回，避免点池关闭时反复踩同一片海洋/空洞。
     */
    public RandomEngine(XrConfig config, ClaimRegistry registry,
                        SchedulerAdapter scheduler, SafetyGate safety, BadSpotLedger ledger) {
        this(config, registry, scheduler, safety, ledger, null, null);
    }

    public RandomEngine(XrConfig config, ClaimRegistry registry,
                        SchedulerAdapter scheduler, SafetyGate safety, BadSpotLedger ledger,
                        ChunkLoadLimiter limiter, SearchDiagnostics diagnostics) {
        this.config = config;
        this.registry = registry;
        this.scheduler = scheduler;
        this.safety = safety;
        this.ledger = ledger;
        this.limiter = limiter == null ? new ChunkLoadLimiter(config) : limiter;
        this.diagnostics = diagnostics == null ? new SearchDiagnostics() : diagnostics;
        int threads = Math.max(1, config.search().maxConcurrent());
        this.concurrency = new Semaphore(threads);
        this.searchExecutor = newSearchExecutor(threads);
    }

    public SearchDiagnostics diagnostics() {
        return diagnostics;
    }

    public ChunkLoadLimiter limiter() {
        return limiter;
    }

    /** 当前排队/进行中的搜索数量，供管理诊断展示。 */
    public int queuedSearches() {
        return queued.get();
    }

    /** 配置重载后更新并发上限；已在途的搜索持旧信号量与旧线程池，结束后自行释放。 */
    public void reload() {
        int threads = Math.max(1, config.search().maxConcurrent());
        this.concurrency = new Semaphore(threads);
        ExecutorService old = this.searchExecutor;
        this.searchExecutor = newSearchExecutor(threads);
        if (old != null) old.shutdown();
    }

    /** 插件关闭时中断仍在等待区块的搜索线程，避免拖住服务端卸载。 */
    public void shutdown() {
        ExecutorService executor = this.searchExecutor;
        if (executor != null) executor.shutdownNow();
    }

    private static ExecutorService newSearchExecutor(int threads) {
        return Executors.newFixedThreadPool(threads, task -> {
            Thread thread = new Thread(task, "XrWarp-Search");
            thread.setDaemon(true);
            return thread;
        });
    }

    /** 玩家退出时主动结束搜索；避免离线玩家继续加载区块、占用搜索线程和票据。 */
    public void cancel(UUID uuid) {
        if (uuid == null) return;
        SearchTicket ticket = tickets.get(uuid);
        if (ticket != null) ticket.cancel();
    }

    public CompletableFuture<SearchTicket.LocationHolder> search(Player player, String worldName,
                                                                 int centerX, int centerZ,
                                                                 int minDistance, int maxDistance) {
        XrConfig.SearchSettings settings = config.search();
        return searchInternal(player.getUniqueId(), player, worldName, centerX, centerZ,
                minDistance, maxDistance, settings.minY(), settings.maxY(), null,
                settings.timeoutSeconds() * 1000L);
    }

    /** 带区域高度的搜索；预检点池关闭或回退实时搜索时仍遵守区域 min-y/max-y。 */
    public CompletableFuture<SearchTicket.LocationHolder> search(Player player, String worldName,
                                                                 int centerX, int centerZ,
                                                                 int minDistance, int maxDistance,
                                                                 int minY, int maxY) {
        return searchInternal(player.getUniqueId(), player, worldName, centerX, centerZ,
                minDistance, maxDistance, minY, maxY, null,
                config.search().timeoutSeconds() * 1000L);
    }

    /** 按区域形状（圆形/方形/矩形/多边形）实时采样，点池关闭或回退时仍不越界。 */
    public CompletableFuture<SearchTicket.LocationHolder> searchRegion(Player player, RegionSpec region) {
        if (region == null || player == null || region.world() == null || region.world().isBlank()) {
            return CompletableFuture.completedFuture(null);
        }
        return searchInternal(player.getUniqueId(), player, region.world(), region.centerX(),
                region.centerZ(), region.minRadius(), region.maxRadius(), region.minY(),
                region.maxY(), region, config.search().timeoutSeconds() * 1000L);
    }

    /**
     * 登录阶段（还没有 Player 实例）使用的区域搜索。
     *
     * <p>首次进服的预检点池为空时（刚开服、join 区域地形恶劣）用它兜底：
     * 仍然只采样、加载区块、查领地，仍然在玩家落地前完成，只是拿不到玩家朝向，
     * 随机一个 yaw、pitch=0。调用方负责给一个不超过登录等待时间的预算。</p>
     *
     * @param uuid         玩家 UUID，用于票据去重与玩家退出时取消
     * @param region       区域定义
     * @param budgetMillis 本次搜索的时间预算（毫秒）
     */
    public CompletableFuture<SearchTicket.LocationHolder> searchRegionFor(UUID uuid, RegionSpec region,
                                                                          long budgetMillis) {
        if (uuid == null || region == null || region.world() == null || region.world().isBlank()) {
            return CompletableFuture.completedFuture(null);
        }
        return searchInternal(uuid, null, region.world(), region.centerX(), region.centerZ(),
                region.minRadius(), region.maxRadius(), region.minY(), region.maxY(), region,
                Math.max(1L, budgetMillis));
    }

    private CompletableFuture<SearchTicket.LocationHolder> searchInternal(UUID id, Player player,
                                                                          String worldName,
                                                                          int centerX, int centerZ,
                                                                          int minDistance, int maxDistance,
                                                                          int minY, int maxY,
                                                                          RegionSpec region,
                                                                          long budgetMillis) {
        CompletableFuture<SearchTicket.LocationHolder> future = new CompletableFuture<>();
        if (id == null || worldName == null || worldName.isBlank()) {
            future.complete(null);
            return future;
        }
        final SearchTicket ticket;
        // 票据保存“异常也转 null”的视图：重复点击拿到的 future 不会因超时抛异常。
        CompletableFuture<SearchTicket.LocationHolder> result = future.exceptionally(error -> null);

        if (player == null) {
            // 登录阶段没有 Player，不占用玩家票据表：否则同一 UUID 登录后立刻 /xrwarp rtp
            // 会拿到这次登录搜索的 future（区域都不是同一个），属于串线。
            // 先原子占位再判断上限，避免多个登录线程同时通过 get() 检查后一起超额。
            if (queued.incrementAndGet() > config.search().queueSize()) {
                queued.decrementAndGet();
                future.complete(null);
                return result;
            }
            ticket = null;
        } else {
            synchronized (ticketLock) {
                SearchTicket existing = tickets.get(id);
                if (existing != null && !existing.getFuture().isDone()) {
                    return existing.getFuture();
                }
                if (queued.incrementAndGet() > config.search().queueSize()) {
                    queued.decrementAndGet();
                    future.complete(null);
                    return result;
                }
                ticket = new SearchTicket(result, future);
                tickets.put(id, ticket);
            }
        }

        World world = Bukkit.getWorld(worldName);
        if (world == null) {
            if (ticket != null) tickets.remove(id, ticket);
            queued.decrementAndGet();
            future.complete(null);
            return result;
        }

        // 任何调度异常/区块卡死都不能让票据永久占位；超时后由 whenComplete 统一清理。
        final long searchStartNanos = System.nanoTime();
        diagnostics.searchStarted();
        future.orTimeout(budgetMillis + 5_000L, TimeUnit.MILLISECONDS);
        future.whenComplete((holder, throwable) -> {
            SearchDiagnostics.SearchResult outcome;
            if (holder != null) outcome = SearchDiagnostics.SearchResult.SUCCESS;
            else if (throwable == null) outcome = SearchDiagnostics.SearchResult.NO_SAFE;
            else if (throwable instanceof TimeoutException) outcome = SearchDiagnostics.SearchResult.TIMEOUT;
            else if (throwable instanceof CancellationException) outcome = SearchDiagnostics.SearchResult.CANCELLED;
            else outcome = SearchDiagnostics.SearchResult.ERROR;
            diagnostics.searchCompleted(outcome, System.nanoTime() - searchStartNanos);
            if (ticket != null) tickets.remove(id, ticket);
            queued.decrementAndGet();
        });

        // 登录阶段没有 Player：直接进搜索线程，随机 yaw、pitch=0。
        if (player == null) {
            startAsync(ThreadLocalRandom.current().nextFloat() * 360f, 0f, world, centerX,
                    centerZ, minDistance, maxDistance, minY, maxY, region, future, budgetMillis);
            return result;
        }
        // Folia 下读取玩家朝向必须在实体线程；Paper 下等价于下一 tick 执行。
        try {
            scheduler.runAtEntity(player, () -> {
                if (future.isDone()) return;
                if (!player.isOnline()) {
                    future.complete(null);
                    return;
                }
                float yaw = player.getYaw();
                float pitch = player.getPitch();
                startAsync(yaw, pitch, world, centerX, centerZ, minDistance, maxDistance,
                        minY, maxY, region, future, budgetMillis);
            });
        } catch (Throwable t) {
            future.complete(null);
        }
        return result;
    }

    private void startAsync(float yaw, float pitch, World world, int centerX, int centerZ,
                            int minDistance, int maxDistance, int minY, int maxY, RegionSpec region,
                            CompletableFuture<SearchTicket.LocationHolder> future, long budgetMillis) {
        ExecutorService executor = searchExecutor;
        // 重载会替换 concurrency/searchExecutor；旧任务必须继续使用提交时的那一组，
        // 否则旧线程池里的任务会去抢新信号量，重载后并发上限会被瞬间突破。
        Semaphore gate = concurrency;
        try {
            executor.execute(() -> {
                boolean acquired;
                try {
                    acquired = gate.tryAcquire(3, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    future.complete(null);
                    return;
                }
                if (!acquired) {
                    future.complete(null);
                    return;
                }
                try {
                    runSearch(yaw, pitch, world, centerX, centerZ, minDistance, maxDistance,
                            minY, maxY, region, future, budgetMillis);
                } catch (Throwable t) {
                    future.complete(null);
                } finally {
                    gate.release();
                }
            });
        } catch (Throwable t) {
            future.complete(null);
        }
    }

    private void runSearch(float yaw, float pitch, World world, int centerX, int centerZ,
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

        // 候选区块并行预加载：实时搜索最贵的是 chunk 生成/读盘，不是 5×5 物理检查。
        // 顺序搜索一次只等一个区块，1 万格环上经常要等 7～10 秒；这里一次预取
        // 多个候选，谁先就绪谁先检查，命中安全点立即返回。Folia 的区块归属由
        // 区域线程管理，不做跨区域并行，自动退回顺序模式。
        final boolean parallel = !scheduler.isFolia() && settings.probeParallelism() > 1;
        final int batchSize = parallel
                ? Math.min(settings.probeParallelism(), settings.maxChunkLoads()) : 1;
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
                if (!SafetyGate.insideBorder(world, x, z, settings.borderMargin())) continue;
                // 坏点记忆同样放在加载前：已知的海洋/空洞区块不再支付一次异步加载成本。
                if (ledger != null && ledger.isBad(world.getName(), x, z)) continue;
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
                while (!pendingLoads.isEmpty()) {
                    if (future.isDone()) return;
                    long left = deadline - System.currentTimeMillis();
                    if (left <= 0) {
                        future.complete(null);
                        return;
                    }
                    CompletableFuture<?>[] futures = new CompletableFuture<?>[pendingLoads.size()];
                    for (int i = 0; i < futures.length; i++) {
                        futures[i] = pendingLoads.get(i).future;
                    }
                    try {
                        await(CompletableFuture.anyOf(futures), future, left);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        future.complete(null);
                        return;
                    } catch (TimeoutException | ExecutionException e) {
                        // 单个区块失败不应终止整批；下面按 isDone 逐个处理，
                        // 全部失败时自然退出本次搜索。
                    }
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
                        if (chunk == null || !chunk.isLoaded()) continue;

                        // 物理检查固定在区块线程执行；claim 与 WG 在本地检查通过后异步查询。
                        // Folia 下异步加载完成后区块可能在下一次区域任务前被卸载，票据保住到检查结束。
                        Candidate candidate = pending.candidate;
                        int candidateChunkX = candidate.x() >> 4;
                        int candidateChunkZ = candidate.z() >> 4;
                        ChunkTicketLease lease = ChunkTicketLease.acquire(
                                scheduler, world, candidateChunkX, candidateChunkZ);
                        ProbeOutcome outcome;
                        try {
                            outcome = probeChunk(world, candidate.x(), candidate.z(),
                                    minY, maxYLimit, region, centerXClamped, centerZClamped,
                                    minRadius, maxRadius, future, deadline);
                        } finally {
                            lease.close();
                        }
                        if (outcome == null) {
                            if (future.isDone()) return;
                            continue;
                        }
                        diagnostics.candidate(outcome.reason());
                        if (outcome.found()) {
                            future.complete(new SearchTicket.LocationHolder(
                                    world.getName(), outcome.x() + 0.5, outcome.groundY() + 1.0,
                                    outcome.z() + 0.5, yaw, pitch));
                            return;
                        }
                    }
                }
            } finally {
                // 搜索提前结束时尚未完成的区块加载许可必须立即归还，否则会永久耗尽全局上限。
                for (PendingLoad pending : pendingLoads) pending.release();
            }
        }
        future.complete(null);
    }

    /** 一次区块检查的结果：找到安全列返回 found，否则带回拒绝原因。 */
    private record ProbeOutcome(int x, int z, int groundY, SearchDiagnostics.Reason reason) {
        static ProbeOutcome found(int x, int z, int groundY) {
            return new ProbeOutcome(x, z, groundY, SearchDiagnostics.Reason.FOUND);
        }

        static ProbeOutcome none(SearchDiagnostics.Reason reason) {
            return new ProbeOutcome(0, 0, SafetyGate.UNSAFE,
                    reason == null ? SearchDiagnostics.Reason.OTHER : reason);
        }

        boolean found() {
            return groundY != SafetyGate.UNSAFE;
        }
    }

    /**
     * 区块线程物理检查 + 同区块多列救援 + 异步 claim/WG 查询。调用方已确认区块加载完成。
     * 主候选列失败后，最多再尝试 columnsPerChunk-1 列同区块内的合法列，
     * 避免一次失败就浪费整个已加载区块；最终只对通过本地规则的候选查领地。
     */
    private ProbeOutcome probeChunk(World world, int x, int z, int minY, int maxYLimit,
                                    RegionSpec region, int centerX, int centerZ,
                                    int minRadius, int maxRadius,
                                    CompletableFuture<?> owner, long deadline) {
        CompletableFuture<ProbeOutcome> check = new CompletableFuture<>();
        try {
            scheduler.runAtChunk(world, x >> 4, z >> 4, () -> {
                try {
                    if (owner.isDone() || check.isDone()) return;
                    runProbeChunk(world, x, z, minY, maxYLimit, region, centerX, centerZ,
                            minRadius, maxRadius, owner, check);
                } catch (Throwable t) {
                    check.complete(ProbeOutcome.none(SearchDiagnostics.Reason.OTHER));
                }
            });
        } catch (Throwable t) {
            check.complete(ProbeOutcome.none(SearchDiagnostics.Reason.OTHER));
        }

        try {
            ProbeOutcome outcome = await(check, owner, Math.max(1, deadline - System.currentTimeMillis()));
            return outcome == null ? ProbeOutcome.none(SearchDiagnostics.Reason.CANCELLED) : outcome;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return ProbeOutcome.none(SearchDiagnostics.Reason.CANCELLED);
        } catch (TimeoutException e) {
            return ProbeOutcome.none(SearchDiagnostics.Reason.TIMEOUT);
        } catch (ExecutionException e) {
            return ProbeOutcome.none(SearchDiagnostics.Reason.OTHER);
        }
    }

    /** 区块线程内执行的多列物理检查与异步领地查询；异常由调用方兜底结算。 */
    private void runProbeChunk(World world, int x, int z, int minY, int maxYLimit,
                               RegionSpec region, int centerX, int centerZ,
                               int minRadius, int maxRadius,
                               CompletableFuture<?> owner, CompletableFuture<ProbeOutcome> check) {
                int columns = Math.max(1, config.search().columnsPerChunk());
                int[] hitX = new int[columns];
                int[] hitY = new int[columns];
                int[] hitZ = new int[columns];
                int hits = 0;
                int tried = 0;
                boolean terrainFailed = false;
                boolean biomeFailed = false;
                int start = ThreadLocalRandom.current().nextInt(256);
                int chunkX = x >> 4;
                int chunkZ = z >> 4;
                BiomeRules biomeRules = config.biomeRules(region == null ? null : region.id());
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
                        if (!SafetyGate.insideBorder(world, cx, cz, config.search().borderMargin())) continue;
                        if (ledger != null && ledger.isBad(world.getName(), cx, cz)) continue;
                    }
                    tried++;
                    int groundY = safety.checkLocal(world, cx, cz, minY, maxYLimit);
                    if (groundY == SafetyGate.UNSAFE) {
                        terrainFailed = true;
                        continue;
                    }
                    if (biomeRules.filterEnabled() || biomeRules.weightEnabled()) {
                        Biome biome = world.getBiome(cx, groundY + 1, cz);
                        String biomeKey = biome == null ? "" : biome.getKey().getKey();
                        if ((biomeRules.filterEnabled() && !biomeRules.allows(biomeKey))
                                || (biomeRules.weightEnabled()
                                && ThreadLocalRandom.current().nextDouble()
                                > biomeRules.acceptance(biomeKey))) {
                            biomeFailed = true;
                            continue;
                        }
                    }
                    hitX[hits] = cx;
                    hitY[hits] = groundY;
                    hitZ[hits] = cz;
                    hits++;
                }
                diagnostics.columnsChecked(tried);
                if (hits == 0) {
                    if (terrainFailed && ledger != null) {
                        ledger.recordFailure(world.getName(), x, z,
                                config.pool().badTtlSeconds(), config.pool().badFailureThreshold());
                    }
                    check.complete(ProbeOutcome.none(terrainFailed
                            ? SearchDiagnostics.Reason.TERRAIN
                            : biomeFailed ? SearchDiagnostics.Reason.BIOME
                            : SearchDiagnostics.Reason.TERRAIN));
                    return;
                }
                final int hitCount = hits;
                try {
                    scheduler.runAsync(() -> {
                        try {
                            for (int i = 0; i < hitCount; i++) {
                                if (owner.isDone() || check.isDone()) return;
                                Location location = new Location(world, hitX[i] + 0.5,
                                        hitY[i] + 1.0, hitZ[i] + 0.5);
                                if (!safety.wgAllows(registry, location)) continue;
                                if (registry.claimAtNonRegion(location).isPresent()) continue;
                                if (ledger != null) ledger.recordSuccess(world.getName(), hitX[i], hitZ[i]);
                                check.complete(ProbeOutcome.found(hitX[i], hitZ[i], hitY[i]));
                                return;
                            }
                            check.complete(ProbeOutcome.none(SearchDiagnostics.Reason.CLAIM));
                        } catch (Throwable t) {
                            check.complete(ProbeOutcome.none(SearchDiagnostics.Reason.OTHER));
                        }
                    });
                } catch (Throwable t) {
                    check.complete(ProbeOutcome.none(SearchDiagnostics.Reason.OTHER));
                }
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
        try {
            return world.getChunkAtAsync(chunkX, chunkZ, true);
        } catch (Throwable t) {
            CompletableFuture<Chunk> future = new CompletableFuture<>();
            try {
                scheduler.runAtChunk(world, chunkX, chunkZ, () -> {
                    try {
                        future.complete(world.getChunkAt(chunkX, chunkZ));
                    } catch (Throwable error) {
                        future.completeExceptionally(error);
                    }
                });
            } catch (Throwable error) {
                future.completeExceptionally(error);
            }
            return future;
        }
    }
}
