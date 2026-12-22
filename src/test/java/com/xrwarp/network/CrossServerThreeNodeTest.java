package com.xrwarp.network;

import com.xrwarp.config.XrConfig;
import com.xrwarp.scheduler.SchedulerAdapter;
import com.xrwarp.store.Database;
import com.xrwarp.store.TransferRepository;
import com.xrwarp.testutil.BukkitBootstrap;
import com.xrwarp.testutil.Fakes;
import com.xrwarp.testutil.TestSupport;
import org.bukkit.Bukkit;
import org.bukkit.Server;
import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.messaging.Messenger;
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
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P1-01：真实 RESP2 假 Redis 上跑 A-B-C 三节点协议：C 无玩家不回失败，B 恰好一次
 * Connect + HLD + 正向 RESULT，A 恰好一次 SUCCESS 且审计 SUCCESS；早到/非持有者结果
 * 不提前结算，无人持有只在超时失败。
 */
public final class CrossServerThreeNodeTest {

    private static final String SECRET = "XrWarp-ThreeNode-Test-Secret-0123456789";
    private static final String CHANNEL = "xrwarp:network";

    @Test
    void threeNodeSuccessEarlyResultNonHolderAndTimeout() throws Exception {
        BukkitBootstrap.install();
        try (FakeRedis redis = new FakeRedis();
             Harness h = new Harness(redis)) {
            Database auditDb = Database.open(new XrConfig.StorageSettings(
                    "h2", "xrwarp_", "mem:threenode_" + UUID.randomUUID().toString().substring(0, 8),
                    false, "127.0.0.1", 3306, "minecraft", "root", "", false, "UTC", 4, 1, 5000),
                    Path.of(System.getProperty("java.io.tmpdir")), quietLogger());
            TransferRepository auditA = new TransferRepository(auditDb, quietLogger());
            TransferRepository auditB = new TransferRepository(auditDb, quietLogger());
            TransferRepository auditC = new TransferRepository(auditDb, quietLogger());
            Node a = h.startNode("a", redis.port(), auditA);
            Node b = h.startNode("b", redis.port(), auditB);
            Node c = h.startNode("c", redis.port(), auditC);
            try {
                assertTrue(h.awaitConnected(a, b, c), "三节点 Redis 订阅必须全部连接");
                h.renameSubscriber(a, "a");
                h.renameSubscriber(b, "b");
                h.renameSubscriber(c, "c");
                h.setNode("a");

                Player steve = h.addPlayerToB("Steve", UUID.randomUUID());
                CommandSender senderA = h.consoleSender("a");
                a.service.send(senderA, "Steve", "c");
                waitUntil(() -> a.console.stream().anyMatch(m -> m.contains("已把 Steve 提交传送到 c")), 5000);

                long successCount = a.console.stream()
                        .filter(m -> m.contains("已把 Steve 提交传送到 c")).count();
                assertEquals(1, successCount, "A 只能收到一次 SUCCESS 提示");
                assertFalse(a.console.stream().anyMatch(m -> m.contains("跨服传送失败")));
                assertFalse(a.console.stream().anyMatch(m -> m.contains("超时")));
                assertEquals(1, b.pluginMessages.size(), "B 必须恰好向代理发送一次 Connect");
                assertTrue(c.pluginMessages.isEmpty(), "C 无玩家不得发送 Connect");
                String connect = new String(b.pluginMessages.get(0), StandardCharsets.UTF_8);
                assertTrue(connect.contains("Connect") && connect.contains("c"));

                String requestId = publishedRequestId(redis, "Steve", "c");
                long hld = redis.messages.stream().filter(m -> m.contains("HLD|" + requestId + "|a|b|")).count();
                long resOk = redis.messages.stream()
                        .filter(m -> m.contains("RES|" + requestId + "|a|c|Steve|1|b|")).count();
                long resFail = redis.messages.stream()
                        .filter(m -> m.contains("RES|" + requestId + "|a|c|Steve|0|")).count();
                assertEquals(1, hld, "B 必须发布一次持有声明");
                assertEquals(1, resOk, "B 必须发布一次正向结果");
                assertEquals(0, resFail, "C 空服不得抢先回 FAILED 结果");

                auditA.close();
                auditB.close();
                auditC.close();
                try (Connection conn = auditDb.connection();
                     PreparedStatement ps = conn.prepareStatement(
                             "SELECT transfer_state FROM xrwarp_transfers WHERE request_id=?")) {
                    ps.setString(1, requestId);
                    try (ResultSet rs = ps.executeQuery()) {
                        assertTrue(rs.next(), "请求审计记录应存在");
                        assertEquals("SUCCESS", rs.getString(1),
                                "A/B 独立异步写入竞态后审计终态仍必须为 SUCCESS");
                    }
                }

                // 早到结果（RES 先于 HLD）不能提前结算为失败；匹配的 HLD 到达后恰好结算一次。
                String earlyId = UUID.randomUUID().toString();
                h.putPending(a, earlyId, "EarlyGuy", "c");
                long now = System.currentTimeMillis();
                h.onMessage(a, signed("RES|" + earlyId + "|a|c|EarlyGuy|1|b|" + now + "|" + nonce()));
                assertTrue(h.pending(a).containsKey(earlyId), "早到结果不得提前结算");
                assertEquals(0, count(a.console, "已把 EarlyGuy 提交传送到 c"));
                h.onMessage(a, signed("HLD|" + earlyId + "|a|b|" + now + "|" + nonce()));
                assertFalse(h.pending(a).containsKey(earlyId), "HLD 到达后应结算");
                assertEquals(1, count(a.console, "已把 EarlyGuy 提交传送到 c"));
                h.onMessage(a, signed("RES|" + earlyId + "|a|c|EarlyGuy|1|b|" + now + "|" + nonce()));
                assertEquals(1, count(a.console, "已把 EarlyGuy 提交传送到 c"),
                        "重复结果不得再次结算或产生第二条提示");

                // 非持有者（C 空回包）在 HLD 之后到达也必须拒绝，不能提前失败；随后 B 正向结果成功。
                String nonHolderId = UUID.randomUUID().toString();
                h.putPending(a, nonHolderId, "NonHolder", "c");
                long rejectedBefore = a.service.nonHolderResultRejectedCount();
                h.onMessage(a, signed("HLD|" + nonHolderId + "|a|b|" + now + "|" + nonce()));
                h.onMessage(a, signed("RES|" + nonHolderId + "|a|c|NonHolder|0|c|" + now + "|" + nonce()));
                assertTrue(h.pending(a).containsKey(nonHolderId), "非持有者结果不得提前结算");
                assertEquals(rejectedBefore + 1, a.service.nonHolderResultRejectedCount());
                assertFalse(a.console.stream().anyMatch(m -> m.contains("跨服传送失败")));
                h.onMessage(a, signed("RES|" + nonHolderId + "|a|c|NonHolder|1|b|" + now + "|" + nonce()));
                assertFalse(h.pending(a).containsKey(nonHolderId));
                assertEquals(1, count(a.console, "已把 NonHolder 提交传送到 c"));

                // 无人持有：既不成功也不提前失败，只在超时后失败一次。
                String timeoutId = UUID.randomUUID().toString();
                h.putPending(a, timeoutId, "NobodyThere", "c");
                h.onMessage(a, signed("RES|" + timeoutId + "|a|c|NobodyThere|0|c|" + now + "|" + nonce()));
                assertTrue(h.pending(a).containsKey(timeoutId), "无人持有的空回包不能提前失败");
                h.invokeTimeout(a, timeoutId);
                assertFalse(h.pending(a).containsKey(timeoutId));
                assertEquals(1, count(a.console, "跨服请求超时"));
                assertEquals(0, count(a.console, "已把 NobodyThere 提交传送到 c"));
                System.out.println("XRW2-EVIDENCE three-node: A_SUCCESS=1 B_CONNECT=1 HLD=1 RES_OK=1 "
                        + "RES_FAIL=0 audit=SUCCESS early_result=deferred duplicate=settled-once "
                        + "nonholder=rejected timeout=once");
            } finally {
                a.close();
                b.close();
                c.close();
                try { auditDb.close(); } catch (Throwable ignored) { }
            }
        }
    }

