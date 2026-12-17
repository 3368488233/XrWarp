package com.xrwarp.network;

import com.xrwarp.config.XrConfig;
import org.junit.jupiter.api.Test;

import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 真实 Redis 传输冒烟：由 verification/run-cross-server-matrix.sh 启动本地 Redis 并设置
 * -Dxrwarp.real.redis.port 后执行。未提供端口直接失败，不跳过、不伪造通过。
 */
public final class RedisBusRealServerTest {

    @Test
    void publishSubscribeRoundTripAgainstRealRedis() throws Exception {
        String port = System.getProperty("xrwarp.real.redis.port");
        if (port == null || port.isBlank()) {
            throw new AssertionError("未提供真实 Redis 端口（-Dxrwarp.real.redis.port），真实传输冒烟不得跳过");
        }
        String channel = "xrwarp:matrix:" + UUID.randomUUID();
        XrConfig.RedisSettings settings = new XrConfig.RedisSettings(
                true, "127.0.0.1", Integer.parseInt(port.trim()), "", 0, 3000,
                channel, "k".repeat(32));
        CountDownLatch received = new CountDownLatch(1);
        AtomicReference<String> payload = new AtomicReference<>();
        RedisBus bus = new RedisBus(settings, Logger.getLogger("XrWarpRealRedisTest"));
        try {
            assertTrue(bus.start((ch, message) -> {
                if (channel.equals(ch) && "matrix-hello".equals(message)) {
                    payload.set(message);
                    received.countDown();
                }
            }), "真实 Redis 订阅应成功启动");
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
            while (!bus.connected() && System.nanoTime() < deadline) Thread.sleep(20L);
            assertTrue(bus.connected(), "应在 8 秒内连接并订阅真实 Redis");
            bus.publish("matrix-hello");
            assertTrue(received.await(8, TimeUnit.SECONDS), "真实 Redis PUBLISH/SUBSCRIBE 应完成回环");
            assertEquals("matrix-hello", payload.get());
        } finally {
            bus.close();
        }
    }

    @Test
    void idleSubscriberKeepsReceivingPastConfiguredReadTimeout() throws Exception {
        String port = System.getProperty("xrwarp.real.redis.port");
        if (port == null || port.isBlank()) {
            throw new AssertionError("未提供真实 Redis 端口（-Dxrwarp.real.redis.port），真实传输冒烟不得跳过");
        }
        String channel = "xrwarp:matrix:idle:" + UUID.randomUUID();
        XrConfig.RedisSettings settings = new XrConfig.RedisSettings(
                true, "127.0.0.1", Integer.parseInt(port.trim()), "", 0, 300,
                channel, "k".repeat(32));
        CountDownLatch received = new CountDownLatch(1);
        RedisBus bus = new RedisBus(settings, Logger.getLogger("XrWarpRealRedisIdleTest"));
        try {
            assertTrue(bus.start((ch, message) -> {
                if (channel.equals(ch) && "after-idle".equals(message)) received.countDown();
            }), "真实 Redis 订阅应成功启动");
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
            while (!bus.connected() && System.nanoTime() < deadline) Thread.sleep(20L);
            assertTrue(bus.connected(), "应在 8 秒内连接并订阅真实 Redis");
            Thread.sleep(900L);
            assertTrue(bus.connected(), "空闲超过读超时后订阅连接仍应保持在线");
            bus.publish("after-idle");
            assertTrue(received.await(2, TimeUnit.SECONDS),
                    "空闲超过配置 timeout-ms 后仍必须收到 PUBLISH/SUBSCRIBE 消息");
        } finally {
            bus.close();
        }
    }
}
