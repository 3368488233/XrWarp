package com.xrwarp.config;

import com.xrwarp.random.BiomeRules;
import com.xrwarp.random.RegionSpec;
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
 * worlds.yml 与旧版 config.yml rtp.worlds / rtp.regions 解析器。
 *
 * <p>新版 worlds.yml 为“一世界一配置块”：顶层 key 即真实世界名，下面写带前缀的
 * {@code rtp-*}（随机传送）与 {@code first-entry-*}（按世界首次进入）配置；
 * 旧版区域 id + 顶层 first-entry 段继续只读兼容。两种结构的索引、前缀剥离和
 * 大小写无关查找由 {@link FlatWorldSections} 统一缓存，解析阶段只做 O(1) 查询。</p>
 */
final class WorldSettingsLoader {

    private final Plugin plugin;
    private final FileConfiguration cfg;
    private final FlatWorldSections sections;
    private volatile Map<String, XrConfig.RtpWorld> worldsCache;
    private volatile Map<String, RegionSpec> rtpRegionCache;
    private final Map<String, BiomeRules> biomeRuleCache = new ConcurrentHashMap<>();

    WorldSettingsLoader(Plugin plugin, FileConfiguration cfg, FileConfiguration worldsCfg) {
        this.plugin = plugin;
        this.cfg = cfg;
        this.sections = new FlatWorldSections(plugin, worldsCfg);
    }

    /** 按世界首次进入配置：兼容旧顶层 first-entry 段 + 新版世界块内 first-entry-* 字段。 */
    Map<String, XrConfig.WorldFirstEntrySettings> worldFirstEntries(XrConfig.PoolSettings pool,
                                                                     int defaultMinY, int defaultMaxY) {
        Map<String, XrConfig.WorldFirstEntrySettings> out = new LinkedHashMap<>();
        Set<String> flatWorlds = new LinkedHashSet<>();
        // 新版一世界一配置块优先：同世界即使旧版 first-entry 段仍存在，也不与新范围混用。
        for (Map.Entry<String, ConfigurationSection> entry : sections.flatFirstEntrySections().entrySet()) {
            String world = entry.getKey().trim();
            if (world.isEmpty()) continue;
            ConfigurationSection section = entry.getValue();
            String regionId = "first-entry:" + world;
            RegionSpec region = buildRegion(regionId, section, pool, defaultMinY, defaultMaxY,
                    0, 7000, Math.max(1, Math.min(8, pool.targetSize())));
            int timeoutMs = ConfigDurations.millis(plugin, section,
                    "timeout-seconds", "timeout-ms", 3.0, 500, 15_000,
                    "first-entry:" + world + ".first-entry-timeout-seconds");
            out.put(regionId, new XrConfig.WorldFirstEntrySettings(world, regionId, world,
                    region, section.getBoolean("send-message", true), timeoutMs));
            flatWorlds.add(world.toLowerCase(Locale.ROOT));
        }
        for (Map.Entry<String, ConfigurationSection> entry : sections.legacyFirstEntryEntries().entrySet()) {
            String id = entry.getKey().trim();
            ConfigurationSection section = entry.getValue();
            if (id.isEmpty() || !section.getBoolean("enabled", true)) continue;
            String world = trimWorld(section.getString("world", id));
            if (world.isEmpty()) world = id;
            if (flatWorlds.contains(world.toLowerCase(Locale.ROOT))) continue;
            putFirstEntry(out, id, section, pool, defaultMinY, defaultMaxY);
        }
        return Collections.unmodifiableMap(out);
    }

    private void putFirstEntry(Map<String, XrConfig.WorldFirstEntrySettings> out, String id,
                               ConfigurationSection section, XrConfig.PoolSettings pool,
                               int defaultMinY, int defaultMaxY) {
        String world = trimWorld(section.getString("world", id));
        if (world.isEmpty()) world = id;
        String regionId = "first-entry:" + id;
        RegionSpec region = buildRegion(regionId, section, pool, defaultMinY, defaultMaxY,
                0, 7000, Math.max(1, Math.min(8, pool.targetSize())));
        int timeoutMs = ConfigDurations.millis(plugin, section,
                "timeout-seconds", "timeout-ms", 3.0, 500, 15_000,
                "first-entry:" + id + ".timeout-seconds");
        out.put(regionId, new XrConfig.WorldFirstEntrySettings(id, regionId, world,
                region, section.getBoolean("send-message", true), timeoutMs));
    }

