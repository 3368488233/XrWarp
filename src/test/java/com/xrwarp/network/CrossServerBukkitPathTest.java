package com.xrwarp.network;

import com.xrwarp.config.XrConfig;
import com.xrwarp.scheduler.SchedulerAdapter;
import com.xrwarp.testutil.BukkitBootstrap;
import com.xrwarp.testutil.TestSupport;
import org.bukkit.Bukkit;
import org.bukkit.Server;
import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.entity.Player;
import org.bukkit.plugin.messaging.Messenger;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Level;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 在假 Bukkit Server 门面下覆盖跨服启用/停用、本地玩家提交、失败结算、自目标请求与超时。 */
public final class CrossServerBukkitPathTest {

    private static final String SECRET = "XrWarp-Test-Secret-0123456789-abcdef";
    private static final String SELF = "lobby";

    @Test
    void startEnableReloadShutdownCoversRegistrationLifecycle() throws Exception {
        Fixture f = fixture(true);
        try {
            f.service.start();
            assertTrue(f.service.enabled());
            assertTrue(f.server.registered.contains("BungeeCord"));
            assertNotNull(f.scheduler.timer.get(), "应注册心跳定时器");
            assertTrue(f.service.networkLines().get(0).contains("启用"));
            f.scheduler.timer.get().run();

            f.service.reload();
            assertTrue(f.service.enabled());

            f.service.shutdown();
            assertFalse(f.service.enabled());
            assertTrue(f.server.unregistered.contains("BungeeCord"));
            assertTrue(f.service.networkLines().get(0).contains("关闭"));
        } finally {
            f.close();
        }
    }

    @Test
    void sendForLocalPlayerCoversSuccessAndAllFailureSettlements() throws Exception {
        Fixture f = fixture(true);
        try {
            f.service.start();
            List<String> console = new ArrayList<>();
            CommandSender sender = sender(console, true, "Console");
            Player ok = f.player("Steve", UUID.randomUUID(), true, null);
            f.server.playersByName.put("Steve", ok);
            f.server.playersById.put(ok.getUniqueId(), ok);
            f.service.send(sender, "Steve", "survival");
            assertEquals(1, f.server.pluginMessages.size(), "成功路径应发送一次代理插件消息");
            byte[] payload = f.server.pluginMessages.get(0);
            DataInputStream in = new DataInputStream(new ByteArrayInputStream(payload));
            assertEquals("Connect", in.readUTF());
            assertEquals("survival", in.readUTF());
            assertTrue(f.server.consoleMessages.stream().anyMatch(m -> m.contains("已把 Steve 提交传送到 survival")));

            List<String> secondConsole = new ArrayList<>();
            CommandSender sender2 = sender(secondConsole, true, "Admin");
            Player broken = f.player("Alex", UUID.randomUUID(), true,
                    new IllegalStateException("channel-broken"));
            f.server.playersByName.put("Alex", broken);
            f.service.send(sender2, "Alex", "survival");
            assertTrue(f.server.consoleMessages.stream().anyMatch(m -> m.contains("代理通道发送失败：channel-broken")));

            List<String> thirdConsole = new ArrayList<>();
            CommandSender sender3 = sender(thirdConsole, true, "Mod");
            Player offline = f.player("Herobrine", UUID.randomUUID(), false, null);
            f.server.playersByName.put("Herobrine", offline);
            f.service.send(sender3, "Herobrine", "survival");
            assertTrue(f.server.consoleMessages.stream().anyMatch(m -> m.contains("玩家已离线")));

            // 调度器拒绝任务：必须结算为失败并通知请求人，而不是只占着冷却。
            f.scheduler.throwOnEntity = true;
            List<String> fourthConsole = new ArrayList<>();
            CommandSender sender4 = sender(fourthConsole, true, "Helper");
            Player rejected = f.player("Rejected", UUID.randomUUID(), true, null);
            f.server.playersByName.put("Rejected", rejected);
            f.service.send(sender4, "Rejected", "survival");
            assertTrue(f.server.consoleMessages.stream().anyMatch(m -> m.contains("传送调度失败")));
            f.scheduler.throwOnEntity = false;

            // 玩家实体在线期间下线：runAtEntity 运行后再次检查 isOnline。
            AtomicBoolean online = new AtomicBoolean(true);
            Player flaky = f.player("Flaky", UUID.randomUUID(), true, null, online);
            f.server.playersByName.put("Flaky", flaky);
            f.scheduler.beforeRun = () -> online.set(false);
            List<String> fifthConsole = new ArrayList<>();
            f.service.send(sender(fifthConsole, true, "Ops"), "Flaky", "survival");
            f.scheduler.beforeRun = null;
            assertTrue(f.server.consoleMessages.stream().anyMatch(m -> m.contains("玩家已离线")));
        } finally {
            f.close();
        }
    }

