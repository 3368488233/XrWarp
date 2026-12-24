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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** P2-1/P2-2：终态收费记录受控人工覆盖、只改记录不移动资金语义、权限拒绝、审计留痕与防重复退款绕过。 */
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
        String refundedId = "op-terminal-refunded";
        try {
            String failedId = "op-terminal-failed";
            journal.begin(operation(failedId, PaidRtpJournal.State.BEGIN));
            journal.recordVerificationEvidence(failedId, "java.lang.Boolean:false",
                    "FakeEconomy (test.Provider)", 1700000000123L).get(5, TimeUnit.SECONDS);
            journal.markFailed(failedId, "verify:not-charged:freeze:" + failedId)
                    .get(5, TimeUnit.SECONDS);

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
            assertTrue(overridden.stream().anyMatch(m -> m.contains("只修正记录状态")
                            && m.contains("不执行任何扣费或退款")
                            && m.contains("如需退款请由管理员在 economy 侧手工完成")),
                    "覆盖成功提示必须明确只修记录、不移动资金与人工退款路径：" + overridden);

            // 已 REFUNDED 不得再次退款（甚至覆盖为 REFUNDED）。
            List<String> doubleRefund = new ArrayList<>();
            command.run(sender(doubleRefund, true, "Admin"),
                    new String[]{"journal", "override", refundedId, "refunded", "再次退款"});
            assertTrue(doubleRefund.stream().anyMatch(m -> m.contains("不得再次退款")),
                    "已 REFUNDED 记录禁止再次退款：" + doubleRefund);
            assertEquals(PaidRtpJournal.State.REFUNDED, journal.operation(refundedId).state());

            // P2-2：先 REFUNDED -> FAILED，再 FAILED -> REFUNDED，两步不得绕过防重复退款。
            List<String> stepOne = new ArrayList<>();
            command.run(sender(stepOne, true, "Admin"),
                    new String[]{"journal", "override", refundedId, "failed", "第一步误标为失败"});
            waitUntil(() -> journal.operation(refundedId).state() == PaidRtpJournal.State.FAILED,
                    5000L, "第一步覆盖未生效：" + stepOne);
            assertTrue(journal.operation(refundedId).everRefunded(),
                    "曾进入 REFUNDED 的标记必须在离开终态后继续保留");
            List<String> stepTwo = new ArrayList<>();
            command.run(sender(stepTwo, true, "Admin"),
                    new String[]{"journal", "override", refundedId, "refunded", "第二步再次退款"});
            waitUntil(() -> stepTwo.stream().anyMatch(m -> m.contains("不得再次退款")),
                    5000L, "两步覆盖第二步必须被拒绝：" + stepTwo);
            assertEquals(PaidRtpJournal.State.FAILED, journal.operation(refundedId).state(),
                    "被拒绝的第二步不得改变 FAILED 状态");
            ExecutionException directError = assertThrows(ExecutionException.class,
                    () -> journal.overrideTerminal(refundedId, PaidRtpJournal.State.REFUNDED,
                            "再次退款", "Admin").get(5, TimeUnit.SECONDS));
            assertTrue(String.valueOf(directError.getCause().getMessage()).contains("不得再次退款"));
            assertTrue(logs.stream().anyMatch(line -> line.contains("人工覆盖拒绝")
                            && line.contains("操作=" + refundedId)
                            && line.contains("曾进入 REFUNDED")
                            && line.contains("不得再次退款")),
                    "两步绕过拒绝必须写入含原因的审计日志：" + logs);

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
            assertEquals(PaidRtpJournal.State.FAILED, reopened.operation(refundedId).state(),
                    "两步绕过后的 FAILED 状态必须持久化");
            assertTrue(reopened.operation(refundedId).everRefunded(),
                    "曾退款标记必须持久化，重载后仍不可再覆盖为 REFUNDED");
            assertTrue(Files.size(file) > 0);
        } finally {
            reopened.close();
        }
    }

    @Test
    void legacyWalFormatsLoadAndRefundedHistoryRemainsProtected() throws Exception {
        Path file = tempDir.resolve("legacy-wal.tsv");
        long ts = System.currentTimeMillis() - 1000L;
        String header = "# legacy header\n";
        String pending11 = String.join("\t", "legacy-pending-11", PLAYER.toString(),
                "Legacy", "10.0", "100.0", "world", "1.0", "70.0", "1.0",
                "BEGIN", Long.toString(ts)) + "\n";
        String success12 = String.join("\t", "legacy-success-12", PLAYER.toString(),
                "Legacy", "12.0", "88.0", "world", "2.0", "70.0", "2.0",
                "SUCCESS", Long.toString(ts), "withdraw:legacy-12") + "\n";
        String refunded15 = String.join("\t", "legacy-refunded-15", PLAYER.toString(),
                "Legacy", "15.0", "85.0", "world", "3.0", "70.0", "3.0",
                "REFUNDED", Long.toString(ts), "deposit:legacy-15",
                "deposit-ok", "LegacyEconomy", Long.toString(ts + 5)) + "\n";
        Files.writeString(file, header + pending11 + success12 + refunded15, java.nio.charset.StandardCharsets.UTF_8);
        List<String> logs = new CopyOnWriteArrayList<>();
        Logger logger = capturingLogger("LegacyWalLogger", logs);
        try (PaidRtpJournal journal = new PaidRtpJournal(file, logger)) {
            assertTrue(journal.available(), "旧 11/12/15 列 WAL 必须可正常加载");
            assertEquals(PaidRtpJournal.State.BEGIN, journal.operation("legacy-pending-11").state());
            assertEquals("", journal.operation("legacy-pending-11").credential());
            assertEquals(PaidRtpJournal.State.SUCCESS, journal.operation("legacy-success-12").state());
            assertEquals("withdraw:legacy-12", journal.operation("legacy-success-12").credential());
            assertFalse(journal.operation("legacy-success-12").everRefunded(),
                    "旧格式缺失曾退款列时按未退款处理");
            PaidRtpJournal.Operation legacyRefunded = journal.operation("legacy-refunded-15");
            assertEquals(PaidRtpJournal.State.REFUNDED, legacyRefunded.state(),
                    "旧格式必须保留可核验原始状态");
            assertEquals("deposit:legacy-15", legacyRefunded.credential());
            assertEquals("deposit-ok", legacyRefunded.verificationRaw());
            assertEquals("LegacyEconomy", legacyRefunded.verificationProvider());
            assertEquals(ts + 5, legacyRefunded.verificationAt());
            assertFalse(legacyRefunded.everRefunded(),
                    "旧格式缺失曾退款列时标记按未退款处理");

            // 旧 REFUNDED 记录一步离开终态后，必须记住曾退款，之后不得再覆盖回 REFUNDED。
            journal.overrideTerminal("legacy-refunded-15", PaidRtpJournal.State.FAILED,
                    "旧记录人工改为失败", "Admin").get(5, TimeUnit.SECONDS);
            assertTrue(journal.operation("legacy-refunded-15").everRefunded(),
                    "旧 REFUNDED 记录离开终态时必须补记曾退款标记");
            ExecutionException blocked = assertThrows(ExecutionException.class,
                    () -> journal.overrideTerminal("legacy-refunded-15", PaidRtpJournal.State.REFUNDED,
                            "旧记录再次退款", "Admin").get(5, TimeUnit.SECONDS));
            assertTrue(String.valueOf(blocked.getCause().getMessage()).contains("不得再次退款"));
            assertEquals(PaidRtpJournal.State.FAILED,
                    journal.operation("legacy-refunded-15").state());
            journal.flush().get(5, TimeUnit.SECONDS);
        }
        try (PaidRtpJournal reopened = new PaidRtpJournal(file, quietLogger("LegacyWalReopen"))) {
            assertEquals(PaidRtpJournal.State.FAILED,
                    reopened.operation("legacy-refunded-15").state());
            assertTrue(reopened.operation("legacy-refunded-15").everRefunded(),
                    "升级写入的曾退款标记必须在重载后保留");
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
