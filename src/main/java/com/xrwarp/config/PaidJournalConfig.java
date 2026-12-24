package com.xrwarp.config;

import org.bukkit.configuration.file.FileConfiguration;

import java.util.List;

/** 收费 RTP WAL 写超时配置：严格解析默认 5 秒、范围 1~120 秒，越界/非法回退默认并告警。 */
public final class PaidJournalConfig {

    public static final int DEFAULT_WRITE_TIMEOUT_SECONDS = 5;
    public static final int MIN_WRITE_TIMEOUT_SECONDS = 1;
    public static final int MAX_WRITE_TIMEOUT_SECONDS = 120;
    public static final long DEFAULT_WRITE_TIMEOUT_MILLIS = DEFAULT_WRITE_TIMEOUT_SECONDS * 1000L;
    public static final String KEY = "economy.paid-journal.write-timeout-seconds";

    private PaidJournalConfig() {
    }

    public static long parse(FileConfiguration source, List<String> warnings) {
        if (source == null || !source.isSet(KEY)) return DEFAULT_WRITE_TIMEOUT_MILLIS;
        Object raw = source.get(KEY);
        if (raw instanceof Number number
                && Double.isFinite(number.doubleValue())
                && Math.rint(number.doubleValue()) == number.doubleValue()
                && number.doubleValue() >= MIN_WRITE_TIMEOUT_SECONDS
                && number.doubleValue() <= MAX_WRITE_TIMEOUT_SECONDS) {
            return number.longValue() * 1000L;
        }
        if (warnings != null) {
            warnings.add(KEY + " 非法或越界（允许 " + MIN_WRITE_TIMEOUT_SECONDS + ".."
                    + MAX_WRITE_TIMEOUT_SECONDS + " 秒），已拒绝并回退默认值 "
                    + DEFAULT_WRITE_TIMEOUT_SECONDS + " 秒");
        }
        return DEFAULT_WRITE_TIMEOUT_MILLIS;
    }
}
