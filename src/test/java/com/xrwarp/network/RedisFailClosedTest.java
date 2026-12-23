package com.xrwarp.network;

import com.xrwarp.config.XrConfig;
import com.xrwarp.scheduler.SchedulerAdapter;
import com.xrwarp.testutil.BukkitBootstrap;
import com.xrwarp.testutil.Fakes;
import com.xrwarp.testutil.TestSupport;
import org.bukkit.World;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Proxy;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** P1-3：AUTH/SELECT/SUBSCRIBE/PUBLISH 应答校验失败必须 fail-closed、明确告警并禁用跨服发送。 */
public final class RedisFailClosedTest {

    @BeforeAll
    static void bootstrap() {
        BukkitBootstrap.install();
    }

    @Test
    void wrongPasswordFailsClosedWithWarningAndNoRetry() throws Exception {
        try (FakeResp server = new FakeResp(FakeResp.Mode.AUTH_REJECT)) {
            Logger logger = capturingLogger("RedisFailClosedWrongPass");
            List<String> warnings = attach(logger);
            XrConfig.RedisSettings settings = new XrConfig.RedisSettings(
                    true, "127.0.0.1", server.port(), "wrong-password", 0, 500,
                    "xrwarp:test", "s".repeat(32));
            RedisBus bus = new RedisBus(settings, logger);
            try {
                assertTrue(bus.start((channel, message) -> { }));
                waitUntil(bus::failClosed, 3000);
                assertFalse(bus.connected(), "认证失败后不得标记已连接");
                assertTrue(warnings.stream().anyMatch(w -> w.contains("fail-closed")
                        && w.contains("WRONGPASS")), "必须输出明确 AUTH fail-closed WARNING：" + warnings);
                assertFalse(bus.start((channel, message) -> { }), "fail-closed 后不得重新启动");
                int before = server.connections.get();
                bus.publish("should-not-send");
                Thread.sleep(150);
                assertEquals(before, server.connections.get(), "fail-closed 后不得再发起发布连接");
                assertTrue(server.commands.stream().anyMatch(c -> c.startsWith("AUTH")),
                        "应实际发送 AUTH 并校验应答，commands=" + server.commands);
            } finally {
                bus.close();
            }
        }
    }

    @Test
    void wrongAclUsernameFailsClosedWithWarning() throws Exception {
        try (FakeResp server = new FakeResp(FakeResp.Mode.ACL_NO_PERM)) {
            Logger logger = capturingLogger("RedisFailClosedAclUser");
            List<String> warnings = attach(logger);
            XrConfig.RedisSettings settings = new XrConfig.RedisSettings(
                    true, "127.0.0.1", server.port(), "right-password", 0, 500,
                    "xrwarp:test", "s".repeat(32), false, "bad-acl-user");
            RedisBus bus = new RedisBus(settings, logger);
            try {
                bus.start((channel, message) -> { });
                waitUntil(bus::failClosed, 3000);
                assertFalse(bus.connected());
                assertTrue(warnings.stream().anyMatch(w -> w.contains("fail-closed")
                        && w.contains("订阅连接")), "必须输出明确 ACL fail-closed WARNING：" + warnings);
                assertTrue(server.commands.stream().anyMatch(c -> c.startsWith("AUTH")
                                && c.contains("bad-acl-user") && c.contains("right-password")),
                        "ACL 路径必须发送 AUTH username password：" + server.commands);
                assertEquals(1, server.connections.get(), "fail-closed 后必须停止重试");
            } finally {
                bus.close();
            }
        }
    }

    @Test
    void outOfRangeDatabaseFailsClosedWithWarning() throws Exception {
        try (FakeResp server = new FakeResp(FakeResp.Mode.SELECT_REJECT)) {
            Logger logger = capturingLogger("RedisFailClosedDb");
            List<String> warnings = attach(logger);
            XrConfig.RedisSettings settings = new XrConfig.RedisSettings(
                    true, "127.0.0.1", server.port(), "", 99, 500,
                    "xrwarp:test", "s".repeat(32));
            RedisBus bus = new RedisBus(settings, logger);
            try {
                bus.start((channel, message) -> { });
                waitUntil(bus::failClosed, 3000);
                assertFalse(bus.connected());
                assertTrue(warnings.stream().anyMatch(w -> w.contains("fail-closed")
                        && w.contains("订阅连接")), "必须输出明确 SELECT fail-closed WARNING：" + warnings);
                assertTrue(server.commands.stream().anyMatch(c -> c.startsWith("SELECT 99")),
                        "越界 database 应发送 SELECT 99 并校验失败：" + server.commands);
                assertEquals(1, server.connections.get(), "fail-closed 后必须停止重试");
            } finally {
                bus.close();
            }
        }
    }

