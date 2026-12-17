package com.xrwarp.util;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** P3-01：可选适配路径的 Throwable 捕获必须有限流日志，不允许静默吞异常。 */
public final class CatchLogTest {

    @Test
    void suppressedLogsAreRateLimitedPerCallSite() {
        CatchLog.reset();
        Logger logger = Logger.getLogger("XrWarp");
        AtomicInteger records = new AtomicInteger();
        Handler handler = new Handler() {
            @Override public void publish(LogRecord record) {
                if (record.getMessage() != null && record.getMessage().contains("CatchLogTest#")) {
                    records.incrementAndGet();
                }
            }
            @Override public void flush() { }
            @Override public void close() { }
        };
        logger.addHandler(handler);
        try {
            for (int i = 0; i < 20; i++) {
                CatchLog.suppressed("CatchLogTest", "可选", new IllegalStateException("boom"));
            }
            assertEquals(1, records.get(), "同一调用点 60 秒内只允许记录一次");
            CatchLog.suppressed("CatchLogTest", "另一路径", new IllegalStateException("boom2"));
            assertEquals(2, records.get(), "不同调用点应独立限流");
        } finally {
            logger.removeHandler(handler);
            CatchLog.reset();
        }
    }
}
