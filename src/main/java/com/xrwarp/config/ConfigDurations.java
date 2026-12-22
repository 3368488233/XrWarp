package com.xrwarp.config;

import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.plugin.Plugin;

import java.util.Locale;

/**
 * 配置时长统一读取器：所有面向用户的时间配置使用秒（支持 0.8、1.1、2.4 等小数），
 * 内部仍换算为毫秒/秒整数供既有逻辑与公共 API 使用。
 *
 * <p>2.3.5 起默认模板只展示 {@code *-seconds} 键；旧配置里的 {@code *-ms} 键继续只读兼容：
 * 只有用户文件里真的写了新键才优先读新键，否则回退旧键，最后才使用默认值。
 * 这里用 {@code contains(key, true)} 忽略 JavaPlugin 合并进来的资源默认值，
 * 避免旧配置缺少新键时被默认模板误判为“已设置”。</p>
 */
final class ConfigDurations {

    private ConfigDurations() {
    }

    /**
     * 读取秒配置并换算成毫秒；支持旧毫秒键回退与上下限 clamp。
     *
     * @param section      配置段（主配置 FileConfiguration 或 worlds 世界子段）
     * @param secondsKey   新键（例如 join.prepare-timeout-seconds 或 timeout-seconds）
     * @param legacyMsKey  旧键（例如 join.prepare-timeout-ms 或 timeout-ms），没有则传 null
     * @param defaultSeconds 两者都缺失时的默认秒数
     * @param minMs        最小毫秒值
     * @param maxMs        最大毫秒值
     * @param label        日志中显示的配置项名
     */
    static int millis(Plugin plugin, ConfigurationSection section,
                      String secondsKey, String legacyMsKey, double defaultSeconds,
                      int minMs, int maxMs, String label) {
        boolean hasSeconds = section.contains(secondsKey, true);
        boolean hasLegacy = legacyMsKey != null && section.contains(legacyMsKey, true);
        if (hasSeconds) {
            Object raw = section.get(secondsKey);
            return parse(plugin, raw, true, defaultSeconds, minMs, maxMs, label);
        }
        if (hasLegacy) {
            Object raw = section.get(legacyMsKey);
            return parse(plugin, raw, false, defaultSeconds, minMs, maxMs, label);
        }
        return clampMillis(defaultSeconds, true, minMs, maxMs);
    }

    /** 某键在用户文件里是否真实存在（忽略资源默认值）。 */
    static boolean has(ConfigurationSection section, String key) {
        return section.contains(key, true);
    }

    private static int parse(Plugin plugin, Object raw, boolean seconds, double defaultSeconds,
                             int minMs, int maxMs, String label) {
        double value = Double.NaN;
        if (raw instanceof Number number) {
            value = number.doubleValue();
        } else if (raw instanceof String text) {
            String trimmed = text.trim();
            if (!trimmed.isEmpty()) {
                try {
                    value = Double.parseDouble(trimmed);
                } catch (NumberFormatException ignored) {
                    // 下面统一按非法值处理
                }
            }
        }
        if (!Double.isFinite(value)) {
            if (plugin != null && plugin.getLogger() != null) {
                plugin.getLogger().warning("配置 " + label + " 不是有效数字，已回退默认值 "
                        + String.format(Locale.ROOT, "%.3f", defaultSeconds) + " 秒");
            }
            return clampMillis(defaultSeconds, true, minMs, maxMs);
        }
        return clampMillis(value, seconds, minMs, maxMs);
    }

    private static int clampMillis(double value, boolean seconds, int minMs, int maxMs) {
        double millis = seconds ? value * 1000.0 : value;
        // 比较运算同时覆盖 ±Infinity：负溢出落到下限、正溢出落到上限；NaN 不会来自调用方
        // （parse 已用 isFinite 拦截，默认值也都是有限数）。
        if (millis <= minMs) return minMs;
        if (millis >= maxMs) return maxMs;
        return (int) Math.round(millis);
    }
}
