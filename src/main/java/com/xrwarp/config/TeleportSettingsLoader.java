package com.xrwarp.config;

import com.xrwarp.random.BiomeRules;
import com.xrwarp.random.RegionSpec;
import org.bukkit.Material;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.plugin.Plugin;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 传送 / 搜索 / 安全 / 区域 / 动画配置域加载器。
 *
 * <p>与 {@link NetworkSettingsLoader} 相同，每次 {@link XrConfig#reload()} 新建实例，
 * 固定当次配置快照并懒加载不可变设置对象与区域映射；群系规则缓存随实例一起替换，
 * 因此快照语义与原先 XrConfig 上的 volatile 缓存一致，但不再把全部域塞进一个类。</p>
 */
final class TeleportSettingsLoader {

    private final Plugin plugin;
    private final FileConfiguration cfg;
    private volatile XrConfig.PoolSettings poolCache;
    private volatile XrConfig.SearchSettings searchCache;
    private volatile XrConfig.JoinSettings joinCache;
    private volatile XrConfig.RtpSettings rtpCache;
    private volatile XrConfig.RtpAnimationSettings rtpAnimationCache;
    private volatile XrConfig.WgSettings wgCache;
    private volatile Set<Material> forbiddenCache;
    private volatile Set<Material> bodyForbiddenCache;
    private volatile Boolean solidGroundCache;
    private volatile XrConfig.EnvironmentBounds environmentBoundsCache;
    private volatile Map<String, RegionSpec> regionCache;
    private volatile Map<String, RegionSpec> rtpRegionCache;
    private final Map<String, BiomeRules> biomeRuleCache = new ConcurrentHashMap<>();

    TeleportSettingsLoader(Plugin plugin, FileConfiguration cfg) {
        this.plugin = plugin;
        this.cfg = cfg;
    }

    // ---------- 首次进服 ----------

    XrConfig.JoinSettings join() {
        XrConfig.JoinSettings cached = joinCache;
        if (cached != null) return cached;
        XrConfig.SearchSettings search = search();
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
        XrConfig.JoinSettings built = new XrConfig.JoinSettings(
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

    XrConfig.SearchSettings search() {
        XrConfig.SearchSettings cached = searchCache;
        if (cached != null) return cached;
        int minY = clamp(cfg.getInt("search.min-y", 30), -4096, 4096);
        int maxY = clamp(cfg.getInt("search.max-y", 200), -4096, 4097);
        if (maxY <= minY) maxY = minY == 4097 ? 4097 : minY + 1;
        XrConfig.SearchSettings built = new XrConfig.SearchSettings(
                clamp(cfg.getInt("search.max-candidates", 20), 1, 512),
                clamp(cfg.getInt("search.max-concurrent-searches", 4), 1, 64),
                clamp(cfg.getInt("search.max-chunk-loads", 32), 1, 256),
                clamp(cfg.getInt("search.probe-parallelism", 4), 1, 8),
                clamp(cfg.getInt("search.search-timeout-seconds", 60), 1, 300),
                clamp(cfg.getInt("search.queue-size", 32), 1, 1024),
                clamp(cfg.getInt("search.border-margin", 100), 0, 1_000_000),
                minY,
                maxY,
                clamp(cfg.getInt("search.headroom", 2), 0, 64),
                clamp(cfg.getInt("search.columns-per-chunk", 3), 1, 16),
                clamp(cfg.getInt("search.max-global-chunk-loads", 24), 1, 512),
                clamp(cfg.getDouble("search.pressure-low-tps", 17.0), 1.0, 20.0),
                clamp(cfg.getDouble("search.pressure-high-mspt", 40.0), 5.0, 500.0)
        );
        searchCache = built;
        return built;
    }

    boolean requireSolidGround() {
        Boolean cached = solidGroundCache;
        if (cached != null) return cached;
        boolean value = cfg.getBoolean("safety.require-solid-ground", true);
        solidGroundCache = value;
        return value;
    }

    /**
     * 落脚方块黑名单。新键 safety.unsafe-ground-blocks 优先；
     * 旧配置只有 safety.forbidden-blocks 时继续沿用，保证升级不改变既有行为。
     */
    Set<Material> forbiddenBlocks() {
        Set<Material> cached = forbiddenCache;
        if (cached != null) return cached;
        List<String> raw;
        if (cfg.contains("safety.unsafe-ground-blocks")) {
            raw = cfg.getStringList("safety.unsafe-ground-blocks");
        } else if (cfg.contains("safety.forbidden-blocks")) {
            raw = cfg.getStringList("safety.forbidden-blocks");
        } else {
            raw = List.of("WATER", "LAVA", "FIRE", "SOUL_FIRE", "MAGMA_BLOCK",
                    "CACTUS", "COBWEB", "POWDER_SNOW", "BEDROCK");
        }
        Set<Material> built = materialSet(raw);
        forbiddenCache = built;
        return built;
    }

    /** 身体/头部不能占据的方块；旧配置没有这个键时使用内置危险方块集合。 */
    Set<Material> unsafeBodyBlocks() {
        Set<Material> cached = bodyForbiddenCache;
        if (cached != null) return cached;
        List<String> raw = cfg.contains("safety.unsafe-body-blocks")
                ? cfg.getStringList("safety.unsafe-body-blocks")
                : List.of("WATER", "LAVA", "FIRE", "SOUL_FIRE", "COBWEB", "POWDER_SNOW",
                "SWEET_BERRY_BUSH", "CAMPFIRE", "SOUL_CAMPFIRE", "MAGMA_BLOCK", "CACTUS");
        Set<Material> built = materialSet(raw);
        bodyForbiddenCache = built;
        return built;
    }

    private static Set<Material> materialSet(List<String> raw) {
        Set<Material> out = new LinkedHashSet<>();
        if (raw != null) {
            for (String name : raw) {
                if (name == null) continue;
                String trimmed = name.trim();
                if (trimmed.isEmpty()) continue;
                try {
                    out.add(Material.valueOf(trimmed.toUpperCase(Locale.ROOT)));
                } catch (IllegalArgumentException ignored) {
                    // 未知方块名跳过，不阻断启动
                }
            }
        }
        return Set.copyOf(out);
    }

    /**
     * 维度有效高度：下界默认压到 120 以下避开基岩顶，末地沿用全局搜索高度；
     * 管理员显式配置 safety.environment.* 时以显式值为准，但仍需 max > min。
     */
    XrConfig.EnvironmentBounds environmentBounds() {
        XrConfig.EnvironmentBounds cached = environmentBoundsCache;
        if (cached != null) return cached;
        XrConfig.SearchSettings search = search();
        int netherMin = clamp(cfg.getInt("safety.environment.nether.min-y", search.minY()),
                -4096, 4096);
        int netherMaxDefault = Math.min(search.maxY(), 120);
        if (netherMaxDefault <= netherMin) netherMaxDefault = netherMin == 4097 ? 4097 : netherMin + 1;
        int netherMax = clamp(cfg.getInt("safety.environment.nether.max-y", netherMaxDefault),
                -4096, 4097);
        if (netherMax <= netherMin) netherMax = netherMin == 4097 ? 4097 : netherMin + 1;
        int endMin = clamp(cfg.getInt("safety.environment.end.min-y", search.minY()), -4096, 4096);
        int endMaxDefault = Math.max(endMin == 4097 ? 4097 : endMin + 1, search.maxY());
        int endMax = clamp(cfg.getInt("safety.environment.end.max-y", endMaxDefault),
                -4096, 4097);
        if (endMax <= endMin) endMax = endMin == 4097 ? 4097 : endMin + 1;
        XrConfig.EnvironmentBounds built = new XrConfig.EnvironmentBounds(
                netherMin, netherMax, endMin, endMax);
        environmentBoundsCache = built;
        return built;
    }

    XrConfig.WgSettings worldGuard() {
        XrConfig.WgSettings cached = wgCache;
        if (cached != null) return cached;
        String mode = cfg.getString("worldguard.mode", "block-all");
        if (mode == null || mode.isBlank()) {
            mode = "block-all";
        } else if (!"allow-all".equalsIgnoreCase(mode) && !"block-all".equalsIgnoreCase(mode)) {
            // 手工改坏配置时按最严格模式处理，避免误把危险区域放行
            mode = "block-all";
            plugin.getLogger().warning("worldguard.mode 非法，已按 block-all 处理");
        }
        XrConfig.WgSettings built = new XrConfig.WgSettings(
                mode,
                stringSet("worldguard.allow-regions"),
                stringSet("worldguard.blocked-regions")
        );
        wgCache = built;
        return built;
    }

    // ---------- RTP ----------

    XrConfig.RtpSettings rtp() {
        XrConfig.RtpSettings cached = rtpCache;
        if (cached != null) return cached;
        Map<String, XrConfig.RtpWorld> worlds = new LinkedHashMap<>();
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
                worlds.put(name.toLowerCase(Locale.ROOT), new XrConfig.RtpWorld(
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
        List<XrConfig.CooldownModifier> modifiers = new ArrayList<>();
        ConfigurationSection modifierSection = cfg.getConfigurationSection("rtp.cooldown-modifiers");
        if (modifierSection != null) {
            for (String key : modifierSection.getKeys(false)) {
                ConfigurationSection modifier = modifierSection.getConfigurationSection(key);
                if (modifier == null) continue;
                String rawPermission = modifier.getString("permission", "");
                String permission = rawPermission == null ? "" : rawPermission.trim();
                if (permission.isEmpty()) {
                    plugin.getLogger().warning("rtp.cooldown-modifiers." + key + " 缺少 permission，已忽略");
                    continue;
                }
                String modeRaw = modifier.getString("mode", "MULTIPLY");
                XrConfig.CooldownMode mode = cooldownModeOf(modeRaw);
                if (mode == null) {
                    plugin.getLogger().warning("rtp.cooldown-modifiers." + key
                            + " mode 非法（" + modeRaw + "），已忽略");
                    continue;
                }
                double value = modifier.getDouble("value", Double.NaN);
                if (!Double.isFinite(value)) {
                    plugin.getLogger().warning("rtp.cooldown-modifiers." + key + " value 非法，已忽略");
                    continue;
                }
                modifiers.add(new XrConfig.CooldownModifier(permission, mode, value,
                        modifier.getInt("priority", 0)));
            }
        }
        modifiers.sort(java.util.Comparator.comparingInt(XrConfig.CooldownModifier::priority));
        XrConfig.RtpSettings built = new XrConfig.RtpSettings(
                defaultWorld.toLowerCase(Locale.ROOT),
                clamp(cfg.getInt("rtp.cooldown-seconds", 30), 0, 86_400),
                cost,
                clamp(cfg.getInt("rtp.combat-tag-seconds", 15), 0, 3600),
                Collections.unmodifiableMap(worlds),
                List.copyOf(modifiers)
        );
        rtpCache = built;
        return built;
    }

    // ---------- RTP 传送动画 ----------

    /**
     * RTP 动画配置。动画只挂在随机传送的最终落点流程上，不参与首次进服和跨服。
     * 配置损坏时全部回退安全默认值，不让一个错误段阻止插件启动。
     */
    XrConfig.RtpAnimationSettings rtpAnimation() {
        XrConfig.RtpAnimationSettings cached = rtpAnimationCache;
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
        XrConfig.RtpAnimationSettings.ApexWaitMode apexWaitMode = apexWaitModeOf(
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
        XrConfig.RtpAnimationSettings.Easing easing = easingOf(
                cfg.getString("rtp.animation.easing", "SMOOTHSTEP"));
        XrConfig.RtpAnimationSettings.CameraMode cameraMode = cameraModeOf(
                cfg.getString("rtp.animation.camera-mode", "AUTO"));
        double viewPitch = cfg.getDouble("rtp.animation.view-pitch", 65.0);
        if (!Double.isFinite(viewPitch)) viewPitch = 65.0;
        viewPitch = Math.max(-90.0, Math.min(90.0, viewPitch));
        XrConfig.RtpAnimationSettings built = new XrConfig.RtpAnimationSettings(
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

    XrConfig.PoolSettings pool() {
        XrConfig.PoolSettings cached = poolCache;
        if (cached != null) return cached;
        XrConfig.PoolSettings built = new XrConfig.PoolSettings(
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
                clamp(cfg.getInt("rtp.pool.max-concurrent-loads", 6), 1, 64),
                clamp(cfg.getInt("rtp.pool.bad-failure-threshold", 2), 1, 10),
                cfg.getBoolean("rtp.pool.demand-only", true),
                clamp(cfg.getInt("rtp.pool.demand-window-seconds", 60), 1, 3600),
                clamp(cfg.getInt("rtp.pool.failure-backoff-seconds", 30), 0, 3600)
        );
        poolCache = built;
        return built;
    }

    /**
     * 所有预检区域：固定 id "join" + RTP 区域。
     * join 区域始终由 join 段合成；RTP 不能占用 join id，也不能用同名 world 冒充。
     */
    Map<String, RegionSpec> regions() {
        Map<String, RegionSpec> cached = regionCache;
        if (cached != null) return cached;
        Map<String, RegionSpec> out = new LinkedHashMap<>();
        if (cfg.getBoolean("modules.join", true)) {
            XrConfig.JoinSettings join = join();
            out.put("join", RegionSpec.builder("join", join.world())
                    .shape(RegionSpec.Shape.CIRCLE)
                    .spread(RegionSpec.Spread.UNIFORM)
                    .center(join.centerX(), join.centerZ())
                    .radius(join.minDistance(), join.maxDistance())
                    .pool(join.poolSize(), pool().batchSize(), pool().maxInFlight())
                    .height(join.minY(), join.maxY())
                    .build());
        }
        if (cfg.getBoolean("modules.rtp", true)) out.putAll(rtpRegions());
        Map<String, RegionSpec> immutable = Collections.unmodifiableMap(out);
        regionCache = immutable;
        return immutable;
    }

    /** RTP 可使用的区域；永远不包含 join，避免 RTP 抽干首次进服库存。 */
    Map<String, RegionSpec> rtpRegions() {
        Map<String, RegionSpec> cached = rtpRegionCache;
        if (cached != null) return cached;
        Map<String, RegionSpec> out = new LinkedHashMap<>();
        XrConfig.PoolSettings pool = pool();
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

        for (Map.Entry<String, XrConfig.RtpWorld> entry : rtp().worlds().entrySet()) {
            String id = entry.getKey();
            if ("join".equalsIgnoreCase(id)) {
                plugin.getLogger().warning("rtp.worlds.join 是保留区域，已忽略");
                continue;
            }
            if (out.containsKey(id) || !entry.getValue().enabled()) continue;
            XrConfig.RtpWorld world = entry.getValue();
            out.put(id, RegionSpec.builder(id, world.worldName())
                    .shape(RegionSpec.Shape.CIRCLE)
                    .spread(RegionSpec.Spread.UNIFORM)
                    .center(world.centerX(), world.centerZ())
                    .radius(world.minDistance(), world.maxDistance())
                    .pool(pool.targetSize(), pool.batchSize(), pool.maxInFlight())
                    .height(defaultMinY, defaultMaxY)
                    .build());
        }
        Map<String, RegionSpec> immutable = Collections.unmodifiableMap(out);
        rtpRegionCache = immutable;
        return immutable;
    }

    private RegionSpec buildRegion(String id, ConfigurationSection section,
                                   XrConfig.PoolSettings pool,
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
    BiomeRules biomeRules(String regionId) {
        return biomeRuleCache.computeIfAbsent(regionId == null ? "" : regionId, this::buildBiomeRules);
    }

    private BiomeRules buildBiomeRules(String regionId) {
        // 高级区域 rtp.regions.<id> 优先；简易世界列表 rtp.worlds.<id> 的 biomes /
        // biome-weights 同样生效，否则示例配置里写的群系筛选会被静默忽略。
        ConfigurationSection section = cfg.getConfigurationSection("rtp.regions." + regionId);
        if (section == null) {
            section = cfg.getConfigurationSection("rtp.worlds." + regionId);
        }
        if (section == null) {
            return new BiomeRules(Set.of(), Map.of());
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
        return new BiomeRules(biomes, weights);
    }

    // ---------- 领地 / 经济 ----------

    boolean requireProvider() {
        return cfg.getBoolean("claims.require-provider", false);
    }

    String currencyName() {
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
        return Collections.unmodifiableSet(out);
    }

    private static double clamp(double value, double lo, double hi) {
        if (!Double.isFinite(value)) return lo;
        return Math.max(lo, Math.min(hi, value));
    }

    private static int clamp(int value, int lo, int hi) {
        return Math.max(lo, Math.min(hi, value));
    }

    private static String trimWorld(String value) {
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

    private static XrConfig.RtpAnimationSettings.Easing easingOf(String value) {
        try {
            return XrConfig.RtpAnimationSettings.Easing.valueOf(value == null ? "SMOOTHSTEP"
                    : value.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return XrConfig.RtpAnimationSettings.Easing.SMOOTHSTEP;
        }
    }

    private static XrConfig.RtpAnimationSettings.CameraMode cameraModeOf(String value) {
        try {
            return XrConfig.RtpAnimationSettings.CameraMode.valueOf(value == null ? "AUTO"
                    : value.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return XrConfig.RtpAnimationSettings.CameraMode.AUTO;
        }
    }

    private static XrConfig.RtpAnimationSettings.ApexWaitMode apexWaitModeOf(String value) {
        try {
            return XrConfig.RtpAnimationSettings.ApexWaitMode.valueOf(value == null ? "CONDITION"
                    : value.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return XrConfig.RtpAnimationSettings.ApexWaitMode.CONDITION;
        }
    }

    private static XrConfig.CooldownMode cooldownModeOf(String raw) {
        if (raw == null) return null;
        return switch (raw.trim().toUpperCase(Locale.ROOT)) {
            case "ADD" -> XrConfig.CooldownMode.ADD;
            case "MULTIPLY" -> XrConfig.CooldownMode.MULTIPLY;
            case "SET" -> XrConfig.CooldownMode.SET;
            default -> null;
        };
    }
}