    private static long count(List<String> messages, String needle) {
        return messages.stream().filter(m -> m.contains(needle)).count();
    }

    private static String publishedRequestId(FakeRedis redis, String player, String target) {
        for (String msg : redis.messages) {
            String payload = payloadOf(msg);
            if (payload.startsWith("REQ|") && payload.contains("|" + player + "|")
                    && payload.contains("|" + target + "|")) {
                String[] p = payload.split("\\|", -1);
                return p[1];
            }
        }
        throw new AssertionError("未找到请求发布消息");
    }

    private static String payloadOf(String signedMessage) {
        int first = signedMessage.indexOf('|');
        int last = signedMessage.lastIndexOf('|');
        if (first < 0 || last <= first) return "";
        return signedMessage.substring(first + 1, last);
    }

    private static String signed(String payload) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] digest = mac.doFinal(payload.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte value : digest) hex.append(String.format("%02x", value));
            return "XRW2|" + payload + "|" + hex;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String nonce() {
        return "n" + UUID.randomUUID().toString().replace("-", "");
    }

    private static void waitUntil(java.util.function.BooleanSupplier cond, long timeoutMs)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (cond.getAsBoolean()) return;
            Thread.sleep(20);
        }
        assertTrue(cond.getAsBoolean(), "等待条件超时");
    }

    private static Logger quietLogger() {
        Logger logger = Logger.getLogger("XrWarpThreeNodeTest");
        logger.setLevel(Level.OFF);
        logger.setUseParentHandlers(false);
        return logger;
    }

    private static final class Node implements AutoCloseable {
        final String id;
        final CrossServerService service;
        final List<String> console = new CopyOnWriteArrayList<>();
        final List<byte[]> pluginMessages = new CopyOnWriteArrayList<>();
        final Map<String, Player> players = new ConcurrentHashMap<>();
        final Map<UUID, Player> playersById = new ConcurrentHashMap<>();

        Node(String id, CrossServerService service) {
            this.id = id;
            this.service = service;
        }

        @Override public void close() {
            try { service.shutdown(); } catch (Throwable ignored) { }
        }
    }

    private static final class Harness implements AutoCloseable {
        final FakeRedis redis;
        final ThreadLocal<String> node = ThreadLocal.withInitial(() -> "a");
        final AtomicInteger counter = new AtomicInteger();
        final List<Node> nodes = new ArrayList<>();
        final Object previousServer;
        final Map<String, Node> byId = new ConcurrentHashMap<>();

        Harness(FakeRedis redis) throws Exception {
            this.redis = redis;
            Field serverField = Bukkit.class.getDeclaredField("server");
            serverField.setAccessible(true);
            previousServer = serverField.get(null);
            serverField.set(null, serverProxy());
        }

        void setNode(String id) {
            node.set(id);
        }

        String currentNode() {
            String threadName = Thread.currentThread().getName();
            if (threadName.startsWith("Redis-")) {
                return threadName.substring("Redis-".length()).toLowerCase(java.util.Locale.ROOT);
            }
            return node.get().toLowerCase(java.util.Locale.ROOT);
        }

        Server serverProxy() {
            Messenger messenger = (Messenger) Proxy.newProxyInstance(
                    Messenger.class.getClassLoader(), new Class<?>[]{Messenger.class},
                    (p, m, a) -> switch (m.getName()) {
                        case "isOutgoingChannelRegistered" -> true;
                        case "registerOutgoingPluginChannel" -> null;
                        case "unregisterOutgoingPluginChannel" -> null;
                        case "toString" -> "ThreeNodeMessenger";
                        case "hashCode" -> System.identityHashCode(p);
                        case "equals" -> p == a[0];
                        default -> null;
                    });
            return (Server) Proxy.newProxyInstance(Server.class.getClassLoader(),
                    new Class<?>[]{Server.class}, (p, m, a) -> switch (m.getName()) {
                        case "getMessenger" -> messenger;
                        case "getPlayerExact" -> {
                            Node n = byId.get(currentNode());
                            yield n == null ? null : n.players.get(String.valueOf(a[0]));
                        }
                        case "getPlayer" -> {
                            Node n = byId.get(currentNode());
                            yield n == null ? null : n.playersById.get((UUID) a[0]);
                        }
                        case "getConsoleSender" -> consoleSender(currentNode());
                        case "getName" -> "ThreeNodeServer";
                        case "getLogger" -> quietLogger();
                        case "toString" -> "ThreeNodeServer";
                        case "hashCode" -> System.identityHashCode(p);
                        case "equals" -> p == a[0];
                        default -> Fakes.defaultValue(m.getReturnType());
                    });
        }

        CommandSender consoleSender(String nodeId) {
            Node n = byId.get(nodeId);
            List<String> sink = n == null ? new CopyOnWriteArrayList<>() : n.console;
            return (CommandSender) Proxy.newProxyInstance(
                    ConsoleCommandSender.class.getClassLoader(),
                    new Class<?>[]{ConsoleCommandSender.class}, (p, m, a) -> switch (m.getName()) {
                        case "hasPermission" -> true;
                        case "getName" -> "CONSOLE";
                        case "sendMessage" -> {
                            if (a != null && a.length > 0) {
                                if (a[0] instanceof String s) sink.add(s);
                                else if (a[0] instanceof String[] arr) sink.addAll(List.of(arr));
                            }
                            yield null;
                        }
                        case "toString" -> "Console(" + nodeId + ")";
                        case "hashCode" -> System.identityHashCode(p);
                        case "equals" -> p == a[0];
                        default -> Fakes.defaultValue(m.getReturnType());
                    });
        }

        Node startNode(String id, int port, TransferRepository transfers) throws Exception {
            Map<String, Object> yamlMap = new java.util.HashMap<>();
            var yaml = TestSupport.defaultYaml();
            yaml.set("cross-server.enabled", true);
            yaml.set("cross-server.server-id", id);
            yaml.set("cross-server.proxy-channel", "BungeeCord");
            yaml.set("cross-server.allowed-servers", List.of("a", "b", "c"));
            yaml.set("cross-server.request-cooldown-seconds", 0);
            yaml.set("cross-server.request-timeout-seconds", 2.0);
            yaml.set("redis.enabled", true);
            yaml.set("redis.host", "127.0.0.1");
            yaml.set("redis.port", port);
            yaml.set("redis.channel", CHANNEL);
            yaml.set("redis.shared-secret", SECRET);
            yaml.set("redis.timeout-seconds", 0.8);
            Plugin plugin = TestSupport.fakePlugin(yaml);
            XrConfig config = new XrConfig(plugin);
            CrossServerService service = new CrossServerService(plugin, new FakeScheduler(), config,
                    transfers, quietLogger());
            Node node = new Node(id, service);
            byId.put(id, node);
            nodes.add(node);
            service.start();
            return node;
        }

        boolean awaitConnected(Node... list) throws InterruptedException {
            long deadline = System.currentTimeMillis() + 5000;
            while (System.currentTimeMillis() < deadline) {
                boolean all = true;
                for (Node n : list) all &= n.service.redisConnected();
                if (all) return true;
                Thread.sleep(20);
            }
            return false;
        }

        void renameSubscriber(Node node, String name) throws Exception {
            Field redisField = CrossServerService.class.getDeclaredField("redis");
            redisField.setAccessible(true);
            RedisBus bus = (RedisBus) redisField.get(node.service);
            Field threadField = RedisBus.class.getDeclaredField("subscriberThread");
            threadField.setAccessible(true);
            Thread thread = (Thread) threadField.get(bus);
            if (thread != null) thread.setName("Redis-" + name);
        }

        Player addPlayerToB(String name, UUID uuid) {
            Node b = byId.get("b");
            Player player = (Player) Proxy.newProxyInstance(Player.class.getClassLoader(),
                    new Class<?>[]{Player.class}, (p, m, a) -> switch (m.getName()) {
                        case "getUniqueId" -> uuid;
                        case "getName" -> name;
                        case "isOnline" -> true;
                        case "hasPermission" -> true;
                        case "sendPluginMessage" -> {
                            if (a != null && a.length > 2 && a[2] instanceof byte[] data) {
                                b.pluginMessages.add(data.clone());
                            }
                            yield null;
                        }
                        case "sendMessage" -> null;
                        case "toString" -> "Player(" + name + ")";
                        case "hashCode" -> System.identityHashCode(p);
                        case "equals" -> p == a[0];
                        default -> Fakes.defaultValue(m.getReturnType());
                    });
            b.players.put(name, player);
            b.playersById.put(uuid, player);
            return player;
        }

        void putPending(Node node, String requestId, String playerName, String target) throws Exception {
            Class<?> cls = Class.forName("com.xrwarp.network.CrossServerService$Pending");
            var ctor = cls.getDeclaredConstructor(String.class, String.class, UUID.class,
                    String.class, String.class, long.class);
            ctor.setAccessible(true);
            pending(node).put(requestId, ctor.newInstance(requestId, "CONSOLE", null,
                    playerName, target, System.currentTimeMillis()));
        }

        @SuppressWarnings("unchecked")
        Map<String, Object> pending(Node node) throws Exception {
            Field f = CrossServerService.class.getDeclaredField("pending");
            f.setAccessible(true);
            return (Map<String, Object>) f.get(node.service);
        }

        void onMessage(Node node, String message) throws Exception {
            Method m = CrossServerService.class.getDeclaredMethod("onRedisMessage",
                    String.class, String.class);
            m.setAccessible(true);
            m.invoke(node.service, CHANNEL, message);
        }

        void invokeTimeout(Node node, String requestId) throws Exception {
            Method m = CrossServerService.class.getDeclaredMethod("timeout", String.class);
            m.setAccessible(true);
            m.invoke(node.service, requestId);
        }

        @Override public void close() {
            for (Node n : nodes) n.close();
            try {
                Field serverField = Bukkit.class.getDeclaredField("server");
                serverField.setAccessible(true);
                serverField.set(null, previousServer);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException("恢复 Bukkit.server 失败", e);
            }
        }
    }

    private static final class FakeScheduler implements SchedulerAdapter {
        @Override public void runGlobal(Runnable r) { r.run(); }
        @Override public void runAtEntity(Player p, Runnable r) { r.run(); }
        @Override public void runAtChunk(org.bukkit.World w, int x, int z, Runnable r) { r.run(); }
        @Override public void runAtEntityLater(Player p, Runnable r, long d) { }
        @Override public void runAsync(Runnable r) { r.run(); }
        @Override public void runLater(Runnable r, long d) { }
        @Override public Runnable runTimer(Runnable r, long d, long p) { return () -> { }; }
        @Override public boolean isFolia() { return false; }
        @Override public void shutdown() { }
    }

    /** 极简 RESP2 假 Redis：支持 AUTH/SELECT/SUBSCRIBE/PUBLISH 与跨订阅者广播。 */
    private static final class FakeRedis implements AutoCloseable {
        final ServerSocket server;
        final int port;
        final List<OutputStream> subscribers = new CopyOnWriteArrayList<>();
        final List<String> messages = new CopyOnWriteArrayList<>();
        final ExecutorService pool = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "FakeRedis");
            t.setDaemon(true);
            return t;
        });
        volatile boolean running = true;

        FakeRedis() throws IOException {
            server = new ServerSocket(0);
            port = server.getLocalPort();
            Thread accept = new Thread(this::acceptLoop, "FakeRedis-Accept");
            accept.setDaemon(true);
            accept.start();
        }

        int port() {
            return port;
        }

        private void acceptLoop() {
            while (running) {
                try {
                    Socket socket = server.accept();
                    pool.execute(() -> serve(socket));
                } catch (IOException e) {
                    if (running) continue;
                    return;
                }
            }
        }

        private void serve(Socket socket) {
            try (Socket s = socket) {
                InputStream in = new BufferedInputStream(s.getInputStream());
                OutputStream out = new BufferedOutputStream(s.getOutputStream());
                while (running) {
                    List<String> cmd = readCommand(in);
                    if (cmd == null || cmd.isEmpty()) return;
                    String op = cmd.get(0).toUpperCase(java.util.Locale.ROOT);
                    switch (op) {
                        case "AUTH", "SELECT" -> {
                            out.write("+OK\r\n".getBytes(StandardCharsets.US_ASCII));
                            out.flush();
                        }
                        case "SUBSCRIBE" -> {
                            String channel = cmd.size() > 1 ? cmd.get(1) : CHANNEL;
                            subscribers.add(out);
                            out.write(("*3\r\n$9\r\nsubscribe\r\n$" + channel.getBytes(StandardCharsets.UTF_8).length
                                    + "\r\n" + channel + "\r\n:1\r\n").getBytes(StandardCharsets.UTF_8));
                            out.flush();
                        }
                        case "PUBLISH" -> {
                            String channel = cmd.size() > 1 ? cmd.get(1) : CHANNEL;
                            String message = cmd.size() > 2 ? cmd.get(2) : "";
                            messages.add(message);
                            for (OutputStream sub : subscribers) {
                                String frame = "*3\r\n$7\r\nmessage\r\n$"
                                        + channel.getBytes(StandardCharsets.UTF_8).length + "\r\n"
                                        + channel + "\r\n$"
                                        + message.getBytes(StandardCharsets.UTF_8).length + "\r\n"
                                        + message + "\r\n";
                                synchronized (sub) {
                                    sub.write(frame.getBytes(StandardCharsets.UTF_8));
                                    sub.flush();
                                }
                            }
                            out.write(":0\r\n".getBytes(StandardCharsets.US_ASCII));
                            out.flush();
                        }
                        default -> {
                            out.write("+OK\r\n".getBytes(StandardCharsets.US_ASCII));
                            out.flush();
                        }
                    }
                }
            } catch (IOException ignored) {
            } finally {
                try { subscribers.remove(outOf(socket)); } catch (Throwable ignored) { }
            }
        }

        private OutputStream outOf(Socket socket) {
            return null;
        }

        private static List<String> readCommand(InputStream in) throws IOException {
            int marker = in.read();
            if (marker < 0) return null;
            if (marker != '*') return null;
            int count = Integer.parseInt(readLine(in));
            List<String> args = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                int dollar = in.read();
                if (dollar != '$') return null;
                int length = Integer.parseInt(readLine(in));
                byte[] data = in.readNBytes(length);
                if (data.length != length) return null;
                expectCrlf(in);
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
                    int n = in.read();
                    if (n == '\n') return line.toString(StandardCharsets.UTF_8);
                } else {
                    line.write(b);
                }
            }
        }

        private static void expectCrlf(InputStream in) throws IOException {
            if (in.read() != '\r' || in.read() != '\n') throw new IOException("bad crlf");
        }

        @Override public void close() throws IOException {
            running = false;
            server.close();
            for (OutputStream sub : subscribers) {
                try { sub.close(); } catch (IOException ignored) { }
            }
            pool.shutdownNow();
        }
    }
}
