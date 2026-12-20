package com.xrwarp.config;

import com.xrwarp.random.BiomeRules;
import com.xrwarp.random.RegionSpec;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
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
 * worlds.yml（按世界分表）+ 旧版 config.yml 的 rtp.worlds / rtp.regions 解析器。
 * 新文件优先级最高；旧段继续兼容读取，保证升级不丢已有世界配置。
 */
final class WorldSettingsLoader {

    private final Plugin plugin;
    private final FileConfiguration cfg;
    private final FileConfiguration worldsCfg;
    private volatile Map<String, ConfigurationSection> worldsFileEntriesCache;
    private volatile Map<String, XrConfig.RtpWorld> worldsCache;
    private volatile Map<String, RegionSpec> rtpRegionCache;
    private final Map<String, BiomeRules> biomeRuleCache = new ConcurrentHashMap<>();

    WorldSettingsLoader(Plugin plugin, FileConfiguration cfg, FileConfiguration worldsCfg) {
        this.plugin = plugin;
        this.cfg = cfg;
        this.worldsCfg = worldsCfg == null ? new YamlConfiguration() : worldsCfg;
    }

    /** 新 worlds.yml 的分区表；顶层保留键 version 不当作世界。 */
    private Map<String, ConfigurationSection> worldsFileEntries() {
        Map<String, ConfigurationSection> cached = worldsFileEntriesCache;
        if (cached != null) return cached;
        Map<String, ConfigurationSection> out = new LinkedHashMap<>();
        for (String key : worldsCfg.getKeys(false)) {
            if (key == null || key.isBlank() || "version".equalsIgnoreCase(key)
                    || "first-entry".equalsIgnoreCase(key)) continue;
            ConfigurationSection section = worldsCfg.getConfigurationSection(key);
            if (section != null) out.put(key, section);
        }
        Map<String, ConfigurationSection> immutable = Collections.unmodifiableMap(out);
        worldsFileEntriesCache = immutable;
        return immutable;
    }

    /** worlds.yml 顶层 first-entry 段：每个子段是一个独立世界的首次进入配置。 */
    private Map<String, ConfigurationSection> firstEntryEntries() {
        ConfigurationSection root = worldsCfg.getConfigurationSection("first-entry");
        if (root == null) return Map.of();
        Map<String, ConfigurationSection> out = new LinkedHashMap<>();
        for (String key : root.getKeys(false)) {
            if (key == null || key.isBlank()) continue;
            ConfigurationSection section = root.getConfigurationSection(key);
            if (section != null) out.put(key, section);
        }
        return Collections.unmodifiableMap(out);
    }

    /** 按世界首次进入配置；每个配置项生成独立区域 id，绝不混入 RTP 目标表。 */
    Map<String, XrConfig.WorldFirstEntrySettings> worldFirstEntries(XrConfig.PoolSettings pool,
                                                                     int defaultMinY, int defaultMaxY) {
        Map<String, XrConfig.WorldFirstEntrySettings> out = new LinkedHashMap<>();
        for (Map.Entry<String, ConfigurationSection> entry : firstEntryEntries().entrySet()) {
            String id = entry.getKey().trim();
            ConfigurationSection section = entry.getValue();
            if (id.isEmpty() || !section.getBoolean("enabled", true)) continue;
            String world = trimWorld(section.getString("world", id));
            if (world.isEmpty()) world = id;
            String regionId = "first-entry:" + id;
            RegionSpec region = buildRegion(regionId, section, pool, defaultMinY, defaultMaxY,
                    0, 7000, Math.max(1, Math.min(8, pool.targetSize())));
            int timeoutMs = clamp(section.getInt("timeout-ms", 3000), 500, 15_000);
            out.put(regionId, new XrConfig.WorldFirstEntrySettings(id, regionId, world,
                    region, section.getBoolean("send-message", true), timeoutMs));
        }
        return Collections.unmodifiableMap(out);
    }

