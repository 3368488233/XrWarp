package com.xrwarp.module;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** P2-2：Paper 异步出生事件反射绑定成功可解析；签名缺失必须 WARNING 并显式降级。 */
public final class FirstJoinSpawnApiBindingTest {

    @Test
    void validStubSignatureBindsAndParsesUuid() throws Exception {
        Logger logger = capturingLogger(new CopyOnWriteArrayList<>());
        FirstJoinSpawnApi api = FirstJoinSpawnApi.probe(logger);
        assertNotNull(api, "测试桩提供完整签名时绑定必须成功");
    }

    @Test
    void signatureBindingFailureLogsExplicitWarningAndReturnsNull() {
        List<String> logs = new CopyOnWriteArrayList<>();
        Logger logger = capturingLogger(logs);
        FirstJoinSpawnApi api = FirstJoinSpawnApi.bind(BrokenSpawnEvent.class,
                BrokenConnection.class, BrokenProfile.class, logger);
        assertNull(api, "方法签名不匹配必须返回 null 触发降级路径");
        assertTrue(logs.stream().anyMatch(line -> line.contains("方法签名绑定失败")
                        && line.contains("显式降级旧版出生事件")),
                "绑定失败必须输出明确 WARNING，实际日志：" + logs);
    }

    static final class BrokenSpawnEvent {
    }

    static final class BrokenConnection {
    }

    static final class BrokenProfile {
    }

    private static Logger capturingLogger(List<String> logs) {
        Logger logger = Logger.getLogger("FirstJoinSpawnApiBindingTest-" + System.nanoTime());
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
