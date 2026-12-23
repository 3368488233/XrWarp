package com.xrwarp.command;

import com.xrwarp.XrWarpPlugin;
import com.xrwarp.module.PaidRtpJournal;
import com.xrwarp.testsupport.UnsafeAllocator;
import com.xrwarp.testutil.Fakes;
import org.bukkit.command.CommandSender;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** P1-1：/xrwarpadmin journal 权限拒绝、列出未决记录与人工核验终结。 */
@SuppressWarnings({"deprecation", "removal", "sunapi"})
public final class AdminCommandJournalTest {

    @Test
    void journalCommandRequiresPermissionListsAndResolvesPendingRecord() throws Exception {
        XrWarpPlugin plugin = UnsafeAllocator.allocate(XrWarpPlugin.class);
        PaidRtpJournal journal = PaidRtpJournal.inMemory();
        set(plugin, "paidJournal", journal);
        set(plugin, "teleport", null);
        String opId = "op-journal-cli-1";
        journal.begin(new PaidRtpJournal.Operation(opId, UUID.randomUUID(), "JournalPlayer",
                12.5, 100.0, "world", 10, 80, 10,
                PaidRtpJournal.State.BEGIN, System.currentTimeMillis()));
        assertNotNull(journal.operation(opId));

        AdminCommand command = new AdminCommand(plugin);

        List<String> denied = new ArrayList<>();
        CommandSender noPerm = sender(denied, false);
        command.run(noPerm, new String[]{"journal"});
        assertTrue(denied.stream().anyMatch(m -> m.contains("你没有管理权限")),
                "无权限玩家执行 journal 必须被拒绝：" + denied);
        assertTrue(command.complete(noPerm, new String[]{"journal"}).isEmpty(),
                "无权限玩家 journal Tab 补全必须为空");
        assertEquals(PaidRtpJournal.State.BEGIN, journal.operation(opId).state(),
                "被拒绝的命令不得修改日志");

        List<String> listed = new ArrayList<>();
        CommandSender admin = sender(listed, true);
        command.run(admin, new String[]{"journal"});
        assertTrue(listed.stream().anyMatch(m -> m.contains(opId)
                        && m.contains("BEGIN") && m.contains("JournalPlayer")
                        && m.contains("12.5")),
                "有权限管理员应能列出未决记录与状态/凭据：" + listed);
        assertTrue(command.complete(admin, new String[]{"journal", "resolve", "op-"})
                        .contains(opId),
                "journal resolve 补全应包含未决操作编号");

        List<String> invalid = new ArrayList<>();
        CommandSender invalidSender = sender(invalid, true);
        command.run(invalidSender, new String[]{"journal", "resolve", opId, "bogus", "x"});
        assertTrue(invalid.stream().anyMatch(m -> m.contains("success、refunded 或 failed")),
                "非法目标状态必须被参数校验拒绝：" + invalid);
        assertEquals(PaidRtpJournal.State.BEGIN, journal.operation(opId).state());

        List<String> resolved = new ArrayList<>();
        CommandSender resolveSender = sender(resolved, true);
        command.run(resolveSender, new String[]{"journal", "resolve", opId, "success", "人工核验已到账"});
        assertEquals(PaidRtpJournal.State.SUCCESS, journal.operation(opId).state(),
                "人工核验后应终结为指定终态");
        assertTrue(journal.operation(opId).credential().startsWith("manual:"),
                "人工终结必须写入 manual: 凭据");
        assertTrue(resolved.stream().anyMatch(m -> m.contains("已终结收费记录")
                        && m.contains(opId) && m.contains("SUCCESS")),
                "应回复终结结果：" + resolved);
        assertTrue(journal.pending().isEmpty(), "终结后不得继续留在未决列表");
    }

    private static CommandSender sender(List<String> messages, boolean allowed) {
        return (CommandSender) Proxy.newProxyInstance(CommandSender.class.getClassLoader(),
                new Class<?>[]{CommandSender.class}, (p, m, a) -> switch (m.getName()) {
                    case "hasPermission" -> allowed;
                    case "getName" -> allowed ? "Admin" : "NoPerm";
                    case "sendMessage" -> {
                        if (a != null && a.length > 0) {
                            if (a[0] instanceof String s) messages.add(s);
                            else if (a[0] instanceof String[] arr) messages.addAll(List.of(arr));
                        }
                        yield null;
                    }
                    case "toString" -> "JournalSender-" + allowed;
                    case "hashCode" -> System.identityHashCode(p);
                    case "equals" -> p == a[0];
                    default -> Fakes.defaultValue(m.getReturnType());
                });
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field field = XrWarpPlugin.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
