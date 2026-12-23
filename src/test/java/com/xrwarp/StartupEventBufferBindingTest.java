package com.xrwarp;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** P2-2：启动事件缓冲对 Paper 异步出生事件的反射绑定失败必须显式 WARNING 并降级。 */
public final class StartupEventBufferBindingTest {

    @Test
    void asyncSpawnBindingFailureLogsWarningAndReturnsNull() {
        List<String> logs = new CopyOnWriteArrayList<>();
        Logger logger = Logger.getLogger("StartupEventBufferBindingTest-" + System.nanoTime());
        logger.setUseParentHandlers(false);
        logger.setLevel(Level.ALL);
        logger.addHandler(new Handler() {
            @Override public void publish(LogRecord record) {
                logs.add(record.getLevel() + " " + record.getMessage());
            }
            @Override public void flush() { }
            @Override public void close() { }
        });
        StartupEventBuffer.AsyncSpawnMethods methods = StartupEventBuffer.bindAsyncSpawn(
                BrokenEvent.class, BrokenConnection.class, BrokenProfile.class, logger);
        assertNull(methods, "签名缺失必须返回 null 走旧版出生事件降级");
        assertTrue(logs.stream().anyMatch(line -> line.contains("绑定失败")
                        && line.contains("显式降级旧版出生事件")),
                "绑定失败必须显式 WARNING，实际日志：" + logs);
    }

    static final class BrokenEvent {
    }

    static final class BrokenConnection {
    }

    static final class BrokenProfile {
    }
}
