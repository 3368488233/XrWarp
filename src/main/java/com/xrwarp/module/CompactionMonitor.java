package com.xrwarp.module;

import java.time.Instant;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;

/** 收费 WAL 压缩健康监控：连续失败升级 SEVERE，并提供管理命令可见的计数/时间/耗时。 */
final class CompactionMonitor {

    private final AtomicInteger consecutiveFailures = new AtomicInteger();
    private final AtomicInteger totalFailures = new AtomicInteger();
    private volatile long lastFailureAt;
    private volatile long lastSuccessAt;
    private volatile long lastDurationMillis;
    private volatile String lastFailureMessage = "";
    private volatile boolean escalated;

    void recordFailure(Throwable failure, Logger logger) {
        long now = System.currentTimeMillis();
        String message = failure == null ? "unknown"
                : (failure.getMessage() == null || failure.getMessage().isBlank()
                ? failure.getClass().getName() : failure.getMessage());
        message = sanitize(message);
        if (message.length() > 200) message = message.substring(0, 200);
        int consecutive = consecutiveFailures.incrementAndGet();
        totalFailures.incrementAndGet();
        lastFailureAt = now;
        lastFailureMessage = message;
        logger.warning("收费 RTP 操作日志压缩失败，保留旧文件并继续追加：" + message);
        if (consecutive == PaidRtpJournal.COMPACTION_SEVERE_FAILURE_THRESHOLD) {
            escalated = true;
            logger.severe("收费 RTP 操作日志压缩连续失败达到阈值 "
                    + PaidRtpJournal.COMPACTION_SEVERE_FAILURE_THRESHOLD
                    + " 次，已升级为 SEVERE 告警：" + message
                    + "；请检查磁盘空间/权限与 /xrwarpadmin journal 状态");
        }
    }

    void recordSuccess(long startedNanos) {
        long now = System.currentTimeMillis();
        consecutiveFailures.set(0);
        escalated = false;
        lastSuccessAt = now;
        lastDurationMillis = Math.max(0L, TimeUnit.NANOSECONDS.toMillis(
                System.nanoTime() - startedNanos));
    }

    PaidRtpJournal.CompactionHealth health() {
        return new PaidRtpJournal.CompactionHealth(consecutiveFailures.get(),
                totalFailures.get(), lastFailureAt, lastSuccessAt, lastDurationMillis,
                lastFailureMessage, escalated);
    }

    String statusLine() {
        PaidRtpJournal.CompactionHealth health = health();
        String failureAt = health.lastFailureAt() > 0L
                ? Instant.ofEpochMilli(health.lastFailureAt()) + "(" + health.lastFailureAt() + ")"
                : "无";
        String successAt = health.lastSuccessAt() > 0L
                ? Instant.ofEpochMilli(health.lastSuccessAt()) + "(" + health.lastSuccessAt() + ")"
                : "无";
        String reason = health.lastFailureMessage() == null || health.lastFailureMessage().isBlank()
                ? "无" : health.lastFailureMessage();
        return "连续失败=" + health.consecutiveFailures() + "/"
                + PaidRtpJournal.COMPACTION_SEVERE_FAILURE_THRESHOLD
                + "，总失败=" + health.totalFailures()
                + "，最近失败时间=" + failureAt
                + "，最近成功时间=" + successAt
                + "，最近耗时=" + health.lastDurationMillis() + "ms"
                + "，最近原因=" + reason
                + "，已升级SEVERE=" + (health.escalated() ? "是" : "否");
    }

    private static String sanitize(String value) {
        return value == null ? "" : value.replace('\t', ' ').replace('\n', ' ')
                .replace('\r', ' ');
    }
}
