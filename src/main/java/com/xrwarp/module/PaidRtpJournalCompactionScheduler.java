package com.xrwarp.module;

import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** 收费 WAL 压缩调度：终态写入阈值触发、周期保留期检查、失败指数退避与有限重试。 */
final class PaidRtpJournalCompactionScheduler {

    interface Hooks {
        boolean needsCompaction();
        boolean compactBlocking();
        void recordCompactionFailure(Throwable failure);
    }

    private final boolean enabled;
    private final ScheduledExecutorService writer;
    private final int compactEveryTerminalWrites;
    private final long maintenanceIntervalMillis;
    private final long retryBaseMillis;
    private final long maxRetryBackoffMillis;
    private final Hooks hooks;
    private int terminalWritesSinceCompact;
    private boolean retryPending;
    private boolean retryScheduled;
    private long retryBackoffMillis;

    PaidRtpJournalCompactionScheduler(boolean enabled, ScheduledExecutorService writer,
                                      int compactEveryTerminalWrites, long maintenanceIntervalMillis,
                                      long retryBaseMillis, long maxRetryBackoffMillis, Hooks hooks) {
        this.enabled = enabled;
        this.writer = writer;
        this.compactEveryTerminalWrites = Math.max(1, compactEveryTerminalWrites);
        this.maintenanceIntervalMillis = Math.max(1L, maintenanceIntervalMillis);
        this.retryBaseMillis = Math.max(1L, retryBaseMillis);
        this.maxRetryBackoffMillis = Math.max(this.retryBaseMillis, maxRetryBackoffMillis);
        this.retryBackoffMillis = this.retryBaseMillis;
        this.hooks = hooks;
    }

    void start() {
        if (!enabled || writer == null) return;
        writer.scheduleWithFixedDelay(this::runScheduledMaintenance,
                maintenanceIntervalMillis, maintenanceIntervalMillis, TimeUnit.MILLISECONDS);
    }

    void onTerminalAppendCommitted() {
        if (!enabled) return;
        terminalWritesSinceCompact++;
        if (terminalWritesSinceCompact >= compactEveryTerminalWrites) compactNow();
    }

    /** 由 writer 单线程调用；成功清零计数并重置退避，失败保留旧文件并安排下一次有限退避。 */
    boolean compactNow() {
        if (!enabled) return true;
        try {
            if (hooks.compactBlocking()) {
                retryPending = false;
                terminalWritesSinceCompact = 0;
                resetRetryBackoff();
                return true;
            }
            scheduleRetryLocked();
            return false;
        } catch (Throwable failure) {
            hooks.recordCompactionFailure(failure);
            scheduleRetryLocked();
            return false;
        }
    }

    private void runScheduledMaintenance() {
        if (!enabled || writer == null || writer.isShutdown()) return;
        try {
            if (!retryPending && !hooks.needsCompaction()) {
                resetRetryBackoff();
                return;
            }
            compactNow();
        } catch (Throwable failure) {
            hooks.recordCompactionFailure(failure);
            scheduleRetryLocked();
        }
    }

    private void resetRetryBackoff() {
        retryBackoffMillis = retryBaseMillis;
    }

    private void scheduleRetryLocked() {
        retryPending = true;
        if (!enabled || writer == null || writer.isShutdown() || retryScheduled) return;
        retryScheduled = true;
        long delay = Math.max(retryBaseMillis, retryBackoffMillis);
        retryBackoffMillis = Math.min(maxRetryBackoffMillis,
                Math.max(retryBaseMillis, retryBackoffMillis > Long.MAX_VALUE / 2
                        ? Long.MAX_VALUE : retryBackoffMillis * 2L));
        try {
            writer.schedule(() -> {
                retryScheduled = false;
                runScheduledMaintenance();
            }, delay, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException ignored) {
            retryScheduled = false;
        }
    }
}
