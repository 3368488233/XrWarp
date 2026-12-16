package com.xrwarp.config;

import org.bukkit.Material;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.plugin.Plugin;
import com.xrwarp.random.RegionSpec;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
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
 */
public final class XrConfig {

    private final Plugin plugin;
    private volatile FileConfiguration cfg;
    private volatile PoolSettings poolCache;
    private volatile SearchSettings searchCache;
    private volatile JoinSettings joinCache;
    private volatile RtpSettings rtpCache;
    private volatile RtpAnimationSettings rtpAnimationCache;
    private volatile WgSettings wgCache;
    private volatile Set<Material> forbiddenCache;
    private volatile Boolean solidGroundCache;
    private volatile Map<String, RegionSpec> regionCache;
    private volatile Map<String, RegionSpec> rtpRegionCache;
    private volatile StorageSettings storageCache;
    private volatile IntegrationSettings integrationCache;
    private volatile CrossServerSettings crossServerCache;
    private volatile RedisSettings redisCache;
    private final Map<String, com.xrwarp.random.BiomeRules> biomeRuleCache =
            new java.util.concurrent.ConcurrentHashMap<>();

    public XrConfig(Plugin plugin) {
        this.plugin = plugin;
        reload();
    }

    public void reload() {
        plugin.reloadConfig();
        this.cfg = plugin.getConfig();
        this.poolCache = null;
        this.searchCache = null;
        this.joinCache = null;
        this.rtpCache = null;
        this.rtpAnimationCache = null;
        this.wgCache = null;
        this.forbiddenCache = null;
        this.solidGroundCache = null;
        this.regionCache = null;
        this.rtpRegionCache = null;
        this.storageCache = null;
        this.integrationCache = null;
        this.crossServerCache = null;
        this.redisCache = null;
        this.biomeRuleCache.clear();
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
        StorageSettings cached = storageCache;
        if (cached != null) return cached;
        String type = cfg.getString("storage.type", "h2");
        if (type == null || type.isBlank()) type = "h2";
        type = type.trim().toLowerCase(Locale.ROOT);
        if (!"h2".equals(type) && !"mysql".equals(type) && !"mariadb".equals(type)) {
            plugin.getLogger().warning("storage.type 非法，已回退 h2：" + type);
            type = "h2";
        }
        int maxPool = clamp(cfg.getInt("storage.pool.maximum-size", 6), 1, 32);
        int minIdle = clamp(cfg.getInt("storage.pool.minimum-idle", 1), 0, maxPool);
        String timezone = sqlTimezone(cfg.getString("storage.sql.server-timezone", "UTC"));
        StorageSettings built = new StorageSettings(
                type,
                cfg.getString("storage.table-prefix", "xrwarp_"),
                cfg.getString("storage.h2.file", "data/xrwarp"),
                cfg.getBoolean("storage.h2.auto-server", true),
                cfg.getString("storage.sql.host", "127.0.0.1"),
                clamp(cfg.getInt("storage.sql.port", 3306), 1, 65535),
                cfg.getString("storage.sql.database", "minecraft"),
                cfg.getString("storage.sql.username", "root"),
                cfg.getString("storage.sql.password", ""),
                cfg.getBoolean("storage.sql.use-ssl", false),
                timezone,
                maxPool,
                minIdle,
                clamp(cfg.getInt("storage.pool.connection-timeout-ms", 5000), 500, 60_000)
        );
        storageCache = built;
        return built;
    }

    /**
     * 校验 JDBC 的 serverTimezone。
     *
     * <p>这个值会原样拼进连接串，因此只允许 IANA 时区名和 GMT±N 这类安全字符；
     * 以前用 URLEncoder 兜底，结果 {@code Asia/Shanghai} 被写成 {@code Asia%2FShanghai}，
     * 驱动解析不到就当 UTC 用，跨服审计时间会整体偏移。这里改成白名单校验：
     * 合法值原样保留，非法值回退 UTC 并给出一次警告。</p>
     */
    private String sqlTimezone(String raw) {
        if (raw == null) return "UTC";
        String value = raw.trim();
        if (value.isEmpty()) return "UTC";
        if (value.length() > 64 || !value.matches("[A-Za-z0-9_+\\-/:]+")) {
            plugin.getLogger().warning("storage.sql.server-timezone 非法，已回退 UTC：" + value);
            return "UTC";
        }
        return value;
    }

