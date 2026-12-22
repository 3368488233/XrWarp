package com.xrwarp.network;

import com.xrwarp.config.XrConfig;
import com.xrwarp.testutil.BukkitBootstrap;
import com.xrwarp.testutil.Fakes;
import com.xrwarp.testutil.TestSupport;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** P1-1：Redis TLS 与 Redis 6 ACL 用户名配置、AUTH 命令及错误口令 fail-closed。 */
public final class RedisTlsAndAclTest {

    @Test
    void configParsesUseSslAndUsernameAndBuildsAclAuthCommand() {
        BukkitBootstrap.install();
        YamlConfiguration yaml = TestSupport.defaultYaml();
        yaml.set("redis.enabled", true);
        yaml.set("redis.username", "xrwarp");
        yaml.set("redis.password", "secret");
        yaml.set("redis.use-ssl", true);
        yaml.set("redis.shared-secret", "k".repeat(32));
        XrConfig config = new XrConfig(TestSupport.fakePlugin(yaml));
        XrConfig.RedisSettings settings = config.redis();
        assertTrue(settings.useSsl());
        assertEquals("xrwarp", settings.username());
        assertArrayEquals(new String[]{"AUTH", "xrwarp", "secret"},
                RedisBus.authCommand(settings));
        // 旧配置/旧调用保持兼容：无用户名时仍发送单参数 AUTH password。
        XrConfig.RedisSettings legacy = new XrConfig.RedisSettings(
                true, "127.0.0.1", 6379, "pass", 0, 3000, "ch", "s".repeat(32));
        assertFalse(legacy.useSsl());
        assertEquals("", legacy.username());
        assertArrayEquals(new String[]{"AUTH", "pass"}, RedisBus.authCommand(legacy));
        assertNull(RedisBus.authCommand(new XrConfig.RedisSettings(
                true, "127.0.0.1", 6379, "", 0, 3000, "ch", "s".repeat(32))));
    }

    @Test
    void aclUsernameWithoutPasswordFailsClosed() {
        XrConfig.RedisSettings invalid = new XrConfig.RedisSettings(
                true, "127.0.0.1", 6379, "", 0, 300, "ch", "s".repeat(32), false, "acl-user");
        RedisBus bus = new RedisBus(invalid, Logger.getLogger("RedisAclInvalid"));
        try {
            assertFalse(bus.start((channel, message) -> { }),
                    "配置 ACL 用户名但密码为空时必须拒绝启动");
            assertFalse(bus.connected());
        } finally {
            bus.close();
        }
    }

    @Test
    void aclAuthenticationSendsUsernameAndWrongPasswordRejected() throws Exception {
        try (ServerSocket server = new ServerSocket(0)) {
            AtomicReference<String> command = new AtomicReference<>();
            CountDownLatch handled = new CountDownLatch(1);
            Thread fake = new Thread(() -> {
                try (Socket socket = server.accept()) {
                    socket.setSoTimeout(2000);
                    InputStream in = socket.getInputStream();
                    byte[] buffer = new byte[512];
                    int read = in.read(buffer);
                    String text = new String(buffer, 0, Math.max(0, read), StandardCharsets.UTF_8);
                    command.set(text);
                    OutputStream out = socket.getOutputStream();
                    out.write("-WRONGPASS invalid username-password pair\r\n"
                            .getBytes(StandardCharsets.UTF_8));
                    out.flush();
                    handled.countDown();
                } catch (Exception ignored) {
                }
            }, "FakeRedisAcl");
            fake.setDaemon(true);
            fake.start();
            XrConfig.RedisSettings settings = new XrConfig.RedisSettings(
                    true, "127.0.0.1", server.getLocalPort(), "wrong", 0, 500,
                    "ch", "s".repeat(32), false, "xrwarp");
            RedisBus bus = new RedisBus(settings, Logger.getLogger("RedisAclWrongPass"));
            try {
                bus.start((channel, message) -> { });
                assertTrue(handled.await(3, TimeUnit.SECONDS), "假 Redis 应收到连接与 AUTH");
                String sent = command.get();
                assertNotNull(sent);
                assertTrue(sent.contains("AUTH") && sent.contains("xrwarp") && sent.contains("wrong"),
                        "ACL 路径必须发送 AUTH username password：" + sent);
                Thread.sleep(120);
                assertFalse(bus.connected(), "错误口令被 Redis 拒绝后不得标记已连接");
            } finally {
                bus.close();
            }
        }
    }

    @Test
    void useSslStartsTlsHandshakeInsteadOfPlainResp() throws Exception {
        try (ServerSocket server = new ServerSocket(0)) {
            AtomicReference<Integer> firstByte = new AtomicReference<>(-1);
            CountDownLatch accepted = new CountDownLatch(1);
            Thread fake = new Thread(() -> {
                try (Socket socket = server.accept()) {
                    socket.setSoTimeout(2000);
                    int b = socket.getInputStream().read();
                    firstByte.set(b);
                    accepted.countDown();
                } catch (Exception ignored) {
                }
            }, "FakePlainRedisForTls");
            fake.setDaemon(true);
            fake.start();
            XrConfig.RedisSettings settings = new XrConfig.RedisSettings(
                    true, "127.0.0.1", server.getLocalPort(), "", 0, 800,
                    "ch", "s".repeat(32), true, "");
            RedisBus bus = new RedisBus(settings, Logger.getLogger("RedisTlsHandshake"));
            try {
                bus.start((channel, message) -> { });
                assertTrue(accepted.await(3, TimeUnit.SECONDS), "启用 TLS 时应连接并主动发起握手");
                assertEquals(0x16, firstByte.get(),
                        "TLS 首字节必须是 TLS ClientHello（0x16），而不是明文 RESP '*'");
                assertFalse(bus.connected(), "对端不是 TLS 服务时握手失败必须 fail-closed");
            } finally {
                bus.close();
            }
        }
    }
}
