package com.xrwarp.config;

import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.Plugin;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * worlds.yml 的新旧两种结构视图与大小写无关索引。
 *
 * <p>新版“一世界一配置块”：顶层 key 是真实世界名，字段带 {@code rtp-} /
 * {@code first-entry-} 前缀。这里一次性把新版世界块剥离前缀转成只读归一化视图并缓存，
 * 后续每次重载/命令解析只做 O(1) 哈希查找，不再重复扫描 YAML 或构造临时配置。</p>
 */
final class FlatWorldSections {

    static final String RTP_PREFIX = "rtp-";
    static final String FIRST_ENTRY_PREFIX = "first-entry-";

    private final Plugin plugin;
    private final FileConfiguration worldsCfg;
    private volatile Map<String, ConfigurationSection> flatEntriesCache;
    private volatile Map<String, ConfigurationSection> legacyEntriesCache;
    private volatile Map<String, ConfigurationSection> flatRtpCache;
    private volatile Map<String, ConfigurationSection> flatFirstEntryCache;
    private volatile Map<String, ConfigurationSection> legacyFirstEntryCache;
    private volatile Map<String, ConfigurationSection> flatRtpByLower;
    private volatile Map<String, ConfigurationSection> legacyByLower;
    private volatile Map<String, ConfigurationSection> flatFirstEntryByLower;
    private volatile Map<String, ConfigurationSection> legacyFirstEntryByLower;

    FlatWorldSections(Plugin plugin, FileConfiguration worldsCfg) {
        this.plugin = plugin;
        this.worldsCfg = worldsCfg == null ? new YamlConfiguration() : worldsCfg;
    }