    @Test
    void publishErrorReplyFailsClosedAndDisablesSending() throws Exception {
        try (FakeResp server = new FakeResp(FakeResp.Mode.PUBLISH_REJECT)) {
            Logger logger = capturingLogger("RedisFailClosedPublish");
            List<String> warnings = attach(logger);
            XrConfig.RedisSettings settings = new XrConfig.RedisSettings(
                    true, "127.0.0.1", server.port(), "", 0, 500,
                    "xrwarp:test", "s".repeat(32));
            RedisBus bus = new RedisBus(settings, logger);
            try {
                assertTrue(bus.start((channel, message) -> { }));
                waitUntil(bus::connected, 3000);
                bus.publish("hello");
                waitUntil(bus::failClosed, 3000);
                assertFalse(bus.connected());
                assertTrue(warnings.stream().anyMatch(w -> w.contains("fail-closed")
                        && w.contains("发布连接") && w.contains("NOPERM")),
                        "发布应答 -NOPERM 必须触发 fail-closed 告警：" + warnings);
                assertTrue(server.commands.stream().anyMatch(c -> c.startsWith("PUBLISH")),
                        "发布命令必须发送并校验应答：" + server.commands);
                int before = server.connections.get();
                Thread.sleep(100);
                assertEquals(before, server.connections.get(), "fail-closed 后发布连接关闭且不得重试");
            } finally {
                bus.close();
            }
        }
    }

    @Test
    void crossServerServiceRefusesRemoteSendWhenRedisFailsClosed() throws Exception {
        try (FakeResp server = new FakeResp(FakeResp.Mode.AUTH_REJECT)) {
            Logger logger = capturingLogger("RedisFailClosedCrossServer");
            List<String> warnings = attach(logger);
            YamlConfiguration yaml = TestSupport.defaultYaml();
            yaml.set("cross-server.enabled", true);
            yaml.set("cross-server.server-id", "lobby");
            yaml.set("cross-server.proxy-channel", "BungeeCord");
            yaml.set("cross-server.allowed-servers", List.of("survival"));
            yaml.set("cross-server.request-cooldown-seconds", 0);
            yaml.set("redis.enabled", true);
            yaml.set("redis.host", "127.0.0.1");
            yaml.set("redis.port", server.port());
            yaml.set("redis.password", "wrong-password");
            yaml.set("redis.channel", "xrwarp:test");
            yaml.set("redis.shared-secret", "0123456789abcdef0123456789abcdef");
            yaml.set("redis.timeout-seconds", 0.5);
            Plugin plugin = TestSupport.fakePlugin(yaml);
            XrConfig config = new XrConfig(plugin);
            Runnable restore = Fakes.installServer(new HashMap<>(), new HashMap<>());
            CrossServerService service = new CrossServerService(plugin, new FakeScheduler(), config,
                    null, logger);
            try {
                service.start();
                waitUntil(() -> warnings.stream().anyMatch(w -> w.contains("fail-closed")), 3000);
                assertFalse(service.redisConnected(), "Redis 认证失败后 redisConnected 必须为 false");
                List<String> messages = new CopyOnWriteArrayList<>();
                CommandSender sender = sender(messages);
                service.send(sender, "Steve", "survival");
                assertTrue(messages.stream().anyMatch(m -> m.contains("需要启用 Redis")),
                        "Redis fail-closed 后远程跨服发送必须被拒绝并明确提示：" + messages);
                assertTrue(server.commands.stream().noneMatch(c -> c.startsWith("PUBLISH")),
                        "fail-closed 时不得向 Redis 发布跨服请求：" + server.commands);
            } finally {
                service.shutdown();
                restore.run();
            }
        }
    }

    private static Logger capturingLogger(String name) {
        Logger logger = Logger.getLogger(name + "-" + System.nanoTime());
        logger.setUseParentHandlers(false);
        logger.setLevel(Level.ALL);
        return logger;
    }

    private static List<String> attach(Logger logger) {
        List<String> events = new CopyOnWriteArrayList<>();
        logger.addHandler(new Handler() {
            @Override public void publish(LogRecord record) {
                if (record.getLevel().intValue() >= Level.WARNING.intValue()) {
                    events.add(record.getLevel() + " " + record.getMessage());
                }
            }
            @Override public void flush() { }
            @Override public void close() { }
        });
        return events;
    }

