package com.xrwarp.module;

import com.xrwarp.claim.ClaimRegistry;
import com.xrwarp.config.XrConfig;
import com.xrwarp.model.FirstJoinPlan;
import com.xrwarp.model.FirstJoinRecord;
import com.xrwarp.random.RandomEngine;
import com.xrwarp.random.RegionSpec;
import com.xrwarp.random.SafetyGate;
import com.xrwarp.random.SpotPoolManager;
import com.xrwarp.scheduler.SchedulerAdapter;
import com.xrwarp.store.FirstJoinStore;
import com.xrwarp.util.Messages;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginManager;
import org.spigotmc.event.player.PlayerSpawnLocationEvent;

import java.io.File;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * 首次进服无感落点。
 *
 * <p>流程分成三段，避免玩家先出生在默认世界再被传送：</p>
 * <ol>
 *   <li>登录校验阶段异步从 join 点池取点，并按 UUID 完成与 RTP 相同的领地/WorldGuard 校验；</li>
 *   <li>玩家真正落地前改写初始出生坐标：Paper 用旧版出生事件，Folia 用异步出生事件；</li>
 *   <li>进服后 1 tick 复核实际位置，写入 DONE，并把该位置设为玩家的强制重生点。</li>
 * </ol>
 *
 * <p>床、重生锚、CMI 等正常方式设置的重生点优先：本插件只在首次进服时设置一次
 * respawn，之后不再覆盖。退服重进完全交给服务端 last location，本插件不干预。</p>
 *
 * <p>点池拿不到点时用实时搜索兜底；仍拿不到就保持默认出生。唯一例外是异步启动窗口内
 * 已派发完毕的旧出生事件：旧 setter 无消费者，绝不伪装已改写，而是进服后补偿传送到计划点
 * 并核对实际位置；补偿失败如实记录真实落点，不写入从未到达的随机重生点。</p>
 */
@SuppressWarnings("deprecation")
public final class FirstJoinService implements Listener {

    private static final long PLAN_TTL_MILLIS = 300_000L;
    /** 预取令牌的硬保留期；失败登录/卡死点池不能把 preparing 表无限撑大。 */
    private static final long PREPARE_TTL_MILLIS = 120_000L;
    private static final int MAX_POINT_ATTEMPTS = 2;
    /** 单次点池取点的等待上限；两次合计 1.4 秒，剩余时间留给实时搜索。 */
    private static final long JOIN_ACQUIRE_MS = 700L;

    private final Plugin plugin;
    private final XrConfig config;
    private final FirstJoinStore store;
    private final SpotPoolManager pools;
    private final RandomEngine engine;
    private final ClaimRegistry claims;
    private final SchedulerAdapter scheduler;
    private final Logger logger;
    private final ConcurrentHashMap<UUID, FirstJoinPlan> plans = new ConcurrentHashMap<>();
    /** 预取令牌与创建时间：退出/重登取消旧回调并清理卡死登录。 */
    private final Map<UUID, Object> preparing = new ConcurrentHashMap<>();
    private final Map<UUID, Long> preparingStarted = new ConcurrentHashMap<>();
    /** 本次登录的出生事件观察结果：实时改写是否成功，或启动期旧事件已过期需补偿传送。 */
    private record SpawnObservation(long at, boolean rewrote, boolean startupDeferred) {
    }
    /** 本次登录是否已经经过出生事件（含启动期旧事件过期标记），用于清理失败登录留下的死 UUID。 */
    private final Map<UUID, SpawnObservation> spawnSeen = new ConcurrentHashMap<>();
    /** 每个首登计划的会话令牌：退出/重新登录会替换令牌，使迟到的补偿回调不会污染新会话。 */
    private final Map<UUID, Object> sessions = new ConcurrentHashMap<>();
    /** 出生事件与异步预取完成之间的极短临界区，保证“标记已出生”和“发布计划”不会互相插队。 */
    private final Object planLock = new Object();
    private volatile boolean spawnHookRegistered;
    private FirstJoinSpawnApi spawnApi;
    private volatile java.util.function.BiConsumer<Player, String> landedHook;
    public void setLandedHook(java.util.function.BiConsumer<Player, String> hook) { this.landedHook = hook; }

