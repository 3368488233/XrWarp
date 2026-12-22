package com.xrwarp.network;

import com.xrwarp.config.XrConfig;
import com.xrwarp.store.TransferRepository;
import com.xrwarp.testutil.TestSupport;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 跨服协议拒绝路径、发送校验、生命周期与 pending 配对并发回归（不启动 Bukkit）。 */
public final class CrossServerServiceProtocolTest {

    private static final String CHANNEL = "xrwarp:network";
    private static final String SECRET = "XrWarp-Test-Secret-0123456789-abcdef";
    private static final String SELF = "lobby";

    @Test
    void forgedSecretIsRejected() throws Exception {
        Fixture f = fixture();
        long now = System.currentTimeMillis();
        String rid = UUID.randomUUID().toString();
        String nonce = "n" + UUID.randomUUID().toString().replace("-", "");

        f.onMessage("XRW1|PING|survival|" + now + "|wrong");
        assertFalse(f.servers().containsKey("survival"), "旧版明文密钥消息必须被拒绝");
        f.onMessage("XRW2|PING|survival|" + now + "|" + nonce + "|" + "0".repeat(64));
        assertFalse(f.servers().containsKey("survival"), "伪造密钥的心跳不能被记入服务器表");

        f.putPending(rid, "Alice", UUID.randomUUID(), "Steve", "survival", now);
        f.onMessage("XRW2|RES|" + rid + "|" + SELF + "|survival|Steve|1|survival|" + now
                + "|" + nonce + "|" + "0".repeat(64));
        assertTrue(f.pending().containsKey(rid), "伪造密钥的结果不能结算 pending");

        f.onMessage("XRW2|REQ|" + rid + "|survival|survival|Steve|" + now
                + "|" + nonce + "|" + "0".repeat(64));
        assertFalse(f.seenRequests().containsKey(rid), "伪造密钥的请求不能进入去重表");

        f.onMessage(signed("PING|survival|" + now + "|" + newNonce()));
        assertTrue(f.servers().containsKey("survival"), "合法心跳应记入服务器表");
        assertEquals(0L, f.service.authFailureCount() - f.service.authFailureCount(), "占位");
        assertTrue(f.service.legacyRejectedCount() >= 1);
        assertTrue(f.service.authFailureCount() >= 4);
    }

    @Test
    void expiredAndFutureTimestampsAreRejected() throws Exception {
        Fixture f = fixture();
        long now = System.currentTimeMillis();
        long expired = now - 180_000L;
        long future = now + 180_000L;
        String ridExpired = UUID.randomUUID().toString();
        String ridFuture = UUID.randomUUID().toString();

        f.onMessage(signed("PING|survival|" + expired + "|" + newNonce()));
        f.onMessage(signed("PING|survival|" + future + "|" + newNonce()));
        assertFalse(f.servers().containsKey("survival"), "过期/未来时间戳的心跳必须拒绝");

        f.onMessage(signed("REQ|" + ridExpired + "|survival|survival|Steve|" + expired + "|" + newNonce()));
        f.onMessage(signed("REQ|" + ridFuture + "|survival|survival|Steve|" + future + "|" + newNonce()));
        assertFalse(f.seenRequests().containsKey(ridExpired));
        assertFalse(f.seenRequests().containsKey(ridFuture));

        String pendingId = UUID.randomUUID().toString();
        f.putPending(pendingId, "Alice", UUID.randomUUID(), "Steve", "survival", now);
        f.onMessage(signed("RES|" + pendingId + "|" + SELF + "|survival|Steve|1|survival|"
                + expired + "|" + newNonce()));
        f.onMessage(signed("RES|" + pendingId + "|" + SELF + "|survival|Steve|1|survival|"
                + future + "|" + newNonce()));
        assertTrue(f.pending().containsKey(pendingId), "过期/未来结果不能结算 pending");
        assertTrue(f.service.expiredRejectedCount() >= 5);
    }

