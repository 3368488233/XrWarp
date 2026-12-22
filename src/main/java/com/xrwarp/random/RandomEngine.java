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
    private final RandomSearchRunner runner;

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
        this.runner = new RandomSearchRunner(config, registry, scheduler, safety, ledger,
                this.limiter, this.diagnostics);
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
        // 在调用线程（主线程 / 实体区域线程）采集不可变快照，搜索线程不再触碰 World / WorldBorder。
        SearchWorldSnapshot snapshot = SearchWorldSnapshot.capture(world);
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
                    runner.runSearch(yaw, pitch, world, snapshot, centerX, centerZ, minDistance, maxDistance,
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

    // 候选批处理与区块检查已拆到 RandomSearchRunner；这里只保留搜索入口与票据/线程池生命周期。
}
