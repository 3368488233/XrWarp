package com.xrwarp;

import com.xrwarp.animation.AnimationRecovery;
import com.xrwarp.animation.RtpAnimationService;
import com.xrwarp.integration.TeleportAnimationService;
import com.xrwarp.claim.ClaimRegistry;
import com.xrwarp.claim.provider.GriefPreventionProvider;
import com.xrwarp.claim.provider.LandsProvider;
import com.xrwarp.claim.provider.RedProtectProvider;
import com.xrwarp.claim.provider.ResidenceProvider;
import com.xrwarp.claim.provider.TownyProvider;
import com.xrwarp.claim.provider.WorldGuardProvider;
import com.xrwarp.command.AdminCommand;
import com.xrwarp.command.XrWarpCommand;
import com.xrwarp.config.XrConfig;
import com.xrwarp.economy.EconomyBridge;
import com.xrwarp.module.FirstJoinService;
import com.xrwarp.module.PaidRtpJournal;
import com.xrwarp.module.RtpModule;
import com.xrwarp.module.TeleportCountdownService;
import com.xrwarp.module.TeleportService;
import com.xrwarp.module.WorldFirstEntryService;
import com.xrwarp.network.CrossServerService;
import com.xrwarp.random.BadSpotLedger;
import com.xrwarp.random.ChunkLoadLimiter;
import com.xrwarp.random.RandomEngine;
import com.xrwarp.random.SafetyGate;
import com.xrwarp.random.SearchDiagnostics;
import com.xrwarp.random.SpotPoolManager;
import com.xrwarp.scheduler.SchedulerAdapter;
import com.xrwarp.store.Database;
import com.xrwarp.store.FirstJoinStore;
import com.xrwarp.store.LegacyH2Migrator;
import com.xrwarp.store.TransferRepository;
import com.xrwarp.store.WorldVisitStore;
import com.xrwarp.util.CombatTracker;
import org.bukkit.event.HandlerList;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import static com.xrwarp.StartupErrors.closeQuietly;
import static com.xrwarp.StartupErrors.configErrorMessage;
import static com.xrwarp.StartupErrors.looksCorrupted;
import static com.xrwarp.StartupErrors.rootMessage;

/**
 * XrWarp 主类：装配首次进服、随机传送、跨服传送和存储。
 *
 * <p>启动顺序：配置 → 调度器 → 数据库 → 领地 registry → 安全门 → 坏点记忆 → 点池
 * → 随机引擎 → 传送服务 → 跨服服务 → 命令。点池必须在进服服务之前启动，否则首个
 * 玩家登录时 join 池还没建好；数据库失败只会停用首次进服和跨服审计，不会拖垮 RTP。</p>
 */
public final class XrWarpPlugin extends JavaPlugin {

    private XrConfig config;
    private SchedulerAdapter scheduler;
    private Database database;
    private ClaimRegistry claims;
    private SafetyGate safety;
    private BadSpotLedger ledger;
    private ChunkLoadLimiter chunkLimiter;
    private SearchDiagnostics diagnostics;
    private SpotPoolManager pools;
    private RandomEngine engine;
    private EconomyBridge economy;
    private CombatTracker combat;
    private AnimationRecovery animationRecovery;
    private RtpAnimationService animation;
    private TeleportAnimationService integration;
    private TeleportCountdownService countdown;
    private TeleportService teleport;
    private RtpModule rtp;
    private FirstJoinStore firstJoinStore;
    private WorldVisitStore worldVisitStore;
    private FirstJoinService firstJoin;
    private WorldFirstEntryService worldFirstEntry;
    private TransferRepository transferRepository;
    private LegacyH2Migrator.Report legacyH2Report = new LegacyH2Migrator.Report(0, 0, 0, 0, 0, List.of(), List.of());
    private CrossServerService crossServer;
    private PaidRtpJournal paidJournal;
    private ExecutorService ioExecutor;
    private volatile CompletableFuture<Void> shutdownDrain;
    private volatile Thread shutdownDrainHook;
    private final AtomicBoolean enabled = new AtomicBoolean(false);
    private final AtomicBoolean disabling = new AtomicBoolean(false);
    private volatile String startupError;

