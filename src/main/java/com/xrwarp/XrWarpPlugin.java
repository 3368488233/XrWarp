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
import com.xrwarp.module.RtpModule;
import com.xrwarp.module.TeleportService;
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
import com.xrwarp.util.CombatTracker;
import org.bukkit.command.PluginCommand;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.List;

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
    private TeleportService teleport;
    private RtpModule rtp;
    private FirstJoinStore firstJoinStore;
    private FirstJoinService firstJoin;
    private TransferRepository transferRepository;
    private LegacyH2Migrator.Report legacyH2Report = new LegacyH2Migrator.Report(0, 0, 0, 0, 0, List.of(), List.of());
    private CrossServerService crossServer;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        config = new XrConfig(this);
        scheduler = SchedulerAdapter.create(this);
        // 2.1 旧 H2 可能正好位于配置的目标路径且使用 SA/public schema；
        // 必须先改名腾位，否则新版本以默认空用户打开会直接认证失败。
        LegacyH2Migrator.relocateLegacyTargetIfNeeded(getDataFolder().toPath(),
                config.storage(), getLogger());

        try {
            database = Database.open(config.storage(), getDataFolder().toPath(), getLogger());
        } catch (Throwable t) {
            database = null;
            getLogger().severe("数据库初始化失败，首次进服记录与跨服审计将不可用；RTP 仍可运行："
                    + rootMessage(t));
            if (looksCorrupted(t)) {
                getLogger().severe("H2 数据库文件疑似损坏（错误 90030）。处理办法：先停服并备份 "
                        + "plugins/XrWarp/data/xrwarp.mv.db，再用 H2 的 Recover 工具导出，"
                        + "或直接删除该文件让插件重建；重建后老玩家的首次落点记录会丢失，"
                        + "但他们已经有 playedBefore 标记，不会被重复随机。");
            }
            getLogger().severe("请检查 storage 配置和驱动/数据库权限。");
        }
        firstJoinStore = new FirstJoinStore(database, getLogger());
        firstJoinStore.load();
        firstJoinStore.migrateLegacy(new java.io.File(getDataFolder(), "first-join.tsv").toPath());
        legacyH2Report = LegacyH2Migrator.migrateAll(getDataFolder().toPath(),
                LegacyH2Migrator.targetFile(getDataFolder().toPath(), config.storage()),
                firstJoinStore, getLogger());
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
        integration = new TeleportAnimationService(this, config, animation, combat, scheduler);
        teleport = new TeleportService(config, scheduler, economy, combat, animation);
        rtp = new RtpModule(config, claims, engine, scheduler, pools, teleport, safety);
        crossServer = new CrossServerService(this, scheduler, config, transferRepository, getLogger());

        firstJoin = new FirstJoinService(this, config, firstJoinStore, pools, engine, claims, scheduler);

        getServer().getPluginManager().registerEvents(combat, this);
        getServer().getPluginManager().registerEvents(rtp, this);
        getServer().getPluginManager().registerEvents(animation, this);
        getServer().getPluginManager().registerEvents(integration, this);
        getServer().getPluginManager().registerEvents(animationRecovery, this);
        firstJoin.register(this);
        crossServer.start();

        registerCommands();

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
                + "，首次进服记录=" + firstJoinStore.count()
                + "，存储=" + firstJoinStore.backend()
                + "，可用领地 provider=" + claims.availableProviderCount());
    }

    private void registerCommands() {
        XrWarpCommand playerExecutor = new XrWarpCommand(rtp, crossServer);
        AdminCommand adminExecutor = new AdminCommand(this);
        PluginCommand playerCommand = getCommand("xrwarp");
        if (playerCommand != null) {
            playerCommand.setExecutor(playerExecutor);
            playerCommand.setTabCompleter(playerExecutor);
        }
        PluginCommand adminCommand = getCommand("xrwarpadmin");
        if (adminCommand != null) {
            adminCommand.setExecutor(adminExecutor);
            adminCommand.setTabCompleter(adminExecutor);
        }
        registerModernPaperCommands(playerExecutor, adminExecutor);
    }

    /**
     * Paper 26.4 起传统 plugin.yml 命令无法进入客户端命令树（string() 参数被新版协议拒绝），
     * 必须在版本为 26.x 时额外用 Brigadier 注册一次。用反射加载桥接类，Spigot/旧 Paper
     * 不会触碰 Paper 生命周期 API；注册失败只记录警告，传统命令至少还能由控制台执行。
     */
    private void registerModernPaperCommands(XrWarpCommand playerExecutor, AdminCommand adminExecutor) {
        String minecraftVersion = getServer().getMinecraftVersion();
        int major;
        try {
            String[] parts = minecraftVersion.split("\\.");
            major = Integer.parseInt(parts[0]);
        } catch (Throwable t) {
            return;
        }
        if (major < 26) return;
        try {
            Class<?> bridge = Class.forName("com.xrwarp.command.PaperCommandBridge");
            bridge.getMethod("register", JavaPlugin.class, XrWarpCommand.class, AdminCommand.class)
                    .invoke(null, this, playerExecutor, adminExecutor);
        } catch (Throwable t) {
            getLogger().warning("Paper 新版命令注册失败，玩家可能看不到 /xrwarp："
                    + t.getClass().getSimpleName() + " " + t.getMessage());
        }
    }

    /**
     * /xrwarpadmin reload 的统一入口。
     *
     * <p>存储后端连接池不在运行时重建；修改 storage.* 后需要重启服务端。其余配置
     * 会刷新，跨服通道/Redis 也会按新配置重启。</p>
     */
    public void reloadAll() {
        config.reload();
        chunkLimiter.invalidatePressure();
        combat.refresh(config.rtp().combatTagSeconds());
        if (economy != null) economy.reload();
        engine.reload();
        pools.reload();
        if (crossServer != null) crossServer.reload();
        if (config.joinEnabled()) {
            try {
                pools.scan("join", Math.min(32, config.join().poolSize()));
            } catch (Throwable t) {
                getLogger().warning("重载后首次进服点池预热提交失败：" + t.getMessage());
            }
        }
    }

    @Override
    public void onDisable() {
        // 先停业务，再停数据库；任何一步都不能让后台写入在连接池关闭后才执行。
        if (firstJoin != null) firstJoin.shutdown();
        if (teleport != null) teleport.shutdown();
        if (engine != null) engine.shutdown();
        if (pools != null) pools.shutdown();
        if (crossServer != null) crossServer.shutdown();
        if (firstJoinStore != null) firstJoinStore.close();
        if (transferRepository != null) transferRepository.close();
        if (database != null) database.close();
        if (scheduler != null) scheduler.shutdown();
    }

    public XrConfig config() {
        return config;
    }

    public ClaimRegistry claims() {
        return claims;
    }

    public SpotPoolManager pools() {
        return pools;
    }

    public RandomEngine engine() {
        return engine;
    }

    public SafetyGate safety() {
        return safety;
    }

    public BadSpotLedger ledger() {
        return ledger;
    }

    public ChunkLoadLimiter chunkLimiter() {
        return chunkLimiter;
    }

    public SearchDiagnostics diagnostics() {
        return diagnostics;
    }

    public SchedulerAdapter scheduler() {
        return scheduler;
    }

    public FirstJoinStore firstJoinStore() {
        return firstJoinStore;
    }

    /** 最近一次旧 2.1 H2 自动迁移报告，供管理命令与诊断查看。 */
    public LegacyH2Migrator.Report legacyH2Report() {
        return legacyH2Report;
    }

    /** 管理命令按需再次扫描并迁移旧 H2 文件（新上传的旧库或修复后的坏库）。 */
    public LegacyH2Migrator.Report migrateLegacyH2Now() {
        legacyH2Report = LegacyH2Migrator.migrateAll(getDataFolder().toPath(),
                LegacyH2Migrator.targetFile(getDataFolder().toPath(), config.storage()),
                firstJoinStore, getLogger());
        return legacyH2Report;
    }

    public CrossServerService crossServer() {
        return crossServer;
    }

    public AnimationRecovery animationRecovery() {
        return animationRecovery;
    }

    public RtpAnimationService animation() {
        return animation;
    }

    /** 取最内层异常的文案，避免 Hikari 的 “Failed to initialize pool” 外壳盖住真正的 H2 报错。 */
    private static String rootMessage(Throwable error) {
        String message = null;
        for (Throwable current = error; current != null; current = current.getCause()) {
            String text = current.getMessage();
            if (text != null && !text.isBlank()) message = text;
        }
        if (message == null) return error.getClass().getSimpleName();
        int newline = message.indexOf('\n');
        return newline > 0 ? message.substring(0, newline) : message;
    }

    /** H2 文件损坏时给出可执行的处置建议，而不是只丢一句 “连接失败”。 */
    private static boolean looksCorrupted(Throwable error) {
        for (Throwable current = error; current != null; current = current.getCause()) {
            String text = current.getMessage();
            if (text == null) continue;
            if (text.contains("90030") || text.contains("File corrupted")
                    || text.contains("文件损坏")) {
                return true;
            }
        }
        return false;
    }
}
