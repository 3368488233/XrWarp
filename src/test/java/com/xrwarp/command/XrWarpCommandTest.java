package com.xrwarp.command;

import com.xrwarp.config.XrConfig;
import com.xrwarp.claim.ClaimRegistry;
import com.xrwarp.module.RtpModule;
import com.xrwarp.network.CrossServerService;
import com.xrwarp.testutil.BukkitBootstrap;
import com.xrwarp.testutil.Fakes;
import com.xrwarp.testutil.TestSupport;
import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 玩家命令与 Tab 补全：参数校验、权限/模块拦截、Brigadier 空参数兼容。 */
public final class XrWarpCommandTest {

    @BeforeAll
    static void bootstrap() {
        BukkitBootstrap.install();
    }

    @Test
    void commandRoutesUsageSendAndPlayerRtpGates() {
        Map<String, Plugin> plugins = new HashMap<>();
        Fakes.FakeWorld world = Fakes.world("world");
        Map<String, org.bukkit.World> worlds = new HashMap<>();
        worlds.put("world", world.proxy());
        Fakes.FakePlayer online = new Fakes.FakePlayer(UUID.randomUUID(), "Steve",
                world.proxy(), 0, 64, 0, 0, 0);
        Map<UUID, Player> players = new HashMap<>();
        players.put(online.uuid, online.proxy());
        Runnable restore = Fakes.installServer(worlds, players, plugins, null);
        try {
            Plugin plugin = Fakes.plugin(Fakes.tempFolder(), TestSupport.defaultYaml());
            XrConfig config = new XrConfig(plugin);
            Fakes.SyncScheduler scheduler = new Fakes.SyncScheduler();
            CrossServerService cross = new CrossServerService(plugin, scheduler, config, null,
                    plugin.getLogger());
            cross.start();
            RtpModule rtp = new RtpModule(config, new ClaimRegistry(plugin), null, scheduler,
                    null, null, null);
            XrWarpCommand command = new XrWarpCommand(rtp, cross);

            List<String> messages = new ArrayList<>();
            CommandSender console = sender(messages, false, "CONSOLE");
            assertTrue(command.run(console, new String[0]));
            assertTrue(messages.get(0).contains("/xrwarp rtp"));
            command.run(console, new String[]{"send", "Steve"});
            assertTrue(messages.get(1).contains("用法：/xrwarp send"));
            command.run(console, new String[]{"send", "Steve", "survival"});
            assertTrue(messages.get(2).contains("跨服传送未启用"));
            command.run(console, new String[]{"rtp"});
            assertTrue(messages.get(3).contains("只能由玩家执行"));
            command.run(console, new String[]{"bogus"});
            assertTrue(messages.get(4).contains("只能由玩家执行"));

            List<String> playerMessages = new ArrayList<>();
            online.messages.clear();
            // 权限关闭：第一层拦截，不进入搜索。
            online.permissions.put("xrwarp.rtp", false);
            assertTrue(command.run(online.proxy(), new String[]{"rtp"}));
            assertTrue(online.messages.get(0).contains("没有随机传送权限"));

            // 未知子命令。
            online.messages.clear();
            command.run(online.proxy(), new String[]{"nope"});
            assertTrue(online.messages.get(0).contains("未知子命令"));

            // 模块关闭：提示模块已关闭。
            var yaml = TestSupport.defaultYaml();
            yaml.set("modules.rtp", false);
            Plugin offPlugin = Fakes.plugin(Fakes.tempFolder(), yaml);
            XrConfig offConfig = new XrConfig(offPlugin);
            RtpModule offRtp = new RtpModule(offConfig, new ClaimRegistry(offPlugin), null,
                    scheduler, null, null, null);
            XrWarpCommand offCommand = new XrWarpCommand(offRtp, cross);
            online.messages.clear();
            online.permissions.put("xrwarp.rtp", true);
            assertTrue(offCommand.run(online.proxy(), new String[]{"rtp", "world"}));
            assertTrue(online.messages.get(0).contains("随机传送模块已关闭"));
            assertTrue(playerMessages.isEmpty());
            cross.shutdown();
        } finally {
            restore.run();
        }
    }