    /** 统一异步启动就绪状态：STARTING 期间公共 getter fail-closed，READY 才发布服务。 */
    public enum StartupState {
        NEW, STARTING, READY, FAILED, DISABLED
    }

    private volatile StartupState startupState = StartupState.NEW;
    private volatile CompletableFuture<XrWarpPlugin> readyFuture = new CompletableFuture<>();
    private volatile StartupEventBuffer startupEventBuffer;
    private volatile StartupCommandGate commandGate;

    /** 测试注入点：默认 null 使用真实插件资源/文件系统；仅包内生命周期测试可替换。 */
    ConfigFilePreparer startupConfigPreparer;

    @Override
    public void onEnable() {
        // P1-02：服务器线程只做纯内存初始化与提交启动 IO，绝不 saveDefaultConfig、
        // saveResource、Files.writeString、迁移或同步读盘。配置文件准备、临时文件+force+
        // 原子 move 与完整快照加载全部在专用 IO 线程完成，完成后经 scheduler.runGlobal
        // 回主线程原子发布；命令先挂非阻塞 ready gate，未就绪期间只提示等待/失败。
        disabling.set(false);
        enabled.set(false);
        startupError = null;
        synchronized (this) {
            startupState = StartupState.STARTING;
            readyFuture = new CompletableFuture<>();
        }
        ioExecutor = createIoExecutor();
        registerShutdownDrainHook();
        scheduler = SchedulerAdapter.create(this);
        config = XrConfig.deferred(this);
        // P1-01：配置/数据库异步加载前先挂纯内存缓冲监听；早登录事件在 ready 后按序重放。
        StartupEventBuffer buffer = new StartupEventBuffer(this);
        startupEventBuffer = buffer;
        buffer.register();
        StartupCommandGate gate = new StartupCommandGate(this);
        commandGate = gate;
        gate.registerStartup();
        try {
            ioExecutor.execute(this::bootstrapConfigAsync);
        } catch (RejectedExecutionException e) {
            handleStartupFailure(e);
        }
    }

    /** 启动 IO 阶段：默认文件复制/旧段迁移原子写，然后构建完整不可变快照。 */
    private void bootstrapConfigAsync() {
        try {
            ConfigFilePreparer preparer = startupConfigPreparer != null
                    ? startupConfigPreparer : new ConfigFilePreparer(this);
            preparer.prepare();
            if (disabling.get()) return;
            XrConfig.Snapshot snapshot = config.loadSnapshotFromDisk();
            if (disabling.get()) return;
            Database openedDatabase = openDatabaseOnStartupIo(snapshot);
            if (disabling.get()) {
                closeQuietly(openedDatabase, getLogger());
                return;
            }
            StartupStorageLoader.Prepared prepared = StartupStorageLoader.load(
                    getDataFolder(), snapshot, openedDatabase, getLogger());
            if (disabling.get()) {
                StartupStorageLoader.closeQuietly(prepared.store(), prepared.worldVisitStore(), getLogger());
                closeQuietly(openedDatabase, getLogger());
                return;
            }
            runMain(() -> completeStartup(snapshot, openedDatabase, prepared));
        } catch (Throwable t) {
            handleStartupFailure(t);
        }
    }

    private void handleStartupFailure(Throwable t) {
        if (disabling.get()) return;
        String message = configErrorMessage(t);
        startupError = message;
        getLogger().severe("启动配置加载失败，插件不会用内置示例替换现有配置：" + message);
        failStartup(message, t);
        runMain(() -> {
            if (disabling.get()) return;
            try {
                getServer().getPluginManager().disablePlugin(this);
            } catch (Throwable disableError) {
                getLogger().severe("配置损坏后停用插件失败，请手动停服修复配置：" + rootMessage(disableError));
            }
        });
    }

