package com.xrwarp.module;

import com.xrwarp.XrWarpPlugin;
import com.xrwarp.command.AdminCommand;
import com.xrwarp.testsupport.UnsafeAllocator;
import com.xrwarp.testutil.Fakes;
import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** P2-4：WAL fail-closed 后受控 journal resume 恢复、权限保护、审计日志与未决记录完整性。 */
@SuppressWarnings({"deprecation", "removal", "sunapi"})
public final class PaidJournalResumeTest {

    private static final UUID PLAYER = UUID.fromString("00000000-0000-0000-0000-0000000000b2");

    @TempDir
    Path tempDir;

    @Test
    void failClosedJournalResumesOnlyByAuthorizedAdminKeepsPendingAndAudits() throws Exception {
        Path file = tempDir.resolve("paid-resume.tsv");
        List<String> logs = new CopyOnWriteArrayList<>();
        Logger logger = capturingLogger("PaidResumeLogger", logs);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        String pendingId = "op-pending-resume";
        try (PaidRtpJournal journal = new PaidRtpJournal(file, logger,
                100, TimeUnit.DAYS.toMillis(7), 1_000_000, 30L, 30L, 5000L)) {
            journal.begin(operation(pendingId)).get(15, TimeUnit.SECONDS);
            journal.flush().get(15, TimeUnit.SECONDS);
            journal.setCompactionHook(path -> {
                entered.countDown();
                try {
                    if (!release.await(12, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("等待释放超时压缩钩子失败");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("压缩钩子被中断", e);
                }
            });
            var compaction = journal.compact();
            assertTrue(entered.await(5, TimeUnit.SECONDS), "压缩任务应进入阻塞钩子");
            ExecutionException timeout = assertThrows(ExecutionException.class,
                    () -> compaction.get(9, TimeUnit.SECONDS));
            assertTrue(timeout.getCause() instanceof TimeoutException);
            assertFalse(journal.available(), "超时后必须 fail-closed");
            release.countDown();
            waitUntil(() -> journal.compactionHealth().lastSuccessAt() > 0L, 5000L);
            journal.setCompactionHook(null);
            assertFalse(journal.available(), "释放阻塞不会自动恢复，必须人工 resume");
            assertEquals(PaidRtpJournal.State.BEGIN, journal.operation(pendingId).state(),
                    "fail-closed 期间未决记录必须完整保留");

            XrWarpPlugin plugin = UnsafeAllocator.allocate(XrWarpPlugin.class);
            set(plugin, "paidJournal", journal);
            set(plugin, "teleport", null);
            AdminCommand command = new AdminCommand(plugin);

            List<String> denied = new ArrayList<>();
            command.run(sender(denied, CommandSender.class, false, "NoPerm"),
                    new String[]{"journal", "resume"});
            assertTrue(denied.stream().anyMatch(m -> m.contains("你没有管理权限")),
                    "无权限玩家执行 journal resume 必须被拒绝：" + denied);
            assertFalse(journal.available(), "无权限不得恢复 WAL");
            assertTrue(logs.stream().noneMatch(line -> line.contains("人工恢复审计")),
                    "无权限拒绝不得写入恢复审计：" + logs);

            List<String> consoleMessages = new ArrayList<>();
            command.run(sender(consoleMessages, ConsoleCommandSender.class, false, "CONSOLE"),
                    new String[]{"journal", "resume"});
            assertTrue(journal.available(), "控制台执行 journal resume 后必须恢复可用");
            assertTrue(consoleMessages.stream().anyMatch(m -> m.contains("恢复")),
                    "控制台应收到恢复结果：" + consoleMessages);
            assertTrue(logs.stream().anyMatch(line -> line.startsWith("INFO")
                            && line.contains("收费 RTP 操作日志人工恢复审计")
                            && line.contains("操作者=CONSOLE")
                            && line.contains("未决记录数=1")),
                    "恢复必须写入含操作者与未决数量的审计日志：" + logs);
            assertEquals(1, journal.pending().size(), "恢复后未决记录必须仍完整存在");
            assertEquals(pendingId, journal.pending().get(0).operationId());
            assertEquals(PaidRtpJournal.State.BEGIN, journal.operation(pendingId).state());

            journal.markPaid(pendingId, "withdraw:resumed").get(15, TimeUnit.SECONDS);
            assertEquals(PaidRtpJournal.State.PAID, journal.operation(pendingId).state(),
                    "resume 后写入必须重新成功");
            journal.flush().get(15, TimeUnit.SECONDS);
        }
        try (PaidRtpJournal reopened = new PaidRtpJournal(file, quietLogger("PaidResumeReopen"))) {
            assertEquals(PaidRtpJournal.State.PAID, reopened.operation(pendingId).state(),
                    "恢复后写入必须持久化");
        }
    }

    @Test
    void openOnIoHonorsConfiguredWriteTimeoutMillis() {
        Path file = tempDir.resolve("configured-timeout.tsv");
        try (PaidRtpJournal journal = PaidRtpJournal.openOnIo(file,
                quietLogger("ConfiguredTimeout"), 1234L)) {
            assertTrue(journal.compactionStatusLine().contains("写入超时可接受上界=1234ms"),
                    "openOnIo 必须应用配置传入的超时上界：" + journal.compactionStatusLine());
        }
    }

    private static PaidRtpJournal.Operation operation(String id) {
        return new PaidRtpJournal.Operation(id, PLAYER, "ResumePlayer", 10.0, 100.0,
                "world", 1.0, 70.0, 1.0, PaidRtpJournal.State.BEGIN,
                System.currentTimeMillis(), "freeze:" + id);
    }

    private static CommandSender sender(List<String> messages, Class<?> senderType,
                                        boolean allowed, String name) {
        return (CommandSender) Proxy.newProxyInstance(CommandSender.class.getClassLoader(),
                new Class<?>[]{senderType}, (p, m, a) -> switch (m.getName()) {
                    case "hasPermission" -> allowed;
                    case "getName" -> name;
                    case "sendMessage" -> {
                        if (a != null && a.length > 0) {
                            if (a[0] instanceof String s) messages.add(s);
                            else if (a[0] instanceof String[] arr) messages.addAll(List.of(arr));
                        }
                        yield null;
                    }
                    case "toString" -> "PaidResumeSender-" + name;
                    case "hashCode" -> System.identityHashCode(p);
                    case "equals" -> p == a[0];
                    default -> Fakes.defaultValue(m.getReturnType());
                });
    }

    private static void waitUntil(java.util.function.BooleanSupplier condition, long timeoutMs)
            throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) return;
            Thread.sleep(10L);
        }
        assertTrue(condition.getAsBoolean(), "等待恢复条件超时");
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

    private static void set(Object target, String name, Object value) throws Exception {
        Field field = XrWarpPlugin.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