    @Test
    void playerCommandRateLimitBlocksBurstAndResetsAfterWindow() {
        Fakes.FakeWorld world = Fakes.world("world");
        Map<String, org.bukkit.World> worlds = new HashMap<>();
        worlds.put("world", world.proxy());
        Fakes.FakePlayer online = new Fakes.FakePlayer(UUID.randomUUID(), "Burst",
                world.proxy(), 0, 64, 0, 0, 0);
        Map<UUID, Player> players = new HashMap<>();
        players.put(online.uuid, online.proxy());
        Runnable restore = Fakes.installServer(worlds, players);
        try {
            Plugin plugin = Fakes.plugin(Fakes.tempFolder(), TestSupport.defaultYaml());
            XrConfig config = new XrConfig(plugin);
            Fakes.SyncScheduler scheduler = new Fakes.SyncScheduler();
            CrossServerService cross = new CrossServerService(plugin, scheduler, config, null,
                    plugin.getLogger());
            cross.start();
            RtpModule rtp = new RtpModule(config, new ClaimRegistry(plugin), null, scheduler,
                    null, null, null);
            AtomicLong now = new AtomicLong(10_000L);
            XrWarpCommand command = new XrWarpCommand(rtp, cross, 2, 1_000L, now::get);
            online.messages.clear();
            assertTrue(command.run(online.proxy(), new String[]{"nope"}));
            assertTrue(command.run(online.proxy(), new String[]{"nope"}));
            assertTrue(command.run(online.proxy(), new String[]{"nope"}),
                    "超过窗口上限的命令仍返回已处理（仅提示限流）");
            assertEquals(3, online.messages.size());
            assertTrue(online.messages.get(2).contains("命令过于频繁"),
                    "第三次命令必须被每玩家速率限制拦截：" + online.messages);
            now.addAndGet(1_000L);
            command.run(online.proxy(), new String[]{"nope"});
            assertTrue(online.messages.get(3).contains("未知子命令"),
                    "窗口到期后必须恢复命令执行：" + online.messages);
            cross.shutdown();
        } finally {
            restore.run();
        }
    }

    @Test
    void configuredRateLimitTakesEffectAndIsDynamicallyRead() {
        var yaml = TestSupport.defaultYaml();
        yaml.set("commands.max-per-window", 1);
        yaml.set("commands.window-seconds", 2.0);
        yaml.set("messages.position", "chat");
        Plugin plugin = Fakes.plugin(Fakes.tempFolder(), yaml);
        XrConfig config = new XrConfig(plugin);
        XrWarpCommand command = new XrWarpCommand(null, null, config);
        List<String> messages = new ArrayList<>();
        CommandSender player = sender(messages, true, "Configured");
        assertTrue(command.run(player, new String[]{"nope"}));
        assertTrue(command.run(player, new String[]{"nope"}));
        assertEquals(2, messages.size());
        assertTrue(messages.get(1).contains("命令过于频繁"), messages.toString());
        assertTrue(messages.get(1).contains("2 秒"), messages.toString());
    }

    @Test
    void rateLimitWindowTableHasHardLruBound() {
        AtomicLong now = new AtomicLong(50_000L);
        XrWarpCommand burst = new XrWarpCommand(null, null, 1, 1_000_000L, now::get);
        for (int i = 0; i < 6000; i++) {
            CommandSender player = playerWithId(new UUID(0L, i + 1L));
            assertTrue(burst.checkRateLimit((Player) player).allowed());
        }
        assertEquals(XrWarpCommand.MAX_TRACKED_WINDOWS, burst.trackedWindowCount(),
                "大量活跃窗口下规模必须收敛到声明上界");
        assertTrue(burst.trackedWindowCount() <= XrWarpCommand.MAX_TRACKED_WINDOWS);

        XrWarpCommand lru = new XrWarpCommand(null, null, 1, 1_000_000L, now::get);
        List<Player> tracked = new ArrayList<>();
        for (int i = 0; i < XrWarpCommand.MAX_TRACKED_WINDOWS; i++) {
            Player player = (Player) playerWithId(new UUID(1L, i + 1L));
            tracked.add(player);
            assertTrue(lru.checkRateLimit(player).allowed());
        }
        assertEquals(XrWarpCommand.MAX_TRACKED_WINDOWS, lru.trackedWindowCount());
        // 访问第 0 个玩家使其成为最近使用，再加入新玩家应淘汰最久未使用的第 1 个玩家。
        assertFalse(lru.checkRateLimit(tracked.get(0)).allowed());
        Player newest = (Player) playerWithId(new UUID(2L, 1L));
        assertTrue(lru.checkRateLimit(newest).allowed());
        assertEquals(XrWarpCommand.MAX_TRACKED_WINDOWS, lru.trackedWindowCount());
        assertTrue(lru.checkRateLimit(tracked.get(1)).allowed(),
                "最旧未访问窗口应已被 LRU 淘汰");
        assertFalse(lru.checkRateLimit(tracked.get(0)).allowed(),
                "最近访问窗口不得被淘汰");
        assertEquals(XrWarpCommand.MAX_TRACKED_WINDOWS, lru.trackedWindowCount());
    }