    /**
     * CMI / Multiverse 等第三方插件传送动画的开关与限制。
     *
     * <p>默认全部关闭：装完插件行为和以前完全一致，只有显式打开对应来源才会接管动画。
     * 视觉参数共用 {@code rtp.animation}，这里只管“谁的传送要播、什么情况下不播”。</p>
     */
    public IntegrationSettings integrations() {
        IntegrationSettings cached = integrationCache;
        if (cached != null) return cached;
        String crossWorld = trim(cfg.getString("integrations.cross-world", "arrival"))
                .toLowerCase(Locale.ROOT);
        boolean arrival;
        if ("skip".equals(crossWorld)) {
            arrival = false;
        } else if ("arrival".equals(crossWorld)) {
            arrival = true;
        } else {
            plugin.getLogger().warning("integrations.cross-world 非法，已回退 arrival：" + crossWorld);
            arrival = true;
        }
        IntegrationSettings built = new IntegrationSettings(
                cfg.getBoolean("integrations.cmi.enabled", false),
                cfg.getBoolean("integrations.cmi.commands", true),
                cfg.getBoolean("integrations.cmi.portals", true),
                cfg.getBoolean("integrations.multiverse.enabled", false),
                cfg.getBoolean("integrations.multiverse.commands", true),
                cfg.getBoolean("integrations.multiverse.portals", true),
                cfg.getBoolean("integrations.other.enabled", false),
                clamp(cfg.getInt("integrations.min-distance", 24), 0, 100_000),
                clamp(cfg.getInt("integrations.max-distance", 0), 0, 30_000_000),
                clamp(cfg.getInt("integrations.cooldown-seconds", 3), 0, 600),
                cfg.getBoolean("integrations.ignore-combat", true),
                arrival,
                clamp(cfg.getInt("integrations.command-window-ms", 3000), 200, 10_000)
        );
        integrationCache = built;
        return built;
    }

    public CrossServerSettings crossServer() {
        CrossServerSettings cached = crossServerCache;
        if (cached != null) return cached;
        String serverId = trim(cfg.getString("cross-server.server-id", "server-1"));
        if (serverId.isEmpty()) serverId = "server-1";
        Set<String> allowed = new LinkedHashSet<>();
        for (String value : cfg.getStringList("cross-server.allowed-servers")) {
            if (value == null) continue;
            String id = value.trim();
            if (!id.isEmpty()) allowed.add(id);
        }
        CrossServerSettings built = new CrossServerSettings(
                cfg.getBoolean("cross-server.enabled", false),
                serverId,
                trim(cfg.getString("cross-server.proxy-channel", "BungeeCord")),
                java.util.Collections.unmodifiableSet(allowed),
                clamp(cfg.getInt("cross-server.request-cooldown-seconds", 5), 0, 3600),
                clamp(cfg.getInt("cross-server.request-timeout-ms", 5000), 1000, 60_000),
                clamp(cfg.getInt("cross-server.heartbeat-seconds", 15), 5, 300)
        );
        crossServerCache = built;
        return built;
    }

    public RedisSettings redis() {
        RedisSettings cached = redisCache;
        if (cached != null) return cached;
        RedisSettings built = new RedisSettings(
                cfg.getBoolean("redis.enabled", false),
                trim(cfg.getString("redis.host", "127.0.0.1")),
                clamp(cfg.getInt("redis.port", 6379), 1, 65535),
                cfg.getString("redis.password", ""),
                clamp(cfg.getInt("redis.database", 0), 0, 15),
                clamp(cfg.getInt("redis.timeout-ms", 3000), 500, 30_000),
                trim(cfg.getString("redis.channel", "xrwarp:network")),
                trim(cfg.getString("redis.shared-secret", ""))
        );
        redisCache = built;
        return built;
    }

    // ---------- 首次进服 ----------

