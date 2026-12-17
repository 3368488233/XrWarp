package com.xrwarp.random;

import com.xrwarp.claim.ClaimRegistry;
import com.xrwarp.config.XrConfig;
import com.xrwarp.model.ClaimRef;
import com.xrwarp.scheduler.ChunkTicketLease;
import com.xrwarp.scheduler.SchedulerAdapter;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.Biome;
import org.bukkit.plugin.Plugin;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.logging.Level;

/**
 * 预检点池管理器：负责区域装配、后台补货、候选点校验、玩家间距与取点确认。
 *
 * <p>线程模型：</p>
 * <ol>
 *   <li>采样与入队在全局线程（tick）完成；</li>
 *   <li>区块加载走 Paper 异步区块 API；</li>
 *   <li>方块/群系检查回区块所属线程，因为 Bukkit 方块读取不是线程安全的；</li>
 *   <li>领地查询走异步线程，领地插件本身允许异步读。</li>
 * </ol>
 *
 * <p>所有候选点在生成阶段就拒绝 claim / WorldGuard 禁区；取点时再做一次最终确认，
 * 防止预检后领地发生变化。</p>
 */
public final class SpotPoolManager implements PoolHost {

    private final Plugin plugin;
    private final XrConfig config;
    private final ClaimRegistry registry;
    private final SafetyGate safety;
    final SchedulerAdapter scheduler;
    private final BadSpotLedger ledger;
    private final ChunkLoadLimiter limiter;
    final PoolHealthTracker health;
    private final Map<String, SpotPool> pools = new ConcurrentHashMap<>();
    private final Map<String, Deque<RecentSpot>> recent = new ConcurrentHashMap<>();
    private volatile Semaphore chunkLoads;
    private final Map<UUID, Object> busy = new ConcurrentHashMap<>();
    private volatile boolean closed;
    /** 坏点记忆是否已从磁盘载入；未载入时关服保存会覆盖掉旧文件。 */
    private volatile boolean ledgerReady;
    private boolean timerStarted;
    /** 点池自己的补货任务取消句柄；reload/关服必须主动取消，避免旧定时器继续空转。 */
    private Runnable timerCancel;
    private long lastMaintenanceAt;
    private final AtomicBoolean maintenance = new AtomicBoolean();
    /** 取点触发的补货合并标记，确保只向全局线程提交一次补货任务。 */
    private final AtomicBoolean refillScheduled = new AtomicBoolean();
    final Set<PoolAttempt> activeAttempts = ConcurrentHashMap.newKeySet();
    /** 统计通过 Bukkit/Folia 异步调度器提交的池任务，关服时等待它们退出，避免拖到插件卸载之后。 */
    private final AtomicInteger asyncTasks = new AtomicInteger();
    private volatile long lastTickWarnAt;
    /** 补货线程复用的采样数组；generate 只会从主线程/周期任务调用，失败也不跨线程共享结果。 */
    private final ThreadLocal<int[]> sampleBuffer = ThreadLocal.withInitial(() -> new int[2]);

    public SpotPoolManager(Plugin plugin, XrConfig config, ClaimRegistry registry, SafetyGate safety,
                           SchedulerAdapter scheduler, BadSpotLedger ledger) {
        this(plugin, config, registry, safety, scheduler, ledger, null);
    }

    public SpotPoolManager(Plugin plugin, XrConfig config, ClaimRegistry registry, SafetyGate safety,
                           SchedulerAdapter scheduler, BadSpotLedger ledger, ChunkLoadLimiter limiter) {
        this.plugin = plugin;
        this.config = config;
        this.registry = registry;
        this.safety = safety;
        this.scheduler = scheduler;
        this.ledger = ledger;
        this.limiter = limiter == null ? new ChunkLoadLimiter(config) : limiter;
        this.health = new PoolHealthTracker(config, plugin);
        this.chunkLoads = new Semaphore(Math.max(1, config.pool().maxConcurrentLoads()));
    }

    /** 供诊断命令查看共享区块加载许可与区域退避状态。 */
    public ChunkLoadLimiter limiter() {
        return limiter;
    }

    public boolean backedOff(String regionId) {
        return health.isBackedOff(pool(regionId));
    }

    public long backoffRemainingSeconds(String regionId) {
        return health.backoffRemainingSeconds(pool(regionId));
    }