    /** 启动失败/取消统一收尾：关闭尚未发布的缓冲、注销早期监听并让 whenReady 明确异常完成。 */
    private void failStartup(String message, Throwable cause) {
        startupError = message;
        StartupEventBuffer buffer;
        synchronized (this) {
            if (startupState != StartupState.DISABLED) {
                startupState = StartupState.FAILED;
            }
            enabled.set(false);
            buffer = startupEventBuffer;
        }
        if (buffer != null) buffer.shutdown();
        try {
            HandlerList.unregisterAll(this);
        } catch (Throwable cleanupError) {
            getLogger().log(java.util.logging.Level.FINE, "启动失败注销监听器失败", cleanupError);
        }
        CompletableFuture<XrWarpPlugin> future = readyFuture;
        if (future != null && !future.isDone()) {
            PluginNotReadyException failure = cause instanceof PluginNotReadyException pre
                    ? pre : new PluginNotReadyException("XrWarp", "startup", startupStateName());
            future.completeExceptionally(failure);
        }
    }

    /** 旧 H2 改名腾位与数据库打开同属启动 IO；失败只降级存储，不阻断 RTP。 */
    private Database openDatabaseOnStartupIo(XrConfig.Snapshot snapshot) {
        // 2.1 旧 H2 可能正好位于配置的目标路径且使用 SA/public schema；
        // 必须先改名腾位，否则新版本以默认空用户打开会直接认证失败。
        LegacyH2Migrator.relocateLegacyTargetIfNeeded(getDataFolder().toPath(),
                snapshot.storage(), getLogger());
        try {
            return Database.open(snapshot.storage(), getDataFolder().toPath(), getLogger());
        } catch (Throwable t) {
            getLogger().severe("数据库初始化失败，首次进服记录与跨服审计将不可用；RTP 仍可运行："
                    + rootMessage(t));
            if (looksCorrupted(t)) {
                getLogger().severe("H2 数据库文件疑似损坏（错误 90030）。处理办法：先停服并备份 "
                        + "plugins/XrWarp/data/xrwarp.mv.db，再用 H2 的 Recover 工具导出，"
                        + "或直接删除该文件让插件重建；重建后老玩家的首次落点记录会丢失，"
                        + "但他们已经有 playedBefore 标记，不会被重复随机。");
            }
            getLogger().severe("请检查 storage 配置和驱动/数据库权限。");
            return null;
        }
    }

    /** 主线程只发布已加载的不可变快照并完成内存服务接线，不再接触配置文件/数据库 IO。 */
    private void completeStartup(XrConfig.Snapshot snapshot, Database openedDatabase,
                                 StartupStorageLoader.Prepared prepared) {
        if (disabling.get()) {
            StartupStorageLoader.closeQuietly(prepared.store(), prepared.worldVisitStore(), getLogger());
            closeQuietly(openedDatabase, getLogger());
            return;
        }
        List<StartupEventBuffer.PlayerEvents> earlyEvents;
        try {
            config.applySnapshot(snapshot);
            legacyH2Report = prepared.legacyReport();
            synchronized (this) {
                if (disabling.get() || startupState == StartupState.FAILED) {
                    StartupStorageLoader.closeQuietly(prepared.store(), prepared.worldVisitStore(), getLogger());
                    closeQuietly(openedDatabase, getLogger());
                    return;
                }
                // 与登录事件门控共用插件锁：运行时服务装配期间事件只能入队，
                // 装配完成后同一临界区进入重放并取出快照，队列清空前保持入队，不存在监听切换丢事件窗口。
                initializeRuntime(openedDatabase, prepared.store(), prepared.worldVisitStore());
                StartupEventBuffer buffer = startupEventBuffer;
                earlyEvents = buffer == null ? List.of() : buffer.completeStartupAndDrain();
                startupState = StartupState.READY;
                enabled.set(true);
            }
        } catch (Throwable t) {
            String message = rootMessage(t);
            getLogger().severe("XrWarp 启动初始化失败：" + message);
            failStartup(message, t);
            try {
                getServer().getPluginManager().disablePlugin(this);
            } catch (Throwable disableError) {
                getLogger().severe("启动失败后停用插件失败：" + rootMessage(disableError));
            }
            return;
        }
        CompletableFuture<XrWarpPlugin> future = readyFuture;
        if (future != null) future.complete(this);
        if (!earlyEvents.isEmpty()) replayEarlyEvents(earlyEvents);
    }

    /** 按玩家原事件顺序重放启动窗口事件：委托给独立协调器，避免主类膨胀。 */
    private void replayEarlyEvents(List<StartupEventBuffer.PlayerEvents> events) {
        new StartupReplayCoordinator(this).replay(events);
    }

