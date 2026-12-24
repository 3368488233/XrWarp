package com.xrwarp.config;

import com.xrwarp.random.BiomeRules;
import com.xrwarp.random.RegionSpec;
import com.xrwarp.util.Messages;
import org.bukkit.Material;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.Plugin;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 配置只读视图。所有业务模块通过本类读取配置，禁止直接调用 saveConfig()。
 *
 * <p>业务模块为 join（首次进服落点）与 rtp（随机传送）；storage 负责
 * H2/MySQL/MariaDB 持久化，cross-server/redis 负责可选的跨服传送。
 * 首次进服与 RTP 共用 search / safety / worldguard / claims 规则。</p>
 *
 * <p>配置加载按域拆成 {@link NetworkSettingsLoader} 与 {@link TeleportSettingsLoader}：
 * 每次 {@link #reload()} 捕获当次 {@link FileConfiguration} 并替换整套加载器快照，
 * 加载器内懒构建不可变设置 record；旧调用方持有的设置对象不变，新读取自然看到新配置。</p>
 */
public final class XrConfig {

    private final Plugin plugin;
    private final AtomicLong reloadEpoch = new AtomicLong(1L);
    private volatile FileConfiguration cfg;
    private volatile NetworkSettingsLoader networkLoader;
    private volatile TeleportSettingsLoader teleportLoader;
    private volatile Messages.Settings messageSettings = Messages.Settings.defaults();
    private volatile Map<String, String> messageTemplates = Map.of();
    private volatile CommandRateLimitSettings commandRateLimit = CommandRateLimitSettings.defaults();
    private volatile String withdrawalQueryBooleanMeans = "unknown";
    private volatile long paidJournalWriteTimeoutMillis = PaidJournalConfig.DEFAULT_WRITE_TIMEOUT_MILLIS;
    /** 已构建但尚未发布的完整配置快照；可在异步线程准备，主线程只做原子替换。 */
    public record Snapshot(FileConfiguration cfg, NetworkSettingsLoader network,
                           TeleportSettingsLoader teleport, Messages.Settings messages,
                           Map<String, String> messageTemplates) {
        /** 启动 IO 阶段可直接读取存储配置，避免主线程为打开数据库再解析配置或读盘。 */
        public StorageSettings storage() {
            return network.storage();
        }
    }

    public XrConfig(Plugin plugin) {
        this(plugin, true);
    }

    private XrConfig(Plugin plugin, boolean loadNow) {
        this.plugin = plugin;
        if (loadNow) {
            reload();
            return;
        }
        // 启动专用 IO 阶段加载完成前，主线程只持有不可变空快照，不触碰磁盘；
        // 未就绪期间命令由非阻塞 ready gate 拦截，loadSnapshotFromDisk 成功后
        // 才在主线程 applySnapshot 发布完整配置。
        YamlConfiguration empty = new YamlConfiguration();
        this.cfg = empty;
        this.networkLoader = new NetworkSettingsLoader(plugin, empty);
        this.teleportLoader = new TeleportSettingsLoader(plugin, empty, new YamlConfiguration());
        Messages.configure(messageSettings, messageTemplates);
    }

    /** 启动阶段由 onEnable 创建的空壳配置，必须在 IO 线程 loadSnapshotFromDisk 后发布。 */
    public static XrConfig deferred(Plugin plugin) {
        return new XrConfig(plugin, false);
    }

    public void reload() {
        plugin.reloadConfig();
        FileConfiguration next = plugin.getConfig();
        if (next == null) {
            plugin.getLogger().warning("配置重新加载失败，保留上一份有效快照：config.yml 读取为空");
            return;
        }
        try {
            FileConfiguration worlds = loadAuxFromDiskStrict("worlds.yml", next);
            FileConfiguration messages = loadAuxFromDiskStrict("messages.yml", next);
            applySnapshot(prepareSnapshot(next, worlds, messages));
        } catch (IOException e) {
            plugin.getLogger().warning("配置重新加载失败，保留上一份有效快照：" + e.getMessage());
        }
    }

    /** 在任意线程构建不可变配置快照；不修改当前生效配置；损坏的辅助文件 fail-closed。 */
    public Snapshot prepareSnapshot(FileConfiguration next) {
        if (next == null) throw new IllegalArgumentException("配置为空");
        try {
            FileConfiguration worlds = loadAuxFromDiskStrict("worlds.yml", next);
            FileConfiguration messages = loadAuxFromDiskStrict("messages.yml", next);
            return prepareSnapshot(next, worlds, messages);
        } catch (IOException e) {
            throw new IllegalStateException(e.getMessage(), e);
        }
    }

    /** 使用显式 worlds.yml / messages.yml 构建快照，便于测试与磁盘重载复用。 */
    public Snapshot prepareSnapshot(FileConfiguration next, FileConfiguration worlds,
                                    FileConfiguration messageYaml) {
        if (next == null) throw new IllegalArgumentException("配置为空");
        FileConfiguration worldCfg = worlds == null ? new YamlConfiguration() : worlds;
        FileConfiguration messageCfg = messageYaml == null ? new YamlConfiguration() : messageYaml;
        Messages.Settings settings = buildMessageSettings(next);
        Map<String, String> templates = Collections.unmodifiableMap(
                new LinkedHashMap<>(Messages.flatten(messageCfg)));
        return new Snapshot(next, new NetworkSettingsLoader(plugin, next),
                new TeleportSettingsLoader(plugin, next, worldCfg), settings, templates);
    }

    /** 从磁盘读取 config.yml / worlds.yml / messages.yml 并构建快照；只应在异步线程调用。 */
    @SuppressWarnings("deprecation")
    public Snapshot loadSnapshotFromDisk() throws IOException {
        File dataFolder = plugin.getDataFolder();
        File file = dataFolder == null ? new File("config.yml") : new File(dataFolder, "config.yml");
        YamlConfiguration yaml = new YamlConfiguration();
        if (file.isFile()) {
            try {
                yaml.load(file);
            } catch (InvalidConfigurationException e) {
                throw new IOException("config.yml 格式无效：" + e.getMessage(), e);
            }
        } else if (file.exists()) {
            throw new IOException("config.yml 不是普通文件");
        } else {
            // 首次启动/测试桩没有落盘文件时退回当前内存配置快照。
            FileConfiguration fallback = plugin.getConfig();
            if (fallback == null) throw new IOException("config.yml 不存在");
            return prepareSnapshot(fallback);
        }
        return prepareSnapshot(yaml,
                loadAuxFromDiskStrict("worlds.yml", yaml),
                loadAuxFromDiskStrict("messages.yml", yaml));
    }

    /**
     * 区分“文件不存在”和“文件存在但无法解析”：不存在时首次可回退内置示例
     * （worlds.yml 优先保留旧版 config.yml 段）；存在但目录/权限/YAML 损坏时
     * 必须抛 IOException fail-closed，由 reload/启动流程保留上一份有效快照并告警，
     * 绝不把内置示例当成用户配置发布，也不自动改写/删除损坏文件。
     */
    private FileConfiguration loadAuxFromDiskStrict(String name, FileConfiguration mainCfg)
            throws IOException {
        File dataFolder = plugin.getDataFolder();
        File file = dataFolder == null ? new File(name) : new File(dataFolder, name);
        if (file.exists()) {
            if (!file.isFile()) throw new IOException(name + " 不是普通文件");
            return loadYamlFile(file, name);
        }
        // 没有 worlds.yml 且用户仍使用旧版 rtp.worlds / rtp.regions 时，只加载旧段，
        // 不混入内置示例世界，避免升级瞬间凭空多出一个 world 目标。
        if ("worlds.yml".equals(name) && hasLegacyWorldSections(mainCfg)) {
            return new YamlConfiguration();
        }
        return loadBundled(name);
    }

    private static boolean hasLegacyWorldSections(FileConfiguration cfg) {
        if (cfg == null) return false;
        ConfigurationSection worlds = cfg.getConfigurationSection("rtp.worlds");
        ConfigurationSection regions = cfg.getConfigurationSection("rtp.regions");
        return (worlds != null && !worlds.getKeys(false).isEmpty())
                || (regions != null && !regions.getKeys(false).isEmpty());
    }

    private FileConfiguration loadBundled(String name) {
        FileConfiguration out = new YamlConfiguration();
        try (InputStream stream = plugin.getResource(name)) {
            if (stream != null) {
                out.load(new InputStreamReader(stream, StandardCharsets.UTF_8));
                return out;
            }
        } catch (IOException | InvalidConfigurationException | RuntimeException ignored) {
            // 资源不可读时再尝试类加载器（单元测试没有插件实例资源）。
        }
        try (InputStream stream = XrConfig.class.getClassLoader().getResourceAsStream(name)) {
            if (stream != null) {
                out.load(new InputStreamReader(stream, StandardCharsets.UTF_8));
                return out;
            }
        } catch (IOException | InvalidConfigurationException ignored) {
            // 回退空配置；调用方仍可通过旧版 config.yml 段工作。
        }
        return out;
    }

    private static YamlConfiguration loadYamlFile(File file, String label) throws IOException {
        YamlConfiguration yaml = new YamlConfiguration();
        try {
            yaml.load(file);
        } catch (InvalidConfigurationException e) {
            throw new IOException(label + " 格式无效：" + e.getMessage(), e);
        }
        return yaml;
    }

    private Messages.Settings buildMessageSettings(FileConfiguration next) {
        String rawPosition = next.getString("messages.position", "actionbar");
        Messages.DisplayPosition position = Messages.parsePosition(rawPosition);
        if (rawPosition != null && !rawPosition.isBlank()) {
            String normalized = rawPosition.trim().toLowerCase(Locale.ROOT);
            if (!normalized.equals("chat") && !normalized.equals("actionbar")
                    && !normalized.equals("action-bar") && !normalized.equals("action_bar")
                    && !normalized.equals("title")) {
                plugin.getLogger().warning("messages.position 非法，已回退 actionbar：" + rawPosition);
            }
        }
        String prefix = next.getString("messages.prefix", "&b[XrWarp] &r");
        if (prefix == null) prefix = "&b[XrWarp] &r";
        int fadeIn = ConfigDurations.millis(plugin, next,
                "messages.title.fade-in-seconds", "messages.title.fade-in-ms",
                0.0, 0, 10_000, "messages.title.fade-in-seconds");
        int stay = ConfigDurations.millis(plugin, next,
                "messages.title.stay-seconds", "messages.title.stay-ms",
                1.5, 100, 60_000, "messages.title.stay-seconds");
        int fadeOut = ConfigDurations.millis(plugin, next,
                "messages.title.fade-out-seconds", "messages.title.fade-out-ms",
                0.3, 0, 10_000, "messages.title.fade-out-seconds");
        return new Messages.Settings(position, prefix, fadeIn, stay, fadeOut);
    }

    private static int clampInt(int value, int lo, int hi) {
        return Math.max(lo, Math.min(hi, value));
    }

    /** 主线程原子替换整个快照；并发读取不会看到“新 cfg + 旧加载器”的混合状态。 */
    public void applySnapshot(Snapshot next) {
        if (next == null) throw new IllegalArgumentException("配置快照为空");
        this.messageSettings = next.messages() == null ? Messages.Settings.defaults() : next.messages();
        this.messageTemplates = next.messageTemplates() == null ? Map.of() : next.messageTemplates();
        Messages.configure(this.messageSettings, this.messageTemplates);
        this.cfg = next.cfg();
        this.networkLoader = next.network();
        this.teleportLoader = next.teleport();
        List<String> warnings = new ArrayList<>();
        this.commandRateLimit = parseCommandRateLimit(next.cfg(), warnings);
        this.withdrawalQueryBooleanMeans = WithdrawalQueryConfig.parseBooleanMeans(next.cfg(), warnings);
        this.paidJournalWriteTimeoutMillis = PaidJournalConfig.parse(next.cfg(), warnings);
        for (String warning : warnings) plugin.getLogger().warning(warning);
        reloadEpoch.incrementAndGet();
    }

    public Messages.Settings messageSettings() {
        return messageSettings;
    }

    public Map<String, String> messageTemplates() {
        return messageTemplates;
    }

    /** 配置代次：每次原子替换递增，异步搜索提交前捕获、最终传送前比对。 */
    public long reloadEpoch() {
        return reloadEpoch.get();
    }
    public FileConfiguration raw() {
        return cfg;
    }

    // ---------- 模块开关 ----------

    public boolean module(String key) {
        return cfg.getBoolean("modules." + key, true);
    }

    public boolean joinEnabled() {
        return module("join");
    }

    public boolean rtpEnabled() {
        return module("rtp");
    }

    // ---------- 存储 / 网络 ----------

    public StorageSettings storage() {
        return networkLoader.storage();
    }

    /**
     * CMI / Multiverse 等第三方插件传送动画的开关与限制。
     *
     * <p>默认全部关闭：装完插件行为和以前完全一致，只有显式打开对应来源才会接管动画。
     * 视觉参数共用 {@code rtp.animation}，这里只管“谁的传送要播、什么情况下不播”。</p>
     */
    public IntegrationSettings integrations() {
        return networkLoader.integrations();
    }

    public CrossServerSettings crossServer() {
        return networkLoader.crossServer();
    }

    public RedisSettings redis() {
        return networkLoader.redis();
    }

    // ---------- 首次进服 ----------

    public JoinSettings join() {
        return teleportLoader.join();
    }

    // ---------- 搜索与安全 ----------

    public SearchSettings search() {
        return teleportLoader.search();
    }

    public boolean requireSolidGround() {
        return teleportLoader.requireSolidGround();
    }

    public Set<Material> forbiddenBlocks() {
        return teleportLoader.forbiddenBlocks();
    }

    /** 身体/头部不能占据的方块；与落脚方块规则分开，避免把“不能站”和“不能碰”混为一谈。 */
    public Set<Material> unsafeBodyBlocks() {
        return teleportLoader.unsafeBodyBlocks();
    }

    /** 各维度的有效高度边界；区域高度会再与这里求交集，防止下界选到基岩顶或末地选到虚空。 */
    public EnvironmentBounds environmentBounds() {
        return teleportLoader.environmentBounds();
    }

    public WgSettings worldGuard() {
        return teleportLoader.worldGuard();
    }

    // ---------- RTP ----------

    public RtpSettings rtp() {
        return teleportLoader.rtp();
    }

    /** 传送前等待时间与第三方时间接管配置。 */
    public TeleportDelaySettings teleportDelay() {
        return teleportLoader.teleportDelay();
    }

    /**
     * 解析某个 RTP 区域或目标世界实际生效的等待秒数：
     * worlds.yml 对应世界/区域 > 世界名匹配项 > config.yml 的 teleport-delay.default-seconds。
     */
    public int teleportDelaySeconds(String regionId, String worldName) {
        return teleportLoader.teleportDelaySeconds(regionId, worldName);
    }

    /**
     * 某世界/区域单次随机传送的实际费用，只取 worlds.yml 该世界自己的 rtp-cost：
     * 不写或写 0 表示免费，正数才收费；负数与非法值按 0（免费）并记录告警。
     * 配置重载后按新快照解析，不缓存旧价格。
     */
    public double rtpCost(String regionId, String worldName) {
        return teleportLoader.rtpCost(regionId, worldName);
    }

    /** 解析某世界的动画开关覆盖：null 表示跟随 rtp.animation.enabled。 */
    public Boolean animationOverride(String regionId, String worldName) {
        return teleportLoader.animationOverride(regionId, worldName);
    }

    /** 世界配置是否单独禁用了动画（true 表示明确关闭，会压过全局动画总闸）。 */
    public boolean animationDisabledForWorld(String regionId, String worldName) {
        return Boolean.FALSE.equals(animationOverride(regionId, worldName));
    }

    // ---------- RTP 传送动画 ----------

    /**
     * RTP 动画配置。动画只挂在随机传送的最终落点流程上，不参与首次进服和跨服。
     * 配置损坏时全部回退安全默认值，不让一个错误段阻止插件启动。
     */
    public RtpAnimationSettings rtpAnimation() {
        return teleportLoader.rtpAnimation();
    }

    // ---------- 预检点池 ----------

    public PoolSettings pool() {
        return teleportLoader.pool();
    }

    /**
     * 所有预检区域：固定 id "join" + RTP 区域。
     * join 区域始终由 join 段合成；RTP 不能占用 join id，也不能用同名 world 冒充。
     */
    public Map<String, RegionSpec> regions() {
        return teleportLoader.regions();
    }

    /** RTP 可使用的区域；永远不包含 join，避免 RTP 抽干首次进服库存。 */
    public Map<String, RegionSpec> rtpRegions() {
        return teleportLoader.rtpRegions();
    }

    /** 按世界首次进入的预检区域（独立于 RTP / join，不参与 /xrwarp rtp 目标解析）。 */
    public Map<String, RegionSpec> worldFirstEntryRegions() {
        return teleportLoader.worldFirstEntryRegions();
    }

    /** 按世界首次进入配置，按配置 id 索引；未配置时为空表。 */
    public Map<String, WorldFirstEntrySettings> worldFirstEntries() {
        return teleportLoader.worldFirstEntries();
    }

    /** 按实际世界名查找按世界首次进入配置（大小写不敏感）；未配置返回 null。 */
    public WorldFirstEntrySettings worldFirstEntry(String worldName) {
        return teleportLoader.worldFirstEntry(worldName);
    }

    /** 某个区域的群系规则；区域没有单独配置时返回空规则（全放行）。 */
    public BiomeRules biomeRules(String regionId) {
        return teleportLoader.biomeRules(regionId);
    }

    // ---------- 领地 / 经济 ----------

    public boolean requireProvider() {
        return teleportLoader.requireProvider();
    }
    public String currencyName() {
        return teleportLoader.currencyName();
    }
    /** 是否显式启用可选的提供者交易核验 SPI；默认关闭。 */
    public boolean withdrawalQueryEnabled() { return cfg.getBoolean("economy.withdrawal-query.enabled", false); }
    /** Boolean 语义声明：仅显式 charged 时解释 Boolean，默认/非法值 unknown（按 UNKNOWN 保留未决）。 */
    public String withdrawalQueryBooleanMeans() { return withdrawalQueryBooleanMeans; }
    public boolean withdrawalQueryBooleanMeansCharged() { return "charged".equals(withdrawalQueryBooleanMeans); }
    /** 收费 RTP WAL 单次追加/压缩/刷盘硬超时（毫秒）；配置值 1~120 秒，默认 5 秒。 */
    public long paidJournalWriteTimeoutMillis() { return paidJournalWriteTimeoutMillis; }
    /** 玩家 /xrwarp 命令限速设置；越界或非法配置在装载快照时被拒绝并回退默认值。 */
    public CommandRateLimitSettings commandRateLimit() { return commandRateLimit; }
    public record CommandRateLimitSettings(int maxPerWindow, long windowMillis) {
        public static final int MIN_PER_WINDOW = 1;
        public static final int MAX_PER_WINDOW = 1000;
        public static final double MIN_WINDOW_SECONDS = 0.1;
        public static final double MAX_WINDOW_SECONDS = 3600.0;
        public static final int DEFAULT_PER_WINDOW = 10;
        public static final double DEFAULT_WINDOW_SECONDS = 10.0;

        public static CommandRateLimitSettings defaults() {
            return new CommandRateLimitSettings(DEFAULT_PER_WINDOW,
                    Math.round(DEFAULT_WINDOW_SECONDS * 1000.0));
        }
    }

    /**
     * 严格解析并校验 commands.max-per-window / commands.window-seconds；越界或类型非法时
     * 拒绝该值并回退默认值，同时记录告警，避免非法配置放宽或锁死命令入口。
     */
    static CommandRateLimitSettings parseCommandRateLimit(FileConfiguration source,
                                                           List<String> warnings) {
        int maxPerWindow = CommandRateLimitSettings.DEFAULT_PER_WINDOW;
        long windowMillis = Math.round(CommandRateLimitSettings.DEFAULT_WINDOW_SECONDS * 1000.0);
        if (source != null && source.isSet("commands.max-per-window")) {
            Object raw = source.get("commands.max-per-window");
            if (raw instanceof Number number
                    && Double.isFinite(number.doubleValue())
                    && Math.rint(number.doubleValue()) == number.doubleValue()
                    && number.doubleValue() >= CommandRateLimitSettings.MIN_PER_WINDOW
                    && number.doubleValue() <= CommandRateLimitSettings.MAX_PER_WINDOW) {
                maxPerWindow = number.intValue();
            } else {
                warnings.add("commands.max-per-window 非法或越界（允许 "
                        + CommandRateLimitSettings.MIN_PER_WINDOW + ".."
                        + CommandRateLimitSettings.MAX_PER_WINDOW + "），已拒绝并回退默认值 "
                        + CommandRateLimitSettings.DEFAULT_PER_WINDOW);
            }
        }
        if (source != null && source.isSet("commands.window-seconds")) {
            Object raw = source.get("commands.window-seconds");
            if (raw instanceof Number number
                    && Double.isFinite(number.doubleValue())
                    && number.doubleValue() >= CommandRateLimitSettings.MIN_WINDOW_SECONDS
                    && number.doubleValue() <= CommandRateLimitSettings.MAX_WINDOW_SECONDS) {
                long parsed = Math.round(number.doubleValue() * 1000.0);
                if (parsed >= 100L && parsed <= 3_600_000L) {
                    windowMillis = parsed;
                } else {
                    warnings.add("commands.window-seconds 换算毫秒后越界，已拒绝并回退默认值 "
                            + CommandRateLimitSettings.DEFAULT_WINDOW_SECONDS);
                }
            } else {
                warnings.add("commands.window-seconds 非法或越界（允许 "
                        + CommandRateLimitSettings.MIN_WINDOW_SECONDS + ".."
                        + CommandRateLimitSettings.MAX_WINDOW_SECONDS + "），已拒绝并回退默认值 "
                        + CommandRateLimitSettings.DEFAULT_WINDOW_SECONDS);
            }
        }
        return new CommandRateLimitSettings(maxPerWindow, windowMillis);
    }

    // ---------- 内嵌设置类型 ----------

    public record SearchSettings(int maxCandidates, int maxConcurrent, int maxChunkLoads,
                                 int probeParallelism, int timeoutSeconds, int queueSize,
                                 int borderMargin, int minY, int maxY, int headroom,
                                 int columnsPerChunk, int maxGlobalChunkLoads,
                                 double pressureLowTps, double pressureHighMspt) {
    }

    public record WgSettings(String mode, Set<String> allowRegions, Set<String> blockedRegions) {
    }

    public record PoolSettings(boolean enabled, int targetSize, int batchSize, int maxInFlight,
                               int refillIntervalTicks, int acquireTimeoutMs, int spotTtlSeconds,
                               int spacingBlocks, int spacingWindowSeconds, int badTtlSeconds,
                               int maxConcurrentLoads, int badFailureThreshold,
                               boolean demandOnly, int demandWindowSeconds,
                               int failureBackoffSeconds) {
    }

    /** 某维度的默认有效高度；区域显式 min-y/max-y 会再与其求交集。 */
    public record EnvironmentBounds(int netherMinY, int netherMaxY, int endMinY, int endMaxY) {
    }

    /** 冷却修正方式：ADD 加减秒数，MULTIPLY 按倍率缩放，SET 直接覆盖。 */
    public enum CooldownMode { ADD, MULTIPLY, SET }

    /**
     * 单条按权限生效的冷却修正。加载时已按 priority 升序排好；同优先级保持配置顺序。
     * value 的含义随 mode 变化：ADD 为秒数，MULTIPLY 为倍率，SET 为秒数。
     */
    public record CooldownModifier(String permission, CooldownMode mode, double value, int priority) {
    }

    /**
     * 全服首次进服设置。{@code region} 是真正参与选点与预检的区域定义，
     * 支持 circle / square / rectangle / polygon 四种形状；其余字段是从区域
     * 与全局设置投影出的兼容访问器，旧调用方无需改动。
     */
    public record JoinSettings(String world, int centerX, int centerZ, int minDistance,
                               int maxDistance, int minY, int maxY, int prepareTimeoutMs,
                               boolean setRespawn, boolean sendMessage, int poolSize,
                               RegionSpec region) {

        public JoinSettings {
            if (region == null) throw new IllegalArgumentException("join region 不能为空");
        }

        /** 旧签名兼容：未提供区域时按旧版圆形语义生成区域。 */
        public JoinSettings(String world, int centerX, int centerZ, int minDistance,
                            int maxDistance, int minY, int maxY, int prepareTimeoutMs,
                            boolean setRespawn, boolean sendMessage, int poolSize) {
            this(world, centerX, centerZ, minDistance, maxDistance, minY, maxY,
                    prepareTimeoutMs, setRespawn, sendMessage, poolSize,
                    RegionSpec.builder("join", world)
                            .shape(RegionSpec.Shape.CIRCLE)
                            .spread(RegionSpec.Spread.UNIFORM)
                            .center(centerX, centerZ)
                            .radius(minDistance, maxDistance)
                            .pool(poolSize, 1, 1)
                            .height(minY, maxY)
                            .build());
        }

        public RegionSpec.Shape shape() {
            return region.shape();
        }
    }

    public record RtpWorld(String worldName, int centerX, int centerZ, int minDistance,
                           int maxDistance, boolean enabled, int teleportDelaySeconds,
                           Boolean animationEnabled) {
        /** 旧签名兼容：未写等待时间（继承全局），动画跟随全局。 */
        public RtpWorld(String worldName, int centerX, int centerZ, int minDistance,
                        int maxDistance, boolean enabled) {
            this(worldName, centerX, centerZ, minDistance, maxDistance, enabled, -1, null);
        }
    }

    /** 按世界首次进入：每个世界独立配置，每名玩家进入该世界只触发一次。 */
    public record WorldFirstEntrySettings(String id, String regionId, String worldName,
                                          RegionSpec region, boolean sendMessage, int timeoutMs) {
    }

    /** 第三方插件传送的“时间接管”开关；与动画接管 integrations 完全独立。 */
    public record TimingTakeoverSettings(boolean cmiEnabled, boolean cmiCommands, boolean cmiPortals,
                                         boolean multiverseEnabled, boolean multiverseCommands,
                                         boolean multiversePortals, boolean otherEnabled) {
        public boolean anyEnabled() {
            return (cmiEnabled && (cmiCommands || cmiPortals))
                    || (multiverseEnabled && (multiverseCommands || multiversePortals))
                    || otherEnabled;
        }
    }

    public record TeleportDelaySettings(int defaultSeconds, boolean cancelOnMove,
                                        boolean cancelOnDamage, TimingTakeoverSettings takeover,
                                        int commandWindowMs, int cooldownSeconds) {
        /** 旧签名兼容：未配置时使用 3 秒默认间隔。 */
        public TeleportDelaySettings(int defaultSeconds, boolean cancelOnMove,
                                     boolean cancelOnDamage, TimingTakeoverSettings takeover,
                                     int commandWindowMs) {
            this(defaultSeconds, cancelOnMove, cancelOnDamage, takeover, commandWindowMs, 3);
        }
    }

    public record RtpSettings(String defaultWorld, int cooldownSeconds, double cost,
                              int combatTagSeconds, Map<String, RtpWorld> worlds,
                              List<CooldownModifier> cooldownModifiers) {
        /**
         * 兼容旧 API 的全局费用字段：2.3.3 起不存在全局扣费，该值恒为 0。
         * 请使用 {@link XrConfig#rtpCost(String, String)} 读取目标世界自己的费用。
         */
        public double cost() {
            return cost;
        }
        public RtpWorld world(String name) {
            return name == null ? null : worlds.get(name.toLowerCase(Locale.ROOT));
        }

        /**
         * 计算玩家本次实际冷却秒数。先应用基础冷却，再按 priority 升序依次叠加命中的修正；
         * 结果限制在 0..86400 秒，非法值回退到 0，避免负数冷却变成立即传送或整型溢出。
         */
        public int effectiveCooldown(java.util.function.Predicate<String> permissions) {
            double seconds = cooldownSeconds;
            if (cooldownModifiers != null && permissions != null) {
                for (CooldownModifier modifier : cooldownModifiers) {
                    if (modifier == null || modifier.permission() == null
                            || modifier.permission().isBlank()
                            || !permissions.test(modifier.permission())) {
                        continue;
                    }
                    double value = modifier.value();
                    if (!Double.isFinite(value) || modifier.mode() == null) continue;
                    switch (modifier.mode()) {
                        case ADD -> seconds += value;
                        case MULTIPLY -> seconds *= value;
                        case SET -> seconds = value;
                        default -> {
                        }
                    }
                    if (!Double.isFinite(seconds)) seconds = 0;
                }
            }
            if (!Double.isFinite(seconds) || seconds <= 0) return 0;
            return (int) Math.min(86_400L, Math.round(seconds));
        }
    }

    /**
     * RTP 传送动画配置。
     *
     * <p>cameraMode=AUTO 时同世界优先用 PacketEvents 包相机（装了才用），其次真实相机实体，
     * 失败自动退回玩家视角；跨世界只能用玩家视角，因为客户端切换世界时不能继续引用旧世界实体。</p>
     */
    public record RtpAnimationSettings(boolean enabled, boolean sameWorldOnly,
                                       int segments, int segmentHeight,
                                       int segmentDurationMs, int descentDurationMs,
                                       int topHoldMs, int farApexHoldMs,
                                       ApexWaitMode apexWaitMode,
                                       int preloadChunkRadius,
                                       Easing easing, boolean lockView,
                                       boolean lockMovement, CameraMode cameraMode,
                                       double viewPitch, boolean sound,
                                       boolean particles,
                                       boolean takeoffLookEnabled, double takeoffLookPitch,
                                       int takeoffLookMs) {

        public enum Easing {
            LINEAR, SMOOTHSTEP, EASE_IN_OUT
        }

        /** 顶点等待策略。 */
        public enum ApexWaitMode {
            /** 最短停留后，一旦客户端 5×5 就绪就下降；far-apex-hold-ms 只作为上限。 */
            CONDITION,
            /** 旧行为：先固定等满 top/far，再检查客户端就绪。 */
            FIXED
        }

        public enum CameraMode {
            /** 装了 PacketEvents 优先包相机，否则真实相机，再否则玩家视角。 */
            AUTO,
            /** 只允许服务端真实相机实体；目标区块未加载时放弃动画。 */
            ENTITY,
            /** 只用玩家本体视角。 */
            PLAYER,
            /** 优先 PacketEvents 客户端假相机；没装或不可用时退回玩家视角。 */
            PACKET
        }

        public int segmentTicks() {
            return Math.max(1, (segmentDurationMs + 49) / 50);
        }

        public int topHoldTicks() {
            return topHoldMs <= 0 ? 0 : Math.max(1, (topHoldMs + 49) / 50);
        }

        /** 超远距离、目标区块原本未加载时的额外顶点停留 tick 数。 */
        public int farApexHoldTicks() {
            return farApexHoldMs <= 0 ? 0 : Math.max(1, (farApexHoldMs + 49) / 50);
        }

        /** 预加载半径对应的总区块数，便于状态/测试核对。 */
        public int preloadAreaChunks() {
            int side = 2 * preloadChunkRadius + 1;
            return side * side;
        }

        /** 下降段 tick 数；直接垂直下降，不再包含空中平移段。 */
        public int descentTicks() {
            return Math.max(1, (descentDurationMs + 49) / 50);
        }

        /** 起飞下压与升空同步进行时占用的 tick 数；0 表示关闭下压、保持 view-pitch。 */
        public int takeoffLookTicks() {
            if (!takeoffLookEnabled || takeoffLookMs <= 0) return 0;
            return Math.max(1, (takeoffLookMs + 49) / 50);
        }

        /** 完整动画 tick 数：上升 + 下降 + 顶点停留（起飞下压包含在上升内）。 */
        public int totalTicks() {
            long total = (long) Math.max(1, segments) * segmentTicks()
                    + descentTicks() + topHoldTicks();
            return clampTicks(total);
        }

        /**
         * 单次动画的理论最坏 tick 数：预加载 + 完整动画 + 顶点最短停留 + 客户端区块就绪门 + 余量。
         *
         * <p>目标区块未加载时顶点至少停留 minUnloadedTicks；CONDITION 模式下超远距离
         * 以 far-apex-hold-ms 为等待上限，FIXED 模式下再叠加客户端就绪门（最多 260 tick）。
         * TeleportService 的 watchdog 必须覆盖这个总和，避免等待客户端加载时被误判为卡死。</p>
         */
        public int worstCaseTicks(int preloadTicks, int clientWaitTicks, int marginTicks) {
            long total = Math.max(0, preloadTicks)
                    + (long) Math.max(1, segments) * segmentTicks()
                    + descentTicks()
                    + Math.max(1, Math.max(topHoldTicks(), farApexHoldTicks()))
                    + Math.max(0, clientWaitTicks)
                    + Math.max(0, marginTicks);
            return clampTicks(total);
        }

        private static int clampTicks(long total) {
            return (int) Math.min(Integer.MAX_VALUE, Math.max(1L, total));
        }
    }

    public record StorageSettings(String type, String tablePrefix, String h2File,
                                  boolean h2AutoServer, String host, int port,
                                  String database, String username, String password,
                                  boolean useSsl, String serverTimezone,
                                  int maxPoolSize, int minIdle, int connectionTimeoutMs) {
    }

    /**
     * 第三方传送动画配置。commands / portals 分别控制命令传送与传送门（没有命令窗口的传送）。
     */
    public record IntegrationSettings(boolean cmiEnabled, boolean cmiCommands, boolean cmiPortals,
                                      boolean multiverseEnabled, boolean multiverseCommands,
                                      boolean multiversePortals, boolean otherEnabled,
                                      int minDistance, int maxDistance, int cooldownSeconds,
                                      boolean ignoreCombat, boolean crossWorldArrival,
                                      int commandWindowMs) {
        /** 任何一个“有效”来源打开时，监听器才有必要工作；总闸开但分闸全关不算。 */
        public boolean anyEnabled() {
            return (cmiEnabled && (cmiCommands || cmiPortals))
                    || (multiverseEnabled && (multiverseCommands || multiversePortals))
                    || otherEnabled;
        }
    }

    public record CrossServerSettings(boolean enabled, String serverId, String proxyChannel,
                                      Set<String> allowedServers, int cooldownSeconds,
                                      int requestTimeoutMs, int heartbeatSeconds) {
    }

    public record RedisSettings(boolean enabled, String host, int port, String password,
                                int database, int timeoutMs, String channel,
                                String sharedSecret, boolean useSsl, String username) {
        /** 兼容旧调用方（不启用 TLS、无 ACL 用户名）。 */
        public RedisSettings(boolean enabled, String host, int port, String password,
                             int database, int timeoutMs, String channel, String sharedSecret) {
            this(enabled, host, port, password, database, timeoutMs, channel, sharedSecret,
                    false, "");
        }
    }
}