    private static CommandSender playerWithId(UUID id) {
        return (CommandSender) Proxy.newProxyInstance(Player.class.getClassLoader(),
                new Class<?>[]{Player.class}, (p, method, args) -> switch (method.getName()) {
                    case "getUniqueId" -> id;
                    case "getName" -> "P-" + id;
                    case "hasPermission" -> true;
                    case "isOp" -> false;
                    case "toString" -> "P-" + id;
                    case "hashCode" -> id.hashCode();
                    case "equals" -> p == args[0];
                    default -> Fakes.defaultValue(method.getReturnType());
                });
    }

    @Test
    void tabCompletionHandlesEmptyPrefixesPlayersAndServers() {
        var yaml = TestSupport.defaultYaml();
        yaml.set("cross-server.allowed-servers", List.of("survival", "creative"));
        yaml.set("modules.rtp", false);
        Fakes.FakeWorld world = Fakes.world("world");
        Map<String, org.bukkit.World> worlds = new HashMap<>();
        worlds.put("world", world.proxy());
        Fakes.FakePlayer alex = new Fakes.FakePlayer(UUID.randomUUID(), "Alex",
                world.proxy(), 0, 64, 0, 0, 0);
        Fakes.FakePlayer steve = new Fakes.FakePlayer(UUID.randomUUID(), "Steve",
                world.proxy(), 0, 64, 0, 0, 0);
        Map<UUID, Player> players = new HashMap<>();
        players.put(alex.uuid, alex.proxy());
        players.put(steve.uuid, steve.proxy());
        Runnable restore = Fakes.installServer(worlds, players);
        try {
            Plugin plugin = Fakes.plugin(Fakes.tempFolder(), yaml);
            XrConfig config = new XrConfig(plugin);
            Fakes.SyncScheduler scheduler = new Fakes.SyncScheduler();
            CrossServerService cross = new CrossServerService(plugin, scheduler, config, null,
                    plugin.getLogger());
            cross.start();
            RtpModule rtp = new RtpModule(config, new ClaimRegistry(plugin), null, scheduler,
                    null, null, null);
            XrWarpCommand command = new XrWarpCommand(rtp, cross);
            CommandSender sender = sender(new ArrayList<>(), true, "Tester");

            assertEquals(List.of("rtp", "send"), command.complete(sender, new String[0]));
            assertEquals(List.of("send"), command.complete(sender, new String[]{"s"}));
            assertEquals(List.of("Steve"), command.complete(sender, new String[]{"send", "st"}));
            assertEquals(List.of("survival"), command.complete(sender, new String[]{
                    "send", "Steve", "su"}));
            assertTrue(command.complete(sender, new String[]{"send", "Steve", "survival", "x"})
                    .isEmpty());
            // rtp 区域补全排除 join；空前缀返回全部可用区域，且不返回 null。
            assertEquals(List.of("world"), command.complete(sender, new String[]{"rtp", ""}));
            assertFalse(rtp.regionIds().stream().anyMatch(id -> id.equalsIgnoreCase("join")));
            assertEquals(List.of(), command.complete(sender, new String[]{"rtp", "x", "extra"}));
            assertFalse(command.onTabComplete(sender, null, "xwrarp",
                    new String[0]).isEmpty());
            cross.shutdown();
        } finally {
            restore.run();
        }
    }

    private static CommandSender sender(List<String> messages, boolean player, String name) {
        Class<?> type = player ? Player.class : ConsoleCommandSender.class;
        return (CommandSender) Proxy.newProxyInstance(type.getClassLoader(),
                new Class<?>[]{type}, (p, method, args) -> switch (method.getName()) {
                    case "getName" -> name;
                    case "hasPermission" -> true;
                    case "isOp" -> false;
                    case "isOnline" -> true;
                    case "sendMessage" -> {
                        if (args != null && args.length > 0) {
                            if (args[0] instanceof String s) messages.add(s);
                            else if (args[0] instanceof String[] a) messages.addAll(List.of(a));
                        }
                        yield null;
                    }
                    case "toString" -> name;
                    case "hashCode" -> System.identityHashCode(p);
                    case "equals" -> p == args[0];
                    default -> Fakes.defaultValue(method.getReturnType());
                });
    }
}