package com.xrwarp.command;

import com.xrwarp.XrWarpPlugin;
import com.xrwarp.config.XrConfig;
import com.xrwarp.util.Messages;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** 管理命令：reload / status / providers / pool / network / clear。 */
public final class AdminCommand implements CommandExecutor, TabCompleter {

    /** 根命令补全列表，供空数组和一级参数共用。 */
    private static final List<String> ROOT_COMMANDS =
            List.of("reload", "status", "providers", "pool", "network", "clear");

    private final XrWarpPlugin plugin;

    public AdminCommand(XrWarpPlugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        return run(sender, args);
    }

    /** 供 Paper Brigadier 命令桥复用；不依赖 Bukkit 的 Command 对象。 */
    public boolean run(CommandSender sender, String[] args) {
        if (!sender.hasPermission("xrwarp.admin")) {
            sender.sendMessage(Messages.error("你没有管理权限"));
            return true;
        }
        if (args.length == 0) {
            sender.sendMessage(Messages.msg("&b/xrwarpadmin reload|status|providers|pool|network|clear <玩家>"));
            return true;
        }
        switch (args[0].toLowerCase(Locale.ROOT)) {
            case "reload" -> {
                plugin.reloadAll();
                sender.sendMessage(Messages.ok("配置、点池、领地 provider、跨服通道已重载；"
                        + "storage 段修改需要重启"));
            }
            case "status" -> status(sender);
            case "providers" -> providers(sender);
            case "pool" -> pool(sender, args);
            case "network" -> network(sender);
            case "clear" -> clear(sender, args);
            default -> sender.sendMessage(Messages.error("未知子命令"));
        }
        return true;
    }

    /** 配置已开但插件没装时单独提示，避免“开了没反应”的疑问。 */
    private static String state(boolean enabled, boolean installed) {
        if (!enabled) return "关";
        return installed ? "开" : "开（未检测到插件）";
    }

    private void status(CommandSender sender) {
        sender.sendMessage(Messages.msg("&bXrWarp 状态"));
        sender.sendMessage("§7模块：进服=" + plugin.config().joinEnabled()
                + "，随机传送=" + plugin.config().rtpEnabled());
        sender.sendMessage("§7存储：" + plugin.firstJoinStore().backend()
                + "，首次进服记录=" + plugin.firstJoinStore().count() + " 条"
                + "，状态=" + (plugin.firstJoinStore().available() ? "正常" : "不可用（进服自动落点已停用）"));
        sender.sendMessage("§7跨服：server-id=" + plugin.crossServer().serverId()
                + "，状态=" + (plugin.crossServer().enabled() ? "启用" : "关闭")
                + "，Redis=" + (plugin.crossServer().redisConnected() ? "已连接" : "未连接/未启用"));
        XrConfig.IntegrationSettings integration = plugin.config().integrations();
        boolean cmiInstalled = plugin.getServer().getPluginManager().isPluginEnabled("CMI");
        boolean mvInstalled = plugin.getServer().getPluginManager().isPluginEnabled("Multiverse-Core");
        sender.sendMessage("§7第三方传送动画：CMI=" + state(integration.cmiEnabled(), cmiInstalled)
                + "，MV=" + state(integration.multiverseEnabled(), mvInstalled)
                + "，其他插件=" + (integration.otherEnabled() ? "开" : "关")
                + "，跨世界=" + (integration.crossWorldArrival() ? "到达下降" : "不播"));
        sender.sendMessage("§7可用领地 provider：" + plugin.claims().availableProviderCount()
                + " / " + plugin.claims().diagnostics().size());
        String poolState;
        if (!plugin.config().pool().enabled()) {
            poolState = "已关闭（RTP 与首次进服都实时搜索）";
        } else if (plugin.pools().isClosed()) {
            poolState = "重建中/关闭";
        } else {
            poolState = "运行中";
        }
        sender.sendMessage("§7预检点池：" + poolState);
        sender.sendMessage("§7RTP 动画：" + (plugin.config().rtpAnimation().enabled() ? "启用" : "关闭")
                + "，中断恢复待处理=" + plugin.animationRecovery().pending() + " 条");
        var animation = plugin.config().rtpAnimation();
        int preloadSide = 2 * animation.preloadChunkRadius() + 1;
        sender.sendMessage("§7顶点等待：" + animation.apexWaitMode()
                + "，预加载=" + preloadSide + "×" + preloadSide
                + "，升空=" + (animation.segments() * animation.segmentDurationMs()) + "ms"
                + "，下降=" + animation.descentDurationMs() + "ms");
        sender.sendMessage("§7包相机：" + plugin.animation().cameraStatus()
                + "，模式=" + animation.cameraMode());
        for (String id : plugin.pools().regionIds()) {
            var pool = plugin.pools().pool(id);
            if (pool != null) sender.sendMessage("§8 - " + pool.statLine());
        }
    }

