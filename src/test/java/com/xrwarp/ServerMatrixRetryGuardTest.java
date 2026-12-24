package com.xrwarp;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** P3-2：server-matrix 仅对协议/环境解析异常做有限重试，插件断言失败绝不重试。 */
public final class ServerMatrixRetryGuardTest {

    @TempDir
    Path tempDir;

    @Test
    void protocolFailureIsClassifiedRetryableAndExits75() throws Exception {
        Path logs = tempDir.resolve("logs");
        Path work = tempDir.resolve("work");
        Files.createDirectories(logs);
        Files.createDirectories(work);
        Files.writeString(work.resolve("bot.log"),
                "ERR Error: array size is abnormally large, not reading: 115803713\n");
        Path summary = logs.resolve("summary.txt");
        Files.writeString(summary, "");
        Process process = new ProcessBuilder("bash", "verification/classify-server-matrix-failure.sh",
                logs.toString(), work.toString(), summary.toString())
                .redirectErrorStream(true).start();
        assertTrue(process.waitFor(15, TimeUnit.SECONDS));
        String output = new String(process.getInputStream().readAllBytes());
        assertEquals(75, process.exitValue(), "协议解析异常必须返回可重试退出码 75：" + output);
        String classification = Files.readString(logs.resolve("failure-classification.txt"));
        assertTrue(classification.contains("FAILURE_CLASS=ENVIRONMENT_PROTOCOL"));
        assertTrue(classification.contains("RETRYABLE=yes"));
        assertTrue(Files.readString(summary).contains("FAILURE_CLASS=ENVIRONMENT_PROTOCOL"));
    }

    @Test
    void pluginFailureOrNoProtocolEvidenceIsNotRetryable() throws Exception {
        Path logs = tempDir.resolve("logs-plugin");
        Path work = tempDir.resolve("work-plugin");
        Files.createDirectories(logs);
        Files.createDirectories(work);
        Files.writeString(work.resolve("server.log"),
                "Error occurred while enabling XrWarp v2.3.5: IllegalStateException\n");
        Files.writeString(work.resolve("bot.log"),
                "ERR Error: array size is abnormally large, not reading: 115803713\n");
        Path summary = logs.resolve("summary.txt");
        Files.writeString(summary, "");
        Process process = new ProcessBuilder("bash", "verification/classify-server-matrix-failure.sh",
                logs.toString(), work.toString(), summary.toString())
                .redirectErrorStream(true).start();
        assertTrue(process.waitFor(15, TimeUnit.SECONDS));
        String output = new String(process.getInputStream().readAllBytes());
        assertEquals(1, process.exitValue(), "含插件异常时即使有协议报错也不得重试：" + output);
        String classification = Files.readString(logs.resolve("failure-classification.txt"));
        assertTrue(classification.contains("FAILURE_CLASS=PLUGIN_ASSERTION"));
        assertTrue(classification.contains("RETRYABLE=no"));
    }

    @Test
    void workflowRetryIsFiniteAndClassified() throws Exception {
        String ci = Files.readString(Path.of(".github/workflows/ci.yml"));
        String release = Files.readString(Path.of(".github/workflows/release.yml"));
        String script = Files.readString(Path.of("verification/run-ci-server-matrix.sh"));
        for (String workflow : List.of(ci, release)) {
            assertTrue(workflow.contains("XRS_SERVER_MATRIX_MAX_ATTEMPTS: \"2\""),
                    "工作流必须显式限制最多 2 次尝试");
            assertTrue(workflow.contains("if [ \"$rc\" -eq 75 ] && [ \"$attempt\" -lt \"$max_attempts\" ]"),
                    "工作流必须仅在退出码 75 且未达上限时重试");
            assertTrue(workflow.contains("分类=PLUGIN_ASSERTION，不重试，阻断发布"),
                    "工作流日志必须区分插件断言不重试");
            assertTrue(workflow.contains("分类=ENVIRONMENT_PROTOCOL，重试次数已耗尽"),
                    "工作流日志必须标注协议重试耗尽仍阻断");
            assertTrue(workflow.contains("exit \"$rc\""), "重试耗尽或插件失败必须阻断发布");
        }
        assertTrue(script.contains("classify-server-matrix-failure.sh"),
                "矩阵脚本必须调用独立分类器");
    }
}
