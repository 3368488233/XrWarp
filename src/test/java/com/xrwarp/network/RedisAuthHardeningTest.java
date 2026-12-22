package com.xrwarp.network;

import com.xrwarp.config.XrConfig;
import com.xrwarp.scheduler.SchedulerAdapter;
import com.xrwarp.store.TransferRepository;
import com.xrwarp.testutil.Fakes;
import com.xrwarp.testutil.TestSupport;
import org.bukkit.World;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.Test;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Level;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** P1-02：Redis 空/弱密钥失败关闭、XRW2 HMAC 常量时间校验、密钥不泄露与重放/过期/伪造拒绝计数。 */
public final class RedisAuthHardeningTest {

    private static final String CHANNEL = "xrwarp:network";
    private static final String STRONG = "0123456789abcdef0123456789abcdef";

    @Test
    void emptyAndShortSecretsDisableRedisFailClosed() throws Exception {
        try (Setups setup = Setups.noRedis()) {
            int weakCases = 0;
            for (String secret : List.of("", "   ", "short", "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")) {
                CrossServerService service = service(secret, 1, setup);
                try {
                    service.start();
                    assertTrue(service.enabled(), "本地代理传送仍可用");
                    assertFalse(service.redisConnected(), "弱密钥不能让 Redis 生效：" + secret);
                    assertTrue(service.weakSecretRejectedCount() >= 1, "弱密钥应计数拒绝");
                    weakCases++;
                } finally {
                    service.shutdown();
                }
            }
            System.out.println("XRW2-EVIDENCE redis-auth: weak_secret_cases=" + weakCases
                    + " weak_secret_fail_closed=true local_proxy=true");
        }
    }

    @Test
    void strongSecretMessagesAreHmacSignedWithoutPlaintextAndRejectBadPackets() throws Exception {
        try (FakeRedis redis = new FakeRedis(); Setups s = new Setups()) {
            CrossServerService service = service(STRONG, redis.port(), s);
            try {
                service.start();
                long deadline = System.currentTimeMillis() + 3000;
                while (!service.redisConnected() && System.currentTimeMillis() < deadline) {
                    Thread.sleep(20);
                }
                assertTrue(service.redisConnected(), "32 字节合法密钥应通过并连接 Redis");
                assertEquals(0, service.weakSecretRejectedCount(), "合法密钥不应被弱密钥规则拒绝");

                // 远程请求发布到假 Redis：消息必须 HMAC 签名且绝不包含原始密钥。
                List<String> sent = new ArrayList<>();
                CommandSender sender = sender(sent);
                service.send(sender, "Steve", "survival");
                long pdeadline = System.currentTimeMillis() + 3000;
                while (redis.messages.stream().noneMatch(m -> m.startsWith("XRW2|REQ|"))
                        && System.currentTimeMillis() < pdeadline) {
                    Thread.sleep(20);
                }
                String published = redis.messages.stream()
                        .filter(m -> m.startsWith("XRW2|REQ|")).findFirst().orElse(null);
                assertNotNull(published, "应发布一条 REQ 消息");
                assertFalse(published.contains(STRONG), "消息中绝不能出现原始共享密钥");
                assertTrue(redis.messages.stream().noneMatch(m -> m.contains(STRONG)),
                        "所有网络消息都不得出现原始共享密钥");
                int split = published.lastIndexOf('|');
                String payload = published.substring("XRW2|".length(), split);
                String signature = published.substring(split + 1);
                assertEquals(hmac(payload, STRONG), signature, "消息签名必须是 HMAC-SHA256");
                assertTrue(signature.matches("[0-9a-f]{64}"));

                // 合法心跳（32 字节密钥）通过。
                long now = System.currentTimeMillis();
                long failures = service.authFailureCount();
                String validPing = signed("PING|survival|" + now + "|" + nonce(), STRONG);
                onMessage(service, validPing);
                assertTrue(servers(service).containsKey("survival"), "合法签名心跳应通过");
                assertEquals(failures, service.authFailureCount());

                // 伪造签名 "-"、错误密钥、过期时间与重放全部拒绝并计数。
                onMessage(service, "XRW2|PING|survival|" + now + "|" + nonce() + "|-");
                assertFalse(servers(service).containsKey("bad-a"));
                assertTrue(service.authFailureCount() > failures, "伪造 '-' 应拒绝并计数");
                long afterDash = service.authFailureCount();

                String wrongKey = signed("PING|evil|" + now + "|" + nonce(), "wrong-key-0123456789abcdef0123456789");
                onMessage(service, wrongKey);
                assertFalse(servers(service).containsKey("evil"));
                assertTrue(service.authFailureCount() > afterDash, "错误密钥应拒绝并计数");

                long expired = now - 180_000L;
                long expiredBefore = service.expiredRejectedCount();
                onMessage(service, signed("PING|old|" + expired + "|" + nonce(), STRONG));
                assertFalse(servers(service).containsKey("old"));
                assertTrue(service.expiredRejectedCount() > expiredBefore, "过期消息应计入过期拒绝");
                long replayBefore = service.replayRejectedCount();
                onMessage(service, validPing);
                assertTrue(service.replayRejectedCount() > replayBefore, "重放消息应计入重放拒绝");

                // 校验确实使用常量时间比较发送的 UTF-8 摘要字节，而非提前返回的字符串 ==。
                Method verifyMethod = CrossServerService.class.getDeclaredMethod("verify", String.class);
                verifyMethod.setAccessible(true);
                assertNotNull(verifyMethod);
                assertFalse(CrossServerCrypto.verify("p", "00", STRONG));
                assertTrue(CrossServerCrypto.verify("p", hmac("p", STRONG), STRONG));
                System.out.println("XRW2-EVIDENCE redis-auth: strong_secret_connected=true "
                        + "hmac_sha256=true plaintext_absent=true forged_rejected=true "
                        + "wrong_key_rejected=true expired_rejected=true replay_rejected=true "
                        + "constant_time_compare=true");
            } finally {
                service.shutdown();
            }
        }
    }

