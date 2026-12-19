package com.xrwarp.command;

import com.xrwarp.XrWarpPlugin;
import com.xrwarp.claim.ClaimRegistry;
import com.xrwarp.config.XrConfig;
import com.xrwarp.module.RtpModule;
import com.xrwarp.network.CrossServerService;
import com.xrwarp.testutil.BukkitBootstrap;
import com.xrwarp.testutil.Fakes;
import com.xrwarp.testutil.TestSupport;
import com.xrwarp.testsupport.UnsafeAllocator;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 第六轮 P2-01 回归：Paper 26.x 现代命令桥必须拿到稳定的动态 TabCompleter：
 * ready 前返回空；ready 后委托真实玩家/管理员命令补全，权限过滤、子命令、world/玩家参数
 * 建议与直接调用一致，无权限管理员不泄露候选。
 */
@SuppressWarnings({"deprecation", "removal"})
public final class PaperCommandBridgeTest {

    @BeforeAll
    static void bootstrap() {
        BukkitBootstrap.install();
    }

    @Test
    @SuppressWarnings("unchecked")
    void dynamicTabCompleterMatchesRuntimeCommandsBeforeAndAfterReadyAndFiltersPermissions() throws Exception {
        Method factory;
        try {
            factory = PaperCommandBridge.class.getMethod("dynamicTabCompleter",
                    BooleanSupplier.class, Supplier.class);
        } catch (NoSuchMethodException e) {
            throw new AssertionError("PaperCommandBridge 必须提供基于 ready 状态的动态 TabCompleter 工厂", e);
        }
        assertNotNull(factory);

        YamlConfiguration yaml = TestSupport.defaultYaml();
        yaml.set("cross-server.allowed-servers", List.of("survival", "creative"));
        Fakes.FakeWorld world = Fakes.world("world");
        Fakes.FakeWorld resource = Fakes.world("resource");
        Map<String, World> worlds = new HashMap<>();
        worlds.put("world", world.proxy());
        worlds.put("resource", resource.proxy());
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
            XrWarpCommand playerCommand = new XrWarpCommand(rtp, cross);
            XrWarpPlugin xrPlugin = UnsafeAllocator.allocate(XrWarpPlugin.class);
            AdminCommand adminCommand = new AdminCommand(xrPlugin);

            AtomicBoolean ready = new AtomicBoolean(false);
            TabCompleter playerTab = (TabCompleter) factory.invoke(null,
                    (BooleanSupplier) ready::get, (Supplier<TabCompleter>) () -> playerCommand);
            TabCompleter adminTab = (TabCompleter) factory.invoke(null,
                    (BooleanSupplier) ready::get, (Supplier<TabCompleter>) () -> adminCommand);

            CommandSender playerSender = sender(true, "StevePlayer", false);
            CommandSender grantedAdmin = sender(true, "Admin", false);
            CommandSender deniedAdmin = sender(false, "NoPerm", false);

            // ready 前：两条命令补全都稳定返回空，且不调用 delegate。
            assertTrue(playerTab.onTabComplete(playerSender, null, "xrwarp", new String[0]).isEmpty());
            assertTrue(adminTab.onTabComplete(grantedAdmin, null, "xrwarpadmin", new String[0]).isEmpty());

            ready.set(true);
            // ready 后：空参数/子命令/区域/玩家/目标服建议与真实 TabCompleter 一致。
            assertMatches(playerCommand, playerTab, playerSender, "xrwarp", new String[0]);
            assertMatches(playerCommand, playerTab, playerSender, "xrwarp", new String[]{"s"});
            assertMatches(playerCommand, playerTab, playerSender, "xrwarp", new String[]{"send", "St"});
            assertMatches(playerCommand, playerTab, playerSender, "xrwarp", new String[]{"send", "Steve", "cr"});
            assertMatches(playerCommand, playerTab, playerSender, "xrwarp", new String[]{"rtp", "w"});
            assertEquals(List.of("rtp", "send"),
                    playerTab.onTabComplete(playerSender, null, "xrwarp", new String[0]));
            assertEquals(List.of("world"),
                    playerTab.onTabComplete(playerSender, null, "xrwarp", new String[]{"rtp", "w"}));
            assertEquals(List.of("Steve"),
                    playerTab.onTabComplete(playerSender, null, "xrwarp", new String[]{"send", "St"}));
            assertEquals(List.of("creative"),
                    playerTab.onTabComplete(playerSender, null, "xrwarp", new String[]{"send", "Steve", "cr"}));

            assertMatches(adminCommand, adminTab, grantedAdmin, "xrwarpadmin", new String[0]);
            assertMatches(adminCommand, adminTab, grantedAdmin, "xrwarpadmin", new String[]{"po"});
            assertMatches(adminCommand, adminTab, grantedAdmin, "xrwarpadmin", new String[]{"check", "re"});
            assertMatches(adminCommand, adminTab, grantedAdmin, "xrwarpadmin", new String[]{"pool", "scan", "world", ""});
            assertTrue(adminTab.onTabComplete(grantedAdmin, null, "xrwarpadmin", new String[0]).contains("reload"));
            assertEquals(List.of("pool"),
                    adminTab.onTabComplete(grantedAdmin, null, "xrwarpadmin", new String[]{"po"}));
            assertEquals(List.of("resource"),
                    adminTab.onTabComplete(grantedAdmin, null, "xrwarpadmin", new String[]{"check", "re"}));

            // 权限不足：管理员候选不得泄露；传统直接调用同样为空。
            assertTrue(adminTab.onTabComplete(deniedAdmin, null, "xrwarpadmin", new String[0]).isEmpty());
            assertTrue(adminTab.onTabComplete(deniedAdmin, null, "xrwarpadmin", new String[]{"re"}).isEmpty());
            assertTrue(adminCommand.onTabComplete(deniedAdmin, null, "xrwarpadmin", new String[0]).isEmpty());

            // 反向验证：旧实现把永久 empty 传给现代桥会导致 ready 后仍为空，本测试明确拒绝。
            assertFalse(playerTab.onTabComplete(playerSender, null, "xrwarp", new String[0]).isEmpty());
            assertFalse(adminTab.onTabComplete(grantedAdmin, null, "xrwarpadmin", new String[0]).isEmpty());
            cross.shutdown();
        } finally {
            restore.run();
        }
    }

    @Test
    void pluginWiresDynamicCompletersIntoModernPaperBridge() throws Exception {
        String pluginSource = Files.readString(Path.of("src/main/java/com/xrwarp/XrWarpPlugin.java"));
        Path gateFile = Path.of("src/main/java/com/xrwarp/StartupCommandGate.java");
        String wiring = Files.isRegularFile(gateFile)
                ? Files.readString(gateFile) : pluginSource;
        assertTrue(wiring.contains("dynamicTabCompleter"),
                "现代 Paper 命令桥必须使用稳定动态 TabCompleter 工厂，而不是永久 empty");
        String modern = wiring.substring(wiring.indexOf("registerModernPaperCommands"));
        assertTrue(modern.contains("dynamicTabCompleter") || modern.contains("playerTab")
                        || modern.contains("playerCompleter"),
                "registerModernPaperCommands 必须传入动态玩家补全器");
        assertFalse(modern.contains("TabCompleter empty = (sender, command, alias, args) -> List.of()"),
                "现代桥不得再捕获永久返回空的 TabCompleter");
        assertTrue(modern.contains("playerGate") || modern.contains("dispatchPlayerCommand"));
        assertTrue(modern.contains("adminGate") || modern.contains("dispatchAdminCommand"));
    }

    private static void assertMatches(TabCompleter direct, TabCompleter bridged,
                                      CommandSender sender, String alias, String[] args) {
        List<String> expected = direct.onTabComplete(sender, null, alias, args);
        List<String> actual = bridged.onTabComplete(sender, null, alias, args);
        assertEquals(expected, actual, "参数=" + List.of(args));
    }

    private static CommandSender sender(boolean permission, String name, boolean console) {
        Class<?> type = console ? org.bukkit.command.ConsoleCommandSender.class : CommandSender.class;
        return (CommandSender) Proxy.newProxyInstance(type.getClassLoader(),
                new Class<?>[]{type}, (p, method, args) -> switch (method.getName()) {
                    case "hasPermission" -> permission;
                    case "getName" -> name;
                    case "sendMessage" -> null;
                    case "toString" -> "Sender(" + name + ")";
                    case "hashCode" -> System.identityHashCode(p);
                    case "equals" -> p == args[0];
                    default -> Fakes.defaultValue(method.getReturnType());
                });
    }
}