    public JoinSettings join() {
        JoinSettings cached = joinCache;
        if (cached != null) return cached;
        SearchSettings search = search();
        String world = trimWorld(cfg.getString("join.world", "world"));
        if (world.isEmpty()) world = "world";
        int minDistance = clamp(cfg.getInt("join.min-distance", 1000), 0, 30_000_000);
        int maxDistance = clamp(cfg.getInt("join.max-distance", 7000), 0, 30_000_000);
        if (maxDistance <= minDistance) {
            maxDistance = minDistance == 30_000_000 ? 30_000_000 : minDistance + 1;
        }
        int minY = clamp(cfg.getInt("join.min-y", search.minY()), -4096, 4096);
        int maxY = clamp(cfg.getInt("join.max-y", search.maxY()), -4096, 4097);
        if (maxY <= minY) maxY = minY == 4097 ? 4097 : minY + 1;
        JoinSettings built = new JoinSettings(
                world,
                clamp(cfg.getInt("join.center-x", 0), -30_000_000, 30_000_000),
                clamp(cfg.getInt("join.center-z", 0), -30_000_000, 30_000_000),
                minDistance,
                maxDistance,
                minY,
                maxY,
                clamp(cfg.getInt("join.prepare-timeout-ms", 5000), 0, 15_000),
                cfg.getBoolean("join.set-respawn", true),
                cfg.getBoolean("join.send-message", true),
                clamp(cfg.getInt("join.pool-size", 8), 1, 128)
        );
        joinCache = built;
        return built;
    }

    // ---------- 搜索与安全 ----------

    public SearchSettings search() {
        SearchSettings cached = searchCache;
        if (cached != null) return cached;
        int minY = clamp(cfg.getInt("search.min-y", 30), -4096, 4096);
        int maxY = clamp(cfg.getInt("search.max-y", 200), -4096, 4097);
        if (maxY <= minY) maxY = minY == 4097 ? 4097 : minY + 1;
        SearchSettings built = new SearchSettings(
                clamp(cfg.getInt("search.max-candidates", 20), 1, 512),
                clamp(cfg.getInt("search.max-concurrent-searches", 4), 1, 64),
                clamp(cfg.getInt("search.max-chunk-loads", 32), 1, 256),
                clamp(cfg.getInt("search.probe-parallelism", 4), 1, 8),
                clamp(cfg.getInt("search.search-timeout-seconds", 60), 1, 300),
                clamp(cfg.getInt("search.queue-size", 32), 1, 1024),
                clamp(cfg.getInt("search.border-margin", 100), 0, 1_000_000),
                minY,
                maxY,
                clamp(cfg.getInt("search.headroom", 2), 0, 64)
        );
        searchCache = built;
        return built;
    }

    public boolean requireSolidGround() {
        Boolean cached = solidGroundCache;
        if (cached != null) return cached;
        boolean value = cfg.getBoolean("safety.require-solid-ground", true);
        solidGroundCache = value;
        return value;
    }

    public Set<Material> forbiddenBlocks() {
        Set<Material> cached = forbiddenCache;
        if (cached != null) return cached;
        Set<Material> out = new LinkedHashSet<>();
        List<String> raw = cfg.getStringList("safety.forbidden-blocks");
        if (!cfg.contains("safety.forbidden-blocks")) {
            raw = List.of("WATER", "LAVA", "FIRE", "SOUL_FIRE", "MAGMA_BLOCK",
                    "CACTUS", "COBWEB", "POWDER_SNOW");
        }
        for (String name : raw) {
            if (name == null) continue;
            try {
                out.add(Material.valueOf(name.trim().toUpperCase(Locale.ROOT)));
            } catch (IllegalArgumentException ignored) {
                // 未知方块名跳过，不阻断启动
            }
        }
        Set<Material> built = Set.copyOf(out);
        forbiddenCache = built;
        return built;
    }

    public WgSettings worldGuard() {
        WgSettings cached = wgCache;
        if (cached != null) return cached;
        String mode = cfg.getString("worldguard.mode", "block-all");
        if (mode == null || mode.isBlank()) {
            mode = "block-all";
        } else if (!"allow-all".equalsIgnoreCase(mode) && !"block-all".equalsIgnoreCase(mode)) {
            // 手工改坏配置时按最严格模式处理，避免误把危险区域放行
            mode = "block-all";
            plugin.getLogger().warning("worldguard.mode 非法，已按 block-all 处理");
        }
        WgSettings built = new WgSettings(
                mode,
                stringSet("worldguard.allow-regions"),
                stringSet("worldguard.blocked-regions")
        );
        wgCache = built;
        return built;
    }