    @Test
    void remoteTransferAndLocalNotifyErrorsAreIsolated() throws Exception {
        Fixture f = fixture(true);
        try {
            f.service.start();
            UUID uuid = UUID.randomUUID();
            Player ok = f.player("Steve", uuid, true, null);
            f.server.playersById.put(uuid, ok);
            f.server.playersByName.put("Steve", ok);
            invokeTransferLocal(f, ok, "survival", "rid-remote-ok", "Console", null, true, "creative");
            assertEquals(1, f.server.pluginMessages.size(), "远程请求在目标服成功提交后应回报结果");

            Player fail = f.player("Broken", UUID.randomUUID(), true, new IllegalStateException("nope"));
            invokeTransferLocal(f, fail, "survival", "rid-remote-fail", "Console", null, true, "creative");
            assertEquals(1, f.server.pluginMessages.size(), "失败路径不应再发代理消息");

            // 本地通知但玩家已不在线：只记录审计，不抛异常。
            Player gone = f.player("Gone", UUID.randomUUID(), true, null);
            invokeTransferLocal(f, gone, "survival", "rid-local-ok", "Console", uuid, false, SELF);

            // notifyRequester 的调度失败被捕获，不影响调用方。
            f.service.shutdown();
            f.service.start();
            f.scheduler.throwOnEntity = true;
            List<String> console = new ArrayList<>();
            CommandSender sender = sender(console, true, "Console");
            Player local = f.player("Local", UUID.randomUUID(), true, null);
            f.server.playersByName.put("Local", local);
            f.service.send(sender, "Local", "survival");
            assertTrue(f.scheduler.throwOnEntity);
        } finally {
            f.close();
        }
    }