    /** 简单世界目标表：旧版 rtp.worlds → 旧版 worlds.yml 块 → 新版世界块覆盖。 */
    Map<String, XrConfig.RtpWorld> worldsMap() {
        Map<String, XrConfig.RtpWorld> cached = worldsCache;
        if (cached != null) return cached;
        Map<String, XrConfig.RtpWorld> worlds = new LinkedHashMap<>();
        ConfigurationSection legacyWorlds = cfg.getConfigurationSection("rtp.worlds");
        if (legacyWorlds != null) {
            for (String name : legacyWorlds.getKeys(false)) {
                ConfigurationSection worldSection = legacyWorlds.getConfigurationSection(name);
                if (worldSection == null) continue;
                worlds.put(name.toLowerCase(Locale.ROOT), parseWorld(name, worldSection));
            }
        }
        for (Map.Entry<String, ConfigurationSection> entry : sections.legacyEntries().entrySet()) {
            String key = entry.getKey();
            if ("join".equalsIgnoreCase(key)) {
                plugin.getLogger().warning("worlds.yml 的 join 是保留区域，已忽略；首次进服请配置 join 段");
                continue;
            }
            worlds.put(key.toLowerCase(Locale.ROOT), parseWorld(key, entry.getValue()));
        }
        for (Map.Entry<String, ConfigurationSection> entry : sections.flatRtpSections().entrySet()) {
            String key = entry.getKey();
            if ("join".equalsIgnoreCase(key)) {
                plugin.getLogger().warning("worlds.yml 的 join 是保留世界名，已忽略 RTP 配置；首次进服请配置 join 段");
                continue;
            }
            worlds.put(key.toLowerCase(Locale.ROOT), parseWorld(key, entry.getValue()));
        }
        Map<String, XrConfig.RtpWorld> immutable = Collections.unmodifiableMap(worlds);
        worldsCache = immutable;
        return immutable;
    }

    private XrConfig.RtpWorld parseWorld(String name, ConfigurationSection section) {
        int min = clamp(section.getInt("min-distance", section.getInt("min-radius", 1000)),
                0, 30_000_000);
        int max = clamp(section.getInt("max-distance", section.getInt("max-radius", 7000)),
                0, 30_000_000);
        if (max <= min) max = min == 30_000_000 ? 30_000_000 : min + 1;
        String actualWorld = trimWorld(section.getString("world", name));
        if (actualWorld.isEmpty()) actualWorld = name;
        int delay = -1;
        if (section.contains("teleport-delay-seconds")) {
            int rawDelay = section.getInt("teleport-delay-seconds", -1);
            if (rawDelay >= 0) delay = clamp(rawDelay, 0, 3600);
        }
        Boolean animation = section.contains("animation")
                ? section.getBoolean("animation", true) : null;
        return new XrConfig.RtpWorld(
                actualWorld,
                clamp(section.getInt("center-x", 0), -30_000_000, 30_000_000),
                clamp(section.getInt("center-z", 0), -30_000_000, 30_000_000),
                min, max,
                section.getBoolean("enabled", true),
                delay,
                animation
        );
    }