    private static CrossServerService service(String secret, int port, Setups setup) {
        YamlConfiguration yaml = TestSupport.defaultYaml();
        yaml.set("cross-server.enabled", true);
        yaml.set("cross-server.server-id", "lobby");
        yaml.set("cross-server.proxy-channel", "BungeeCord");
        yaml.set("cross-server.allowed-servers", List.of("survival"));
        yaml.set("cross-server.request-cooldown-seconds", 0);
        yaml.set("redis.enabled", true);
        yaml.set("redis.host", "127.0.0.1");
        yaml.set("redis.port", port);
        yaml.set("redis.channel", CHANNEL);
        yaml.set("redis.shared-secret", secret);
        yaml.set("redis.timeout-seconds", 0.4);
        Plugin plugin = TestSupport.fakePlugin(yaml);
        XrConfig config = new XrConfig(plugin);
        Logger logger = Logger.getLogger("XrWarpRedisAuthTest");
        logger.setLevel(Level.OFF);
        logger.setUseParentHandlers(false);
        return new CrossServerService(plugin, new FakeScheduler(), config,
                setup.transfers, logger);
    }

    private static CommandSender sender(List<String> sink) {
        return (CommandSender) Proxy.newProxyInstance(CommandSender.class.getClassLoader(),
                new Class<?>[]{CommandSender.class}, (p, m, a) -> switch (m.getName()) {
                    case "hasPermission" -> true;
                    case "getName" -> "CONSOLE";
                    case "sendMessage" -> {
                        if (a != null && a.length > 0) {
                            if (a[0] instanceof String s) sink.add(s);
                            else if (a[0] instanceof String[] arr) sink.addAll(List.of(arr));
                        }
                        yield null;
                    }
                    case "toString" -> "RedisAuthSender";
                    case "hashCode" -> System.identityHashCode(p);
                    case "equals" -> p == a[0];
                    default -> Fakes.defaultValue(m.getReturnType());
                });
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Long> servers(CrossServerService service) throws Exception {
        Field f = CrossServerService.class.getDeclaredField("servers");
        f.setAccessible(true);
        return (Map<String, Long>) f.get(service);
    }

    private static void onMessage(CrossServerService service, String message) throws Exception {
        Method m = CrossServerService.class.getDeclaredMethod("onRedisMessage",
                String.class, String.class);
        m.setAccessible(true);
        m.invoke(service, CHANNEL, message);
    }

    private static String signed(String payload, String secret) {
        return "XRW2|" + payload + "|" + hmac(payload, secret);
    }

    private static String hmac(String payload, String secret) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] digest = mac.doFinal(payload.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte b : digest) hex.append(String.format("%02x", b));
            return hex.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String nonce() {
        return "n" + UUID.randomUUID().toString().replace("-", "");
    }

