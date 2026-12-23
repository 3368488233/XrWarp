package com.xrwarp;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P0-1 回归守卫：启动装配链（bootstrapConfigAsync 的磁盘/经济预加载 → completeStartup →
 * initializeRuntime）在主线程回调中不得出现文件 IO、CMI 配置读取或 Vault 余额/退款调用。
 */
public final class StartupMainThreadIoTest {

    @Test
    void initializeRuntimeAndMainStartupCallbackHaveNoFileOrEconomyCalls() throws Exception {
        Path source = Path.of("src/main/java/com/xrwarp/XrWarpPlugin.java");
        String text = Files.readString(source);
        List<String> violations = new ArrayList<>();
        for (String method : List.of("completeStartup", "initializeRuntime")) {
            String body = methodBody(text, method);
            assertNotNull(body, "未找到方法：" + method);
            for (String forbidden : List.of("Files.", "loadConfiguration(",
                    "economy.queryBalance", "economy.deposit", "queryBalance(",
                    ".withdraw(", ".deposit(", "new AnimationRecovery", "new PaidRtpJournal",
                    "probeCmiConflict(")) {
                if (body.contains(forbidden)) {
                    violations.add(method + " 含主线程禁止调用：" + forbidden);
                }
            }
        }
        assertTrue(violations.isEmpty(), "主线程启动装配链违规：" + violations);
        assertTrue(text.contains("AnimationRecovery.createOnIo("),
                "恢复表必须在启动 IO 线程加载");
        assertTrue(text.contains("PaidRtpJournal.openOnIo("),
                "收费 RTP WAL 必须在启动 IO 线程加载");
        assertTrue(text.contains("PaidRtpRecovery") || text.contains("TeleportService"),
                "收费 RTP 未决恢复必须由主线程服务调度，IO 线程只做文件加载");
        assertFalse(text.contains("PaidRtpRecovery.recoverPendingOnIo("),
                "启动 IO 线程不得直接执行收费 RTP 恢复或 Vault 经济调用");
        assertTrue(text.contains("FirstJoinService.probeCmiConflict("),
                "CMI 配置探测必须在启动 IO 线程执行");
    }

    @Test
    void startupPreparationClassesArePureIoHelpers() throws Exception {
        String recovery = Files.readString(Path.of(
                "src/main/java/com/xrwarp/animation/AnimationRecovery.java"));
        int ctor = recovery.indexOf("private AnimationRecovery(");
        assertTrue(ctor > 0, "AnimationRecovery 应有不读盘的私有构造");
        String ctorBody = recovery.substring(ctor, recovery.indexOf("\n    }", ctor) + 6);
        assertFalse(ctorBody.contains("Files."), "AnimationRecovery 构造不得同步读盘");
        assertTrue(recovery.contains("createOnIo("), "AnimationRecovery 必须提供启动 IO 加载入口");

        String journal = Files.readString(Path.of(
                "src/main/java/com/xrwarp/module/PaidRtpJournal.java"));
        assertTrue(journal.contains("openOnIo("), "PaidRtpJournal 必须提供启动 IO 打开入口");
        assertTrue(journal.contains("openAsync("), "PaidRtpJournal 必须提供异步打开入口");
        String main = Files.readString(Path.of("src/main/java/com/xrwarp/XrWarpPlugin.java"));
        assertFalse(main.contains("new PaidRtpJournal("),
                "主类不得直接 new PaidRtpJournal 在主线程同步读盘");
    }

    private static String methodBody(String source, String method) {
        int index = source.indexOf(" void " + method + "(");
        if (index < 0) index = source.indexOf(" " + method + "(");
        if (index < 0) return null;
        int brace = source.indexOf('{', index);
        if (brace < 0) return null;
        int depth = 0;
        for (int i = brace; i < source.length(); i++) {
            char c = source.charAt(i);
            if (c == '{') depth++;
            else if (c == '}') {
                depth--;
                if (depth == 0) return source.substring(brace, i + 1);
            }
        }
        return null;
    }
}