    /** 解析某 RTP 区域 / 目标世界实际生效的等待秒数。 */
    int teleportDelaySeconds(String regionId, String worldName, int defaultSeconds) {
        if (regionId != null && !regionId.isBlank()) {
            // 新版世界块/旧版同名目标完全覆盖旧段：即使没写延迟也继承全局默认，不混用旧配置。
            ConfigurationSection newEntry = sections.entry(regionId);
            if (newEntry != null) {
                if (!newEntry.getBoolean("enabled", true)) return defaultSeconds;
                Integer delay = explicitDelay(newEntry);
                if (delay != null) return delay;
                Integer byWorld = worldsFileDelayByWorldName(worldName);
                return byWorld != null ? byWorld : defaultSeconds;
            }
            // 旧版同名时 rtp.regions 原本就覆盖 rtp.worlds，延迟解析保持同一优先级。
            ConfigurationSection legacyRegion = legacyRegionEntry(regionId);
            if (legacyRegion != null) {
                Integer delay = explicitDelay(legacyRegion);
                if (delay != null) return delay;
            }
            ConfigurationSection legacyWorld = legacyWorldEntry(regionId);
            if (legacyWorld != null) {
                XrConfig.RtpWorld world = parseWorld(regionId.trim(), legacyWorld);
                if (world.enabled() && world.teleportDelaySeconds() >= 0) {
                    return world.teleportDelaySeconds();
                }
            }
        }
        Integer newByWorld = worldsFileDelayByWorldName(worldName);
        if (newByWorld != null) return newByWorld;
        Integer legacyRegionByWorld = legacyRegionDelayByWorld(worldName);
        if (legacyRegionByWorld != null) return legacyRegionByWorld;
        Integer legacyWorldByWorld = legacyWorldDelayByWorld(worldName);
        if (legacyWorldByWorld != null) return legacyWorldByWorld;
        return defaultSeconds;
    }

    /** 解析某世界的动画覆盖；null 表示跟随全局 rtp.animation.enabled。 */
    Boolean animationOverride(String regionId, String worldName) {
        if (regionId != null && !regionId.isBlank()) {
            ConfigurationSection newEntry = sections.entry(regionId);
            if (newEntry != null) {
                if (newEntry.contains("animation")) return newEntry.getBoolean("animation", true);
                java.util.Optional<Boolean> byWorld = worldsFileAnimationByWorldName(worldName);
                return byWorld.orElse(null);
            }
            ConfigurationSection legacyRegion = legacyRegionEntry(regionId);
            if (legacyRegion != null && legacyRegion.contains("animation")) {
                return legacyRegion.getBoolean("animation", true);
            }
            ConfigurationSection legacyWorld = legacyWorldEntry(regionId);
            if (legacyWorld != null && legacyWorld.contains("animation")) {
                return legacyWorld.getBoolean("animation", true);
            }
        }
        java.util.Optional<Boolean> newByWorld = worldsFileAnimationByWorldName(worldName);
        if (newByWorld.isPresent()) return newByWorld.get();
        java.util.Optional<Boolean> legacyRegionByWorld = legacyRegionAnimationByWorld(worldName);
        if (legacyRegionByWorld.isPresent()) return legacyRegionByWorld.get();
        return legacyWorldAnimationByWorld(worldName).orElse(null);
    }

    /**
     * 某世界的单次 RTP 费用：只读取该世界自己的 rtp-cost；不写、0、负数或非法值均按免费。
     * 兼容按区域 id 或真实世界名查询，O(1) 命中缓存索引。旧版区域块没有单世界费用字段，
     * 因此不存在默认/继承价格。
     */
    double rtpCost(String regionId, String worldName) {
        ConfigurationSection direct = sections.flatRtp(regionId);
        if (direct == null) direct = sections.flatRtp(worldName);
        if (direct == null || !direct.getBoolean("enabled", true) || !direct.contains("cost")) {
            return 0.0;
        }
        double cost = direct.getDouble("cost", 0.0);
        return Double.isFinite(cost) && cost > 0.0 ? cost : 0.0;
    }

    private ConfigurationSection legacyRegionEntry(String id) {
        return findSection(cfg.getConfigurationSection("rtp.regions"), id);
    }

    private ConfigurationSection legacyWorldEntry(String id) {
        return findSection(cfg.getConfigurationSection("rtp.worlds"), id);
    }

    private static ConfigurationSection findSection(ConfigurationSection parent, String id) {
        if (parent == null || id == null || id.isBlank()) return null;
        String wanted = id.trim();
        for (String key : parent.getKeys(false)) {
            if (key.equalsIgnoreCase(wanted)) return parent.getConfigurationSection(key);
        }
        return null;
    }

