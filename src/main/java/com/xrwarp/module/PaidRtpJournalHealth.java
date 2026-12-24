package com.xrwarp.module;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Logger;

/** 收费 WAL 的写入硬超时、fail-closed 人工恢复与压缩健康观测。 */
final class PaidRtpJournalHealth {

    private final long writeTimeoutMillis;
    private final Logger logger;
    private final CompactionMonitor compactionMonitor = new CompactionMonitor();
    private final AtomicLong writeTimeouts = new AtomicLong();
    private volatile boolean available = true;
    private volatile long lastWriteTimeoutAt;
    private volatile long lastResumeAt;
    private volatile String lastResumeOperator = "";

    PaidRtpJournalHealth(long writeTimeoutMillis, Logger logger) {
        this.writeTimeoutMillis = Math.max(1L, writeTimeoutMillis);
        this.logger = logger;
    }

    boolean available() {
        return available;
    }

    long writeTimeoutMillis() {
        return writeTimeoutMillis;
    }

    void markLoadFailed() {
        available = false;
    }

    boolean writeUnavailable(boolean persistent) {
        return persistent && !available;
    }

    void onWriteTimeout(String operation) {
        long count = writeTimeouts.incrementAndGet();
        lastWriteTimeoutAt = System.currentTimeMillis();
        if (available) {
            available = false;
            logger.severe("收费 RTP 操作日志" + operation + "超时（硬上界 "
                    + writeTimeoutMillis + "ms），已立即 fail-closed 暂停收费传送与所有后续写入；"
                    + "请检查磁盘/文件系统，恢复后由管理员执行 /xrwarpadmin journal resume。"
                    + "超时次数=" + count);
        } else {
            logger.warning("收费 RTP 操作日志" + operation + "在已 fail-closed 状态下超时，次数=" + count);
        }
    }

    /** 人工恢复 fail-closed：不自动重试，必须由受权限审计的管理员/控制台触发。 */
    boolean resume(String operator, int pendingCount) {
        String cleanOperator = operator == null ? "" : operator.replace('\t', ' ')
                .replace('\n', ' ').replace('\r', ' ').trim();
        if (cleanOperator.isBlank()) cleanOperator = "unknown";
        long now = System.currentTimeMillis();
        boolean wasUnavailable = !available;
        available = true;
        lastResumeAt = now;
        lastResumeOperator = cleanOperator;
        logger.info("收费 RTP 操作日志人工恢复审计：操作者=" + cleanOperator
                + " 时间=" + now + " 原状态=" + (wasUnavailable ? "fail-closed" : "可用")
                + " 新状态=可用 未决记录数=" + pendingCount);
        return wasUnavailable;
    }

    long writeTimeoutCount() {
        return writeTimeouts.get();
    }

    long lastWriteTimeoutAt() {
        return lastWriteTimeoutAt;
    }

    PaidRtpJournal.CompactionHealth compactionHealth() {
        return compactionMonitor.health();
    }

    String compactionStatusLine() {
        return compactionMonitor.statusLine() + "，写入超时=" + writeTimeoutCount()
                + "，最近写入超时时间=" + (lastWriteTimeoutAt > 0L ? lastWriteTimeoutAt : "无")
                + "，写入超时可接受上界=" + writeTimeoutMillis + "ms"
                + "，最近人工恢复时间=" + (lastResumeAt > 0L ? lastResumeAt : "无")
                + "，最近人工恢复操作者="
                + (lastResumeOperator.isBlank() ? "无" : lastResumeOperator);
    }

    void recordCompactionFailure(Throwable failure) {
        compactionMonitor.recordFailure(failure, logger);
    }

    void recordCompactionSuccess(long startedNanos) {
        compactionMonitor.recordSuccess(startedNanos);
    }

    static long defaultRetryBaseMillis() {
        return TimeUnit.MINUTES.toMillis(5);
    }
}