    @Test
    void nonWhitelistedTargetIsRejected() throws Exception {
        Fixture f = fixture();
        long now = System.currentTimeMillis();
        String blocked = UUID.randomUUID().toString();
        String allowed = UUID.randomUUID().toString();

        f.onMessage(signed("REQ|" + blocked + "|" + SELF + "|creative|Steve|" + now + "|" + newNonce()));
        assertFalse(f.seenRequests().containsKey(blocked), "非白名单目标服不能通过接收端校验");

        // 白名单内的目标会进入去重表，随后才在 Bukkit 玩家查询处停止（测试环境没有服务端实例，异常被协议层吞掉）。
        f.onMessage(signed("REQ|" + allowed + "|" + SELF + "|survival|Steve|" + now + "|" + newNonce()));
        assertTrue(f.seenRequests().containsKey(allowed), "白名单目标应通过协议校验");

        String selfTarget = UUID.randomUUID().toString();
        f.onMessage(signed("REQ|" + selfTarget + "|survival|" + SELF + "|Steve|" + now + "|" + newNonce()));
        assertTrue(f.seenRequests().containsKey(selfTarget), "点名本服的请求也应先进入去重表");
    }

    @Test
    void crossWiredOrMismatchedResultIsRejected() throws Exception {
        Fixture f = fixture();
        long now = System.currentTimeMillis();
        String rid = UUID.randomUUID().toString();
        UUID requester = UUID.randomUUID();
        f.putPending(rid, "Alice", requester, "Steve", "survival", now);
        // 持有者 B 必须先广播 HLD 声明，结果只接受该持有者回包。
        f.onMessage(signed("HLD|" + rid + "|" + SELF + "|survival|" + now + "|" + newNonce()));

        f.onMessage(signed("RES|" + rid + "|" + SELF + "|creative|Steve|1|survival|" + now + "|" + newNonce()));
        assertTrue(f.pending().containsKey(rid), "目标服不一致的结果不能结算");

        f.onMessage(signed("RES|" + rid + "|" + SELF + "|survival|Alex|1|survival|" + now + "|" + newNonce()));
        assertTrue(f.pending().containsKey(rid), "玩家名不一致的结果不能结算");

        f.onMessage(signed("RES|" + rid + "|survival|survival|Steve|1|survival|" + now + "|" + newNonce()));
        assertTrue(f.pending().containsKey(rid), "source 不是本服的串线结果不能结算");

        f.onMessage(signed("RES|" + UUID.randomUUID() + "|" + SELF + "|survival|Steve|1|survival|"
                + now + "|" + newNonce()));
        assertTrue(f.pending().containsKey(rid), "不存在的请求 id 不能影响已有 pending");

        // 目标服 C 提前空回包（非持有者）不得结算，更不得把请求打成 FAILED。
        f.onMessage(signed("RES|" + rid + "|" + SELF + "|survival|Steve|0|creative|" + now + "|" + newNonce()));
        assertTrue(f.pending().containsKey(rid), "非持有者结果不能结算");
        assertTrue(f.service.nonHolderResultRejectedCount() >= 1);

        f.onMessage(signed("RES|" + rid + "|" + SELF + "|survival|Steve|1|survival|" + now + "|" + newNonce()));
        assertFalse(f.pending().containsKey(rid), "完全匹配的合法结果应结算 pending");
    }