    /** 新版扁平世界块：顶层 key 即世界名，且下面出现 rtp-* 或 first-entry-* 字段。 */
    synchronized Map<String, ConfigurationSection> flatEntries() {
        Map<String, ConfigurationSection> cached = flatEntriesCache;
        if (cached != null) return cached;
        Map<String, ConfigurationSection> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> raw : worldsCfg.getValues(false).entrySet()) {
            String key = raw.getKey();
            if (isReservedTopLevel(key) || !(raw.getValue() instanceof ConfigurationSection section)) continue;
            if (isFlatWorldSection(section)) out.put(key, section);
        }
        Map<String, ConfigurationSection> immutable = Collections.unmodifiableMap(out);
        flatEntriesCache = immutable;
        return immutable;
    }

    /** 旧版区域 id 顶层块（无前缀字段）。 */
    synchronized Map<String, ConfigurationSection> legacyEntries() {
        Map<String, ConfigurationSection> cached = legacyEntriesCache;
        if (cached != null) return cached;
        Map<String, ConfigurationSection> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> raw : worldsCfg.getValues(false).entrySet()) {
            String key = raw.getKey();
            if (isReservedTopLevel(key) || !(raw.getValue() instanceof ConfigurationSection section)) continue;
            if (!isFlatWorldSection(section)) out.put(key, section);
        }
        Map<String, ConfigurationSection> immutable = Collections.unmodifiableMap(out);
        legacyEntriesCache = immutable;
        return immutable;
    }

    private static boolean isReservedTopLevel(String key) {
        return key == null || key.isBlank() || "version".equalsIgnoreCase(key)
                || "first-entry".equalsIgnoreCase(key);
    }

    private static boolean isFlatWorldSection(ConfigurationSection section) {
        for (String key : section.getKeys(false)) {
            if (key != null && (key.startsWith(RTP_PREFIX) || key.startsWith(FIRST_ENTRY_PREFIX))) {
                return true;
            }
        }
        return false;
    }

    /** 新版世界块中 RTP 字段转成旧解析器使用的无前缀视图（key 仍是世界名）。 */
    synchronized Map<String, ConfigurationSection> flatRtpSections() {
        Map<String, ConfigurationSection> cached = flatRtpCache;
        if (cached != null) return cached;
        Map<String, ConfigurationSection> out = new LinkedHashMap<>();
        for (Map.Entry<String, ConfigurationSection> entry : flatEntries().entrySet()) {
            String worldName = entry.getKey().trim();
            ConfigurationSection raw = entry.getValue();
            ConfigurationSection view = prefixedView(raw, RTP_PREFIX);
            if (view == null) continue;
            view.set("world", worldName);
            view.set("enabled", raw.getBoolean("rtp-enabled", true));
            if (raw.contains("rtp-cost")) {
                Object cost = raw.get("rtp-cost");
                if (cost instanceof Number number) {
                    double value = number.doubleValue();
                    if (Double.isFinite(value) && value >= 0.0) {
                        view.set("cost", value);
                    } else {
                        warnInvalidCost(worldName);
                        view.set("cost", 0.0);
                    }
                } else {
                    warnInvalidCost(worldName);
                    view.set("cost", 0.0);
                }
            }
            out.put(worldName, view);
        }
        Map<String, ConfigurationSection> immutable = Collections.unmodifiableMap(out);
        flatRtpCache = immutable;
        return immutable;
    }

    private void warnInvalidCost(String worldName) {
        plugin.getLogger().warning("worlds.yml 世界 " + worldName
                + " 的 rtp-cost 不是有效的非负数字，已按 0（免费）处理");
    }

    /** 新版世界块中开启 first-entry 的字段视图；只有显式 first-entry-enabled: true 才生效。 */
    synchronized Map<String, ConfigurationSection> flatFirstEntrySections() {
        Map<String, ConfigurationSection> cached = flatFirstEntryCache;
        if (cached != null) return cached;
        Map<String, ConfigurationSection> out = new LinkedHashMap<>();
        for (Map.Entry<String, ConfigurationSection> entry : flatEntries().entrySet()) {
            String worldName = entry.getKey().trim();
            ConfigurationSection raw = entry.getValue();
            if (!raw.contains("first-entry-enabled")
                    && !hasPrefixKey(raw, FIRST_ENTRY_PREFIX)) continue;
            if (!raw.getBoolean("first-entry-enabled", false)) continue;
            ConfigurationSection view = prefixedView(raw, FIRST_ENTRY_PREFIX);
            if (view == null) view = new YamlConfiguration();
            view.set("world", worldName);
            view.set("enabled", true);
            out.put(worldName, view);
        }
        Map<String, ConfigurationSection> immutable = Collections.unmodifiableMap(out);
        flatFirstEntryCache = immutable;
        return immutable;
    }

    private static boolean hasPrefixKey(ConfigurationSection section, String prefix) {
        for (String key : section.getKeys(false)) {
            if (key != null && key.startsWith(prefix)) return true;
        }
        return false;
    }

    /** 将 section 中带 prefix 的字段剥离前缀并复制成独立 YAML 视图；没有匹配字段返回 null。 */
    private static ConfigurationSection prefixedView(ConfigurationSection section, String prefix) {
        boolean found = false;
        YamlConfiguration out = new YamlConfiguration();
        for (String key : section.getKeys(false)) {
            if (key == null || !key.startsWith(prefix)) continue;
            found = true;
            String stripped = key.substring(prefix.length());
            if (stripped.isEmpty()) continue;
            Object value = section.get(key);
            if (value instanceof ConfigurationSection nested) {
                copyLeaves(nested, out.createSection(stripped));
            } else {
                out.set(stripped, value);
            }
        }
        return found ? out : null;
    }

    private static void copyLeaves(ConfigurationSection src, ConfigurationSection dst) {
        for (String key : src.getKeys(false)) {
            Object value = src.get(key);
            if (value instanceof ConfigurationSection nested) {
                copyLeaves(nested, dst.createSection(key));
            } else {
                dst.set(key, value);
            }
        }
    }

    /** 旧版 worlds.yml 顶层 first-entry 子段。 */
    synchronized Map<String, ConfigurationSection> legacyFirstEntryEntries() {
        Map<String, ConfigurationSection> cached = legacyFirstEntryCache;
        if (cached != null) return cached;
        ConfigurationSection root = worldsCfg.getConfigurationSection("first-entry");
        if (root == null) {
            legacyFirstEntryCache = Map.of();
            return legacyFirstEntryCache;
        }
        Map<String, ConfigurationSection> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> raw : root.getValues(false).entrySet()) {
            String key = raw.getKey();
            if (key == null || key.isBlank() || !(raw.getValue() instanceof ConfigurationSection section)) continue;
            out.put(key, section);
        }
        Map<String, ConfigurationSection> immutable = Collections.unmodifiableMap(out);
        legacyFirstEntryCache = immutable;
        return immutable;
    }

    /** 新版或旧版顶层世界/区域配置查找（新版优先），O(1)。 */
    ConfigurationSection entry(String id) {
        if (id == null || id.isBlank()) return null;
        String key = normalize(id);
        ConfigurationSection flat = flatRtpByLower().get(key);
        return flat != null ? flat : legacyByLower().get(key);
    }

    /** 仅新版 RTP 世界块查找，O(1)。 */
    ConfigurationSection flatRtp(String name) {
        return name == null || name.isBlank() ? null : flatRtpByLower().get(normalize(name));
    }

    /** 旧版顶层区域块查找，O(1)。 */
    ConfigurationSection legacy(String id) {
        return id == null || id.isBlank() ? null : legacyByLower().get(normalize(id));
    }

    /** 旧版顶层 first-entry 子段查找，O(1)。 */
    ConfigurationSection legacyFirstEntry(String id) {
        if (id == null || id.isBlank()) return null;
        return legacyFirstEntryByLower().get(normalize(id));
    }

    /** 新版开启的首次进入子段查找，O(1)。 */
    ConfigurationSection flatFirstEntry(String id) {
        if (id == null || id.isBlank()) return null;
        return flatFirstEntryByLower().get(normalize(id));
    }

    private Map<String, ConfigurationSection> flatRtpByLower() {
        Map<String, ConfigurationSection> cached = flatRtpByLower;
        if (cached != null) return cached;
        Map<String, ConfigurationSection> out = index(flatRtpSections());
        flatRtpByLower = out;
        return out;
    }

    private Map<String, ConfigurationSection> legacyByLower() {
        Map<String, ConfigurationSection> cached = legacyByLower;
        if (cached != null) return cached;
        Map<String, ConfigurationSection> out = index(legacyEntries());
        legacyByLower = out;
        return out;
    }

    private Map<String, ConfigurationSection> legacyFirstEntryByLower() {
        Map<String, ConfigurationSection> cached = legacyFirstEntryByLower;
        if (cached != null) return cached;
        Map<String, ConfigurationSection> out = index(legacyFirstEntryEntries());
        legacyFirstEntryByLower = out;
        return out;
    }

    private Map<String, ConfigurationSection> flatFirstEntryByLower() {
        Map<String, ConfigurationSection> cached = flatFirstEntryByLower;
        if (cached != null) return cached;
        Map<String, ConfigurationSection> out = index(flatFirstEntrySections());
        flatFirstEntryByLower = out;
        return out;
    }

    private static Map<String, ConfigurationSection> index(Map<String, ConfigurationSection> source) {
        Map<String, ConfigurationSection> out = new java.util.HashMap<>(source.size() * 2);
        for (Map.Entry<String, ConfigurationSection> entry : source.entrySet()) {
            out.put(normalize(entry.getKey()), entry.getValue());
        }
        return Collections.unmodifiableMap(out);
    }

    private static String normalize(String value) {
        return value.trim().toLowerCase(Locale.ROOT);
    }
}