    private void providers(CommandSender sender) {
        for (Map<String, Object> row : plugin.claims().diagnostics()) {
            sender.sendMessage("§7- " + row.get("id")
                    + " 可用=" + row.get("available")
                    + " 连续异常=" + row.get("errors"));
        }
    }

    private void network(CommandSender sender) {
        for (String line : plugin.crossServer().networkLines()) {
            sender.sendMessage(line);
        }
    }

    private void pool(CommandSender sender, String[] args) {
        if (args.length >= 2 && args[1].equalsIgnoreCase("scan")) {
            if (args.length < 4) {
                sender.sendMessage(Messages.error("用法：/xrwarpadmin pool scan <区域> <数量>"));
                return;
            }
            try {
                int count = Integer.parseInt(args[3]);
                int submitted = plugin.pools().scan(args[2], count);
                sender.sendMessage(Messages.ok("已提交 " + submitted + " 个候选点，后台陆续进池"));
            } catch (NumberFormatException e) {
                sender.sendMessage(Messages.error("数量必须是整数"));
            }
            return;
        }
        for (String id : plugin.pools().regionIds()) {
            var pool = plugin.pools().pool(id);
            if (pool != null) sender.sendMessage("§7" + pool.statLine());
        }
    }

    private void clear(CommandSender sender, String[] args) {
        if (args.length < 2) {
            sender.sendMessage(Messages.error("用法：/xrwarpadmin clear <玩家>"));
            return;
        }
        OfflinePlayer target = Bukkit.getOfflinePlayer(args[1]);
        if (target.getUniqueId() == null) {
            sender.sendMessage(Messages.error("找不到该玩家"));
            return;
        }
        // 从未进服的名字也会被 Bukkit 造出一个离线档案；这种“清除成功”是假象，直接说明。
        if (!target.hasPlayedBefore() && !target.isOnline()) {
            sender.sendMessage(Messages.error("找不到该玩家（服务器里没有进服记录）"));
            return;
        }
        boolean cleared = plugin.firstJoinStore().remove(target.getUniqueId());
        // 中断恢复记录一起清：管理员既然要求重置这个人，就不该下次上线又被送回旧出发点。
        plugin.animationRecovery().clear(target.getUniqueId());
        if (cleared) {
            sender.sendMessage(Messages.ok("已清除 " + args[1] + " 的首次进服记录与动画中断记录；"
                    + "仅从未进服的新玩家会在首次登录时随机落点"));
        } else {
            sender.sendMessage(Messages.error("清除失败，请查看控制台"));
        }
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        return complete(sender, args);
    }

    /** 供 Paper Brigadier 命令桥复用；不依赖 Bukkit 的 Command 对象。 */
    public List<String> complete(CommandSender sender, String[] args) {
        if (!sender.hasPermission("xrwarp.admin")) return List.of();
        // 与玩家命令一致：空数组表示“刚输入 /xrwarpadmin ”，返回根补全而不是空列表。
        if (args.length == 0) {
            return filter(ROOT_COMMANDS, "");
        }
        if (args.length == 1) {
            return filter(ROOT_COMMANDS, args[0]);
        }
        if (args.length == 2 && args[0].equalsIgnoreCase("pool")) {
            return filter(List.of("scan"), args[1]);
        }
        if (args.length == 3 && args[0].equalsIgnoreCase("pool") && args[1].equalsIgnoreCase("scan")) {
            return filter(new ArrayList<>(plugin.pools().regionIds()), args[2]);
        }
        return List.of();
    }

    private static List<String> filter(List<String> values, String prefix) {
        String lower = prefix == null ? "" : prefix.toLowerCase(Locale.ROOT);
        List<String> out = new ArrayList<>();
        for (String value : values) {
            if (value.toLowerCase(Locale.ROOT).startsWith(lower)) out.add(value);
        }
        return out;
    }
}
