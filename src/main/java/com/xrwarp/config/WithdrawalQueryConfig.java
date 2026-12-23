package com.xrwarp.config;

import org.bukkit.configuration.file.FileConfiguration;

import java.util.List;
import java.util.Locale;

/** 可选交易核验 SPI 的配置解析：Boolean 返回语义必须显式声明，缺省/非法一律 unknown。 */
final class WithdrawalQueryConfig {

    private WithdrawalQueryConfig() {
    }

    static String parseBooleanMeans(FileConfiguration source, List<String> warnings) {
        if (source == null || !source.isSet("economy.withdrawal-query.boolean-means")) {
            return "unknown";
        }
        Object raw = source.get("economy.withdrawal-query.boolean-means");
        if (raw instanceof String value) {
            String normalized = value.trim().toLowerCase(Locale.ROOT);
            if (normalized.equals("unknown") || normalized.equals("charged")) {
                return normalized;
            }
        }
        if (warnings != null) {
            warnings.add("economy.withdrawal-query.boolean-means 非法（只允许 unknown 或 charged），"
                    + "已按未声明处理：Boolean 返回值一律按 UNKNOWN 保留未决");
        }
        return "unknown";
    }
}