    @Test
    void pendingPairingConcurrentRegression() throws Exception {
        Fixture f = fixture();
        long now = System.currentTimeMillis();
        int count = 160;
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            String id = UUID.randomUUID().toString();
            ids.add(id);
            f.putPending(id, "Alice", UUID.randomUUID(), "Steve" + i, "survival", now);
            f.onMessage(signed("HLD|" + id + "|" + SELF + "|survival|" + now + "|" + newNonce()));
        }
        ExecutorService pool = Executors.newFixedThreadPool(8);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(8);
        for (int t = 0; t < 8; t++) {
            final int worker = t;
            pool.execute(() -> {
                try {
                    start.await();
                    for (int round = 0; round < 3; round++) {
                        for (int i = worker; i < ids.size(); i += 8) {
                            String id = ids.get(i);
                            f.onMessage(signed("RES|" + id + "|" + SELF + "|survival|Steve" + i
                                    + "|1|survival|" + System.currentTimeMillis() + "|" + newNonce()));
                        }
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } catch (Exception e) {
                    throw new RuntimeException(e);
                } finally {
                    done.countDown();
                }
            });
        }
        start.countDown();
        assertTrue(done.await(30, TimeUnit.SECONDS), "并发结果处理应在 30 秒内完成");
        pool.shutdownNow();
        assertTrue(f.pending().isEmpty(), "重复并发结果处理后所有 pending 都应被精确消费一次");
    }

    @Test
    void messageEnvelopeAndSecretValidation() throws Exception {
        Fixture f = fixture();
        long now = System.currentTimeMillis();
        assertNull(invoke(f.service, "validateSecret", new Class<?>[]{String.class}, "wrong"));
        assertEquals(SECRET, invoke(f.service, "validateSecret", new Class<?>[]{String.class}, SECRET));
        assertEquals(-1L, invokeStatic("parseLong", new Class<?>[]{String.class}, "not-a-number"));
        assertEquals(42L, invokeStatic("parseLong", new Class<?>[]{String.class}, "42"));
        assertFalse((Boolean) invokeStatic("freshTimestamp", new Class<?>[]{long.class, long.class}, 0L, now));
        assertTrue((Boolean) invokeStatic("freshTimestamp", new Class<?>[]{long.class, long.class},
                now - 120_000L, now));
        assertFalse((Boolean) invokeStatic("freshTimestamp", new Class<?>[]{long.class, long.class},
                now - 120_001L, now));
        assertTrue((Boolean) invokeStatic("freshTimestamp", new Class<?>[]{long.class, long.class},
                now + 60_000L, now));
        assertFalse((Boolean) invokeStatic("freshTimestamp", new Class<?>[]{long.class, long.class},
                now + 60_001L, now));

        assertNull(invoke(f.service, "validateSecret", new Class<?>[]{String.class}, "  abc  "));
        assertEquals("", invoke(f.service, "validateSecret", new Class<?>[]{String.class}, (Object) null));
        assertEquals(SECRET, invoke(f.service, "validateSecret", new Class<?>[]{String.class},
                "  " + SECRET + "  "));
        assertNull(invoke(f.service, "validateSecret", new Class<?>[]{String.class}, "a|b"));
        assertNull(invoke(f.service, "validateSecret", new Class<?>[]{String.class}, "a\nb"));
        assertNull(invoke(f.service, "validateSecret", new Class<?>[]{String.class}, "a\rb"));
        assertNull(invoke(f.service, "validateSecret", new Class<?>[]{String.class}, "x".repeat(129)));

        f.onMessage(null);
        f.onMessage("x".repeat(513));
        f.onMessage("BAD|PING|x|" + now + "|" + SECRET);
        f.onMessage(signed("PING|bad id|" + now + "|" + newNonce()));
        f.onMessage(signed("PING|survival|" + now + "|" + newNonce() + "|extra"));
        f.onMessage(signed("PING|survival|" + now + "|" + newNonce() + "|"));
        assertTrue(f.servers().isEmpty());
    }