    private static Integer explicitDelay(ConfigurationSection section) {
        if (section == null || !section.contains("teleport-delay-seconds")) return null;
        int raw = section.getInt("teleport-delay-seconds", -1);
        return raw < 0 ? null : clamp(raw, 0, 3600);
    }

    private Integer worldsFileDelayByWorldName(String worldName) {
        if (worldName == null || worldName.isBlank()) return null;
        String wanted = worldName.trim();
        ConfigurationSection flat = sections.flatRtp(wanted);
        if (flat != null) {
            return flat.getBoolean("enabled", true) ? explicitDelay(flat) : null;
        }
        for (Map.Entry<String, ConfigurationSection> entry : sections.legacyEntries().entrySet()) {
            if ("join".equalsIgnoreCase(entry.getKey())) continue;
            ConfigurationSection section = entry.getValue();
            if (!section.getBoolean("enabled", true)) continue;
            if (!worldOf(entry.getKey(), section).equalsIgnoreCase(wanted)) continue;
            Integer delay = explicitDelay(section);
            if (delay != null) return delay;
        }
        return null;
    }

    private java.util.Optional<Boolean> worldsFileAnimationByWorldName(String worldName) {
        if (worldName == null || worldName.isBlank()) return java.util.Optional.empty();
        String wanted = worldName.trim();
        ConfigurationSection flat = sections.flatRtp(wanted);
        if (flat != null) {
            return flat.contains("animation")
                    ? java.util.Optional.of(flat.getBoolean("animation", true))
                    : java.util.Optional.empty();
        }
        for (Map.Entry<String, ConfigurationSection> entry : sections.legacyEntries().entrySet()) {
            if ("join".equalsIgnoreCase(entry.getKey())) continue;
            ConfigurationSection section = entry.getValue();
            if (!section.contains("animation")) continue;
            if (worldOf(entry.getKey(), section).equalsIgnoreCase(wanted)) {
                return java.util.Optional.of(section.getBoolean("animation", true));
            }
        }
        return java.util.Optional.empty();
    }

    private Integer legacyRegionDelayByWorld(String worldName) {
        ConfigurationSection section = cfg.getConfigurationSection("rtp.regions");
        if (section == null || worldName == null || worldName.isBlank()) return null;
        String wanted = worldName.trim();
        for (String id : section.getKeys(false)) {
            if ("join".equalsIgnoreCase(id) || sections.entry(id) != null) continue;
            ConfigurationSection region = section.getConfigurationSection(id);
            if (region == null) continue;
            Integer delay = explicitDelay(region);
            if (delay != null && worldOf(id, region).equalsIgnoreCase(wanted)) return delay;
        }
        return null;
    }

    private java.util.Optional<Boolean> legacyRegionAnimationByWorld(String worldName) {
        ConfigurationSection section = cfg.getConfigurationSection("rtp.regions");
        if (section == null || worldName == null || worldName.isBlank()) return java.util.Optional.empty();
        String wanted = worldName.trim();
        for (String id : section.getKeys(false)) {
            if ("join".equalsIgnoreCase(id) || sections.entry(id) != null) continue;
            ConfigurationSection region = section.getConfigurationSection(id);
            if (region == null || !region.contains("animation")) continue;
            if (worldOf(id, region).equalsIgnoreCase(wanted)) {
                return java.util.Optional.of(region.getBoolean("animation", true));
            }
        }
        return java.util.Optional.empty();
    }

    private Integer legacyWorldDelayByWorld(String worldName) {
        ConfigurationSection section = cfg.getConfigurationSection("rtp.worlds");
        if (section == null || worldName == null || worldName.isBlank()) return null;
        String wanted = worldName.trim();
        for (String id : section.getKeys(false)) {
            if ("join".equalsIgnoreCase(id) || sections.entry(id) != null) continue;
            ConfigurationSection legacy = section.getConfigurationSection(id);
            if (legacy == null) continue;
            XrConfig.RtpWorld world = parseWorld(id, legacy);
            if (world.enabled() && world.teleportDelaySeconds() >= 0
                    && world.worldName().equalsIgnoreCase(wanted)) {
                return world.teleportDelaySeconds();
            }
        }
        return null;
    }