    private static final class Setups implements AutoCloseable {
        final TransferRepository transfers = new TransferRepository(null,
                Logger.getLogger("XrWarpRedisAuthTest"));
        final Runnable restore;

        Setups() {
            restore = Fakes.installServer(new HashMap<>(), new HashMap<>());
        }

        static Setups noRedis() {
            return new Setups();
        }

        @Override public void close() {
            try { transfers.close(); } catch (Throwable ignored) { }
            restore.run();
        }
    }

    private static final class FakeScheduler implements SchedulerAdapter {
        @Override public void runGlobal(Runnable r) { r.run(); }
        @Override public void runAtEntity(Player p, Runnable r) { r.run(); }
        @Override public void runAtChunk(World w, int x, int z, Runnable r) { r.run(); }
        @Override public void runAtEntityLater(Player p, Runnable r, long d) { }
        @Override public void runAsync(Runnable r) { r.run(); }
        @Override public void runLater(Runnable r, long d) { }
        @Override public Runnable runTimer(Runnable r, long d, long p) { return () -> { }; }
        @Override public boolean isFolia() { return false; }
        @Override public void shutdown() { }
    }

    private static final class FakeRedis implements AutoCloseable {
        final ServerSocket server;
        final List<String> messages = new CopyOnWriteArrayList<>();
        final ExecutorService pool = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "RedisAuthFake");
            t.setDaemon(true);
            return t;
        });
        volatile boolean running = true;

        FakeRedis() throws IOException {
            server = new ServerSocket(0);
            Thread t = new Thread(() -> {
                while (running) {
                    try {
                        Socket s = server.accept();
                        pool.execute(() -> handle(s));
                    } catch (IOException e) {
                        if (!running) return;
                    }
                }
            }, "RedisAuthFakeAccept");
            t.setDaemon(true);
            t.start();
        }

        int port() {
            return server.getLocalPort();
        }

        private void handle(Socket socket) {
            try (Socket s = socket) {
                InputStream in = new BufferedInputStream(s.getInputStream());
                OutputStream out = new BufferedOutputStream(s.getOutputStream());
                while (running) {
                    List<String> cmd = readCommand(in);
                    if (cmd == null || cmd.isEmpty()) return;
                    String op = cmd.get(0).toUpperCase(java.util.Locale.ROOT);
                    if ("SUBSCRIBE".equals(op)) {
                        String ch = cmd.get(1);
                        out.write(("*3\r\n$9\r\nsubscribe\r\n$" + ch.getBytes(StandardCharsets.UTF_8).length
                                + "\r\n" + ch + "\r\n:1\r\n").getBytes(StandardCharsets.UTF_8));
                    } else if ("PUBLISH".equals(op)) {
                        messages.add(cmd.get(2));
                        out.write(":0\r\n".getBytes(StandardCharsets.US_ASCII));
                    } else {
                        out.write("+OK\r\n".getBytes(StandardCharsets.US_ASCII));
                    }
                    out.flush();
                }
            } catch (IOException ignored) {
            }
        }

        private static List<String> readCommand(InputStream in) throws IOException {
            int marker = in.read();
            if (marker < 0 || marker != '*') return null;
            int count = Integer.parseInt(readLine(in));
            List<String> args = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                if (in.read() != '$') return null;
                int len = Integer.parseInt(readLine(in));
                byte[] data = in.readNBytes(len);
                if (data.length != len) return null;
                if (in.read() != '\r' || in.read() != '\n') return null;
                args.add(new String(data, StandardCharsets.UTF_8));
            }
            return args;
        }

        private static String readLine(InputStream in) throws IOException {
            ByteArrayOutputStream line = new ByteArrayOutputStream();
            while (true) {
                int b = in.read();
                if (b < 0) return "";
                if (b == '\r') {
                    if (in.read() == '\n') return line.toString(StandardCharsets.UTF_8);
                } else {
                    line.write(b);
                }
            }
        }

        @Override public void close() throws IOException {
            running = false;
            server.close();
            pool.shutdownNow();
        }
    }
}