    // ---------- RTP ----------

    public RtpSettings rtp() {
        RtpSettings cached = rtpCache;
        if (cached != null) return cached;
        Map<String, RtpWorld> worlds = new LinkedHashMap<>();
        ConfigurationSection section = cfg.getConfigurationSection("rtp.worlds");
        if (section != null) {
            for (String name : section.getKeys(false)) {
                ConfigurationSection worldSection = section.getConfigurationSection(name);
                if (worldSection == null) continue;
                int min = clamp(worldSection.getInt("min-distance", 1000), 0, 30_000_000);
                int max = clamp(worldSection.getInt("max-distance", 7000), 0, 30_000_000);
                if (max <= min) max = min == 30_000_000 ? 30_000_000 : min + 1;
                String actualWorld = trimWorld(worldSection.getString("world", name));
                if (actualWorld.isEmpty()) actualWorld = name;
                worlds.put(name.toLowerCase(Locale.ROOT), new RtpWorld(
                        actualWorld,
                        clamp(worldSection.getInt("center-x", 0), -30_000_000, 30_000_000),
                        clamp(worldSection.getInt("center-z", 0), -30_000_000, 30_000_000),
                        min, max,
                        worldSection.getBoolean("enabled", true)
                ));
            }
        }
        double cost = cfg.getDouble("rtp.cost", 0);
        if (!Double.isFinite(cost) || cost < 0) cost = 0;
        String defaultWorld = trimWorld(cfg.getString("rtp.default-world", ""));
        RtpSettings built = new RtpSettings(
                defaultWorld.toLowerCase(Locale.ROOT),
                clamp(cfg.getInt("rtp.cooldown-seconds", 30), 0, 86_400),
                cost,
                clamp(cfg.getInt("rtp.combat-tag-seconds", 15), 0, 3600),
                java.util.Collections.unmodifiableMap(worlds)
        );
        rtpCache = built;
        return built;
    }

    // ---------- RTP 传送动画 ----------