    private java.util.Optional<Boolean> legacyWorldAnimationByWorld(String worldName) {
        ConfigurationSection section = cfg.getConfigurationSection("rtp.worlds");
        if (section == null || worldName == null || worldName.isBlank()) return java.util.Optional.empty();
        String wanted = worldName.trim();
        for (String id : section.getKeys(false)) {
            if ("join".equalsIgnoreCase(id) || sections.entry(id) != null) continue;
            ConfigurationSection legacy = section.getConfigurationSection(id);
            if (legacy == null || !legacy.contains("animation")) continue;
            XrConfig.RtpWorld world = parseWorld(id, legacy);
            if (world.worldName().equalsIgnoreCase(wanted)) {
                return java.util.Optional.of(world.animationEnabled());
            }
        }
        return java.util.Optional.empty();
    }

    private static String worldOf(String id, ConfigurationSection section) {
        String world = trimWorld(section.getString("world", id));
        return world.isEmpty() ? id : world;
    }

    private static boolean containsIgnoreCase(Map<String, RegionSpec> regions, String id) {
        for (String key : regions.keySet()) {
            if (key.equalsIgnoreCase(id)) return true;
        }
        return false;
    }

    /** RTP 可使用的区域；永远不包含 join，避免 RTP 抽干首次进服库存。 */
    Map<String, RegionSpec> rtpRegions(XrConfig.PoolSettings pool, int defaultMinY, int defaultMaxY) {
        Map<String, RegionSpec> cached = rtpRegionCache;
        if (cached != null) return cached;
        Map<String, RegionSpec> out = new LinkedHashMap<>();

        // 1) 新版 worlds.yml 世界块（rtp-*）：所有形状都支持，优先级最高。
        for (Map.Entry<String, ConfigurationSection> entry : sections.flatRtpSections().entrySet()) {
            String id = entry.getKey();
            if ("join".equalsIgnoreCase(id)) continue;
            ConfigurationSection region = entry.getValue();
            if (!region.getBoolean("enabled", true)) continue;
            out.put(id, buildRegion(id, region, pool, defaultMinY, defaultMaxY));
        }

        // 2) 旧版 worlds.yml 顶层区域 id：同名被新版覆盖。
        for (Map.Entry<String, ConfigurationSection> entry : sections.legacyEntries().entrySet()) {
            String id = entry.getKey();
            if ("join".equalsIgnoreCase(id)) continue;
            if (containsIgnoreCase(out, id)) continue;
            ConfigurationSection region = entry.getValue();
            if (!region.getBoolean("enabled", true)) continue;
            out.put(id, buildRegion(id, region, pool, defaultMinY, defaultMaxY));
        }

        // 3) 旧版 rtp.regions：同名被 worlds.yml 覆盖，其余照旧工作。
        ConfigurationSection section = cfg.getConfigurationSection("rtp.regions");
        if (section != null) {
            for (String id : section.getKeys(false)) {
                if ("join".equalsIgnoreCase(id)) {
                    plugin.getLogger().warning("rtp.regions.join 是保留区域，已忽略；首次进服请配置 join 段");
                    continue;
                }
                if (sections.entry(id) != null || containsIgnoreCase(out, id)) continue;
                ConfigurationSection region = section.getConfigurationSection(id);
                if (region == null) continue;
                out.put(id, buildRegion(id, region, pool, defaultMinY, defaultMaxY));
            }
        }

        // 4) 旧版 rtp.worlds：未被 worlds.yml / rtp.regions 覆盖的简单世界目标。
        for (Map.Entry<String, XrConfig.RtpWorld> entry : worldsMap().entrySet()) {
            String id = entry.getKey();
            if ("join".equalsIgnoreCase(id)) {
                plugin.getLogger().warning("rtp.worlds.join 是保留区域，已忽略");
                continue;
            }
            if (sections.entry(id) != null || containsIgnoreCase(out, id)
                    || !entry.getValue().enabled()) {
                continue;
            }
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

    RegionSpec buildRegion(String id, ConfigurationSection section,
                           XrConfig.PoolSettings pool,
                           int defaultMinY, int defaultMaxY) {
        return buildRegion(id, section, pool, defaultMinY, defaultMaxY, 1000, 7000,
                pool.targetSize(), "circle");
    }

    RegionSpec buildRegion(String id, ConfigurationSection section,
                           XrConfig.PoolSettings pool,
                           int defaultMinY, int defaultMaxY,
                           int defaultMinRadius, int defaultMaxRadius,
                           int defaultPoolSize) {
        return buildRegion(id, section, pool, defaultMinY, defaultMaxY,
                defaultMinRadius, defaultMaxRadius, defaultPoolSize, "circle");
    }

    /**
     * 构建区域。{@code defaultShapeWhenMissing} 用于区分“新配置显式写了 shape”与
     * “旧配置完全没写 shape”：旧 join 缺 shape 时仍按圆形兼容，不能被资源默认值带走。
     */
    RegionSpec buildRegion(String id, ConfigurationSection section,
                           XrConfig.PoolSettings pool,
                           int defaultMinY, int defaultMaxY,
                           int defaultMinRadius, int defaultMaxRadius,
                           int defaultPoolSize, String defaultShapeWhenMissing) {
        return buildRegion(id, section, pool, defaultMinY, defaultMaxY,
                defaultMinRadius, defaultMaxRadius, defaultPoolSize,
                defaultShapeWhenMissing, id);
    }

    RegionSpec buildRegion(String id, ConfigurationSection section,
                           XrConfig.PoolSettings pool,
                           int defaultMinY, int defaultMaxY,
                           int defaultMinRadius, int defaultMaxRadius,
                           int defaultPoolSize, String defaultShapeWhenMissing,
                           String defaultWorldWhenMissing) {
        String fallbackWorld = defaultWorldWhenMissing == null || defaultWorldWhenMissing.isBlank()
                ? id : defaultWorldWhenMissing.trim();
        String world = trimWorld(section.getString("world", fallbackWorld));
        if (world.isEmpty()) world = fallbackWorld;
        String shapeRaw = section.contains("shape", true)
                ? section.getString("shape", defaultShapeWhenMissing) : defaultShapeWhenMissing;
        RegionSpec.Shape shape = shapeOf(shapeRaw, defaultShapeWhenMissing);
        RegionSpec.Spread spread = spreadOf(section.getString("spread", "uniform"));
        int minY = section.getInt("min-y", defaultMinY);
        int maxY = section.getInt("max-y", defaultMaxY);
        int poolSize = section.getInt("pool-size", defaultPoolSize);
        int minRadius = section.contains("min-radius")
                ? section.getInt("min-radius", defaultMinRadius)
                : section.getInt("min-distance", defaultMinRadius);
        int maxRadius = section.contains("max-radius")
                ? section.getInt("max-radius", defaultMaxRadius)
                : section.getInt("max-distance", defaultMaxRadius);
        int centerX = section.getInt("center-x", 0);
        int centerZ = section.getInt("center-z", 0);
        if (shape == RegionSpec.Shape.SQUARE && hasSquareBounds(section)) {
            // 允许方形直接写 min-x/min-z/max-x/max-z（例如 -5000..5000 = 10000×10000）。
            // 内部仍转换为切比雪夫 center/radius，保持既有 square 数学语义与单测不变。
            int minX = clamp(section.getInt("min-x", 0), -30_000_000, 30_000_000);
            int maxX = clamp(section.getInt("max-x", 10_000), -30_000_000, 30_000_000);
            int minZ = clamp(section.getInt("min-z", 0), -30_000_000, 30_000_000);
            int maxZ = clamp(section.getInt("max-z", 10_000), -30_000_000, 30_000_000);
            if (maxX < minX) { int swap = minX; minX = maxX; maxX = swap; }
            if (maxZ < minZ) { int swap = minZ; minZ = maxZ; maxZ = swap; }
            int width = maxX - minX;
            int height = maxZ - minZ;
            if (width <= 0) width = 1;
            if (height <= 0) height = 1;
            if (width != height) {
                plugin.getLogger().warning("区域 " + id + " 的 square 边界宽高不一致（"
                        + width + "×" + height + "），按较小边生成正方形；需要矩形请改 shape=rectangle");
            }
            int side = Math.min(width, height);
            centerX = minX + width / 2;
            centerZ = minZ + height / 2;
            maxRadius = Math.max(1, side / 2);
            if (!section.contains("min-radius") && !section.contains("min-distance")) {
                minRadius = 0;
            }
            if (minRadius >= maxRadius) {
                int adjusted = Math.max(0, maxRadius - 1);
                plugin.getLogger().warning("区域 " + id + " 的 min-radius(" + minRadius
                        + ") 不小于边界可容纳的最大半径(" + maxRadius + ")，已收紧为 " + adjusted);
                minRadius = adjusted;
            }
        }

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
                .center(centerX, centerZ)
                .radius(minRadius, maxRadius)
                .rect(section.getInt("min-x", -7000), section.getInt("min-z", -7000),
                        section.getInt("max-x", 7000), section.getInt("max-z", 7000))
                .polygon(xs, zs)
                .pool(poolSize, pool.batchSize(), pool.maxInFlight())
                .height(minY, maxY)
                .build();
    }

    private static boolean hasSquareBounds(ConfigurationSection section) {
        return section.contains("min-x") || section.contains("max-x")
                || section.contains("min-z") || section.contains("max-z");
    }

    /** 某个区域的群系规则；区域没有单独配置时返回空规则（全放行）。 */
    BiomeRules biomeRules(String regionId) {
        return biomeRuleCache.computeIfAbsent(regionId == null ? "" : regionId, this::buildBiomeRules);
    }

    private BiomeRules buildBiomeRules(String regionId) {
        ConfigurationSection section = regionSection(regionId);
        if (section == null || (!section.contains("biomes") && !section.contains("biome-weights"))) {
            ConfigurationSection legacy = null;
            if (!regionId.startsWith("first-entry:")) {
                legacy = cfg.getConfigurationSection("rtp.regions." + regionId);
                if (legacy == null) {
                    legacy = cfg.getConfigurationSection("rtp.worlds." + regionId);
                } else if (!legacy.contains("biomes") && !legacy.contains("biome-weights")) {
                    ConfigurationSection legacyWorld = cfg.getConfigurationSection("rtp.worlds." + regionId);
                    if (legacyWorld != null) legacy = legacyWorld;
                }
            }
            if (legacy == null || (!legacy.contains("biomes") && !legacy.contains("biome-weights"))) {
                return new BiomeRules(Set.of(), Map.of());
            }
            section = legacy;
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

    private ConfigurationSection regionSection(String regionId) {
        if (regionId == null) return null;
        if (regionId.startsWith("first-entry:")) {
            String id = regionId.substring("first-entry:".length());
            // 与 worldFirstEntries 一致：新版世界块内 first-entry-* 优先于旧顶层同世界配置。
            ConfigurationSection flat = sections.flatFirstEntry(id);
            return flat != null ? flat : sections.legacyFirstEntry(id);
        }
        ConfigurationSection flat = sections.flatRtp(regionId);
        return flat != null ? flat : sections.legacy(regionId);
    }

    private static int clamp(int value, int lo, int hi) {
        return Math.max(lo, Math.min(hi, value));
    }

    private static String trimWorld(String value) {
        return value == null ? "" : value.trim();
    }

    private static RegionSpec.Shape shapeOf(String value, String fallback) {
        try {
            return RegionSpec.Shape.valueOf(value == null ? fallback.toUpperCase(Locale.ROOT)
                    : value.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            try {
                return RegionSpec.Shape.valueOf(fallback.toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException ignored) {
                return RegionSpec.Shape.CIRCLE;
            }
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
}
