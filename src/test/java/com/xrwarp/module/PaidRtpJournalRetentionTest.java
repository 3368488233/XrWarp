package com.xrwarp.module;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** P2-1：收费 RTP 日志的内存索引硬上限、终态保留窗口、原子压缩与压缩半途失败保护。 */
public final class PaidRtpJournalRetentionTest {

    private static final UUID PLAYER = UUID.fromString("00000000-0000-0000-0000-000000000001");

    @TempDir
    Path tempDir;

    @Test
    void hundredThousandTerminalRecordsStayBoundedCompactedAndKeepPending() throws Exception {
        Path file = tempDir.resolve("paid-100k.tsv");
        long now = System.currentTimeMillis();
        try (BufferedWriter writer = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
            writer.write("# header\n");
            writer.write(line("op-pending", PaidRtpJournal.State.BEGIN, now, "freeze:op-pending"));
            for (int i = 0; i < 100_000; i++) {
                writer.write(line("op-terminal-" + i, PaidRtpJournal.State.SUCCESS, now, ""));
            }
        }
        long beforeBytes = Files.size(file);
        try (PaidRtpJournal journal = new PaidRtpJournal(file, quietLogger("Retention100k"))) {
            assertTrue(journal.available(), "100,000 条终态日志必须能正常加载");
            assertTrue(journal.retainedTerminalCount() <= PaidRtpJournal.MAX_TERMINAL_RECORDS,
                    "终态内存索引必须受硬上限约束，实际 " + journal.retainedTerminalCount());
            assertTrue(journal.retainedRecordCount() <= PaidRtpJournal.MAX_TERMINAL_RECORDS + 1,
                    "总内存记录数不得超过终态上限 + 未决，实际 " + journal.retainedRecordCount());
            List<PaidRtpJournal.Operation> pending = journal.pending();
            assertEquals(1, pending.size(), "未决记录必须完整保留");
            assertEquals("op-pending", pending.get(0).operationId());
            assertEquals(PaidRtpJournal.State.BEGIN, journal.operation("op-pending").state());
            long afterLines = Files.lines(file, StandardCharsets.UTF_8).count();
            assertTrue(afterLines <= PaidRtpJournal.MAX_TERMINAL_RECORDS + 2L,
                    "文件必须压缩为表头 + 未决 + 窗口内终态，实际行数 " + afterLines);
            long afterBytes = Files.size(file);
            assertTrue(afterBytes < beforeBytes / 10,
                    "100,000 条终态文件必须显著压缩，压缩前 " + beforeBytes + " 压缩后 " + afterBytes);
        }
    }

    @Test
    void compactionCrashBeforeAtomicMovePreservesOldFileAndPending() throws Exception {
        Path file = tempDir.resolve("paid-crash.tsv");
        List<String> logs = new CopyOnWriteArrayList<>();
        Logger logger = capturingLogger("CompactionCrashLogger", logs);
        String pendingId = "op-pending-crash";
        try (PaidRtpJournal journal = new PaidRtpJournal(file, logger)) {
            journal.begin(operation(pendingId, 10, System.currentTimeMillis()));
            for (int i = 0; i < 12; i++) {
                String id = "op-terminal-crash-" + i;
                journal.begin(operation(id, 10, System.currentTimeMillis()));
                journal.markFailed(id).get(5, TimeUnit.SECONDS);
            }
            journal.flush().get(5, TimeUnit.SECONDS);
            long linesBefore = Files.lines(file, StandardCharsets.UTF_8).count();
            journal.setCompactionHook(ignored -> {
                throw new IllegalStateException("模拟压缩中崩溃");
            });
            ExecutionException error = assertThrows(ExecutionException.class,
                    () -> journal.compact().get(5, TimeUnit.SECONDS));
            assertTrue(String.valueOf(error.getCause().getMessage()).contains("压缩失败"));
            assertTrue(logs.stream().anyMatch(line -> line.contains("压缩失败")
                            && line.contains("保留旧文件")),
                    "压缩失败必须输出明确告警，实际：" + logs);
            assertEquals(linesBefore, Files.lines(file, StandardCharsets.UTF_8).count(),
                    "原子替换前失败不得改动旧文件");
            String content = Files.readString(file, StandardCharsets.UTF_8);
            assertTrue(content.contains(pendingId), "旧文件中的未决记录不得丢失");
        }
        try (PaidRtpJournal reopened = new PaidRtpJournal(file, quietLogger("CompactionCrashReopen"))) {
            List<PaidRtpJournal.Operation> pending = reopened.pending();
            assertEquals(1, pending.size(), "重新打开后未决记录必须仍可恢复");
            assertEquals(pendingId, pending.get(0).operationId());
            assertNotNull(reopened.operation(pendingId));
            assertTrue(reopened.operation(pendingId).credential().startsWith("freeze:"));
        }
    }