    private static void waitUntil(java.util.function.BooleanSupplier condition, long timeoutMs)
            throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) return;
            Thread.sleep(15L);
        }
        throw new AssertionError("等待 Redis 状态超时");
    }

    private static CommandSender sender(List<String> messages) {
        return (CommandSender) Proxy.newProxyInstance(CommandSender.class.getClassLoader(),
                new Class<?>[]{CommandSender.class}, (p, m, a) -> switch (m.getName()) {
                    case "hasPermission" -> true;
                    case "getName" -> "CONSOLE";
                    case "sendMessage" -> {
                        if (a != null && a.length > 0) {
                            if (a[0] instanceof String s) messages.add(s);
                            else if (a[0] instanceof String[] arr) messages.addAll(List.of(arr));
                        }
                        yield null;
                    }
                    case "toString" -> "RedisFailClosedSender";
                    case "hashCode" -> System.identityHashCode(p);
                    case "equals" -> p == a[0];
                    default -> Fakes.defaultValue(m.getReturnType());
                });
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

    private static final class FakeResp implements AutoCloseable {
        enum Mode { AUTH_REJECT, ACL_NO_PERM, SELECT_REJECT, PUBLISH_REJECT }

        final Mode mode;
        final ServerSocket server;
        final ExecutorService pool = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "RedisFailClosedFake");
            t.setDaemon(true);
            return t;
        });
        final Set<Socket> sockets = ConcurrentHashMap.newKeySet();
        final List<String> commands = new CopyOnWriteArrayList<>();
        final AtomicInteger connections = new AtomicInteger();
        final AtomicBoolean running = new AtomicBoolean(true);

        FakeResp(Mode mode) throws IOException {
            this.mode = mode;
            this.server = new ServerSocket(0);
            Thread accept = new Thread(() -> {
                while (running.get()) {
                    try {
                        Socket socket = server.accept();
                        connections.incrementAndGet();
                        sockets.add(socket);
                        pool.execute(() -> handle(socket));
                    } catch (IOException e) {
                        if (!running.get()) return;
                    }
                }
            }, "RedisFailClosedAccept");
            accept.setDaemon(true);
            accept.start();
        }

        int port() {
            return server.getLocalPort();
        }

        private void handle(Socket socket) {
            try (Socket s = socket;
                 InputStream in = new BufferedInputStream(s.getInputStream());
                 OutputStream out = new BufferedOutputStream(s.getOutputStream())) {
                while (running.get()) {
                    List<String> command = readCommand(in);
                    if (command == null || command.isEmpty()) return;
                    String rendered = String.join(" ", command);
                    commands.add(rendered);
                    String op = command.get(0).toUpperCase(Locale.ROOT);
                    String response;
                    switch (op) {
                        case "AUTH" -> response = switch (mode) {
                            case AUTH_REJECT -> "-WRONGPASS invalid username-password pair\r\n";
                            case ACL_NO_PERM -> "-NOPERM this user has no permissions\r\n";
                            default -> "+OK\r\n";
                        };
                        case "SELECT" -> response = mode == Mode.SELECT_REJECT
                                ? "-ERR DB index is out of range\r\n" : "+OK\r\n";
                        case "SUBSCRIBE" -> {
                            String ch = command.get(1);
                            response = "*3\r\n$9\r\nsubscribe\r\n$" + ch.getBytes(StandardCharsets.UTF_8).length
                                    + "\r\n" + ch + "\r\n:1\r\n";
                        }
                        case "PUBLISH" -> response = mode == Mode.PUBLISH_REJECT
                                ? "-NOPERM this user has no permissions to run the 'publish' command\r\n"
                                : ":1\r\n";
                        default -> response = "+OK\r\n";
                    }
                    out.write(response.getBytes(StandardCharsets.UTF_8));
                    out.flush();
                }
            } catch (IOException ignored) {
                // 客户端 fail-closed 关闭连接属于预期路径。
            } finally {
                sockets.remove(socket);
            }
        }

        private static List<String> readCommand(InputStream in) throws IOException {
            int marker = in.read();
            if (marker < 0 || marker != '*') return null;
            int count = Integer.parseInt(readLine(in));
            List<String> args = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                if (in.read() != '$') return null;
                int length = Integer.parseInt(readLine(in));
                byte[] data = in.readNBytes(length);
                if (data.length != length) return null;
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
            running.set(false);
            server.close();
            for (Socket socket : sockets) {
                try { socket.close(); } catch (IOException ignored) { }
            }
            sockets.clear();
            pool.shutdownNow();
        }
    }
}
