package com.xrwarp.command;

import com.xrwarp.XrWarpPlugin;
import com.xrwarp.module.PaidRtpJournal;
import com.xrwarp.testsupport.UnsafeAllocator;
import com.xrwarp.testutil.Fakes;
import org.bukkit.command.CommandSender;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** P2-1：终态收费记录受控人工覆盖、权限拒绝、审计留痕与已 REFUNDED 禁止再次退款。 */
@SuppressWarnings({"deprecation", "removal", "sunapi"})
public final class PaidRtpTerminalOverrideTest {

    private static final UUID PLAYER = UUID.fromString("00000000-0000-0000-0000-0000000000a1");

    @TempDir
    Path tempDir;

    @Test
    void authorizedAdminOverridesTerminalWritesAuditAndRefusesDoubleRefund() throws Exception {
        Path file = tempDir.resolve("paid-override.tsv");
        List<String> logs = new CopyOnWriteArrayList<>();
        Logger logger = capturingLogger("TerminalOverrideAudit", logs);
        PaidRtpJournal journal = new PaidRtpJournal(file, logger);
        try {
            String failedId = "op-terminal-failed";
            journal.begin(operation(failedId, PaidRtpJournal.State.BEGIN));
            journal.recordVerificationEvidence(failedId, "java.lang.Boolean:false",
                    "FakeEconomy (test.Provider)", 1700000000123L).get(5, TimeUnit.SECONDS);
            journal.markFailed(failedId, "verify:not-charged:freeze:" + failedId)
                    .get(5, TimeUnit.SECONDS);

            String refundedId = "op-terminal-refunded";
            journal.begin(operation(refundedId, PaidRtpJournal.State.BEGIN));
            journal.markPaid(refundedId, "withdraw:r1").get(5, TimeUnit.SECONDS);
            journal.markRefunding(refundedId, "refund:" + refundedId).get(5, TimeUnit.SECONDS);
            journal.markRefunded(refundedId, "deposit:receipt-1").get(5, TimeUnit.SECONDS);

            String pendingId = "op-still-pending";
            journal.begin(operation(pendingId, PaidRtpJournal.State.BEGIN));
            journal.flush().get(5, TimeUnit.SECONDS);

            XrWarpPlugin plugin = UnsafeAllocator.allocate(XrWarpPlugin.class);
            set(plugin, "paidJournal", journal);
            set(plugin, "teleport", null);
            AdminCommand command = new AdminCommand(plugin);

            // 无权限玩家被拒绝，且不得产生覆盖审计。
            List<String> denied = new ArrayList<>();
            command.run(sender(denied, false, "NoPerm"),
                    new String[]{"journal", "override", failedId, "success", "无权限尝试"});
            assertTrue(denied.stream().anyMatch(m -> m.contains("你没有管理权限")),
                    "无权限覆盖必须被拒绝：" + denied);
            assertEquals(PaidRtpJournal.State.FAILED, journal.operation(failedId).state(),
                    "无权限不得修改终态记录");
            assertTrue(logs.stream().noneMatch(line -> line.contains("人工覆盖审计")),
                    "无权限被拒绝时不得写入覆盖审计：" + logs);

            // 授权管理员可覆盖终态并写入审计（插件日志 + WAL credential）。
            List<String> overridden = new ArrayList<>();
            CommandSender admin = sender(overridden, true, "Admin");
            assertTrue(command.complete(admin, new String[]{"journal", "override", "op-terminal-"})
                            .contains(failedId),
                    "override 补全应包含终态操作编号");
            command.run(admin,
                    new String[]{"journal", "override", failedId, "success", "人工核验已到账"});
            waitUntil(() -> overridden.stream().anyMatch(m -> m.contains("已由 Admin 审计覆盖")),
                    5000L, "等待覆盖回复超时：" + overridden);
            PaidRtpJournal.Operation updated = journal.operation(failedId);
            assertEquals(PaidRtpJournal.State.SUCCESS, updated.state(),
                    "授权管理员应能把 FAILED 覆盖为 SUCCESS");
            assertTrue(updated.credential().startsWith("override:Admin:"),
                    "WAL 必须保存覆盖审计凭据：" + updated.credential());
            assertTrue(updated.credential().contains("FAILED->SUCCESS")
                            && updated.credential().contains("人工核验已到账"),
                    "审计凭据必须包含原状态、新状态与说明：" + updated.credential());
            assertTrue(updated.verificationRaw().contains("Boolean:false")
                            && updated.verificationProvider().contains("FakeEconomy")
                            && updated.verificationAt() == 1700000000123L,
                    "覆盖终态不得丢失原核验凭据");
            assertTrue(logs.stream().anyMatch(line -> line.contains("INFO")
                            && line.contains("收费 RTP 记录人工覆盖审计")
                            && line.contains("操作者=Admin")
                            && line.contains("时间=")
                            && line.contains("操作=" + failedId)
                            && line.contains("原状态=FAILED")
                            && line.contains("新状态=SUCCESS")
                            && line.contains("说明=人工核验已到账")),
                    "必须写入完整审计日志（操作者/时间/原状态/新状态/说明）：" + logs);
            assertTrue(overridden.stream().anyMatch(m -> m.contains(failedId)
                            && m.contains("FAILED->SUCCESS") && m.contains("Admin")),
                    "命令应回复覆盖审计结果：" + overridden);

            // 已 REFUNDED 不得再次退款（甚至覆盖为 REFUNDED）。
            List<String> doubleRefund = new ArrayList<>();
            command.run(sender(doubleRefund, true, "Admin"),
                    new String[]{"journal", "override", refundedId, "refunded", "再次退款"});
            assertTrue(doubleRefund.stream().anyMatch(m -> m.contains("不得再次退款")),
                    "已 REFUNDED 记录禁止再次退款：" + doubleRefund);
            assertEquals(PaidRtpJournal.State.REFUNDED, journal.operation(refundedId).state());
            ExecutionException directError = assertThrows(ExecutionException.class,
                    () -> journal.overrideTerminal(refundedId, PaidRtpJournal.State.REFUNDED,
                            "再次退款", "Admin").get(5, TimeUnit.SECONDS));
            assertTrue(String.valueOf(directError.getCause().getMessage()).contains("不得再次退款"));

            // 未决记录仍走 resolve，不允许 override。
            List<String> pendingReject = new ArrayList<>();
            command.run(sender(pendingReject, true, "Admin"),
                    new String[]{"journal", "override", pendingId, "success", "未决不可覆盖"});
            assertTrue(pendingReject.stream().anyMatch(m -> m.contains("只能覆盖终态记录")),
                    "未决记录不允许 override：" + pendingReject);
            assertEquals(PaidRtpJournal.State.BEGIN, journal.operation(pendingId).state());

            journal.flush().get(5, TimeUnit.SECONDS);
        } finally {
            journal.close();
        }

        // 重新加载 WAL：覆盖终态、审计凭据与原核验留痕必须持久化可回溯。
        PaidRtpJournal reopened = new PaidRtpJournal(file, quietLogger("TerminalOverrideReopen"));
        try {
            PaidRtpJournal.Operation persisted = reopened.operation("op-terminal-failed");
            assertEquals(PaidRtpJournal.State.SUCCESS, persisted.state());
            assertTrue(persisted.credential().startsWith("override:Admin:"));
            assertTrue(persisted.credential().contains("人工核验已到账"));
            assertTrue(persisted.verificationRaw().contains("Boolean:false"));
            assertTrue(Files.size(file) > 0);
        } finally {
            reopened.close();
        }
    }

