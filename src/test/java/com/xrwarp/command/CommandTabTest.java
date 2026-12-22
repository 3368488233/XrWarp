package com.xrwarp.command;

import com.xrwarp.testsupport.UnsafeAllocator;

import com.xrwarp.XrWarpPlugin;
import com.xrwarp.testutil.Fakes;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.command.CommandSender;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** P0-05：Tab 补全同样执行权限过滤，无权限玩家/未授权 OP 得不到任何管理候选。 */
@SuppressWarnings({"deprecation", "removal", "sunapi"})
public final class CommandTabTest {

    @Test
    void adminTabCompletionHonorsPermissionAndWorldSuggestions() throws Exception {
        Map<String, World> worlds = new HashMap<>();
        worlds.put("world", Fakes.world("world").proxy());
        worlds.put("resource", Fakes.world("resource").proxy());
        Runnable restore = Fakes.installServer(worlds, Map.of());
        try {
            XrWarpPlugin plugin = UnsafeAllocator.allocate(XrWarpPlugin.class);
            AdminCommand command = new AdminCommand(plugin);

            CommandSender denied = sender(false);
            assertTrue(command.complete(denied, new String[]{"reload"}).isEmpty());
            assertTrue(command.complete(denied, new String[0]).isEmpty());

            CommandSender granted = sender(true);
            List<String> root = command.complete(granted, new String[0]);
            assertTrue(root.contains("reload"));
            assertTrue(root.contains("clear"));
            assertTrue(root.contains("migrate"));
            List<String> filtered = command.complete(granted, new String[]{"po"});
            assertEquals(List.of("pool"), filtered);
            List<String> check = command.complete(granted, new String[]{"check", "re"});
            assertEquals(List.of("resource"), check);
            assertTrue(command.complete(granted, new String[]{"unknown", "x"}).isEmpty());
        } finally {
            restore.run();
        }
    }

    @Test
    void playerCommandTabCompletionRequiresPermissionAndLeaksNoServersOrPlayers() throws Exception {
        Map<String, World> worlds = new HashMap<>();
        worlds.put("world", Fakes.world("world").proxy());
        Runnable restore = Fakes.installServer(worlds, Map.of());
        try {
            XrWarpCommand command = new XrWarpCommand(null, null);
            CommandSender denied = permissionSender(false);
            assertTrue(command.complete(denied, new String[0]).isEmpty(),
                    "无 xrwarp.rtp/crossserver 权限时根补全必须为空");
            assertTrue(command.complete(denied, new String[]{"send"}).isEmpty());
            assertTrue(command.complete(denied, new String[]{"send", "A"}).isEmpty());
            assertTrue(command.complete(denied, new String[]{"rtp", ""}).isEmpty());

            CommandSender rtpOnly = permissionSender(true, false);
            assertEquals(List.of("rtp"), command.complete(rtpOnly, new String[0]));
            assertTrue(command.complete(rtpOnly, new String[]{"send", "A"}).isEmpty(),
                    "无 crossserver 权限不得补全在线玩家或目标服");
        } finally {
            restore.run();
        }
    }

    private static CommandSender permissionSender(boolean rtp) {
        return permissionSender(rtp, false);
    }

    private static CommandSender permissionSender(boolean rtp, boolean crossServer) {
        return (CommandSender) Proxy.newProxyInstance(CommandSender.class.getClassLoader(),
                new Class<?>[]{CommandSender.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "hasPermission" -> {
                        String permission = String.valueOf(args[0]);
                        yield "xrwarp.rtp".equals(permission) ? rtp
                                : "xrwarp.crossserver".equals(permission) && crossServer;
                    }
                    case "getName" -> "PlayerTab";
                    case "sendMessage" -> null;
                    case "toString" -> "PlayerTabSender";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> Fakes.defaultValue(method.getReturnType());
                });
    }

    private static CommandSender sender(boolean permission) {
        return (CommandSender) Proxy.newProxyInstance(CommandSender.class.getClassLoader(),
                new Class<?>[]{CommandSender.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "hasPermission" -> permission;
                    case "getName" -> permission ? "Allowed" : "Denied";
                    case "sendMessage" -> null;
                    case "toString" -> "TabSender(" + permission + ")";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> Fakes.defaultValue(method.getReturnType());
                });
    }
}