    /**
     * RTP 动画配置。动画只挂在随机传送的最终落点流程上，不参与首次进服和跨服。
     * 配置损坏时全部回退安全默认值，不让一个错误段阻止插件启动。
     */
    public RtpAnimationSettings rtpAnimation() {
        RtpAnimationSettings cached = rtpAnimationCache;
        if (cached != null) return cached;
        int segments = clamp(cfg.getInt("rtp.animation.segments", 3), 1, 12);
        int segmentHeight = clamp(cfg.getInt("rtp.animation.segment-height", 20), 1, 256);
        int segmentDuration = clamp(cfg.getInt("rtp.animation.segment-duration-ms", 800),
                100, 10_000);
        // 下降段独立时长：升空和下降高度相同，默认时长也保持一致（各 2400ms），
        // 同一缓动曲线下两者的平均速度与峰值速度完全一致，不会出现“起飞快、下降慢”。
        // 3×800ms + 2400ms + 顶点 100ms 仍是 98 tick（4.9 秒），实机约 6 秒。
        int descentDuration = clamp(cfg.getInt("rtp.animation.descent-duration-ms", 2400),
                100, 15_000);
        // 兼容旧版默认配置：旧默认升空 3×600ms=1800ms、下降 3000ms（更早的配置
        // 甚至没有 descent-duration-ms 键，靠缺省回退 3000ms），升降速度相差 1.67 倍。
        // 若读取到的仍是这套旧默认值，自动迁移成等速的 800/2400；管理员主动改过
        // 任一值则原样保留，不覆盖自定义配置。
        boolean legacyDescentKeyMissing = !cfg.contains("rtp.animation.descent-duration-ms", true);
        if (segments == 3 && segmentDuration == 600
                && (legacyDescentKeyMissing || descentDuration == 3000)) {
            segmentDuration = 800;
            descentDuration = 2400;
        }
        int topHold = clamp(cfg.getInt("rtp.animation.top-hold-ms", 100), 0, 10_000);
        // 超远距离且目标区块原本未加载时，服务端把区块发给客户端后，客户端仍要
        // 用一段时间构建网格；只等“已发送”会在客户端加载画面上直接播完下降。
        // 这段停留单独配置，避免为了远距离把普通近距离 RTP 也拖长。
        int farApexHold = clamp(cfg.getInt("rtp.animation.far-apex-hold-ms", 1_500),
                0, 30_000);
        // CONDITION：顶点只等“最短停留 + 客户端就绪”，far-apex-hold-ms 是上限；
        // FIXED：保持旧行为，far-apex-hold-ms 是固定最低停留。默认 CONDITION。
        RtpAnimationSettings.ApexWaitMode apexWaitMode = apexWaitModeOf(
                cfg.getString("rtp.animation.apex-wait-mode", "CONDITION"));
        // 需要预热的目的地区块半径：0=仅中心，1=3×3，8=17×17，最大 16=33×33（1089 区块）。
        // 只预加载当前选中的落点，不拖累点池；默认 8 覆盖客户端 8 可视距的完整地平线。
        int preloadChunkRadius = clamp(cfg.getInt("rtp.animation.preload-chunk-radius", 8),
                0, 16);
        // 起飞下压镜头：不再原地停顿，而是一边升空一边从玩家传送前的真实朝向
        // 平滑下压到 takeoff-look-pitch，时长由 takeoff-look-ms 决定（在升空
        // 前 72% 内完成，之后全程保持俯视）。这是纯客户端观感参数，锁视角关闭时不生效。
        boolean takeoffLookEnabled = cfg.getBoolean("rtp.animation.takeoff-look-enabled", true);
        int takeoffLookMs = clamp(cfg.getInt("rtp.animation.takeoff-look-ms", 700), 0, 3000);
        double takeoffLookPitch = cfg.getDouble("rtp.animation.takeoff-look-pitch", 62.0);
        if (!Double.isFinite(takeoffLookPitch)) takeoffLookPitch = 62.0;
        takeoffLookPitch = Math.max(-90.0, Math.min(90.0, takeoffLookPitch));
        // 极端配置不能超过传送 watchdog 的安全窗口：按完整动画（上升 + 下降 + 顶点停留）
        // 15 秒封顶，保证不会动画未完就被 TeleportService 当成卡死。正常 3 段 × 800ms
        // + 下降 2400ms 共 98 tick（4.9 秒动画本体），不受影响。
        // 起飞下压与升空同步进行，不是独立阶段，不计入额外时长。
        int holdTicks = topHold <= 0 ? 0 : Math.max(1, (topHold + 49) / 50);
        int ascentTicks = Math.max(1, (segmentDuration + 49) / 50);
        int descentTicks = Math.max(1, (descentDuration + 49) / 50);
        // 按 tick 精确收口：先压下降段，再压升空段，保证
        // segments*ascentTicks*50 + descentTicks*50 + holdTicks*50 <= 15000ms。
        long fixedTicks = (long) holdTicks + (long) segments * ascentTicks;
        long maxTotalTicks = 15_000L / 50L;
        if (fixedTicks + descentTicks > maxTotalTicks) {
            descentTicks = (int) Math.max(2L, maxTotalTicks - fixedTicks);
        }
        if (fixedTicks + descentTicks > maxTotalTicks) {
            while (ascentTicks > 1
                    && (long) segments * ascentTicks + holdTicks + descentTicks > maxTotalTicks) {
                ascentTicks--;
            }
            long remaining = maxTotalTicks - holdTicks - (long) segments * ascentTicks;
            descentTicks = (int) Math.max(2L, Math.min(descentTicks, remaining));
        }
        segmentDuration = ascentTicks * 50;
        descentDuration = descentTicks * 50;
        RtpAnimationSettings.Easing easing = easingOf(
                cfg.getString("rtp.animation.easing", "SMOOTHSTEP"));
        RtpAnimationSettings.CameraMode cameraMode = cameraModeOf(
                cfg.getString("rtp.animation.camera-mode", "AUTO"));
        double viewPitch = cfg.getDouble("rtp.animation.view-pitch", 65.0);
        if (!Double.isFinite(viewPitch)) viewPitch = 65.0;
        viewPitch = Math.max(-90.0, Math.min(90.0, viewPitch));
        RtpAnimationSettings built = new RtpAnimationSettings(
                cfg.getBoolean("rtp.animation.enabled", true),
                cfg.getBoolean("rtp.animation.same-world-only", true),
                segments,
                segmentHeight,
                segmentDuration,
                descentDuration,
                topHold,
                farApexHold,
                apexWaitMode,
                preloadChunkRadius,
                easing,
                cfg.getBoolean("rtp.animation.lock-view", true),
                cfg.getBoolean("rtp.animation.lock-movement", true),
                cameraMode,
                viewPitch,
                cfg.getBoolean("rtp.animation.sound", true),
                cfg.getBoolean("rtp.animation.particles", false),
                takeoffLookEnabled,
                takeoffLookPitch,
                takeoffLookMs
        );
        rtpAnimationCache = built;
        return built;
    }