    @Test
    void terminalEvictionNeverDropsPendingRecords() throws Exception {
        Path file = tempDir.resolve("paid-small-cap.tsv");
        try (PaidRtpJournal journal = new PaidRtpJournal(file, quietLogger("SmallCapLogger"),
                3, TimeUnit.DAYS.toMillis(7), 1_000)) {
            String pendingId = "op-pending-forever";
            journal.begin(operation(pendingId, 25, System.currentTimeMillis()));
            for (int i = 0; i < 20; i++) {
                String id = "op-terminal-small-" + i;
                journal.begin(operation(id, 10, System.currentTimeMillis()));
                journal.markFailed(id).get(5, TimeUnit.SECONDS);
            }
            journal.flush().get(5, TimeUnit.SECONDS);
            assertEquals(3, journal.retainedTerminalCount(), "终态索引不得超过配置上限");
            assertEquals(1, journal.pending().size(), "淘汰终态时绝不能淘汰未决记录");
            assertEquals(pendingId, journal.pending().get(0).operationId());
        }
        try (PaidRtpJournal reopened = new PaidRtpJournal(file, quietLogger("SmallCapReopen"))) {
            assertEquals(1, reopened.pending().size());
            assertEquals("op-pending-forever", reopened.pending().get(0).operationId());
        }
    }


    @Test
    void timeSchedulerCompactsExpiredTerminalAndKeepsPending() throws Exception {
        Path file = tempDir.resolve("paid-time-scheduled.tsv");
        String pendingId = "op-pending-time";
        String terminalId = "op-terminal-time";
        try (PaidRtpJournal journal = new PaidRtpJournal(file, quietLogger("TimeScheduled"),
                100, 150L, 1_000_000, 30L, 30L)) {
            journal.begin(operation(pendingId, 1, System.currentTimeMillis()));
            journal.begin(operation(terminalId, 2, System.currentTimeMillis()));
            journal.markPaid(terminalId).get(5, TimeUnit.SECONDS);
            journal.markSuccess(terminalId).get(5, TimeUnit.SECONDS);
            journal.flush().get(5, TimeUnit.SECONDS);
            String before = Files.readString(file, StandardCharsets.UTF_8);
            assertTrue(before.contains(pendingId));
            assertTrue(before.contains(terminalId));

            waitUntil(() -> {
                if (journal.operation(terminalId) != null) return false;
                try {
                    return !Files.readString(file, StandardCharsets.UTF_8).contains(terminalId);
                } catch (java.io.IOException e) {
                    return false;
                }
            }, 5000L);
            assertTrue(journal.pending().stream().anyMatch(op -> op.operationId().equals(pendingId)),
                    "时间调度压缩不得删除未决记录");
            String after = Files.readString(file, StandardCharsets.UTF_8);
            assertFalse(after.contains(terminalId), "到期终态记录应被时间调度压缩移除");
            assertTrue(after.contains(pendingId), "未决记录必须完整保留在磁盘");
        }
        try (PaidRtpJournal reopened = new PaidRtpJournal(file, quietLogger("TimeScheduledReopen"))) {
            assertEquals(1, reopened.pending().size());
            assertEquals(pendingId, reopened.pending().get(0).operationId());
        }
    }