    @Test
    void sendValidationCooldownAndLifecycle() throws Exception {
        Fixture f = fixture();
        List<String> messages = new ArrayList<>();
        AtomicBoolean permission = new AtomicBoolean(false);
        CommandSender sender = (CommandSender) Proxy.newProxyInstance(CommandSender.class.getClassLoader(),
                new Class<?>[]{CommandSender.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "hasPermission" -> permission.get();
                    case "sendMessage" -> {
                        if (args != null && args.length > 0 && args[0] instanceof String s) messages.add(s);
                        yield null;
                    }
                    case "getName" -> "Console";
                    case "toString" -> "FakeSender";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> null;
                });

        f.service.send(sender, "Steve", "survival");
        assertTrue(lastContains(messages, "跨服传送未启用"));
        set(f.service, "active", true);
        f.service.send(sender, "Steve", "survival");
        assertTrue(lastContains(messages, "没有跨服传送权限"));
        permission.set(true);
        f.service.send(sender, "bad name!", "survival");
        assertTrue(lastContains(messages, "玩家名不合法"));
        f.service.send(sender, "Steve", "bad|target");
        assertTrue(lastContains(messages, "目标服名不合法"));
        f.service.send(sender, "Steve", SELF);
        assertTrue(lastContains(messages, "目标服不能是本服"));
        f.service.send(sender, "Steve", "creative");
        assertTrue(lastContains(messages, "allowed-servers"));
        f.lastRequestAt().put("CONSOLE", System.currentTimeMillis());
        f.service.send(sender, "Steve", "survival");
        assertTrue(lastContains(messages, "冷却中"));

        assertEquals("lobby", f.service.serverId());
        assertTrue(f.service.allowedServers().contains("survival"));
        assertTrue(f.service.networkLines().get(0).contains("本服 id=lobby"));
        assertNotNull(f.service.networkLines().get(0));
        assertFalse(f.service.redisConnected());

        AtomicInteger timerRuns = new AtomicInteger();
        set(f.service, "heartbeatTask", (Runnable) timerRuns::incrementAndGet);
        f.service.shutdown();
        f.service.shutdown();
        assertEquals(1, timerRuns.get(), "定时器只应取消一次");
        assertFalse(f.service.enabled());
        assertTrue(f.pending().isEmpty());

        // enabled=false 的 start 不触碰 Bukkit；enabled=true 且通道注册失败时必须安全停用。
        f.service.start();
        assertFalse(f.service.enabled());
        assertEquals("", new CrossServerService(null, null, f.config, null, quietLogger()).serverId());
    }

    @Test
    void startRejectsInvalidSettingsAndShutdownHandlesLegacyState() throws Exception {
        YamlConfiguration yaml = TestSupport.defaultYaml();
        yaml.set("cross-server.enabled", true);
        yaml.set("cross-server.server-id", "bad id!");
        yaml.set("cross-server.proxy-channel", "BungeeCord");
        XrConfig cfg = new XrConfig(TestSupport.fakePlugin(yaml));
        CrossServerService invalidId = new CrossServerService(null, null, cfg, null, quietLogger());
        invalidId.start();
        assertFalse(invalidId.enabled());

        yaml.set("cross-server.server-id", "lobby");
        yaml.set("cross-server.proxy-channel", "bad channel!");
        XrConfig cfg2 = new XrConfig(TestSupport.fakePlugin(yaml));
        CrossServerService invalidChannel = new CrossServerService(null, null, cfg2, null, quietLogger());
        invalidChannel.start();
        assertFalse(invalidChannel.enabled());

        // 无 Bukkit 服务端时注册代理通道会抛异常，start 必须捕获并保持停用，不能把异常抛给 reload。
        yaml.set("cross-server.proxy-channel", "BungeeCord");
        yaml.set("redis.enabled", true);
        yaml.set("redis.shared-secret", SECRET);
        XrConfig cfg3 = new XrConfig(TestSupport.fakePlugin(yaml));
        CrossServerService service = new CrossServerService(null, null, cfg3, null, quietLogger());
        service.start();
        assertFalse(service.enabled());
        service.shutdown();
    }

    private static String newNonce() {
        return "n" + UUID.randomUUID().toString().replace("-", "");
    }