    // ---------- 预检点池 ----------

    public PoolSettings pool() {
        PoolSettings cached = poolCache;
        if (cached != null) return cached;
        PoolSettings built = new PoolSettings(
                cfg.getBoolean("rtp.pool.enabled", true),
                clamp(cfg.getInt("rtp.pool.target-size", 12), 1, 512),
                clamp(cfg.getInt("rtp.pool.batch-size", 2), 1, 16),
                clamp(cfg.getInt("rtp.pool.max-in-flight", 4), 1, 64),
                clamp(cfg.getInt("rtp.pool.refill-interval-ticks", 20), 5, 72_000),
                clamp(cfg.getInt("rtp.pool.acquire-timeout-ms", 1200), 1, 60_000),
                clamp(cfg.getInt("rtp.pool.spot-ttl-seconds", 90), 1, 86_400),
                clamp(cfg.getInt("rtp.pool.spacing-blocks", 48), 0, 1_000_000),
                clamp(cfg.getInt("rtp.pool.spacing-window-seconds", 120), 0, 86_400),
                clamp(cfg.getInt("rtp.pool.bad-ttl-seconds", 1800), 0, 604_800),
                clamp(cfg.getInt("rtp.pool.max-concurrent-loads", 6), 1, 64)
        );
        poolCache = built;
        return built;
    }

    /**
     * 所有预检区域：固定 id "join" + RTP 区域。
     * join 区域始终由 join 段合成；RTP 不能占用 join id，也不能用同名 world 冒充。
     */
    public Map<String, RegionSpec> regions() {
        Map<String, RegionSpec> cached = regionCache;
        if (cached != null) return cached;
        Map<String, RegionSpec> out = new LinkedHashMap<>();
        if (joinEnabled()) {
            JoinSettings join = join();
            out.put("join", RegionSpec.builder("join", join.world())
                    .shape(RegionSpec.Shape.CIRCLE)
                    .spread(RegionSpec.Spread.UNIFORM)
                    .center(join.centerX(), join.centerZ())
                    .radius(join.minDistance(), join.maxDistance())
                    .pool(join.poolSize(), pool().batchSize(), pool().maxInFlight())
                    .height(join.minY(), join.maxY())
                    .build());
        }
        if (rtpEnabled()) out.putAll(rtpRegions());
        Map<String, RegionSpec> immutable = java.util.Collections.unmodifiableMap(out);
        regionCache = immutable;
        return immutable;
    }