    /** 重放协调器完成一批事件后，继续排空重放期间新入队事件；队列清空才切换实时直通。 */
    void replayBatchComplete() {
        if (disabling.get()) return;
        StartupEventBuffer buffer = startupEventBuffer;
        if (buffer == null) return;
        List<StartupEventBuffer.PlayerEvents> next = buffer.finishReplayBatchAndDrain();
        if (!next.isEmpty() && replayActive()) replayEarlyEvents(next);
    }

    boolean replayActive() {
        return !disabling.get() && isReady();
    }

    FirstJoinService replayFirstJoin() {
        return firstJoin;
    }

    AnimationRecovery replayAnimationRecovery() {
        return animationRecovery;
    }

    WorldFirstEntryService replayWorldFirstEntry() {
        return worldFirstEntry;
    }

    ExecutorService replayIoExecutor() {
        return ioExecutor;
    }

    SchedulerAdapter replayScheduler() {
        return scheduler;
    }

    void replayRunMain(Runnable task) {
        runMain(task);
    }

    String replayRootMessage(Throwable error) {
        return rootMessage(error);
    }

    private void initializeRuntime(Database openedDatabase, FirstJoinStore openedStore,
                                   WorldVisitStore openedVisits) {
        database = openedDatabase;
        firstJoinStore = openedStore != null ? openedStore
                : new FirstJoinStore(database, getLogger());
        worldVisitStore = openedVisits != null ? openedVisits
                : new WorldVisitStore(null, getLogger());
        transferRepository = new TransferRepository(database, getLogger());

        claims = new ClaimRegistry(this);
        claims.register(new LandsProvider(this));
        claims.register(new TownyProvider(this));
        claims.register(new WorldGuardProvider(this));
        claims.register(new GriefPreventionProvider(this));
        claims.register(new ResidenceProvider(this));
        claims.register(new RedProtectProvider(this));

        safety = new SafetyGate(config);
        ledger = new BadSpotLedger(this);
        chunkLimiter = new ChunkLoadLimiter(config);
        diagnostics = new SearchDiagnostics();
        pools = new SpotPoolManager(this, config, claims, safety, scheduler, ledger, chunkLimiter);
        pools.start();

        engine = new RandomEngine(config, claims, scheduler, safety, ledger, chunkLimiter, diagnostics);
        economy = new EconomyBridge(this);
        combat = new CombatTracker(config.rtp().combatTagSeconds());
        animationRecovery = new AnimationRecovery(this, scheduler);
        animation = new RtpAnimationService(this, config, scheduler, animationRecovery);
        countdown = new TeleportCountdownService(this, config, scheduler);
        integration = new TeleportAnimationService(this, config, animation, combat, scheduler, countdown);
        paidJournal = new PaidRtpJournal(
                getDataFolder().toPath().resolve("paid-rtp-journal.tsv"), getLogger());
        teleport = new TeleportService(config, scheduler, economy, combat, animation,
                paidJournal, getLogger());
        rtp = new RtpModule(config, claims, engine, scheduler, pools, teleport, safety, countdown);
        crossServer = new CrossServerService(this, scheduler, config, transferRepository, getLogger());

        firstJoin = new FirstJoinService(this, config, firstJoinStore, pools, engine, claims, scheduler);
        worldFirstEntry = new WorldFirstEntryService(this, config, worldVisitStore, pools, engine, scheduler);
        firstJoin.setLandedHook(worldFirstEntry::onGlobalFirstJoinLanded);
        getServer().getPluginManager().registerEvents(worldFirstEntry, this);
        worldFirstEntry.prewarm();

        getServer().getPluginManager().registerEvents(combat, this);
        getServer().getPluginManager().registerEvents(rtp, this);
        getServer().getPluginManager().registerEvents(animation, this);
        getServer().getPluginManager().registerEvents(countdown, this);
        getServer().getPluginManager().registerEvents(integration, this);
        // 登录/进服/退出与两版出生事件统一由常驻 StartupEventBuffer 分派（含动画恢复 join），
        // 首登服务只初始化桥接句柄，不再注册第二套监听，避免缓冲切换窗口丢失或重复处理。
        firstJoin.registerBridged(this);
        crossServer.start();

        XrWarpCommand playerCommand = new XrWarpCommand(rtp, crossServer);
        AdminCommand adminCommand = new AdminCommand(this);
        StartupCommandGate gate = commandGate;
        if (gate != null) gate.activate(playerCommand, adminCommand);

        // 首个玩家可能在开服后几秒内登录；先提交一批 join 候选点，缩短登录阶段等待。
        if (config.joinEnabled()) {
            try {
                pools.scan("join", Math.min(32, config.join().poolSize()));
            } catch (Throwable t) {
                getLogger().warning("首次进服点池预热提交失败：" + t.getMessage());
            }
        }

        getLogger().info("XrWarp 已启用：进服=" + config.joinEnabled()
                + "，随机传送=" + config.rtpEnabled()
                + "，跨服=" + (crossServer.enabled() ? "开启" : "关闭")
                + "，存储=" + firstJoinStore.backend()
                + "，按世界首次进入=" + config.worldFirstEntries().size()
                + "，可用领地 provider=" + claims.availableProviderCount());
    }