    @Test
    void timeoutSelfTargetRequestAndPruningPaths() throws Exception {
        Fixture f = fixture(true);
        try {
            f.service.start();
            f.putPending("rid-timeout", "Requester", null, "Steve", "survival", System.currentTimeMillis());
            Method timeout = CrossServerService.class.getDeclaredMethod("timeout", String.class);
            timeout.setAccessible(true);
            timeout.invoke(f.service, "rid-timeout");
            timeout.invoke(f.service, "rid-timeout");
            assertTrue(f.server.consoleMessages.stream().anyMatch(m -> m.contains("跨服请求超时")));

            // 自目标请求且玩家不在线：立即回报失败结果并记入去重表。
            long now = System.currentTimeMillis();
            String failedId = UUID.randomUUID().toString();
            f.onMessage(signed("REQ|" + failedId + "|survival|" + SELF + "|Nobody|" + now + "|" + newNonce()));
            assertTrue(f.seenRequests().containsKey(failedId), "无玩家时仍记入去重表但不回失败包");

            // 自目标请求且玩家在线：立即回报成功结果。
            Player here = f.player("Here", UUID.randomUUID(), true, null);
            f.server.playersByName.put("Here", here);
            String hereId = UUID.randomUUID().toString();
            f.onMessage(signed("REQ|" + hereId + "|survival|" + SELF + "|Here|" + now + "|" + newNonce()));
            assertTrue(f.seenRequests().containsKey(hereId));

            // 非自目标的白名单请求且玩家存在：走代理提交。
            String remoteId = UUID.randomUUID().toString();
            Player remote = f.player("Remote", UUID.randomUUID(), true, null);
            f.server.playersByName.put("Remote", remote);
            f.onMessage(signed("REQ|" + remoteId + "|creative|survival|Remote|" + now + "|" + newNonce()));
            assertEquals(1, f.server.pluginMessages.size());

            // 冷却表超过阈值会清理历史项；去重表超过上限会裁剪。
            Map<String, Long> cooldowns = f.lastRequestAt();
            for (int i = 0; i < 4200; i++) cooldowns.put("old-" + i, now - 7_200_000L);
            Method pruneCooldowns = CrossServerService.class.getDeclaredMethod("pruneCooldowns", long.class);
            pruneCooldowns.setAccessible(true);
            pruneCooldowns.invoke(f.service, now);
            assertTrue(cooldowns.size() < 200);

            Map<String, Long> seen = f.seenRequests();
            for (int i = 0; i < 4100; i++) seen.put("req-" + i, now);
            Method remember = CrossServerService.class.getDeclaredMethod("rememberRequest",
                    String.class, long.class);
            remember.setAccessible(true);
            Object remembered = remember.invoke(f.service, "fresh-request", now);
            assertEquals(true, remembered);
            assertTrue(seen.size() <= 4097, "去重表不应无限增长");
        } finally {
            f.close();
        }
    }