    /** RTP 可使用的区域；永远不包含 join，避免 RTP 抽干首次进服库存。 */
    public Map<String, RegionSpec> rtpRegions() {
        Map<String, RegionSpec> cached = rtpRegionCache;
        if (cached != null) return cached;
        Map<String, RegionSpec> out = new LinkedHashMap<>();
        PoolSettings pool = pool();
        int defaultMinY = search().minY();
        int defaultMaxY = search().maxY();

        ConfigurationSection section = cfg.getConfigurationSection("rtp.regions");
        if (section != null) {
            for (String id : section.getKeys(false)) {
                if ("join".equalsIgnoreCase(id)) {
                    plugin.getLogger().warning("rtp.regions.join 是保留区域，已忽略；首次进服请配置 join 段");
                    continue;
                }
                ConfigurationSection region = section.getConfigurationSection(id);
                if (region == null) continue;
                out.put(id, buildRegion(id, region, pool, defaultMinY, defaultMaxY));
            }
        }

        for (Map.Entry<String, RtpWorld> entry : rtp().worlds().entrySet()) {
            String id = entry.getKey();
            if ("join".equalsIgnoreCase(id)) {
                plugin.getLogger().warning("rtp.worlds.join 是保留区域，已忽略");
                continue;
            }
            if (out.containsKey(id) || !entry.getValue().enabled()) continue;
            RtpWorld world = entry.getValue();
            out.put(id, RegionSpec.builder(id, world.worldName())
                    .shape(RegionSpec.Shape.CIRCLE)
                    .spread(RegionSpec.Spread.UNIFORM)
                    .center(world.centerX(), world.centerZ())
                    .radius(world.minDistance(), world.maxDistance())
                    .pool(pool.targetSize(), pool.batchSize(), pool.maxInFlight())
                    .height(defaultMinY, defaultMaxY)
                    .build());
        }
        Map<String, RegionSpec> immutable = java.util.Collections.unmodifiableMap(out);
        rtpRegionCache = immutable;
        return immutable;
    }

    private RegionSpec buildRegion(String id, ConfigurationSection section, PoolSettings pool,
                                   int defaultMinY, int defaultMaxY) {
        String world = trimWorld(section.getString("world", id));
        if (world.isEmpty()) world = id;
        RegionSpec.Shape shape = shapeOf(section.getString("shape", "circle"));
        RegionSpec.Spread spread = spreadOf(section.getString("spread", "uniform"));
        int minY = section.getInt("min-y", defaultMinY);
        int maxY = section.getInt("max-y", defaultMaxY);
        int poolSize = section.getInt("pool-size", pool.targetSize());

        List<Double> polygonX = new ArrayList<>();
        List<Double> polygonZ = new ArrayList<>();
        for (String raw : section.getStringList("polygon")) {
            String[] parts = raw == null ? new String[0] : raw.split(",");
            if (parts.length != 2) continue;
            try {
                double x = Double.parseDouble(parts[0].trim());
                double z = Double.parseDouble(parts[1].trim());
                if (Double.isFinite(x) && Double.isFinite(z)) {
                    polygonX.add(x);
                    polygonZ.add(z);
                }
            } catch (NumberFormatException ignored) {
                // 单个坏点跳过，不影响其余顶点
            }
        }
        double[] xs = new double[polygonX.size()];
        double[] zs = new double[polygonZ.size()];
        for (int i = 0; i < xs.length; i++) {
            xs[i] = polygonX.get(i);
            zs[i] = polygonZ.get(i);
        }
        return RegionSpec.builder(id, world)
                .shape(shape)
                .spread(spread)
                .center(section.getInt("center-x", 0), section.getInt("center-z", 0))
                .radius(section.getInt("min-radius", 1000), section.getInt("max-radius", 7000))
                .rect(section.getInt("min-x", -7000), section.getInt("min-z", -7000),
                        section.getInt("max-x", 7000), section.getInt("max-z", 7000))
                .polygon(xs, zs)
                .pool(poolSize, pool.batchSize(), pool.maxInFlight())
                .height(minY, maxY)
                .build();
    }

    /** 某个区域的群系规则；区域没有单独配置时返回空规则（全放行）。 */
    public com.xrwarp.random.BiomeRules biomeRules(String regionId) {
        return biomeRuleCache.computeIfAbsent(regionId == null ? "" : regionId, this::buildBiomeRules);
    }

    private com.xrwarp.random.BiomeRules buildBiomeRules(String regionId) {
        // 高级区域 rtp.regions.<id> 优先；简易世界列表 rtp.worlds.<id> 的 biomes /
        // biome-weights 同样生效，否则示例配置里写的群系筛选会被静默忽略。
        ConfigurationSection section = cfg.getConfigurationSection("rtp.regions." + regionId);
        if (section == null) {
            section = cfg.getConfigurationSection("rtp.worlds." + regionId);
        }
        if (section == null) {
            return new com.xrwarp.random.BiomeRules(Set.of(), Map.of());
        }
        Set<String> biomes = new LinkedHashSet<>(section.getStringList("biomes"));
        Map<String, Double> weights = new LinkedHashMap<>();
        ConfigurationSection weightSection = section.getConfigurationSection("biome-weights");
        if (weightSection != null) {
            for (String key : weightSection.getKeys(false)) {
                double weight = weightSection.getDouble(key, 1.0);
                if (Double.isFinite(weight) && weight >= 0) weights.put(key, weight);
            }
        }
        return new com.xrwarp.random.BiomeRules(biomes, weights);
    }