    /** 启动配置异步加载完成前返回 false；命令 gate 据此非阻塞提示等待/失败。 */
    public boolean isReady() {
        AtomicBoolean flag = enabled;
        if (flag == null) return false;
        StartupState state = startupState;
        if (state == null) return flag.get();
        return state == StartupState.READY && flag.get();
    }

    /** 当前启动生命周期状态，供第三方诊断日志使用。 */
    public StartupState startupState() {
        StartupState state = startupState;
        return state == null ? StartupState.NEW : state;
    }

    /**
     * 可查询的启动完成 future：正常完成值为当前插件实例；启动失败或被取消时异常完成
     * （{@link PluginNotReadyException}）。onEnable 只创建 future，绝不阻塞主线程等待磁盘。
     */
    public CompletableFuture<XrWarpPlugin> whenReady() {
        CompletableFuture<XrWarpPlugin> future = readyFuture;
        if (future == null) {
            synchronized (this) {
                if (readyFuture == null) readyFuture = new CompletableFuture<>();
                future = readyFuture;
            }
        }
        if (isReady() && !future.isDone()) future.complete(this);
        StartupState state = startupState;
        if (!future.isDone() && (state == StartupState.FAILED || state == StartupState.DISABLED)) {
            future.completeExceptionally(notReady("startup"));
        }
        return future;
    }

    String startupErrorMessage() {
        return startupError;
    }

    private String startupStateName() {
        StartupState state = startupState;
        return state == null ? StartupState.NEW.name() : state.name();
    }

    private PluginNotReadyException notReady(String operation) {
        return new PluginNotReadyException("XrWarp", operation, startupStateName());
    }

    private <T> T requireReady(String operation, T value) {
        if (!isReady()) throw notReady(operation);
        if (value == null) {
            throw new IllegalStateException("XrWarp 已就绪但 " + operation + "() 内部服务尚未装配");
        }
        return value;
    }

    /**
     * /xrwarpadmin reload 的异步入口：磁盘读配置、构建不可变快照和网络关闭都交给 IO 线程，
     * 主线程只做原子快照替换与轻量运行时刷新，避免 Redis 慢关闭或磁盘抖动卡住 tick。
     */
    public void reloadAllAsync(Runnable onSuccess, Consumer<String> onError) {
        ExecutorService io = ioExecutor;
        if (io == null || disabling.get()) {
            onError.accept("插件正在关闭或尚未启用");
            return;
        }
        try {
            io.execute(() -> {
                final XrConfig.Snapshot snapshot;
                try {
                    snapshot = config.loadSnapshotFromDisk();
                } catch (Throwable t) {
                    String message = configErrorMessage(t);
                    getLogger().warning("重载读取配置失败，保留当前有效快照与旧网络：" + message);
                    runMain(() -> onError.accept("读取配置失败：" + message));
                    return;
                }
                if (disabling.get()) return;
                // 旧网络连接在 IO 线程先行非阻塞关闭，避免主线程触发任何 await/join。
                try {
                    if (crossServer != null) crossServer.shutdownNetworkAsync();
                } catch (Throwable t) {
                    getLogger().warning("重载关闭旧网络失败：" + rootMessage(t));
                }
                runMain(() -> {
                    if (disabling.get()) return;
                    try {
                        applyReloadSnapshot(snapshot);
                        onSuccess.run();
                    } catch (Throwable t) {
                        getLogger().warning("重载应用配置失败：" + rootMessage(t));
                        onError.accept("应用配置失败：" + rootMessage(t));
                    }
                });
            });
        } catch (RejectedExecutionException e) {
            onError.accept("插件正在关闭，无法重载");
        }
    }

