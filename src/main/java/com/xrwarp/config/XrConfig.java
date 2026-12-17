package com.xrwarp.config;

import com.xrwarp.random.BiomeRules;
import com.xrwarp.random.RegionSpec;
import org.bukkit.Material;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.Plugin;

import java.io.File;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicLong;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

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

    /** 已构建但尚未发布的完整配置快照；可在异步线程准备，主线程只做原子替换。 */
    public record Snapshot(FileConfiguration cfg, NetworkSettingsLoader network,
                           TeleportSettingsLoader teleport) {
    }

    public XrConfig(Plugin plugin) {
        this.plugin = plugin;
        reload();
    }

    public void reload() {
        plugin.reloadConfig();
        FileConfiguration next = plugin.getConfig();
        applySnapshot(prepareSnapshot(next));
    }

    /** 在任意线程构建不可变配置快照；不修改当前生效配置。 */
    public Snapshot prepareSnapshot(FileConfiguration next) {
        if (next == null) throw new IllegalArgumentException("配置为空");
        return new Snapshot(next, new NetworkSettingsLoader(plugin, next),
                new TeleportSettingsLoader(plugin, next));
    }

    /** 从磁盘读取 config.yml 并构建快照；只应在异步线程调用。 */
    @SuppressWarnings("deprecation")
    public Snapshot loadSnapshotFromDisk() throws IOException {
        File file = new File(plugin.getDataFolder(), "config.yml");
        YamlConfiguration yaml = new YamlConfiguration();
        if (file.isFile()) {
            try {
                yaml.load(file);
            } catch (org.bukkit.configuration.InvalidConfigurationException e) {
                throw new IOException("config.yml 格式无效：" + e.getMessage(), e);
            }
        } else {
            // 首次启动/测试桩没有落盘文件时退回当前内存配置快照。
            FileConfiguration current = plugin.getConfig();
            return prepareSnapshot(current);
        }
        return prepareSnapshot(yaml);
    }

    /** 主线程原子替换整个快照；并发读取不会看到“新 cfg + 旧加载器”的混合状态。 */
    public void applySnapshot(Snapshot next) {
        if (next == null) throw new IllegalArgumentException("配置快照为空");
        this.cfg = next.cfg();
        this.networkLoader = next.network();
        this.teleportLoader = next.teleport();
        reloadEpoch.incrementAndGet();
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

    public record JoinSettings(String world, int centerX, int centerZ, int minDistance,
                               int maxDistance, int minY, int maxY, int prepareTimeoutMs,
                               boolean setRespawn, boolean sendMessage, int poolSize) {
    }

    public record RtpWorld(String worldName, int centerX, int centerZ, int minDistance,
                           int maxDistance, boolean enabled) {
    }

    public record RtpSettings(String defaultWorld, int cooldownSeconds, double cost,
                              int combatTagSeconds, Map<String, RtpWorld> worlds,
                              List<CooldownModifier> cooldownModifiers) {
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
                                String sharedSecret) {
    }
}