    /** 简单世界目标表：旧版 rtp.worlds 先加载，新 worlds.yml 同名项覆盖。 */
    Map<String, XrConfig.RtpWorld> worldsMap() {
        Map<String, XrConfig.RtpWorld> cached = worldsCache;
        if (cached != null) return cached;
        Map<String, XrConfig.RtpWorld> worlds = new LinkedHashMap<>();
        ConfigurationSection section = cfg.getConfigurationSection("rtp.worlds");
        if (section != null) {
            for (String name : section.getKeys(false)) {
                ConfigurationSection worldSection = section.getConfigurationSection(name);
                if (worldSection == null) continue;
                worlds.put(name.toLowerCase(Locale.ROOT), parseWorld(name, worldSection));
            }
        }
        for (Map.Entry<String, ConfigurationSection> entry : worldsFileEntries().entrySet()) {
            String key = entry.getKey();
            if ("join".equalsIgnoreCase(key)) {
                plugin.getLogger().warning("worlds.yml 的 join 是保留区域，已忽略；首次进服请配置 join 段");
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
            // 新 worlds.yml 同名目标完全覆盖旧段：即使没写延迟也继承全局默认，不混用旧配置。
            ConfigurationSection newEntry = worldsFileEntry(regionId);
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
            ConfigurationSection newEntry = worldsFileEntry(regionId);
            if (newEntry != null) {
                if (newEntry.contains("animation")) return newEntry.getBoolean("animation", true);
                return worldsFileAnimationByWorldName(worldName);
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
        Boolean newByWorld = worldsFileAnimationByWorldName(worldName);
        if (newByWorld != null) return newByWorld;
        Boolean legacyRegionByWorld = legacyRegionAnimationByWorld(worldName);
        if (legacyRegionByWorld != null) return legacyRegionByWorld;
        return legacyWorldAnimationByWorld(worldName);
    }

    private ConfigurationSection worldsFileEntry(String id) {
        if (id == null || id.isBlank()) return null;
        String wanted = id.trim();
        for (Map.Entry<String, ConfigurationSection> entry : worldsFileEntries().entrySet()) {
            if (entry.getKey().equalsIgnoreCase(wanted)) return entry.getValue();
        }
        return null;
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
        for (Map.Entry<String, ConfigurationSection> entry : worldsFileEntries().entrySet()) {
            if ("join".equalsIgnoreCase(entry.getKey())) continue;
            ConfigurationSection section = entry.getValue();
            if (!section.getBoolean("enabled", true)) continue;
            String world = worldOf(entry.getKey(), section);
            if (!world.equalsIgnoreCase(wanted)) continue;
            Integer delay = explicitDelay(section);
            if (delay != null) return delay;
        }
        return null;
    }

    private Boolean worldsFileAnimationByWorldName(String worldName) {
        if (worldName == null || worldName.isBlank()) return null;
        String wanted = worldName.trim();
        for (Map.Entry<String, ConfigurationSection> entry : worldsFileEntries().entrySet()) {
            if ("join".equalsIgnoreCase(entry.getKey())) continue;
            ConfigurationSection section = entry.getValue();
            if (!section.contains("animation")) continue;
            if (worldOf(entry.getKey(), section).equalsIgnoreCase(wanted)) {
                return section.getBoolean("animation", true);
            }
        }
        return null;
    }

    private Integer legacyRegionDelayByWorld(String worldName) {
        ConfigurationSection section = cfg.getConfigurationSection("rtp.regions");
        if (section == null || worldName == null || worldName.isBlank()) return null;
        String wanted = worldName.trim();
        for (String id : section.getKeys(false)) {
            if ("join".equalsIgnoreCase(id) || worldsFileEntry(id) != null) continue;
            ConfigurationSection region = section.getConfigurationSection(id);
            if (region == null) continue;
            Integer delay = explicitDelay(region);
            if (delay != null && worldOf(id, region).equalsIgnoreCase(wanted)) return delay;
        }
        return null;
    }

    private Boolean legacyRegionAnimationByWorld(String worldName) {
        ConfigurationSection section = cfg.getConfigurationSection("rtp.regions");
        if (section == null || worldName == null || worldName.isBlank()) return null;
        String wanted = worldName.trim();
        for (String id : section.getKeys(false)) {
            if ("join".equalsIgnoreCase(id) || worldsFileEntry(id) != null) continue;
            ConfigurationSection region = section.getConfigurationSection(id);
            if (region == null || !region.contains("animation")) continue;
            if (worldOf(id, region).equalsIgnoreCase(wanted)) return region.getBoolean("animation", true);
        }
        return null;
    }

    private Integer legacyWorldDelayByWorld(String worldName) {
        ConfigurationSection section = cfg.getConfigurationSection("rtp.worlds");
        if (section == null || worldName == null || worldName.isBlank()) return null;
        String wanted = worldName.trim();
        for (String id : section.getKeys(false)) {
            if ("join".equalsIgnoreCase(id) || worldsFileEntry(id) != null) continue;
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

    private Boolean legacyWorldAnimationByWorld(String worldName) {
        ConfigurationSection section = cfg.getConfigurationSection("rtp.worlds");
        if (section == null || worldName == null || worldName.isBlank()) return null;
        String wanted = worldName.trim();
        for (String id : section.getKeys(false)) {
            if ("join".equalsIgnoreCase(id) || worldsFileEntry(id) != null) continue;
            ConfigurationSection legacy = section.getConfigurationSection(id);
            if (legacy == null || !legacy.contains("animation")) continue;
            XrConfig.RtpWorld world = parseWorld(id, legacy);
            if (world.worldName().equalsIgnoreCase(wanted)) return world.animationEnabled();
        }
        return null;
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
        Map<String, ConfigurationSection> worldsFile = worldsFileEntries();

        // 1) 新 worlds.yml：所有形状都支持，优先级最高。
        for (Map.Entry<String, ConfigurationSection> entry : worldsFile.entrySet()) {
            String id = entry.getKey();
            if ("join".equalsIgnoreCase(id)) continue;
            ConfigurationSection region = entry.getValue();
            if (!region.getBoolean("enabled", true)) continue;
            out.put(id, buildRegion(id, region, pool, defaultMinY, defaultMaxY));
        }

        // 2) 旧版 rtp.regions：同名被 worlds.yml 覆盖，其余照旧工作。
        ConfigurationSection section = cfg.getConfigurationSection("rtp.regions");
        if (section != null) {
            for (String id : section.getKeys(false)) {
                if ("join".equalsIgnoreCase(id)) {
                    plugin.getLogger().warning("rtp.regions.join 是保留区域，已忽略；首次进服请配置 join 段");
                    continue;
                }
                if (worldsFileEntry(id) != null || containsIgnoreCase(out, id)) continue;
                ConfigurationSection region = section.getConfigurationSection(id);
                if (region == null) continue;
                out.put(id, buildRegion(id, region, pool, defaultMinY, defaultMaxY));
            }
        }

        // 3) 旧版 rtp.worlds：未被 worlds.yml / rtp.regions 覆盖的简单世界目标。
        for (Map.Entry<String, XrConfig.RtpWorld> entry : worldsMap().entrySet()) {
            String id = entry.getKey();
            if ("join".equalsIgnoreCase(id)) {
                plugin.getLogger().warning("rtp.worlds.join 是保留区域，已忽略");
                continue;
            }
            if (worldsFileEntry(id) != null || containsIgnoreCase(out, id)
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

    private RegionSpec buildRegion(String id, ConfigurationSection section,
                                   XrConfig.PoolSettings pool,
                                   int defaultMinY, int defaultMaxY) {
        return buildRegion(id, section, pool, defaultMinY, defaultMaxY, 1000, 7000,
                pool.targetSize());
    }

    private RegionSpec buildRegion(String id, ConfigurationSection section,
                                   XrConfig.PoolSettings pool,
                                   int defaultMinY, int defaultMaxY,
                                   int defaultMinRadius, int defaultMaxRadius,
                                   int defaultPoolSize) {
        String world = trimWorld(section.getString("world", id));
        if (world.isEmpty()) world = id;
        RegionSpec.Shape shape = shapeOf(section.getString("shape", "circle"));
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
            int minX = clamp(section.getInt("min-x", -7000), -30_000_000, 30_000_000);
            int maxX = clamp(section.getInt("max-x", 7000), -30_000_000, 30_000_000);
            int minZ = clamp(section.getInt("min-z", -7000), -30_000_000, 30_000_000);
            int maxZ = clamp(section.getInt("max-z", 7000), -30_000_000, 30_000_000);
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
        // 新 worlds.yml 显式写了 biomes / biome-weights 时优先；没写则继续兼容旧配置。
        ConfigurationSection section = regionSection(regionId);
        if (section == null || (!section.contains("biomes") && !section.contains("biome-weights"))) {
            section = cfg.getConfigurationSection("rtp.regions." + regionId);
            if (section == null) {
                section = cfg.getConfigurationSection("rtp.worlds." + regionId);
            } else if (!section.contains("biomes") && !section.contains("biome-weights")) {
                ConfigurationSection legacyWorld = cfg.getConfigurationSection("rtp.worlds." + regionId);
                if (legacyWorld != null) section = legacyWorld;
            }
        }
        if (section == null) return new BiomeRules(Set.of(), Map.of());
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
            return firstEntryEntries().get(regionId.substring("first-entry:".length()));
        }
        return worldsCfg.getConfigurationSection(regionId);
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
}
