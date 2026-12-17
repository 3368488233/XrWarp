package com.xrwarp.command;

import com.xrwarp.testsupport.UnsafeAllocator;

import com.xrwarp.XrWarpPlugin;
import com.xrwarp.config.XrConfig;
import com.xrwarp.network.CrossServerService;
import com.xrwarp.testutil.TestSupport;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** P0-05：plugin.yml 默认权限、OP 未显式授权、显式授权与控制台语义。 */
@SuppressWarnings({"deprecation", "removal", "sunapi"})
public final class CommandPermissionTest {

    @Test
    void pluginYmlDefaultsDisableAdminAndCrossServerButKeepRtp() throws Exception {
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.load(new java.io.File("src/main/resources/plugin.yml"));
        assertEquals("XrWarp", yaml.getString("name"));
        assertFalse(yaml.getBoolean("permissions.xrwarp.admin.default"),
                "xrwarp.admin 默认必须为 false");
        assertFalse(yaml.getBoolean("permissions.xrwarp.crossserver.default"),
                "xrwarp.crossserver 默认必须为 false");
        assertTrue(yaml.getBoolean("permissions.xrwarp.rtp.default"),
                "xrwarp.rtp 默认保持 true");
        assertEquals("xrwarp.admin", yaml.getString("commands.xrwarpadmin.permission"));
    }

    @Test
    void adminRequiresExplicitGrantForPlayersAndOpsButConsoleAlwaysAllowed() throws Exception {
        YamlConfiguration pluginYml = new YamlConfiguration();
        pluginYml.load(new java.io.File("src/main/resources/plugin.yml"));
        boolean adminDefault = pluginYml.getBoolean("permissions.xrwarp.admin.default");
        XrWarpPlugin plugin = UnsafeAllocator.allocate(XrWarpPlugin.class);
        AdminCommand command = new AdminCommand(plugin);

        List<String> opMessages = new ArrayList<>();
        CommandSender op = sender(opMessages, "AdminOP", true, false, Map.of(), adminDefault);
        assertTrue(command.run(op, new String[]{"reload"}));
        assertTrue(opMessages.get(0).contains("你没有管理权限"),
                "未显式授权的 OP 不能执行 /xrwarpadmin");

        List<String> grantedMessages = new ArrayList<>();
        CommandSender granted = sender(grantedMessages, "AdminGranted", true, false,
                Map.of("xrwarp.admin", true), adminDefault);
        assertTrue(command.run(granted, new String[]{"reload"}));
        assertTrue(grantedMessages.stream().anyMatch(m -> m.contains("尚未启用") || m.contains("关闭")),
                "显式授权后应进入管理命令逻辑而不是权限拒绝");

        List<String> consoleMessages = new ArrayList<>();
        CommandSender console = sender(consoleMessages, "CONSOLE", false, true, Map.of(), adminDefault);
        assertTrue(command.run(console, new String[]{"reload"}));
        assertFalse(consoleMessages.stream().anyMatch(m -> m.contains("你没有管理权限")),
                "控制台保留完整管理权限语义");
    }

    @Test
    void crossServerSendRequiresExplicitPermission() throws Exception {
        YamlConfiguration yaml = TestSupport.defaultYaml();
        yaml.set("cross-server.enabled", true);
        yaml.set("cross-server.server-id", "lobby");
        yaml.set("cross-server.allowed-servers", List.of("survival"));
        yaml.set("cross-server.request-cooldown-seconds", 0);
        yaml.set("redis.enabled", false);
        Plugin plugin = TestSupport.fakePlugin(yaml);
        XrConfig config = new XrConfig(plugin);
        Logger logger = Logger.getLogger("XrWarpCommandPermissionTest");
        logger.setLevel(Level.OFF);
        logger.setUseParentHandlers(false);
        CrossServerService service = new CrossServerService(plugin, new FakesScheduler(), config,
                null, logger);
        Field active = CrossServerService.class.getDeclaredField("active");
        active.setAccessible(true);
        active.set(service, true);
        try {
            List<String> opMessages = new ArrayList<>();
            CommandSender op = sender(opMessages, "AdminOP", true, false, Map.of(), false);
            service.send(op, "bad name!", "survival");
            assertTrue(opMessages.get(0).contains("没有跨服传送权限"),
                    "未显式授权的 OP 不能执行 /xrwarp send");

            List<String> grantedMessages = new ArrayList<>();
            CommandSender granted = sender(grantedMessages, "SendGranted", true, false,
                    Map.of("xrwarp.crossserver", true), false);
            service.send(granted, "bad name!", "survival");
            assertTrue(grantedMessages.get(0).contains("玩家名不合法"),
                    "显式授权后应通过权限检查进入参数校验");

            List<String> consoleMessages = new ArrayList<>();
            CommandSender console = sender(consoleMessages, "CONSOLE", false, true, Map.of(), false);
            service.send(console, "bad name!", "survival");
            assertTrue(consoleMessages.get(0).contains("玩家名不合法"),
                    "控制台保留跨服发送权限");
        } finally {
            service.shutdown();
        }
    }

    private static CommandSender sender(List<String> messages, String name, boolean op,
                                        boolean console, Map<String, Boolean> explicit,
                                        boolean defaultAdmin) {
        return (CommandSender) Proxy.newProxyInstance(CommandSender.class.getClassLoader(),
                new Class<?>[]{CommandSender.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "hasPermission" -> {
                        String p = String.valueOf(args[0]);
                        if (explicit.containsKey(p)) yield explicit.get(p);
                        yield console || (op && defaultAdmin);
                    }
                    case "isOp" -> op;
                    case "getName" -> name;
                    case "sendMessage" -> {
                        if (args != null && args.length > 0) {
                            if (args[0] instanceof String s) messages.add(s);
                            else if (args[0] instanceof String[] arr) messages.addAll(List.of(arr));
                        }
                        yield null;
                    }
                    case "toString" -> "FakeSender(" + name + ")";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> com.xrwarp.testutil.Fakes.defaultValue(method.getReturnType());
                });
    }

    private static final class FakesScheduler implements com.xrwarp.scheduler.SchedulerAdapter {
        @Override public void runGlobal(Runnable r) { r.run(); }
        @Override public void runAtEntity(org.bukkit.entity.Player p, Runnable r) { r.run(); }
        @Override public void runAtChunk(org.bukkit.World w, int x, int z, Runnable r) { r.run(); }
        @Override public void runAtEntityLater(org.bukkit.entity.Player p, Runnable r, long d) { }
        @Override public void runAsync(Runnable r) { r.run(); }
        @Override public void runLater(Runnable r, long d) { }
        @Override public Runnable runTimer(Runnable r, long d, long p) { return () -> { }; }
        @Override public boolean isFolia() { return false; }
        @Override public void shutdown() { }
    }
}