    /**
     * 兼容旧调用方的重载入口：不再在调用线程同步读盘，转交给
     * {@link #reloadAllAsync} 在 IO 线程读配置并回主线程应用。
     *
     * @deprecated 请直接使用 {@link #reloadAllAsync(Runnable, Consumer)}；本方法在服务器线程
     * 只提交异步任务，不执行文件或网络 I/O。
     */
    @Deprecated
    public void reloadAll() {
        reloadAllAsync(
                () -> getLogger().fine("兼容异步重载完成"),
                error -> getLogger().warning("兼容异步重载失败：" + error));
    }

    private void applyReloadSnapshot(XrConfig.Snapshot snapshot) {
        config.applySnapshot(snapshot);
        applyRuntimeReload();
        if (crossServer != null) crossServer.reload();
    }

    private void applyRuntimeReload() {
        chunkLimiter.invalidatePressure();
        combat.refresh(config.rtp().combatTagSeconds());
        if (economy != null) economy.reload();
        engine.reload();
        pools.reload();
        if (config.rtpEnabled() && org.bukkit.Bukkit.getServer() != null && org.bukkit.Bukkit.getOnlinePlayers() != null && !org.bukkit.Bukkit.getOnlinePlayers().isEmpty()) pools.noteDemandAll();
        if (worldFirstEntry != null) worldFirstEntry.reload();
        if (config.joinEnabled()) {
            try {
                pools.scan("join", Math.min(32, config.join().poolSize()));
            } catch (Throwable t) {
                getLogger().warning("重载后首次进服点池预热提交失败：" + t.getMessage());
            }
        }
    }

    /** 清除玩家的首次进服记录与动画中断记录；JDBC 与文件 I/O 全部在专用 IO 线程完成。 */
    public void clearPlayerDataAsync(UUID uuid, String displayName, Runnable onSuccess,
                                     Consumer<String> onFailure) {
        ExecutorService io = ioExecutor;
        if (io == null || disabling.get()) {
            onFailure.accept("插件正在关闭或尚未启用");
            return;
        }
        try {
            io.execute(() -> {
                boolean cleared;
                try {
                    cleared = firstJoinStore != null && firstJoinStore.remove(uuid);
                } catch (Throwable t) {
                    getLogger().warning("清除首次进服记录失败：" + rootMessage(t));
                    cleared = false;
                }
                boolean clearedVisits = true;
                if (worldFirstEntry != null) worldFirstEntry.forget(uuid);
                try {
                    if (worldVisitStore != null) {
                        Integer removed = worldVisitStore.removeAllAsync(uuid).get(5, TimeUnit.SECONDS);
                        clearedVisits = removed != null && removed >= 0;
                    }
                } catch (Throwable t) {
                    getLogger().warning("清除按世界首次进入记录失败：" + rootMessage(t));
                    clearedVisits = false;
                }
                try {
                    if (animationRecovery != null) animationRecovery.clearAsync(uuid);
                } catch (Throwable t) {
                    getLogger().warning("清除动画中断记录失败：" + rootMessage(t));
                }
                final boolean result = cleared && clearedVisits;
                runMain(() -> {
                    if (result) onSuccess.run();
                    else onFailure.accept("清除失败，请查看控制台");
                });
            });
        } catch (RejectedExecutionException e) {
            onFailure.accept("插件正在关闭，无法清除");
        }
    }

    public void migrateLegacyH2Async(Consumer<LegacyH2Migrator.Report> onSuccess,
                                     Consumer<String> onFailure) {
        ExecutorService io = ioExecutor;
        if (io == null || disabling.get()) {
            onFailure.accept("插件正在关闭或尚未启用");
            return;
        }
        try {
            io.execute(() -> {
                try {
                    LegacyH2Migrator.Report report = migrateLegacyH2Now();
                    runMain(() -> onSuccess.accept(report));
                } catch (Throwable t) {
                    runMain(() -> onFailure.accept("迁移旧 H2 失败：" + rootMessage(t)));
                }
            });
        } catch (RejectedExecutionException e) {
            onFailure.accept("插件正在关闭，无法迁移");
        }
    }