    // ---------- 领地 / 经济 ----------

    public boolean requireProvider() {
        return cfg.getBoolean("claims.require-provider", false);
    }

    public String currencyName() {
        String name = cfg.getString("economy.currency-name", "金币");
        return name == null || name.isBlank() ? "金币" : name.trim();
    }

    private Set<String> stringSet(String path) {
        Set<String> out = new LinkedHashSet<>();
        for (String value : cfg.getStringList(path)) {
            if (value == null) continue;
            String trimmed = value.trim();
            if (!trimmed.isEmpty()) out.add(trimmed);
        }
        return java.util.Collections.unmodifiableSet(out);
    }

    private static int clamp(int value, int lo, int hi) {
        return Math.max(lo, Math.min(hi, value));
    }

    private static String trimWorld(String value) {
        return value == null ? "" : value.trim();
    }

    private static String trim(String value) {
        return value == null ? "" : value.trim();
    }

    private static RegionSpec.Shape shapeOf(String value) {
        try {
            return RegionSpec.Shape.valueOf(value == null ? "CIRCLE"
                    : value.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return RegionSpec.Shape.CIRCLE;
        }
    }

    private static RegionSpec.Spread spreadOf(String value) {
        try {
            return RegionSpec.Spread.valueOf(value == null ? "UNIFORM"
                    : value.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return RegionSpec.Spread.UNIFORM;
        }
    }

    private static RtpAnimationSettings.Easing easingOf(String value) {
        try {
            return RtpAnimationSettings.Easing.valueOf(value == null ? "SMOOTHSTEP"
                    : value.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return RtpAnimationSettings.Easing.SMOOTHSTEP;
        }
    }

    private static RtpAnimationSettings.CameraMode cameraModeOf(String value) {
        try {
            return RtpAnimationSettings.CameraMode.valueOf(value == null ? "AUTO"
                    : value.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return RtpAnimationSettings.CameraMode.AUTO;
        }
    }

    private static RtpAnimationSettings.ApexWaitMode apexWaitModeOf(String value) {
        try {
            return RtpAnimationSettings.ApexWaitMode.valueOf(value == null ? "CONDITION"
                    : value.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return RtpAnimationSettings.ApexWaitMode.CONDITION;
        }
    }

    // ---------- 内嵌设置类型 ----------

    public record SearchSettings(int maxCandidates, int maxConcurrent, int maxChunkLoads,
                                 int probeParallelism, int timeoutSeconds, int queueSize,
                                 int borderMargin, int minY, int maxY, int headroom) {
    }

    public record WgSettings(String mode, Set<String> allowRegions, Set<String> blockedRegions) {
    }

    public record PoolSettings(boolean enabled, int targetSize, int batchSize, int maxInFlight,
                               int refillIntervalTicks, int acquireTimeoutMs, int spotTtlSeconds,
                               int spacingBlocks, int spacingWindowSeconds, int badTtlSeconds,
                               int maxConcurrentLoads) {
    }

    public record JoinSettings(String world, int centerX, int centerZ, int minDistance,
                               int maxDistance, int minY, int maxY, int prepareTimeoutMs,
                               boolean setRespawn, boolean sendMessage, int poolSize) {
    }

    public record RtpWorld(String worldName, int centerX, int centerZ, int minDistance,
                           int maxDistance, boolean enabled) {
    }

    public record RtpSettings(String defaultWorld, int cooldownSeconds, double cost,
                              int combatTagSeconds, Map<String, RtpWorld> worlds) {
        public RtpWorld world(String name) {
            return name == null ? null : worlds.get(name.toLowerCase(Locale.ROOT));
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