    public long lastDemandAt(String regionId) {
        return health.lastDemandAt(regionId);
    }

    /** 按配置构建所有区域；配置关闭时返回空表，RTP 自动退回实时搜索，首次进服保持默认出生。 */
    public void start() {
        if (!config.pool().enabled()) {
            pools.clear();
            recent.clear();
            plugin.getLogger().info("预检点池已关闭：RTP 与首次进服都改用实时搜索");
            return;
        }
        closed = false;
        maintenance.set(false);
        try {
            ledgerReady = ledger.load();
            buildPools();
        } catch (Throwable t) {
            // 配置/世界枚举异常不能留下半建好的区域表和 closed=true 的假死状态。
            pools.clear();
            recent.clear();
            plugin.getLogger().severe("预检点池启动失败，已退回实时搜索：" + t.getMessage());
            return;
        }
        if (pools.isEmpty()) return;
        ensureTimer();
        plugin.getLogger().info("预检点池已启用：" + pools.keySet());
    }

    /** 配置重载后重建区域表；补货定时器只保留一个。 */
    public synchronized void reload() {
        // 重建期间先挡住新的 tick/enter；旧回调仍可通过 exit 释放旧令牌。
        closed = true;
        maintenance.set(false);
        // 先停旧周期任务：关掉点池后旧任务不能继续空转，重建成功后由 ensureTimer 重新启动。
        cancelTimer();
        // 不在这里清 busy：旧池的在途回调结束时会 release；清掉会让新操作被旧回调误释放。
        chunkLoads = new Semaphore(Math.max(1, config.pool().maxConcurrentLoads()));
        for (SpotPool pool : pools.values()) pool.shutdown();
        for (PoolAttempt attempt : new ArrayList<>(activeAttempts)) attempt.finish(SpotPool.Reason.OTHER);
        try {
            if (!config.pool().enabled()) {
                pools.clear();
                recent.clear();
                return;
            }
            if (!ledgerReady) ledgerReady = ledger.load();
            buildPools();
            if (!pools.isEmpty()) ensureTimer();
            plugin.getLogger().info("预检点池已重建：" + pools.keySet());
        } catch (Throwable t) {
            // 重建失败时清空半成品，让调用方安全退回实时搜索；不能把 closed 留在 true。
            pools.clear();
            recent.clear();
            plugin.getLogger().severe("预检点池重建失败，已退回实时搜索：" + t.getMessage());
        } finally {
            closed = false;
        }
    }

    private synchronized void ensureTimer() {
        if (timerStarted) return;
        try {
            timerCancel = scheduler.runTimer(this::tick, 40L,
                    Math.max(5L, config.pool().refillIntervalTicks()));
            timerStarted = true;
        } catch (Throwable t) {
            timerStarted = false;
            timerCancel = null;
            plugin.getLogger().warning("预检点池定时器启动失败，将依赖玩家取点触发补货：" + t.getMessage());
        }
    }

    /** 取消补货定时器；可重复调用，取消句柄抛异常也不能影响关服主流程。 */
    private void cancelTimer() {
        Runnable cancel = timerCancel;
        timerCancel = null;
        timerStarted = false;
        if (cancel == null) return;
        try {
            cancel.run();
        } catch (Throwable t) {
            plugin.getLogger().log(Level.FINE, "预检点池定时器取消失败", t);
        }
    }

    private void buildPools() {
        pools.clear();
        recent.clear();
        health.reset();
        for (RegionSpec spec : config.regions().values()) {
            if (Bukkit.getWorld(spec.world()) == null) {
                plugin.getLogger().warning("预检区域 " + spec.id() + " 的世界 " + spec.world()
                        + " 未加载，暂时跳过");
                continue;
            }
            pools.put(spec.id(), new SpotPool(spec, this));
            // 同一世界可能有多个区域，间距窗口必须共享同一个队列，不能后者覆盖前者。
            recent.computeIfAbsent(spec.world(), k -> new ArrayDeque<>());
        }
    }