    private static PaidRtpJournal.Operation operation(String id, PaidRtpJournal.State state) {
        return new PaidRtpJournal.Operation(id, PLAYER, "OverridePlayer", 10.0, 100.0,
                "world", 1.0, 70.0, 1.0, state, System.currentTimeMillis(),
                "freeze:" + id);
    }

    private static CommandSender sender(List<String> messages, boolean allowed, String name) {
        return (CommandSender) Proxy.newProxyInstance(CommandSender.class.getClassLoader(),
                new Class<?>[]{CommandSender.class}, (p, m, a) -> switch (m.getName()) {
                    case "hasPermission" -> allowed;
                    case "getName" -> name;
                    case "sendMessage" -> {
                        if (a != null && a.length > 0) {
                            if (a[0] instanceof String s) messages.add(s);
                            else if (a[0] instanceof String[] arr) messages.addAll(List.of(arr));
                        }
                        yield null;
                    }
                    case "toString" -> "OverrideSender-" + name;
                    case "hashCode" -> System.identityHashCode(p);
                    case "equals" -> p == a[0];
                    default -> Fakes.defaultValue(m.getReturnType());
                });
    }

    private static void waitUntil(java.util.function.BooleanSupplier condition, long timeoutMs,
                                  String message) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) return;
            Thread.sleep(10L);
        }
        assertTrue(condition.getAsBoolean(), message);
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
