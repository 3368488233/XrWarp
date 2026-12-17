package com.xrwarp.util;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * 可选兼容/清理路径的统一限流日志。
 *
 * <p>旧版本静默吞掉反射适配、玩家状态恢复、
 * 第三方插件探测等隔离路径的异常；这里保留“可选路径不阻断主流程”的语义，
 * 但每个调用点每 60 秒至少记录一次带上下文的告警，避免线上问题完全不可见，
 * 同时防止高频热路径刷屏。核心业务异常不得使用本工具，必须显式处理并返回失败。</p>
 */
public final class CatchLog {

    private static final long THROTTLE_NANOS = 60_000_000_000L;
    private static final ConcurrentHashMap<String, AtomicLong> LAST = new ConcurrentHashMap<>();
    private static final Logger LOGGER = Logger.getLogger("XrWarp");

    private CatchLog() {
    }

    public static void suppressed(String owner, String action, Throwable failure) {
        String key = owner + "#" + action;
        AtomicLong last = LAST.computeIfAbsent(key, ignored -> new AtomicLong(Long.MIN_VALUE));
        long now = System.nanoTime();
        long previous = last.get();
        if (previous != Long.MIN_VALUE && now - previous < THROTTLE_NANOS) return;
        if (!last.compareAndSet(previous, now)) return;
        String detail = failure == null ? "unknown" : failure.getClass().getSimpleName()
                + (failure.getMessage() == null ? "" : ": " + failure.getMessage());
        LOGGER.log(Level.WARNING, "[限流日志] " + key + " 可选路径已隔离：" + detail, failure);
    }

    /** 测试/诊断：重置限流时间戳（仅当前插件生命周期需要时调用）。 */
    public static void reset() {
        LAST.clear();
    }
}