    public void shutdown() {
        closed = true;
        maintenance.set(false);
        // 先取消自己的周期任务，避免等待异步线程时又提交新的补货；随后取消所有在途 Future。
        cancelTimer();
        for (PoolAttempt attempt : new ArrayList<>(activeAttempts)) attempt.finish(SpotPool.Reason.OTHER);
        // 等待不能放在 synchronized 内：异步回调可能还需要 enter/exit 或池锁才能退出，
        // 持锁睡眠会把正常关服拖成 5 秒超时，也容易与重载互锁。
        long deadline = System.currentTimeMillis() + 5_000L;
        while (asyncTasks.get() > 0 && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(20L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        synchronized (this) {
            for (SpotPool pool : pools.values()) {
                pool.shutdown();
            }
            pools.clear();
            recent.clear();
            busy.clear();
            if (ledgerReady) ledger.save();
        }
    }

    /** 统一包装异步任务：异常也必须减少 asyncTasks，否则关服会无谓等待。 */
    private void runAsyncTracked(Runnable task) {
        asyncTasks.incrementAndGet();
        try {
            scheduler.runAsync(() -> {
                try {
                    task.run();
                } finally {
                    asyncTasks.decrementAndGet();
                }
            });
        } catch (Throwable t) {
            asyncTasks.decrementAndGet();
            throw t;
        }
    }

    /**
     * 标记玩家正在走点池取点，返回本次操作令牌；同一玩家已有操作时返回 null。
     * 令牌用于让 45 秒兜底任务只释放自己那次操作，避免误清新操作的 busy。
     */
    public Object enter(UUID uuid) {
        // 不能因为 reload 窗口就拒绝：调用方会按 isClosed() 退回实时搜索。
        // 令牌只用于防止同一玩家重复点击，与点池是否可用无关。
        Object token = new Object();
        return busy.putIfAbsent(uuid, token) == null ? token : null;
    }

    /** 只释放指定令牌占用的 busy；返回 true 表示确实是本次操作持有的令牌。 */
    public boolean exit(UUID uuid, Object token) {
        return token != null && busy.remove(uuid, token);
    }

    /** 玩家退出时释放其点池占位。旧异步回调会因 {@link #owns} 失败而自行退出。 */
    public void releasePlayer(UUID uuid) {
        if (uuid != null) busy.remove(uuid);
    }

    /** 当前 busy 是否仍属于这次操作；用于异步回调晚于 45 秒兜底时拒绝旧传送。 */
    public boolean owns(UUID uuid, Object token) {
        return uuid != null && token != null && busy.get(uuid) == token;
    }

    private synchronized void tick() {
        // 点池关闭/重建后没有区域时直接返回，避免空表周期任务继续占用主线程。
        if (closed || pools.isEmpty()) return;
        try {
            long now = System.currentTimeMillis();
            sweepAttempts(now);
            XrConfig.PoolSettings settings = config.pool();
            for (SpotPool pool : new ArrayList<>(pools.values())) {
                try {
                    if (!health.shouldRefill(pool)) continue;
                    pool.tick(settings.spotTtlSeconds());
                } catch (Throwable t) {
                    // 单个区域的异常不能让整个周期任务被服务端取消，也不能拖垮其他区域补货。
                    warnTick("区域 " + pool.spec().id() + " 补货异常", t);
                }
            }
            for (Deque<RecentSpot> deque : recent.values()) {
                synchronized (deque) {
                    while (!deque.isEmpty() && deque.peekFirst().expireAt() <= now) {
                        deque.pollFirst();
                    }
                }
            }
            // 维护任务与补货频率解耦：最多每 5 秒一次，避免小间隔配置刷爆异步队列。
            if (now - lastMaintenanceAt >= 5_000L && maintenance.compareAndSet(false, true)) {
                lastMaintenanceAt = now;
                try {
                    runAsyncTracked(() -> {
                        try {
                            ledger.cleanupIfDue(30_000L);
                            ledger.saveIfDirty(30_000L);
                        } finally {
                            maintenance.set(false);
                        }
                    });
                } catch (Throwable t) {
                    maintenance.set(false);
                    warnTick("维护任务提交失败", t);
                }
            }
        } catch (Throwable t) {
            // Bukkit/Folia 的周期任务一旦抛出未捕获异常会被取消；这里必须兜底。
            warnTick("点池周期任务异常", t);
        }
    }

    private void warnTick(String what, Throwable error) {
        long now = System.currentTimeMillis();
        if (now - lastTickWarnAt < 30_000L) return;
        lastTickWarnAt = now;
        plugin.getLogger().warning(what + "（已隔离，下一周期继续）：" + error.getMessage());
    }

    public boolean has(String regionId) {
        return pool(regionId) != null;
    }

    /** 重建/关服窗口内为 true；调用方据此退回实时搜索，而不是把玩家卡在“请稍候”。 */
    public boolean isClosed() {
        return closed;
    }

    public List<String> regionIds() {
        return new ArrayList<>(pools.keySet());
    }

    public SpotPool pool(String regionId) {
        if (regionId == null) return null;
        SpotPool direct = pools.get(regionId);
        if (direct != null) return direct;
        for (Map.Entry<String, SpotPool> entry : pools.entrySet()) {
            if (entry.getKey().equalsIgnoreCase(regionId)) return entry.getValue();
        }
        return null;
    }

    /**
     * 取一个预检落点：先看队列，没有就短暂等待补货；等待超时返回 null，由调用方退回实时搜索。
     */
    public CompletableFuture<PoolSpot> acquire(String regionId) {
        return acquire(regionId, config.pool().acquireTimeoutMs());
    }

    /**
     * 带自定义等待上限的取点；首次进服在登录阶段使用更短的等待，
     * 把剩余时间留给实时搜索兜底。
     */
    public CompletableFuture<PoolSpot> acquire(String regionId, long timeoutMs) {
        if (closed) return CompletableFuture.completedFuture(null);
        SpotPool pool = pool(regionId);
        if (pool == null) return CompletableFuture.completedFuture(null);
        health.noteDemand(pool);
        // 定时器启动失败/间隔很大时，玩家取点也触发一次补货与超时清理，避免池子彻底断流。
        // acquire 可能在 AsyncPlayerPreLogin 线程或点池回调线程被调用，不能在调用线程
        // 直接 tick/读 Bukkit 世界：统一切回全局线程，并合并同一时刻的多次触发。
        if (pool.queued() == 0) scheduleRefill();
        return pool.acquire(Math.max(1L, timeoutMs));
    }

    /** 把“取点触发的补货”合并提交到全局线程，符合采样/入队只能在全局线程完成的约定。 */
    private void scheduleRefill() {
        if (closed || !refillScheduled.compareAndSet(false, true)) return;
        try {
            scheduler.runGlobal(() -> {
                refillScheduled.set(false);
                if (closed) return;
                try {
                    long now = System.currentTimeMillis();
                    sweepAttempts(now);
                    XrConfig.PoolSettings settings = config.pool();
                    for (SpotPool pool : pools.values()) {
                        try {
                            if (pool.queued() < pool.spec().targetSize() && health.shouldRefill(pool)) {
                                pool.tick(settings.spotTtlSeconds());
                            }
                        } catch (Throwable t) {
                            warnTick("取点补货异常（区域 " + pool.spec().id() + "）", t);
                        }
                    }
                } catch (Throwable t) {
                    warnTick("取点补货任务异常", t);
                }
            });
        } catch (Throwable t) {
            refillScheduled.set(false);
            warnTick("取点补货提交失败", t);
        }
    }

    private void sweepAttempts(long now) {
        for (PoolAttempt attempt : activeAttempts) {
            attempt.timeoutIfDue(now);
        }
    }

    /**
     * 取点前的最终确认：世界仍在、WorldGuard 放行、没有任何 claim。
     * 池里的点只保证“生成时安全”，领地随时会变，所以取用时再查一次。
     */
    public CompletableFuture<Boolean> confirm(PoolSpot spot) {
        CompletableFuture<Boolean> future = new CompletableFuture<>();
        if (spot == null || spot.world() == null || spot.world().isBlank()) {
            future.complete(false);
            return future;
        }
        World world = Bukkit.getWorld(spot.world());
        if (world == null) {
            future.complete(false);
            return future;
        }
        // 调度器/领地插件卡死时也必须给调用方一个结果，避免登录阶段无限等待。
        future.orTimeout(5, TimeUnit.SECONDS);
        CompletableFuture<Boolean> result = future.exceptionally(error -> false);
        try {
            if (closed) {
                future.complete(false);
                return result;
            }
            runAsyncTracked(() -> {
                try {
                    // 确认任务可能在 reload/shutdown 之后才被调度执行；关闭后旧点不能再确认成功。
                    if (closed) {
                        future.complete(false);
                        return;
                    }
                    Location loc = new Location(world, spot.x(), spot.y(), spot.z());
                    if (!safety.wgAllows(registry, loc)) {
                        future.complete(false);
                        return;
                    }
                    Optional<ClaimRef> claim = registry.claimAtNonRegion(loc);
                    // provider 查询异常也是 claim；只有“明确没有 claim”才放行。
                    future.complete(claim.isEmpty());
                } catch (Throwable t) {
                    future.complete(false);
                }
            });
        } catch (Throwable t) {
            future.complete(false);
        }
        return result;
    }

    /** 记录一次实际发放的落点，用于玩家间距控制。 */
    public void noteHanded(PoolSpot spot) {
        if (spot == null || spot.world() == null) return;
        Deque<RecentSpot> deque = recent.get(spot.world());
        if (deque == null || config.pool().spacingWindowSeconds() <= 0) return;
        int min = config.pool().spacingBlocks();
        long expire = System.currentTimeMillis() + config.pool().spacingWindowSeconds() * 1000L;
        synchronized (deque) {
            deque.addLast(new RecentSpot(spot.x(), spot.z(), expire));
            while (deque.size() > 512) {
                deque.pollFirst();
            }
        }
        // 已在队列里的点可能是在上一个落点发出前预检的；交付后要把同世界过近的库存清掉。
        if (min > 0) {
            for (SpotPool pool : pools.values()) {
                String poolWorld = pool.spec().world();
                if (poolWorld != null && poolWorld.equalsIgnoreCase(spot.world())) pool.removeNear(spot.x(), spot.z(), min);
            }
        }
    }

    /** 管理员扫描：直接提交一批候选点，结果在后台陆续进池。 */
    public int scan(String regionId, int count) {
        if (closed) return 0;
        SpotPool pool = pool(regionId);
        if (pool == null || pool.isClosed()) return 0;
        health.noteDemand(pool);
        // count=0 表示“不要提交”，不能悄悄改成 1：join.pool-size=0 时靠这条规则彻底关掉补货。
        int submitted = Math.min(Math.max(0, count), 512);
        if (submitted == 0) return 0;
        int accepted = 0;
        for (int i = 0; i < submitted; i++) {
            if (!pool.beginAttempt()) break;
            accepted++;
            generate(pool);
        }
        return accepted;
    }

    /** 生成一个候选点，失败只计数。 */
    @Override
    public void generate(SpotPool pool) {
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
        if (closed || pool == null || pool.isClosed()) {
            if (pool != null) {
                pool.fail(SpotPool.Reason.OTHER);
                pool.finishAttempt();
            }
            return;
        }
        RegionSpec spec = pool.spec();
        World world = Bukkit.getWorld(spec.world());
        if (world == null) { pool.fail(SpotPool.Reason.OTHER); pool.finishAttempt(); return; }
        int[] point = sampleBuffer.get();
        if (!spec.sampleInto(ThreadLocalRandom.current(), point)) { pool.fail(SpotPool.Reason.OTHER); pool.finishAttempt(); return; }
        int x = clampCoord(point[0]);
        int z = clampCoord(point[1]);
        // 采样后的四舍五入/截断可能越过区域边界；区域约束必须先于坏点记忆与区块加载。
        if (!spec.contains(x, z)) { pool.fail(SpotPool.Reason.TERRAIN); pool.finishAttempt(); return; }
        // 世界边界在区块加载前就检查；边界配置异常时失败关闭，避免白加载区块。
        if (!SafetyGate.insideBorder(world, x, z, config.search().borderMargin())) { pool.fail(SpotPool.Reason.TERRAIN); pool.finishAttempt(); return; }
        if (ledger.isBad(spec.world(), x, z)) { pool.fail(SpotPool.Reason.TERRAIN); pool.finishAttempt(); return; }
        long chunkKey = chunkKey(x, z);
        // 捕获当前信号量：reload 会替换 chunkLoads，旧任务必须释放自己借用的那一个。
        final Semaphore loads = chunkLoads;
        if (!pool.reserve(chunkKey)) { pool.fail(SpotPool.Reason.DUPLICATE); pool.finishAttempt(); return; }
        final PoolAttempt attempt = new PoolAttempt(pool, chunkKey, this);
        activeAttempts.add(attempt);
        try {
            runAsyncTracked(() -> {
                boolean handedOff = false;
                try {
                    if (closed) {
                        attempt.finish(SpotPool.Reason.OTHER);
                        return;
                    }
                    if (tooClose(spec.world(), x, z)) {
                        attempt.finish(SpotPool.Reason.SPACING);
                        return;
                    }
                    // 不用阻塞式等待：Paper/Folia 的异步调度线程数量有限，get(8s) 会把
                    // 线程全部占满，登录阶段的 confirm 只能排队，最终表现为首登超时。
                    if (!loads.tryAcquire()) {
                        attempt.finish(SpotPool.Reason.PRESSURE);
                        return;
                    }
                    if (!limiter.tryAcquire()) {
                        loads.release();
                        attempt.finish(SpotPool.Reason.PRESSURE);
                        return;
                    }
                    final int chunkX = x >> 4;
                    final int chunkZ = z >> 4;
                    final CompletableFuture<Chunk> chunkFuture;
                    try {
                        chunkFuture = loadChunk(world, chunkX, chunkZ);
                    } catch (Throwable t) {
                        loads.release();
                        limiter.release();
                        attempt.finish(SpotPool.Reason.OTHER);
                        return;
                    }
                    if (chunkFuture == null) {
                        loads.release();
                        limiter.release();
                        attempt.finish(SpotPool.Reason.PRESSURE);
                        return;
                    }
                    attempt.attachChunkFuture(chunkFuture);
                    handedOff = true;
                    chunkFuture.whenComplete((chunk, error) -> {
                        try {
                            if (error != null || chunk == null || closed || attempt.settled.get()) {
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
                            limiter.release();
                        }
                    });
                } catch (Throwable t) {
                    attempt.finish(SpotPool.Reason.OTHER);
                } finally {
                    // 区块占位由 Attempt.finish 统一释放：只有真正交给区块线程后才完成，
                    // 超时/异常路径也必须释放，避免永久占用。不能在这里提前释放。
                    if (!handedOff) attempt.finish(SpotPool.Reason.OTHER);
                }
            });
        } catch (Throwable t) {
            // 调度器在关服/重载时可能拒绝任务：release 由 Attempt.finish 统一完成。
            attempt.finish(SpotPool.Reason.OTHER);
        }
    }

    /**
     * 区块 Future 的回调线程因服务端实现而异：Paper 常在主线程完成，Folia 常在区域线程完成。
     * Paper 主线程已完成区块加载时直接检查，少一次 runAtChunk 排队；Folia 始终交给区域线程，
     * 绝不在错误的区域线程上读取方块。Spigot 的同步回退本来就在主线程，也会命中直接路径。
     */
    private void scheduleLocalCheck(SpotPool pool, World world, int x, int z, PoolAttempt attempt) {
        if (!scheduler.isFolia() && Bukkit.isPrimaryThread()) {
            checkLocal(pool, world, x, z, attempt);
            return;
        }
        scheduler.runAtChunk(world, x >> 4, z >> 4, () -> checkLocal(pool, world, x, z, attempt));
    }

    /** 区块线程：物理检查 + 群系过滤；同区块多试几列，然后进异步领地检查。 */
    private void checkLocal(SpotPool pool, World world, int x, int z, PoolAttempt attempt) {
        RegionSpec spec = pool.spec();
        try {
            if (closed || pool.isClosed() || attempt.settled.get()) {
                attempt.finish(SpotPool.Reason.OTHER);
                return;
            }
            int columns = Math.max(1, config.search().columnsPerChunk());
            int chunkX = x >> 4;
            int chunkZ = z >> 4;
            int start = ThreadLocalRandom.current().nextInt(256);
            int tried = 0;
            boolean terrainFailed = false;
            boolean biomeFailed = false;
            boolean spacingFailed = false;
            BiomeRules rules = config.biomeRules(spec.id());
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
                    if (!SafetyGate.insideBorder(world, cx, cz, config.search().borderMargin())) continue;
                }
                tried++;
                int groundY = safety.checkLocal(world, cx, cz, spec.minY(), spec.maxY());
                if (groundY == SafetyGate.UNSAFE) {
                    terrainFailed = true;
                    continue;
                }
                String biomeKey = biomeKey(world.getBiome(cx, groundY + 1, cz));
                if (rules.filterEnabled() && !rules.allows(biomeKey)) {
                    biomeFailed = true;
                    continue;
                }
                if (rules.weightEnabled()
                        && ThreadLocalRandom.current().nextDouble() > rules.acceptance(biomeKey)) {
                    biomeFailed = true;
                    continue;
                }
                if (tooClose(spec.world(), cx, cz)) {
                    spacingFailed = true;
                    continue;
                }
                final int hitX = cx;
                final int hitZ = cz;
                final int hitY = groundY;
                try {
                    runAsyncTracked(() -> checkClaim(pool, world, hitX, hitY, hitZ, attempt));
                } catch (Throwable t) {
                    attempt.finish(SpotPool.Reason.OTHER);
                }
                return;
            }
            if (terrainFailed) {
                ledger.recordFailure(spec.world(), x, z, config.pool().badTtlSeconds(),
                        config.pool().badFailureThreshold());
                attempt.finish(SpotPool.Reason.TERRAIN);
            } else if (biomeFailed) {
                attempt.finish(SpotPool.Reason.BIOME);
            } else if (spacingFailed) {
                attempt.finish(SpotPool.Reason.SPACING);
            } else {
                attempt.finish(SpotPool.Reason.TERRAIN);
            }
        } catch (Throwable t) {
            attempt.finish(SpotPool.Reason.OTHER);
        }
    }

    /** 异步线程：WorldGuard + 领地检查，只有明确没有 claim 才入池。 */
    private void checkClaim(SpotPool pool, World world, int x, int groundY, int z, PoolAttempt attempt) {
        RegionSpec spec = pool.spec();
        boolean ok = false;
        try {
            if (closed || pool.isClosed() || attempt.settled.get()) {
                attempt.finish(SpotPool.Reason.OTHER);
                return;
            }
            Location loc = new Location(world, x + 0.5, groundY + 1.0, z + 0.5);
            if (!safety.wgAllows(registry, loc)) {
                attempt.finish(SpotPool.Reason.TERRAIN);
                return;
            }
            Optional<ClaimRef> claim = registry.claimAtNonRegion(loc);
            // provider 查询异常的哨兵不是可用落点；claim 内的点也一律丢弃。
            if (claim.isPresent()) {
                attempt.finish(SpotPool.Reason.TERRAIN);
                return;
            }
            // “检查未结算 + 入池”必须是一个不可分割动作：45 秒超时线程可能在领地查询
            // 返回后、offer 前完成结算，若只做 settled.get() 检查，队列会多出一个幽灵点。
            if (!attempt.commit(() -> pool.offer(new PoolSpot(spec.world(), x + 0.5, groundY + 1.0,
                    z + 0.5, ThreadLocalRandom.current().nextFloat() * 360f, 0f,
                    System.currentTimeMillis())))) {
                attempt.finish(SpotPool.Reason.OTHER);
                return;
            }
            // 只有地形、群系、边界与领地全部通过才清零连续失败计数。
            ledger.recordSuccess(spec.world(), x, z);
            ok = true;
        } catch (Throwable t) {
            attempt.finish(SpotPool.Reason.OTHER);
        } finally {
            if (ok) attempt.finish(null);
        }
    }

    private boolean tooClose(String worldName, int x, int z) {
        int min = config.pool().spacingBlocks();
        if (min <= 0) return false;
        Deque<RecentSpot> deque = recent.get(worldName);
        if (deque == null) return false;
        double min2 = (double) min * min;
        long now = System.currentTimeMillis();
        synchronized (deque) {
            for (RecentSpot spot : deque) {
                if (spot.expireAt() <= now) continue;
                double dx = spot.x() - x;
                double dz = spot.z() - z;
                if (dx * dx + dz * dz < min2) return true;
            }
        }
        return false;
    }

    @Override
    public long spotTtlMillis() {
        return config.pool().spotTtlSeconds() * 1000L;
    }

    private static int clampCoord(int value) {
        return Math.max(-30_000_000, Math.min(30_000_000, value));
    }

    private CompletableFuture<Chunk> loadChunk(World world, int chunkX, int chunkZ) {
        return PoolChunkLoader.load(scheduler, world, chunkX, chunkZ);
    }

    private static long chunkKey(int x, int z) {
        return ((long) (x >> 4) << 32) ^ ((z >> 4) & 0xFFFFFFFFL);
    }

    private static String biomeKey(Biome biome) {
        return biome == null ? "" : biome.getKey().getKey();
    }

    /** 最近发放记录，用于间距控制。 */
    private record RecentSpot(double x, double z, long expireAt) {
    }

}