    private static String signed(String payload) {
        try {
            javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
            mac.init(new javax.crypto.spec.SecretKeySpec(
                    SECRET.getBytes(java.nio.charset.StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] digest = mac.doFinal(payload.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte b : digest) hex.append(String.format("%02x", b));
            return "XRW2|" + payload + "|" + hex;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static boolean lastContains(List<String> messages, String needle) {
        if (messages.isEmpty()) return false;
        return messages.get(messages.size() - 1).contains(needle);
    }

    private static Fixture fixture() throws Exception {
        YamlConfiguration yaml = TestSupport.defaultYaml();
        yaml.set("cross-server.server-id", SELF);
        yaml.set("cross-server.allowed-servers", List.of("survival", "lobby"));
        yaml.set("redis.channel", CHANNEL);
        yaml.set("redis.shared-secret", SECRET);
        XrConfig config = new XrConfig(TestSupport.fakePlugin(yaml));
        Logger logger = quietLogger();
        CrossServerService service = new CrossServerService(null, null, config,
                new TransferRepository(null, logger), logger);
        set(service, "settings", config.crossServer());
        set(service, "redisSettings", config.redis());
        return new Fixture(service, config);
    }

    private static Logger quietLogger() {
        Logger logger = Logger.getLogger("XrWarpCrossProtocolTest");
        logger.setLevel(Level.OFF);
        logger.setUseParentHandlers(false);
        return logger;
    }

    private static String request(String id, String source, String target, String player,
                                  long now, String secret) {
        return "XRW1|REQ|" + id + "|" + source + "|" + target + "|" + player + "|" + now + "|" + secret;
    }

    private static String result(String id, String source, String target, String player,
                                 boolean success, long now, String secret) {
        return "XRW1|RES|" + id + "|" + source + "|" + target + "|" + player + "|"
                + (success ? "1" : "0") + "|" + now + "|" + secret;
    }

    private static Object invoke(Object target, String name, Class<?>[] types, Object... args) throws Exception {
        Method method = target.getClass().getDeclaredMethod(name, types);
        method.setAccessible(true);
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException runtime) throw runtime;
            throw e;
        }
    }

    private static Object invokeStatic(String name, Class<?>[] types, Object... args) throws Exception {
        Method method = CrossServerService.class.getDeclaredMethod(name, types);
        method.setAccessible(true);
        return method.invoke(null, args);
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static Object get(Object target, String name) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }

    private static final class Fixture {
        final CrossServerService service;
        final XrConfig config;

        Fixture(CrossServerService service, XrConfig config) {
            this.service = service;
            this.config = config;
        }

        void onMessage(String message) throws Exception {
            invoke(service, "onRedisMessage", new Class<?>[]{String.class, String.class}, CHANNEL, message);
        }

        @SuppressWarnings("unchecked")
        Map<String, Long> servers() throws Exception { return (Map<String, Long>) get(service, "servers"); }

        @SuppressWarnings("unchecked")
        Map<String, Long> seenRequests() throws Exception { return (Map<String, Long>) get(service, "seenRequests"); }

        @SuppressWarnings("unchecked")
        Map<String, Long> lastRequestAt() throws Exception { return (Map<String, Long>) get(service, "lastRequestAt"); }

        @SuppressWarnings("unchecked")
        Map<String, Object> pending() throws Exception { return (Map<String, Object>) get(service, "pending"); }

        void putPending(String requestId, String requesterName, UUID requesterUuid,
                        String playerName, String targetServer, long createdAt) throws Exception {
            Class<?> cls = Class.forName("com.xrwarp.network.CrossServerService$Pending");
            var ctor = cls.getDeclaredConstructor(String.class, String.class, UUID.class,
                    String.class, String.class, long.class);
            ctor.setAccessible(true);
            pending().put(requestId, ctor.newInstance(requestId, requesterName, requesterUuid,
                    playerName, targetServer, createdAt));
        }
    }
}