    public FirstJoinService(Plugin plugin, XrConfig config, FirstJoinStore store,
                            SpotPoolManager pools, RandomEngine engine, ClaimRegistry claims,
                            SchedulerAdapter scheduler) {
        this.plugin = plugin;
        this.config = config;
        this.store = store;
        this.pools = pools;
        this.engine = engine;
        this.claims = claims;
        this.scheduler = scheduler;
        this.logger = plugin.getLogger();
        warnCmiConflict();
        if (config.joinEnabled() && config.regions().get("join") == null) {
            logger.warning("首次进服自动落点已开启，但没有配置 join 区域；新玩家会落在世界默认出生点。");
        } else if (config.joinEnabled() && !pools.has("join") && !config.pool().enabled()) {
            logger.info("首次进服自动落点走实时搜索（rtp.pool.enabled=false）：新玩家首次进入时现场找点，"
                    + "耗时会比点池略长。");
        }
    }

    /** 独立注册入口：优先异步出生事件，不可用时回退旧版出生事件。 */
    public void register(Plugin plugin) {
        PluginManager pluginManager = Bukkit.getPluginManager();
        pluginManager.registerEvents(this, plugin);
        spawnHookRegistered = registerAsyncSpawn(plugin);
        if (!spawnHookRegistered) {
            spawnHookRegistered = registerLegacySpawn(plugin);
        }
        logSpawnHookState();
    }

    /**
     * 插件运行时桥接注册：由常驻 {@code StartupEventBuffer} 唯一分派 prelogin/spawn/join/quit，
     * 本服务只初始化出生事件反射句柄，不向 Bukkit 注册第二套监听，避免启动门控切换窗口丢/重事件。
     */
    public void registerBridged(Plugin plugin) {
        spawnApi = FirstJoinSpawnApi.probe(logger);
        spawnHookRegistered = spawnApi != null;
        if (!spawnHookRegistered) {
            try {
                Class.forName("org.spigotmc.event.player.PlayerSpawnLocationEvent");
                spawnHookRegistered = true;
            } catch (Throwable unavailable) {
                logger.log(Level.FINE, "旧版出生事件不可用", unavailable);
            }
        }
        logSpawnHookState();
    }

    private void logSpawnHookState() {
        if (!config.joinEnabled()) return;
        if (spawnHookRegistered) {
            logger.info("首次进服自动落点已开启：只对从未进服的玩家生效，同步改写初始出生位置或进服后补偿传送。");
        } else {
            logger.warning("出生事件注册失败，首次进服自动落点不会生效；"
                    + "玩家仍会按服务端默认出生点进入。");
        }
    }

    /** 旧版 Spigot 出生事件；仅作为异步事件不可用时的兼容回退。 */
    @SuppressWarnings("unchecked")
    private boolean registerLegacySpawn(Plugin plugin) {
        try {
            Class<? extends Event> legacyClass =
                    (Class<? extends Event>) Class.forName("org.spigotmc.event.player.PlayerSpawnLocationEvent");
            Bukkit.getPluginManager().registerEvent(legacyClass, this, EventPriority.MONITOR,
                    (listener, event) -> handleSpawn((PlayerSpawnLocationEvent) event), plugin);
            return true;
        } catch (Throwable t) {
            logger.log(Level.WARNING, "注册 PlayerSpawnLocationEvent 失败，首次进服自动落点不会生效；"
                    + "玩家仍会按服务端默认出生点进入。", t);
            return false;
        }
    }

    /** 反射注册 Paper 异步出生事件；Paper 与 Folia 26.x 共用这条路径。 */
    @SuppressWarnings("unchecked")
    private boolean registerAsyncSpawn(Plugin plugin) {
        spawnApi = FirstJoinSpawnApi.probe(logger);
        if (spawnApi == null) return false;
        try {
            Class<? extends Event> eventClass = (Class<? extends Event>) Class.forName(
                    "io.papermc.paper.event.player.AsyncPlayerSpawnLocationEvent");
            Bukkit.getPluginManager().registerEvent(eventClass, this, EventPriority.MONITOR,
                    (listener, event) -> handleAsyncSpawn(event), plugin);
            logger.info("异步出生事件已注册：首次进服会在落地前改写初始位置。");
            return true;
        } catch (Throwable t) {
            logger.log(Level.FINE, "异步出生事件不可用，尝试旧版出生事件。", t);
            return false;
        }
    }

    /** 实时出生事件入口：当前事件仍在原生回调栈内，同步改写会被服务器立即消费。 */
    public void handleLiveSpawn(Event event) {
        if (event == null) return;
        if (event instanceof PlayerSpawnLocationEvent legacy) {
            handleSpawn(legacy);
        } else {
            handleAsyncSpawn(event);
        }
    }