    private void submitIo(String label, Runnable task) {
        try {
            if (ioExecutor != null) ioExecutor.execute(task);
        } catch (RejectedExecutionException e) {
            getLogger().warning(label + "未提交：插件正在关闭");
        }
    }

    private void runMain(Runnable task) {
        if (task == null) return;
        try {
            if (scheduler != null) {
                scheduler.runGlobal(task);
                return;
            }
        } catch (Throwable t) {
            getLogger().fine("主线程回调调度失败，改为直接回调：" + rootMessage(t));
        }
        task.run();
    }

    /** IO 线程保持非 daemon：关服排空任务执行完之前 JVM 不会因为主线程结束而退出。 */
    static ExecutorService createIoExecutor() {
        return Executors.newSingleThreadExecutor(runnable -> new Thread(runnable, "XrWarp-IO"));
    }

    private void registerShutdownDrainHook() {
        Thread previous = shutdownDrainHook;
        if (previous != null) removeShutdownHookQuietly(previous);
        Thread hook = new Thread(() -> {
            CompletableFuture<Void> future = shutdownDrain;
            if (future == null) return;
            try {
                future.get(30, TimeUnit.SECONDS);
            } catch (TimeoutException e) {
                getLogger().warning("关服排空等待超过 30 秒，JVM 将继续退出");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (Throwable t) {
                getLogger().fine("关服排空钩子结束时插件已停用：" + rootMessage(t));
            }
        }, "XrWarp-Shutdown-Drain");
        shutdownDrainHook = hook;
        try {
            Runtime.getRuntime().addShutdownHook(hook);
        } catch (IllegalStateException alreadyShuttingDown) {
            shutdownDrainHook = null;
        }
    }

    private static void removeShutdownHookQuietly(Thread hook) {
        try {
            Runtime.getRuntime().removeShutdownHook(hook);
        } catch (IllegalStateException ignored) {
            // JVM 正在关闭，钩子会自行等待 drain future。
        }
    }

    /** 返回最近一次关服排空的可观测完成 future；尚未停服或重复调用时安全返回已完成 future。 */
    public CompletableFuture<Void> shutdownDrainFuture() {
        CompletableFuture<Void> future = shutdownDrain;
        return future == null ? CompletableFuture.completedFuture(null) : future;
    }

    /**
     * 首次启用/升级时准备独立配置文件（仅应在启动/测试 IO 阶段调用；onEnable 不调用）：
     * - config.yml / messages.yml：缺失时从内置资源临时文件 + force + 原子发布；
     * - worlds.yml：旧版 config.yml 存在 rtp.worlds / rtp.regions 时自动迁移，否则复制内置示例；
     * 目标已存在时永不覆盖；失败保留旧 config.yml 段可读，下次启动自动重试。
     */
    void prepareConfigFiles() {
        new ConfigFilePreparer(this).prepare();
    }

    @Override
    public void onDisable() {
        if (!disabling.compareAndSet(false, true)) return;
        StartupEventBuffer buffer = startupEventBuffer;
        if (buffer != null) buffer.shutdown();
        try {
            HandlerList.unregisterAll(this);
        } catch (Throwable cleanupError) {
            getLogger().log(java.util.logging.Level.FINE, "停用注销监听器失败", cleanupError);
        }
        synchronized (this) {
            enabled.set(false);
            if (startupState != StartupState.READY) {
                startupState = StartupState.DISABLED;
            } else {
                startupState = StartupState.DISABLED;
            }
        }
        CompletableFuture<XrWarpPlugin> ready = readyFuture;
        if (ready != null && !ready.isDone()) ready.completeExceptionally(notReady("startup"));
        // 先停业务提交口；文件/数据库收尾交给专用 IO 线程顺序执行，停止阶段不阻塞主线程数秒。
        if (worldFirstEntry != null) worldFirstEntry.shutdown();
        if (firstJoin != null) firstJoin.shutdown();
        if (countdown != null) countdown.shutdown();
        if (teleport != null) teleport.shutdown();
        if (engine != null) engine.shutdown();
        if (pools != null) {
            pools.shutdown();
            pools.closeLedgerAsync();
        }
        if (crossServer != null) crossServer.shutdownNetworkAsync();
        if (animationRecovery != null) animationRecovery.shutdown();
        CompletableFuture<Void> drain = new CompletableFuture<>();
        shutdownDrain = drain;
        ExecutorService io = ioExecutor;
        if (io != null) {
            try {
                io.execute(() -> {
                    try {
                        runDrainStep("动画恢复 flush", () -> {
                            if (animationRecovery != null) animationRecovery.flushBlocking();
                        });
                        runDrainStep("FirstJoin 队列", () -> {
                            if (firstJoinStore != null) firstJoinStore.close();
                            if (worldVisitStore != null) worldVisitStore.close();
                        });
                        runDrainStep("审计", () -> {
                            if (transferRepository != null) transferRepository.close();
                        });
                        runDrainStep("数据库", () -> {
                            if (database != null) database.close();
                        });
                        runDrainStep("收费 RTP 日志", () -> {
                            if (teleport != null) teleport.closePaidJournal();
                        });
                        getLogger().info("关服存储排空完成：动画恢复 flush、FirstJoin 队列、审计、数据库全部完成");
                    } finally {
                        drain.complete(null);
                    }
                });
            } catch (RejectedExecutionException rejected) {
                drain.complete(null);
            }
            io.shutdown();
        } else {
            drain.complete(null);
        }
        if (scheduler != null) scheduler.shutdown();
    }

    private void runDrainStep(String label, Runnable task) {
        try {
            task.run();
            getLogger().info("关服排空完成：" + label);
        } catch (Throwable t) {
            getLogger().warning("关服排空失败：" + label + "：" + rootMessage(t));
        }
    }

    /** 以下公共 getter 仅在 {@link #isReady()} 为 true 时返回运行时服务；否则抛 NotReady 异常。 */
    public XrConfig config() {
        return requireReady("config", config);
    }

    public ClaimRegistry claims() { return requireReady("claims", claims); }
    public SpotPoolManager pools() { return requireReady("pools", pools); }
    public RandomEngine engine() { return requireReady("engine", engine); }
    public SafetyGate safety() { return requireReady("safety", safety); }

    public BadSpotLedger ledger() { return requireReady("ledger", ledger); }
    public ChunkLoadLimiter chunkLimiter() { return requireReady("chunkLimiter", chunkLimiter); }
    public SearchDiagnostics diagnostics() { return requireReady("diagnostics", diagnostics); }
    public SchedulerAdapter scheduler() { return requireReady("scheduler", scheduler); }
    public FirstJoinStore firstJoinStore() { return requireReady("firstJoinStore", firstJoinStore); }
    public WorldVisitStore worldVisitStore() { return requireReady("worldVisitStore", worldVisitStore); }
    public WorldFirstEntryService worldFirstEntry() { return requireReady("worldFirstEntry", worldFirstEntry); }

    /** 最近一次旧 2.1 H2 自动迁移报告，供管理命令与诊断查看。 */
    public LegacyH2Migrator.Report legacyH2Report() {
        return requireReady("legacyH2Report", legacyH2Report);
    }

    /** 管理命令按需再次扫描并迁移旧 H2 文件（新上传的旧库或修复后的坏库）。 */
    public LegacyH2Migrator.Report migrateLegacyH2Now() {
        if (startupState != null && !isReady()) throw notReady("migrateLegacyH2Now");
        legacyH2Report = LegacyH2Migrator.migrateAll(getDataFolder().toPath(),
                LegacyH2Migrator.targetFile(getDataFolder().toPath(), config.storage()),
                firstJoinStore, getLogger());
        return legacyH2Report;
    }

    public CrossServerService crossServer() {
        return requireReady("crossServer", crossServer);
    }

    public AnimationRecovery animationRecovery() {
        return requireReady("animationRecovery", animationRecovery);
    }

    public RtpAnimationService animation() {
        return requireReady("animation", animation);
    }

    public TeleportCountdownService countdown() {
        return requireReady("countdown", countdown);
    }

}
