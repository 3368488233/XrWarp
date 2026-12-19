package com.xrwarp;

import com.xrwarp.command.AdminCommand;
import com.xrwarp.command.PaperCommandBridge;
import com.xrwarp.command.XrWarpCommand;
import com.xrwarp.util.Messages;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.command.PluginCommand;
import org.bukkit.command.RemoteConsoleCommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.List;

/**
 * 启动期命令门面：onEnable 只做内存级命令占位与 Paper 26 生命周期桥注册，
 * 配置/数据库异步就绪后由 {@link #activate(XrWarpCommand, AdminCommand)} 打开真实命令。
 * 现代桥使用稳定动态 TabCompleter，未就绪返回空、就绪后委托真实补全器。
 */
final class StartupCommandGate {

    private final XrWarpPlugin plugin;
    private volatile XrWarpCommand playerCommand;
    private volatile AdminCommand adminCommand;
    private final TabCompleter playerCompleter;
    private final TabCompleter adminCompleter;

    StartupCommandGate(XrWarpPlugin plugin) {
        this.plugin = plugin;
        this.playerCompleter = PaperCommandBridge.dynamicTabCompleter(
                plugin::isReady, () -> playerCommand);
        this.adminCompleter = PaperCommandBridge.dynamicTabCompleter(
                plugin::isReady, () -> adminCommand);
    }

    void registerStartup() {
        registerStartupGateCommands();
        registerModernPaperCommands();
    }

    /** 运行时服务装配完成后切换传统命令执行器；现代桥通过动态补全器自动生效。 */
    void activate(XrWarpCommand playerExecutor, AdminCommand adminExecutor) {
        this.playerCommand = playerExecutor;
        this.adminCommand = adminExecutor;
        PluginCommand player = plugin.getCommand("xrwarp");
        if (player != null) {
            player.setExecutor(playerExecutor);
            player.setTabCompleter(playerExecutor);
        }
        PluginCommand admin = plugin.getCommand("xrwarpadmin");
        if (admin != null) {
            admin.setExecutor(adminExecutor);
            admin.setTabCompleter(adminExecutor);
        }
    }

    boolean dispatchPlayerCommand(CommandSender sender, String[] args) {
        XrWarpCommand exec = playerCommand;
        if (plugin.isReady() && exec != null) return exec.run(sender, args);
        return showStartupGate(sender);
    }

    boolean dispatchAdminCommand(CommandSender sender, String[] args) {
        boolean console = sender instanceof ConsoleCommandSender
                || sender instanceof RemoteConsoleCommandSender;
        if (!console && !sender.hasPermission("xrwarp.admin")) {
            Messages.sendError(sender, "command.no-permission", "你没有管理权限");
            return true;
        }
        AdminCommand exec = adminCommand;
        if (plugin.isReady() && exec != null) return exec.run(sender, args);
        return showStartupGate(sender);
    }

    private boolean showStartupGate(CommandSender sender) {
        String error = plugin.startupErrorMessage();
        if (error != null) {
            sender.sendMessage(Messages.msgKey("command.config-failed",
                    "&cXrWarp 配置加载失败，插件未启用；请修复配置后重启或查看控制台", "error", error));
        } else {
            sender.sendMessage(Messages.msgKey("command.starting",
                    "&eXrWarp 正在异步加载配置，请稍候再试"));
        }
        return true;
    }

    private void registerStartupGateCommands() {
        CommandExecutor gate = (sender, command, label, args) -> showStartupGate(sender);
        for (String name : new String[]{"xrwarp", "xrwarpadmin"}) {
            try {
                PluginCommand command = plugin.getCommand(name);
                if (command != null) {
                    command.setExecutor(gate);
                    command.setTabCompleter("xrwarp".equals(name) ? playerCompleter : adminCompleter);
                }
            } catch (Throwable gateError) {
                plugin.getLogger().fine("启动命令 gate 注册失败（不影响异步加载）："
                        + gateError.getClass().getSimpleName() + " " + gateError.getMessage());
            }
        }
    }

    /**
     * Paper 26.x 现代命令桥：onEnable 阶段注册稳定转发器与动态补全器；旧版本不触碰
     * Paper 生命周期 API，传统 PluginCommand 路径保持不变。
     */
    private void registerModernPaperCommands() {
        String minecraftVersion = plugin.getServer().getMinecraftVersion();
        int major;
        try {
            String[] parts = minecraftVersion.split("\\.");
            major = Integer.parseInt(parts[0]);
        } catch (Throwable invalidVersion) {
            return;
        }
        if (major < 26) return;
        CommandExecutor playerGate =
                (sender, command, label, args) -> dispatchPlayerCommand(sender, args);
        CommandExecutor adminGate =
                (sender, command, label, args) -> dispatchAdminCommand(sender, args);
        try {
            Class<?> bridge = Class.forName("com.xrwarp.command.PaperCommandBridge");
            bridge.getMethod("register", JavaPlugin.class,
                            CommandExecutor.class, TabCompleter.class,
                            CommandExecutor.class, TabCompleter.class)
                    .invoke(null, plugin, playerGate, playerCompleter, adminGate, adminCompleter);
        } catch (Throwable bridgeError) {
            plugin.getLogger().warning("Paper 新版命令注册失败，玩家可能看不到 /xrwarp："
                    + bridgeError.getClass().getSimpleName() + " " + bridgeError.getMessage());
        }
    }
}