    @Test
    void failedScheduledCompactionRetainsOldFileAndRetriesWithBackoff() throws Exception {
        Path file = tempDir.resolve("paid-time-retry.tsv");
        List<String> logs = new CopyOnWriteArrayList<>();
        String pendingId = "op-pending-retry";
        String terminalId = "op-terminal-retry";
        AtomicInteger attempts = new AtomicInteger();
        try (PaidRtpJournal journal = new PaidRtpJournal(file,
                capturingLogger("TimeRetryLogger", logs),
                100, 150L, 1_000_000, 30L, 30L)) {
            journal.setCompactionHook(path -> {
                if (attempts.incrementAndGet() <= 2) {
                    try {
                        String old = Files.readString(file, StandardCharsets.UTF_8);
                        assertTrue(old.contains(pendingId) && old.contains(terminalId),
                                "压缩失败时旧文件必须完整保留");
                    } catch (IOException e) {
                        throw new java.io.UncheckedIOException(e);
                    }
                    throw new java.io.UncheckedIOException(new IOException("模拟定时压缩失败"));
                }
            });
            journal.begin(operation(pendingId, 3, System.currentTimeMillis()));
            journal.begin(operation(terminalId, 4, System.currentTimeMillis()));
            journal.markPaid(terminalId).get(5, TimeUnit.SECONDS);
            journal.markSuccess(terminalId).get(5, TimeUnit.SECONDS);
            journal.flush().get(5, TimeUnit.SECONDS);
            waitUntil(() -> {
                if (attempts.get() < 3) return false;
                try {
                    return !Files.readString(file, StandardCharsets.UTF_8).contains(terminalId);
                } catch (IOException e) {
                    return false;
                }
            }, 5000L);
            assertTrue(attempts.get() >= 3, "失败后必须退避重试直到压缩成功，实际尝试=" + attempts);
            long failures = logs.stream().filter(line -> line.contains("压缩失败")
                    && line.contains("保留旧文件")).count();
            assertTrue(failures >= 2, "每次压缩失败都必须告警，实际日志：" + logs);
            String content = Files.readString(file, StandardCharsets.UTF_8);
            assertTrue(content.contains(pendingId), "重试压缩后未决记录必须保留");
            assertFalse(content.contains(terminalId));
            assertEquals(1, journal.pending().size());
        }
    }

    private static void waitUntil(BooleanSupplier condition, long timeoutMillis) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) return;
            Thread.sleep(10L);
        }
        assertTrue(condition.getAsBoolean(), "等待定时维护超时");
    }

    private static String line(String id, PaidRtpJournal.State state, long updatedAt, String credential) {
        return String.join("\t", id, PLAYER.toString(), "PaidRtp", "10.0", "100.0",
                "world", "1.0", "70.0", "1.0", state.name(), Long.toString(updatedAt), credential) + "\n";
    }

    private static PaidRtpJournal.Operation operation(String id, double x, long now) {
        return new PaidRtpJournal.Operation(id, PLAYER, "PaidRtp", 10.0, 100.0,
                "world", x, 70.0, x, PaidRtpJournal.State.BEGIN, now, "freeze:" + id);
    }

    private static Logger quietLogger(String name) {
        Logger logger = Logger.getLogger(name + "-" + System.nanoTime());
        logger.setUseParentHandlers(false);
        logger.setLevel(Level.OFF);
        return logger;
    }

    private static Logger capturingLogger(String name, List<String> logs) {
        Logger logger = Logger.getLogger(name + "-" + System.nanoTime());
        logger.setUseParentHandlers(false);
        logger.setLevel(Level.ALL);
        logger.addHandler(new Handler() {
            @Override public void publish(LogRecord record) {
                logs.add(record.getLevel() + " " + record.getMessage());
            }
            @Override public void flush() { }
            @Override public void close() { }
        });
        return logger;
    }
}