    private static void invokeTransferLocal(Fixture f, Player player, String target, String requestId,
                                            String requesterName, UUID requesterUuid,
                                            boolean remote, String requesterServer) throws Exception {
        Method m = CrossServerService.class.getDeclaredMethod("transferLocal",
                Player.class, String.class, String.class, String.class, UUID.class,
                boolean.class, String.class);
        m.setAccessible(true);
        m.invoke(f.service, player, target, requestId, requesterName, requesterUuid,
                remote, requesterServer);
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

    private static CommandSender sender(List<String> sink, boolean permission, String name) {
        return (CommandSender) Proxy.newProxyInstance(CommandSender.class.getClassLoader(),
                new Class<?>[]{CommandSender.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "hasPermission" -> permission;
                    case "sendMessage" -> {
                        if (args != null && args.length > 0 && args[0] instanceof String s) sink.add(s);
                        yield null;
                    }
                    case "getName" -> name;
                    case "toString" -> "FakeSender(" + name + ")";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> null;
                });
    }

    private static Player playerProxy(String name, UUID id, boolean initiallyOnline, Throwable sendFailure,
                                      AtomicBoolean online, List<byte[]> sink) {
        return (Player) Proxy.newProxyInstance(Player.class.getClassLoader(),
                new Class<?>[]{Player.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "getUniqueId" -> id;
                    case "getName" -> name;
                    case "isOnline" -> online.get();
                    case "sendPluginMessage" -> {
                        if (sendFailure != null) throw sendFailure;
                        if (args != null && args.length > 2 && args[2] instanceof byte[] data) {
                            sink.add(data.clone());
                        }
                        yield null;
                    }
                    case "sendMessage" -> null;
                    case "hasPermission" -> true;
                    case "toString" -> "FakePlayer(" + name + ")";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> null;
                });
    }

    private static Fixture fixture(boolean enabled) throws Exception {
        var yaml = TestSupport.defaultYaml();
        yaml.set("cross-server.enabled", enabled);
        yaml.set("cross-server.server-id", SELF);
        yaml.set("cross-server.proxy-channel", "BungeeCord");
        yaml.set("cross-server.allowed-servers", List.of("survival", "lobby"));
        yaml.set("cross-server.request-cooldown-seconds", 0);
        yaml.set("cross-server.request-timeout-seconds", 1.0);
        yaml.set("redis.enabled", false);
        yaml.set("redis.channel", "xrwarp:network");
        yaml.set("redis.shared-secret", SECRET);
        XrConfig config = new XrConfig(TestSupport.fakePlugin(yaml));
        Logger logger = Logger.getLogger("XrWarpCrossBukkitPathTest");
        logger.setLevel(Level.OFF);
        logger.setUseParentHandlers(false);
        BukkitBootstrap.install();
        FakeServer server = new FakeServer();
        Field serverField = Bukkit.class.getDeclaredField("server");
        serverField.setAccessible(true);
        Object previousServer = serverField.get(null);
        serverField.set(null, server.build());
        FakeScheduler scheduler = new FakeScheduler();
        CrossServerService service = new CrossServerService(null, scheduler, config,
                new com.xrwarp.store.TransferRepository(null, logger), logger);
        return new Fixture(server, scheduler, service, previousServer);
    }

    private static final class Fixture {
        final FakeServer server;
        final FakeScheduler scheduler;
        final CrossServerService service;
        final Object previousServer;

        Fixture(FakeServer server, FakeScheduler scheduler, CrossServerService service,
                Object previousServer) {
            this.server = server;
            this.scheduler = scheduler;
            this.service = service;
            this.previousServer = previousServer;
        }

        Player player(String name, UUID id, boolean initiallyOnline, Throwable sendFailure) {
            return playerProxy(name, id, initiallyOnline, sendFailure,
                    new AtomicBoolean(initiallyOnline), server.pluginMessages);
        }

        Player player(String name, UUID id, boolean initiallyOnline, Throwable sendFailure,
                      AtomicBoolean online) {
            return playerProxy(name, id, initiallyOnline, sendFailure, online, server.pluginMessages);
        }

        void onMessage(String message) throws Exception {
            Method m = CrossServerService.class.getDeclaredMethod("onRedisMessage",
                    String.class, String.class);
            m.setAccessible(true);
            m.invoke(service, "xrwarp:network", message);
        }

        @SuppressWarnings("unchecked")
        Map<String, Long> servers() throws Exception {
            Field field = CrossServerService.class.getDeclaredField("servers");
            field.setAccessible(true);
            return (Map<String, Long>) field.get(service);
        }

        @SuppressWarnings("unchecked")
        Map<String, Long> seenRequests() throws Exception {
            Field field = CrossServerService.class.getDeclaredField("seenRequests");
            field.setAccessible(true);
            return (Map<String, Long>) field.get(service);
        }

        @SuppressWarnings("unchecked")
        Map<String, Long> lastRequestAt() throws Exception {
            Field field = CrossServerService.class.getDeclaredField("lastRequestAt");
            field.setAccessible(true);
            return (Map<String, Long>) field.get(service);
        }

        @SuppressWarnings("unchecked")
        Map<String, Object> pending() throws Exception {
            Field field = CrossServerService.class.getDeclaredField("pending");
            field.setAccessible(true);
            return (Map<String, Object>) field.get(service);
        }

        void putPending(String requestId, String requesterName, UUID requesterUuid,
                        String playerName, String targetServer, long createdAt) throws Exception {
            Class<?> cls = Class.forName("com.xrwarp.network.CrossServerService$Pending");
            var ctor = cls.getDeclaredConstructor(String.class, String.class, UUID.class,
                    String.class, String.class, long.class);
            ctor.setAccessible(true);
            pending().put(requestId, ctor.newInstance(requestId, requesterName, requesterUuid,
                    playerName, targetServer, createdAt));
        }

        void close() {
            try { service.shutdown(); } catch (Throwable ignored) { }
            try {
                Field field = Bukkit.class.getDeclaredField("server");
                field.setAccessible(true);
                field.set(null, previousServer);
            } catch (Exception e) {
                throw new AssertionError("恢复 Bukkit.server 失败", e);
            }
        }
    }

    /** 用动态代理实现 Server 与 Messenger，只响应本服务用到的门面方法。 */
    private static final class FakeServer {
        final Map<String, Player> playersByName = new HashMap<>();
        final Map<UUID, Player> playersById = new HashMap<>();
        final List<byte[]> pluginMessages = new ArrayList<>();
        final Set<String> registered = new HashSet<>();
        final Set<String> unregistered = new HashSet<>();
        final List<String> consoleMessages = new ArrayList<>();
        ConsoleCommandSender console = null;

        Server build() {
            Messenger messenger = (Messenger) Proxy.newProxyInstance(Messenger.class.getClassLoader(),
                    new Class<?>[]{Messenger.class}, (proxy, method, args) -> switch (method.getName()) {
                        case "isOutgoingChannelRegistered" -> registered.contains(String.valueOf(args[1]));
                        case "registerOutgoingPluginChannel" -> registered.add(String.valueOf(args[1]));
                        case "unregisterOutgoingPluginChannel" -> unregistered.add(String.valueOf(args[1]));
                        case "toString" -> "FakeMessenger";
                        case "hashCode" -> System.identityHashCode(proxy);
                        case "equals" -> proxy == args[0];
                        default -> null;
                    });
            return (Server) Proxy.newProxyInstance(Server.class.getClassLoader(),
                    new Class<?>[]{Server.class}, (proxy, method, args) -> switch (method.getName()) {
                        case "getMessenger" -> messenger;
                        case "getPlayerExact" -> playersByName.get(String.valueOf(args[0]));
                        case "getPlayer" -> args[0] instanceof UUID id ? playersById.get(id) : null;
                        case "getConsoleSender" -> console == null
                                ? pickConsole() : console;
                        case "getName" -> "FakeServer";
                        case "toString" -> "FakeServer";
                        case "hashCode" -> System.identityHashCode(proxy);
                        case "equals" -> proxy == args[0];
                        default -> null;
                    });
        }

        private ConsoleCommandSender pickConsole() {
            console = (ConsoleCommandSender) Proxy.newProxyInstance(
                    ConsoleCommandSender.class.getClassLoader(),
                    new Class<?>[]{ConsoleCommandSender.class}, (proxy, method, args) -> switch (method.getName()) {
                        case "hasPermission" -> true;
                        case "getName" -> "CONSOLE";
                        case "sendMessage" -> {
                            if (args != null && args.length > 0) {
                                if (args[0] instanceof String s) consoleMessages.add(s);
                                else if (args[0] instanceof String[] arr) consoleMessages.addAll(List.of(arr));
                            }
                            yield null;
                        }
                        case "toString" -> "FakeConsole";
                        case "hashCode" -> System.identityHashCode(proxy);
                        case "equals" -> proxy == args[0];
                        default -> null;
                    });
            return console;
        }
    }

    private static final class FakeScheduler implements SchedulerAdapter {
        final AtomicReference<Runnable> timer = new AtomicReference<>();
        final AtomicInteger later = new AtomicInteger();
        volatile boolean throwOnEntity;
        volatile Runnable beforeRun;

        @Override public void runGlobal(Runnable runnable) { runnable.run(); }
        @Override public void runAtEntity(Player player, Runnable runnable) {
            if (throwOnEntity) throw new IllegalStateException("scheduler-closed");
            if (beforeRun != null) beforeRun.run();
            runnable.run();
        }
        @Override public void runAtChunk(org.bukkit.World world, int cx, int cz, Runnable runnable) { runnable.run(); }
        @Override public void runAtEntityLater(Player player, Runnable runnable, long delayTicks) { runnable.run(); }
        @Override public void runAsync(Runnable runnable) { runnable.run(); }
        @Override public void runLater(Runnable runnable, long delayTicks) { later.incrementAndGet(); }
        @Override public Runnable runTimer(Runnable runnable, long delayTicks, long periodTicks) {
            timer.set(runnable);
            return () -> { };
        }
        @Override public boolean isFolia() { return false; }
        @Override public void shutdown() { }
    }
}
