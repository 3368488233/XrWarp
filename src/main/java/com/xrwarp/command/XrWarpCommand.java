package com.xrwarp.command;

import com.xrwarp.module.RtpModule;
import com.xrwarp.network.CrossServerService;
import com.xrwarp.util.Messages;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * 玩家命令：
 * <ul>
 *   <li>{@code /xrwarp rtp [世界或区域]}：随机传送；</li>
 *   <li>{@code /xrwarp send <玩家> <目标服>}：本地或跨服传送，需要代理插件消息通道。</li>
 * </ul>
 */
public final class XrWarpCommand implements CommandExecutor, TabCompleter {

    /** 每玩家 10 秒窗口最多 10 次 /xrwarp 命令，防止刷屏与高频触发随机搜索/跨服请求。 */
    static final int DEFAULT_MAX_COMMANDS_PER_WINDOW = 10;
    static final long DEFAULT_COMMAND_WINDOW_MILLIS = 10_000L;
    private static final int MAX_TRACKED_WINDOWS = 2048;

    private final RtpModule rtp;
    private final CrossServerService crossServer;
    private final int maxCommandsPerWindow;
    private final long windowMillis;
    private final LongSupplier clock;
    private final ConcurrentHashMap<UUID, CommandWindow> commandWindows = new ConcurrentHashMap<>();

    private record CommandWindow(long windowStart, int count) {
    }

    private record RateCheck(boolean allowed, int retrySeconds) {
    }

    public XrWarpCommand(RtpModule rtp, CrossServerService crossServer) {
        this(rtp, crossServer, DEFAULT_MAX_COMMANDS_PER_WINDOW, DEFAULT_COMMAND_WINDOW_MILLIS,
                System::currentTimeMillis);
    }

    XrWarpCommand(RtpModule rtp, CrossServerService crossServer, int maxCommandsPerWindow,
                  long windowMillis, LongSupplier clock) {
        this.rtp = rtp;
        this.crossServer = crossServer;
        this.maxCommandsPerWindow = Math.max(1, maxCommandsPerWindow);
        this.windowMillis = Math.max(1L, windowMillis);
        this.clock = clock == null ? System::currentTimeMillis : clock;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        return run(sender, args);
    }

    /** 供 Paper Brigadier 命令桥复用；不依赖 Bukkit 的 Command 对象。 */
    public boolean run(CommandSender sender, String[] args) {
        if (sender instanceof Player player) {
            RateCheck check = checkRateLimit(player);
            if (!check.allowed()) {
                Messages.notifyError(player, "command.rate-limited",
                        "命令过于频繁，请 {seconds} 秒后再试",
                        "seconds", check.retrySeconds());
                return true;
            }
        }
        if (args.length == 0) {
            Messages.sendMsg(sender, "command.rtp-usage",
                    "&b/xrwarp rtp [世界] &7- 随机传送；&b/xrwarp send <玩家> <目标服> &7- 跨服传送");
            return true;
        }
        if (args[0].equalsIgnoreCase("send")) {
            if (args.length != 3) {
                Messages.sendError(sender, "command.send-usage", "用法：/xrwarp send <玩家> <目标服>");
                return true;
            }
            crossServer.send(sender, args[1], args[2]);
            return true;
        }
        if (!(sender instanceof Player player)) {
            Messages.sendError(sender, "command.player-only", "随机传送命令只能由玩家执行");
            return true;
        }
        if (!args[0].equalsIgnoreCase("rtp")) {
            Messages.notifyError(player, "command.unknown-player-subcommand",
                    "未知子命令；支持 /xrwarp rtp 或 /xrwarp send");
            return true;
        }
        String world = args.length >= 2 ? args[1] : "";
        rtp.rtp(player, world);
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        return complete(sender, args);
    }

    /** 供 Paper Brigadier 命令桥复用；不依赖 Bukkit 的 Command 对象。 */
    public List<String> complete(CommandSender sender, String[] args) {
        // Paper 的 Brigadier 桥在玩家刚输入 “/xrwarp ” 时会用空数组请求补全，
        // 旧实现直接读 args[0] 会抛 ArrayIndexOutOfBoundsException 并刷红字。
        // 子命令与参数候选必须按权限过滤，避免向无权限玩家泄露在线名单/目标服拓扑。
        boolean canRtp = hasPermission(sender, "xrwarp.rtp");
        boolean canCrossServer = hasPermission(sender, "xrwarp.crossserver");
        List<String> roots = new ArrayList<>();
        if (canRtp) roots.add("rtp");
        if (canCrossServer) roots.add("send");
        if (args.length == 0) {
            return roots;
        }
        if (args.length == 1) {
            return filter(roots, args[0]);
        }
        if (args[0].equalsIgnoreCase("send")) {
            if (!canCrossServer) return List.of();
            if (args.length == 2) {
                List<String> names = new ArrayList<>();
                for (Player player : Bukkit.getOnlinePlayers()) names.add(player.getName());
                return filter(names, args[1]);
            }
            if (args.length == 3) {
                return filter(new ArrayList<>(crossServer.allowedServers()), args[2]);
            }
            return List.of();
        }
        if (args.length == 2 && args[0].equalsIgnoreCase("rtp")) {
            if (!canRtp) return List.of();
            List<String> names = new ArrayList<>();
            for (String id : rtp.regionIds()) {
                if (!"join".equalsIgnoreCase(id)) names.add(id);
            }
            return filter(names, args[1]);
        }
        return List.of();
    }

    private RateCheck checkRateLimit(Player player) {
        long now = clock.getAsLong();
        UUID id = player.getUniqueId();
        CommandWindow window = commandWindows.compute(id, (key, current) -> {
            if (current == null || now < current.windowStart()
                    || now - current.windowStart() >= windowMillis) {
                return new CommandWindow(now, 1);
            }
            return new CommandWindow(current.windowStart(), current.count() + 1);
        });
        if (commandWindows.size() > MAX_TRACKED_WINDOWS) {
            commandWindows.entrySet().removeIf(entry ->
                    now - entry.getValue().windowStart() >= windowMillis * 2L);
        }
        if (window.count() <= maxCommandsPerWindow) return new RateCheck(true, 0);
        long remaining = Math.max(1L, window.windowStart() + windowMillis - now);
        return new RateCheck(false, (int) Math.max(1L, (remaining + 999L) / 1000L));
    }

    private static boolean hasPermission(CommandSender sender, String permission) {
        return sender != null && sender.hasPermission(permission);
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