    /** 配置阶段没有 Player，按 UUID 取预取计划，直接改写当前正在派发的登录出生坐标。 */
    private void handleAsyncSpawn(Event event) {
        UUID eventId = null;
        try {
            if (spawnApi == null) return;
            FirstJoinSpawnApi.Parsed parsed = spawnApi.parse(event);
            if (parsed == null || !parsed.newPlayer() || parsed.uuid() == null) return;
            UUID uuid = parsed.uuid();
            eventId = uuid;
            if (!config.joinEnabled()
                    || (config.requireProvider() && !claims.hasAvailableProvider())) {
                plans.remove(uuid);
                sessions.remove(uuid);
                return;
            }
            FirstJoinPlan plan;
            synchronized (planLock) {
                spawnSeen.put(uuid, new SpawnObservation(System.currentTimeMillis(), false, false));
                plan = plans.get(uuid);
            }
            if (plan == null) return;
            if (!plan.fresh(System.currentTimeMillis(), PLAN_TTL_MILLIS) || !validPlan(plan)) {
                plans.remove(uuid, plan);
                sessions.remove(uuid);
                return;
            }
            // PENDING 已在异步登录阶段原子写入共享数据库；同步出生事件只读内存计划，绝不执行 JDBC。
            World world = Bukkit.getWorld(plan.world());
            if (world == null) {
                plans.remove(uuid, plan);
                sessions.remove(uuid);
                return;
            }
            spawnApi.setSpawnLocation(event,
                    new Location(world, plan.x(), plan.y(), plan.z(), plan.yaw(), plan.pitch()));
            long now = System.currentTimeMillis();
            synchronized (planLock) {
                if (spawnSeen.containsKey(uuid)) {
                    spawnSeen.put(uuid, new SpawnObservation(now, true, false));
                }
            }
            logger.fine("已改写首次出生位置：" + uuid + " -> " + plan.world());
        } catch (Throwable t) {
            // 事件改写未确定成功时，不能保留“已改写”标记；否则 onJoin 会把玩家
            // 实际所在的默认出生点误判成“被其他插件改写”，转而写入随机重生点。
            if (eventId != null) {
                spawnSeen.remove(eventId);
                sessions.remove(eventId);
            }
            // 内部 API 随版本变化时不能影响登录：忽略本次改写，玩家仍按默认出生点进入。
            logger.log(Level.FINE, "异步出生事件处理失败，已回退默认出生点", t);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPreLogin(AsyncPlayerPreLoginEvent event) {
        if (event == null || event.getUniqueId() == null) return;
        handlePreLogin(event.getUniqueId(),
                event.getLoginResult() == AsyncPlayerPreLoginEvent.Result.ALLOWED, false);
    }

    /** 启动异步就绪补偿入口：由启动门控在非主线程补跑原登录计划。 */
    public void replayPreLoginForStartup(UUID uuid) {
        replayPreLoginForStartup(uuid, false);
    }

    public void replayPreLoginForStartup(UUID uuid, boolean knownNewPlayer) {
        if (uuid != null) handlePreLogin(uuid, true, knownNewPlayer);
    }

    public void replayPreLoginEventForStartup(AsyncPlayerPreLoginEvent event, boolean knownNewPlayer) {
        if (event == null || event.getUniqueId() == null) return;
        handlePreLogin(event.getUniqueId(),
                event.getLoginResult() == AsyncPlayerPreLoginEvent.Result.ALLOWED, knownNewPlayer);
    }

    /** 启动重放：旧出生事件已派发完毕，绝不调用 setter 冒充生效，只登记进服后补偿需求。 */
    public void observeStartupSpawn(Event event, boolean newPlayerHint) {
        if (event == null) return;
        UUID uuid = null;
        try {
            if (event instanceof PlayerSpawnLocationEvent legacy) {
                Player player = legacy.getPlayer();
                if (player == null) return;
                if (!newPlayerHint && player.hasPlayedBefore()) return;
                uuid = player.getUniqueId();
            } else {
                if (spawnApi == null) return;
                FirstJoinSpawnApi.Parsed parsed = spawnApi.parse(event);
                if (parsed == null || !parsed.newPlayer()) return;
                uuid = parsed.uuid();
            }
        } catch (Throwable t) {
            logger.log(Level.FINE, "读取启动期旧出生事件失败，按未改写处理", t);
            return;
        }
        if (uuid == null) return;
        synchronized (planLock) {
            SpawnObservation existing = spawnSeen.get(uuid);
            if (existing != null && existing.rewrote()) return;
            spawnSeen.put(uuid, new SpawnObservation(System.currentTimeMillis(), false, true));
        }
        logger.fine("启动期出生事件已派发完毕，登记进服后补偿传送：" + uuid);
    }

    /** 兼容旧入口：只登记过期事实，绝不改写已派发事件。 */
    public void replayStartupSpawn(Event event) {
        boolean hint = true;
        if (event instanceof PlayerSpawnLocationEvent legacy && legacy.getPlayer() != null) {
            hint = !legacy.getPlayer().hasPlayedBefore();
        }
        observeStartupSpawn(event, hint);
    }

    private void handlePreLogin(UUID uuid, boolean allowed, boolean knownNewPlayer) {
        if (uuid == null) return;
        if (!allowed) {
            clear(uuid);
            return;
        }
        if (!spawnHookRegistered || !config.joinEnabled() || !store.available()) {
            clear(uuid);
            return;
        }
        if (config.requireProvider() && !claims.hasAvailableProvider()) {
            // 与 RTP 使用同一条安全规则：没有可查询的领地 provider 时不随机，避免无法确认 claim。
            clear(uuid);
            return;
        }

        cleanExpired();
        // 新一次登录不能继承上一轮失败登录的异步预取、出生事件标记或旧计划。
        // 先清掉这三类短生命周期状态，再读取数据库中的持久状态。
        clearPreparing(uuid);
        spawnSeen.remove(uuid);
        plans.remove(uuid);
        sessions.remove(uuid);
        FirstJoinStore.LookupResult lookup = store.lookup(uuid);
        if (!lookup.ok()) {
            // 共享库读取失败必须 fail-closed 到默认出生，绝不能在未知状态下重新随机或覆盖旧记录。
            plans.remove(uuid);
            logger.warning("首次进服记录读取失败，保持默认出生（fail-closed）：" + uuid
                    + "，原因=" + lookup.error());
            return;
        }
        FirstJoinRecord existing = lookup.record();
        boolean playedBefore = !knownNewPlayer && Bukkit.getOfflinePlayer(uuid).hasPlayedBefore();
        if (existing != null) {
            if (existing.state() == FirstJoinRecord.State.DONE) {
                plans.remove(uuid);
                return;
            }
            if (playedBefore) {
                // 玩家已经真正进过服：原版/CMI 的 last location 与床/重生锚才是权威状态，绝不伪造坐标。
                if (!store.remove(uuid)) {
                    plans.remove(uuid);
                    logger.warning("首次进服遗留 PENDING 清理失败，保持默认出生：" + uuid);
                    return;
                }
                plans.remove(uuid);
                logger.warning("首次进服记录仍为 PENDING，但玩家已进过服，已删除旧记录：" + uuid);
                return;
            }
            FirstJoinPlan resumed = existing.toPlan();
            if (resumed.fresh(System.currentTimeMillis(), PLAN_TTL_MILLIS) && validPlan(resumed)) {
                synchronized (planLock) {
                    publishPlanLocked(uuid, resumed);
                }
                return;
            }
            // 过期 PENDING 不能把玩家送回几天前的坐标；删除失败时 fail-closed 保持默认出生。
            if (!store.remove(uuid)) {
                plans.remove(uuid);
                logger.warning("过期首次进服 PENDING 清理失败，保持默认出生：" + uuid);
                return;
            }
        }

        if (playedBefore) {
            // 老玩家没有记录：不自动随机，保持原版/CMI 的 last location。
            plans.remove(uuid);
            return;
        }

        // 新一次登录从零开始：旧计划可能没有经过本次登录的领地/边界复核。
        Object prepareToken = new Object();
        preparing.put(uuid, prepareToken);
        preparingStarted.put(uuid, System.currentTimeMillis());

        CompletableFuture<FirstJoinPlan> future;
        try {
            future = acquireJoinPlan(uuid, System.currentTimeMillis())
                    .thenApply(candidate -> persistJoinPlan(uuid, candidate));
        } catch (Throwable t) {
            clearPreparing(uuid);
            logger.log(Level.FINE, "首次进服锚点预取启动失败，保持默认出生", t);
            return;
        }

        future.whenComplete((plan, error) -> {
            // 令牌已被退出/新登录替换时，本次结果必须丢弃，不能写进新一轮的 plans。
            if (!preparing.remove(uuid, prepareToken)) return;
            preparingStarted.remove(uuid);
            if (error != null) {
                logger.log(Level.FINE, "首次进服锚点预取失败，保持默认出生", unwrap(error));
                return;
            }
            if (plan == null || !config.joinEnabled() || !validPlan(plan)) return;
            // 计划完成得比玩家落地还晚时不能再缓存：spawnSeen 是本轮登录已经走过出生事件的证据。
            synchronized (planLock) {
                if (!spawnSeen.containsKey(uuid) && Bukkit.getPlayer(uuid) == null) {
                    publishPlanLocked(uuid, plan);
                }
            }
        });

        long timeout = config.join().prepareTimeoutMs();
        if (timeout <= 0) return;
        try {
            // 只等待登录界面，不阻塞主线程；超时后若 future 在落地前完成，仍会被 spawn 事件取用。
            future.get(timeout, TimeUnit.MILLISECONDS);
        } catch (TimeoutException ignored) {
            logger.fine("首次进服锚点预取超时，保持默认出生（不传送、不站桩）");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            logger.fine("首次进服锚点预取被中断，保持默认出生");
        } catch (Throwable t) {
            logger.log(Level.FINE, "首次进服锚点预取异常，保持默认出生", unwrap(t));
        }
    }

    /** 发布计划时绑定新的会话令牌；调用方必须持有 planLock。 */
    private void publishPlanLocked(UUID uuid, FirstJoinPlan plan) {
        plans.put(uuid, plan);
        sessions.put(uuid, new Object());
    }

    /** 从 join 点池取点；最多尝试两个点，每个点取用前都重新确认领地/WorldGuard。 */
    private CompletableFuture<FirstJoinPlan> acquireJoinPlan(UUID uuid, long startedAt) {
        CompletableFuture<FirstJoinPlan> result = new CompletableFuture<>();
        // 点池关闭只代表“不预热”，不代表“新玩家不许随机落点”：此时直接走实时搜索，
        // 与 RTP 在点池关闭时的降级路径完全一致。没配 join 区域才真正放弃。
        if (config.regions().get("join") == null) {
            result.complete(null);
            return result;
        }
        if (!pools.has("join") || pools.isClosed()) {
            // 点池不可用（join 世界未加载/重载中）时直接走实时搜索兜底，而不是让玩家落在默认出生点。
            attemptJoinLive(uuid, result, startedAt);
            return result;
        }
        attemptJoinPoint(uuid, 0, result, startedAt);
        // 防止点池/调度器异常时登录阶段无限等待。
        result.orTimeout(Math.max(1_000, config.join().prepareTimeoutMs() + 1_000), TimeUnit.MILLISECONDS);
        return result.exceptionally(error -> null);
    }

    /**
     * 在异步登录线程里把候选计划原子写入共享库；只有抢占成功或读到其他服已写入的
     * 同一新鲜 PENDING 才返回可发布计划。写失败/已有 DONE/竞态失败一律返回 null，
     * 让出生事件保持默认出生点，绝不在同步出生事件中执行 JDBC。
     */
    private FirstJoinPlan persistJoinPlan(UUID uuid, FirstJoinPlan candidate) {
        if (candidate == null || !config.joinEnabled() || !validPlan(candidate)) return null;
        FirstJoinRecord pending = pendingRecord(candidate);
        if (store.claimPending(pending)) return candidate;
        FirstJoinStore.LookupResult shared = store.lookup(uuid);
        if (!shared.ok()) {
            logger.warning("首次进服 PENDING 抢占失败且共享库不可读，保持默认出生（fail-closed）：" + uuid);
            return null;
        }
        FirstJoinRecord current = shared.record();
        if (current == null || current.state() != FirstJoinRecord.State.PENDING) return null;
        FirstJoinPlan winner = current.toPlan();
        return winner.fresh(System.currentTimeMillis(), PLAN_TTL_MILLIS) && validPlan(winner)
                ? winner : null;
    }

    private void attemptJoinPoint(UUID uuid, int attempt, CompletableFuture<FirstJoinPlan> result,
                                  long startedAt) {
        if (result.isDone()) return;
        // 登录阶段不能等满默认取点超时；留出时间给实时搜索兜底。
        pools.acquire("join", JOIN_ACQUIRE_MS).thenCompose(spot -> {
            if (spot == null) return CompletableFuture.completedFuture(null);
            return pools.confirm(spot).thenApply(ok -> ok ? spot : null);
        }).whenComplete((spot, error) -> {
            if (result.isDone()) return;
            if (spot != null) {
                FirstJoinPlan plan = new FirstJoinPlan(uuid, spot.world(), spot.x(), spot.y(), spot.z(),
                        spot.yaw(), spot.pitch(), System.currentTimeMillis());
                if (validPlan(plan)) {
                    result.complete(plan);
                    return;
                }
            }
            if (attempt + 1 < MAX_POINT_ATTEMPTS) {
                attemptJoinPoint(uuid, attempt + 1, result, startedAt);
            } else {
                // 点池空了/超时：用与 RTP 完全相同的采样与领地规则做一次短预算实时搜索。
                attemptJoinLive(uuid, result, startedAt);
            }
        });
    }

    /**
     * 点池拿不到点时的兜底：走与 RTP 相同的实时搜索（采样、区块加载、WorldGuard、领地查询都一致），
     * 预算受 join.prepare-timeout-ms 约束，不会把登录拖长。
     *
     * <p>没有这一步，刚开服点池还没预热、或 join 区域地形恶劣时，玩家会一直落在默认出生点；
     * 而首次进服只发生一次，等于永久失去自动落点。</p>
     */
    private void attemptJoinLive(UUID uuid, CompletableFuture<FirstJoinPlan> result, long startedAt) {
        RegionSpec region = config.regions().get("join");
        if (engine == null || region == null) {
            result.complete(null);
            return;
        }
        long remaining = config.join().prepareTimeoutMs() - (System.currentTimeMillis() - startedAt) - 200L;
        if (remaining < 400L) {
            result.complete(null);
            return;
        }
        long budget = Math.min(5_000L, remaining);
        engine.searchRegionFor(uuid, region, budget).whenComplete((holder, error) -> {
            if (result.isDone()) return;
            if (holder == null) {
                result.complete(null);
                return;
            }
            FirstJoinPlan plan = new FirstJoinPlan(uuid, holder.world, holder.x, holder.y, holder.z,
                    holder.yaw, holder.pitch, System.currentTimeMillis());
            result.complete(validPlan(plan) ? plan : null);
        });
    }

    private void handleSpawn(PlayerSpawnLocationEvent event) {
        Player player = event.getPlayer();
        if (player == null) return;
        UUID uuid = player.getUniqueId();
        boolean wasNew = !player.hasPlayedBefore();
        FirstJoinPlan plan;
        synchronized (planLock) {
            // 只标记真正的首次进服玩家；返回玩家的出生事件不需要占用这组短生命周期集合。
            if (wasNew) spawnSeen.put(uuid, new SpawnObservation(System.currentTimeMillis(), false, false));
            plan = plans.get(uuid);
        }
        if (plan == null) return;
        if (!config.joinEnabled() || !plan.fresh(System.currentTimeMillis(), PLAN_TTL_MILLIS)
                || !validPlan(plan)) {
            plans.remove(uuid, plan);
            sessions.remove(uuid);
            return;
        }
        // PENDING 已在异步登录阶段持久化成功，这里只读内存计划并改写出生位置。
        World world = Bukkit.getWorld(plan.world());
        if (world == null) {
            plans.remove(uuid, plan);
            sessions.remove(uuid);
            return;
        }
        // 在 MONITOR 最后改写初始出生位置，尽量压过 CMI 等插件的首次出生改写；
        // 玩家从登录界面进入时就在目标点，不会先落在默认世界再传送。
        try {
            event.setSpawnLocation(new Location(world, plan.x(), plan.y(), plan.z(),
                    plan.yaw(), plan.pitch()));
            if (wasNew) {
                long now = System.currentTimeMillis();
                synchronized (planLock) {
                    if (spawnSeen.containsKey(uuid)) {
                        spawnSeen.put(uuid, new SpawnObservation(now, true, false));
                    }
                }
            }
        } catch (Throwable t) {
            // 改写失败时撤销“已改写”标记，onJoin 仍能按真实默认落点记录，不伪造随机重生点。
            plans.remove(uuid, plan);
            spawnSeen.remove(uuid);
            sessions.remove(uuid);
            logger.log(Level.FINE, "旧版出生事件改写失败，保持默认出生点", t);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        if (player == null) return;
        UUID uuid = player.getUniqueId();
        FirstJoinPlan plan;
        boolean spawnHookRewrote;
        boolean startupDeferred;
        Object session;
        synchronized (planLock) {
            plan = plans.remove(uuid);
            SpawnObservation observation = spawnSeen.remove(uuid);
            spawnHookRewrote = observation != null && observation.rewrote();
            startupDeferred = observation != null && observation.startupDeferred();
            if (plan == null) {
                sessions.remove(uuid);
                session = null;
            } else {
                session = sessions.computeIfAbsent(uuid, key -> new Object());
            }
        }
        if (plan == null || session == null || !config.joinEnabled()
                || !plan.fresh(System.currentTimeMillis(), PLAN_TTL_MILLIS)) {
            if (plan != null) sessions.remove(uuid, session);
            return;
        }
        final boolean rewrote = spawnHookRewrote;
        final boolean deferred = startupDeferred;
        // 1 tick 后再设置 respawn / 执行启动期补偿：给 CMI 等登录传送留出最终改写窗口。
        try {
            scheduler.runAtEntityLater(player,
                    () -> finalizeFirstJoin(player, plan, rewrote, deferred, session), 1L);
        } catch (Throwable t) {
            finalizeFirstJoin(player, plan, rewrote, deferred, session);
        }
    }

    private void finalizeFirstJoin(Player player, FirstJoinPlan plan, boolean spawnHookRewrote,
                                   boolean startupDeferred, Object session) {
        if (player == null || !player.isOnline() || !config.joinEnabled()) return;
        UUID uuid = player.getUniqueId();
        if (sessions.get(uuid) != session) return;
        Location actual = player.getLocation();
        boolean matched = FirstJoinCompensation.matches(plan, actual);
        if (!matched && startupDeferred) {
            // 启动期旧出生事件已经派发完毕：旧 setter 不再生效，必须真实补偿传送一次并核对实际位置。
            FirstJoinCompensation.Result compensated = FirstJoinCompensation.compensate(player, plan, logger);
            actual = compensated.actual();
            matched = compensated.matched();
        }
        if (sessions.get(uuid) != session) return;
        Location chosen;
        if (matched) {
            chosen = actual;
        } else if (!spawnHookRewrote) {
            // 出生事件没有触发，或启动期补偿传送未能生效：玩家仍在默认出生点。
            // 这时绝不能把从未去过的随机点写成重生点；只记录真实落点，下次登录不再随机。
            if (actual == null || actual.getWorld() == null) {
                logger.warning("首次进服未取得有效落点，保留 PENDING 记录下次重试：" + player.getName());
                return;
            }
            store.putAsync(doneRecord(uuid, actual, System.currentTimeMillis()));
            notifyLanded(player, actual);
            if (startupDeferred) {
                logger.warning("首次进服启动期出生事件已过期且补偿传送未生效；已记录真实落点 DONE，"
                        + "不写入随机重生点：" + player.getName());
            } else {
                logger.warning("首次进服出生事件未生效，玩家仍在默认出生点；"
                        + "已记录真实落点，不写入随机重生点：" + player.getName());
            }
            sessions.remove(uuid, session);
            return;
        } else {
            World planWorld = Bukkit.getWorld(plan.world());
            if (planWorld == null) {
                logger.warning("首次进服最终落点无效，已放弃设置重生点：" + player.getName());
                return;
            }
            // 其他插件（典型为 CMI FirstSpawn/SpawnOnJoin）改写了登录位置时，
            // 不二次传送；重生点仍使用已经过领地/安全校验的计划点，避免把 claim 内坐标写进 respawn。
            chosen = new Location(planWorld, plan.x(), plan.y(), plan.z(), plan.yaw(), plan.pitch());
            logger.warning("首次进服落点被其他插件改写（可能为 CMI FirstSpawn/SpawnOnJoin），"
                    + "不再二次传送；重生点仍使用安全计划点：" + player.getName());
        }
        // 床/重生锚优先：玩家已经用正常方式设过重生点，首次落点不能把它覆盖掉。
        if (config.join().setRespawn() && player.getBedSpawnLocation() == null) {
            try {
                player.setBedSpawnLocation(chosen, true);
            } catch (Throwable t) {
                logger.log(Level.WARNING, "首次进服设置重生点失败：" + player.getName(), t);
            }
        }
        store.putAsync(doneRecord(uuid, chosen, System.currentTimeMillis()));
        notifyLanded(player, actual);
        if (config.join().sendMessage()) {
            // 被 CMI 等插件改写到别处时，重生点仍记录的是安全计划点，不能对玩家说“这里就是出生点”。
            if (matched) {
                Messages.notifyOk(player, "join.success", "你已在新世界安家，这里就是你的出生点。");
            } else {
                Messages.notifyOk(player, "join.success-respawn", "你已在新世界安家，重生点已设置为安全位置。");
            }
        }
        sessions.remove(uuid, session);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        if (event.getPlayer() == null) return;
        UUID uuid = event.getPlayer().getUniqueId();
        // 旧退出事件不能清掉同一 UUID 新登录的预取令牌与计划。
        Player current = Bukkit.getPlayer(uuid);
        if (current != null && current != event.getPlayer()) return;
        clear(uuid);
    }

    /** 插件关闭时清空短生命周期计划，避免重载后误用旧坐标。 */
    public void shutdown() {
        plans.clear();
        preparing.clear();
        preparingStarted.clear();
        spawnSeen.clear();
        sessions.clear();
    }

    private boolean validPlan(FirstJoinPlan plan) {
        if (plan == null || plan.world() == null || plan.world().isBlank()
                || plan.world().length() > 128
                || !Double.isFinite(plan.x()) || !Double.isFinite(plan.y())
                || !Double.isFinite(plan.z()) || !Float.isFinite(plan.yaw())
                || !Float.isFinite(plan.pitch())) {
            return false;
        }
        World world = Bukkit.getWorld(plan.world());
        return world != null
                && SafetyGate.fitsWorldFeet(world, plan.y())
                && SafetyGate.insideBorder(world, plan.x(), plan.z(), 0);
    }

    private void notifyLanded(Player player, Location actual) {
        var hook = landedHook;
        if (hook != null && actual != null && actual.getWorld() != null) hook.accept(player, actual.getWorld().getName());
    }

    private static FirstJoinRecord pendingRecord(FirstJoinPlan plan) {
        return new FirstJoinRecord(plan.uuid(), plan.world(), plan.x(), plan.y(), plan.z(),
                plan.yaw(), plan.pitch(), FirstJoinRecord.State.PENDING, System.currentTimeMillis());
    }

    private static FirstJoinRecord doneRecord(UUID uuid, Location location, long now) {
        return new FirstJoinRecord(uuid, location.getWorld() == null ? "" : location.getWorld().getName(),
                location.getX(), location.getY(), location.getZ(), location.getYaw(), location.getPitch(),
                FirstJoinRecord.State.DONE, now);
    }

    private void cleanExpired() {
        long now = System.currentTimeMillis();
        plans.entrySet().removeIf(entry -> !entry.getValue().fresh(now, PLAN_TTL_MILLIS));
        // 出生事件后玩家可能因登录失败/超时从未触发 join/quit；给标记一个有限保留期。
        long spawnCutoff = now - Math.max(2L * PLAN_TTL_MILLIS, 120_000L);
        spawnSeen.entrySet().removeIf(entry -> {
            SpawnObservation observation = entry.getValue();
            return observation == null || observation.at() < spawnCutoff;
        });
        // 数据库/点池任务可能永远不完成；登录超时后令牌不能永久占着 preparing。
        for (Map.Entry<UUID, Long> entry : preparingStarted.entrySet()) {
            Long startedAt = entry.getValue();
            if (startedAt == null || now - startedAt < PREPARE_TTL_MILLIS) continue;
            UUID uuid = entry.getKey();
            Object token = preparing.get(uuid);
            if (!preparingStarted.remove(uuid, startedAt)) continue;
            if (token != null) preparing.remove(uuid, token);
            plans.remove(uuid);
        }
    }

    private void clear(UUID uuid) {
        if (uuid == null) return;
        plans.remove(uuid);
        spawnSeen.remove(uuid);
        sessions.remove(uuid);
        clearPreparing(uuid);
    }

    private void clearPreparing(UUID uuid) {
        if (uuid == null) return;
        preparing.remove(uuid);
        preparingStarted.remove(uuid);
    }

    private Throwable unwrap(Throwable error) {
        Throwable current = error;
        while (current instanceof CompletionException && current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }

    private void warnCmiConflict() {
        if (!config.joinEnabled()) return;
        if (Bukkit.getPluginManager().getPlugin("CMI") == null) return;
        boolean firstSpawn = false;
        boolean spawnOnJoin = false;
        try {
            File file = new File(plugin.getDataFolder().getParentFile(), "CMI/config.yml");
            if (file.isFile()) {
                YamlConfiguration cmi = YamlConfiguration.loadConfiguration(file);
                firstSpawn = cmi.getBoolean("Spawn.FirstSpawn.Use", false);
                spawnOnJoin = cmi.getBoolean("Spawn.SpawnOnJoin", false);
            }
        } catch (RuntimeException | LinkageError suppressedError) { com.xrwarp.util.CatchLog.suppressed("FirstJoinService", "可选兼容或清理路径", suppressedError);// CMI 配置读取失败不能影响本插件启用；仍然输出通用提示。
        }
        if (firstSpawn || spawnOnJoin) {
            logger.warning("检测到 CMI 首次出生配置：Spawn.FirstSpawn.Use=" + firstSpawn
                    + "，Spawn.SpawnOnJoin=" + spawnOnJoin
                    + "。建议关闭这两项，只保留 XrWarp 负责首次落点；若实测仍出现"
                    + "“先落地再被 CMI 传送”，请关闭对应项后重启。");
        } else {
            logger.info("检测到 CMI：首次出生配置未开启冲突；床/重生锚/CMI 后续设置的重生点优先，退服重进由服务端 last location 处理。");
        }
    }
}
