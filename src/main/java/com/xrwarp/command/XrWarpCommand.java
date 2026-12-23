package com.xrwarp.command;

import com.xrwarp.config.XrConfig;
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
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.LongSupplier;

/**
 * 玩家命令：
 * <ul>
 *   <li>{@code /xrwarp rtp [世界或区域]}：随机传送；</li>
 *   <li>{@code /xrwarp send <玩家> <目标服>}：本地或跨服传送，需要代理插件消息通道。</li>
 * </ul>
 */
public final class XrWarpCommand implements CommandExecutor, TabCompleter {

    /** 默认每玩家 10 秒窗口最多 10 次 /xrwarp 命令；运行值可由 config.yml 的 commands 段覆盖。 */
    static final int DEFAULT_MAX_COMMANDS_PER_WINDOW = 10;
    static final long DEFAULT_COMMAND_WINDOW_MILLIS = 10_000L;
    /**
     * 每玩家限速窗口表的硬上界：使用按访问顺序排序的 LinkedHashMap 做 LRU 淘汰，
     * 无论有多少不同玩家/伪造 UUID，表规模恒不超过 2048 条（约 300 KB 内存）。
     */
    static final int MAX_TRACKED_WINDOWS = 2048;

    private final RtpModule rtp;
    private final CrossServerService crossServer;
    private final XrConfig config;
    private final int fixedMaxCommandsPerWindow;
    private final long fixedWindowMillis;
    private final LongSupplier clock;
    /** accessOrder=true：读取即刷新最近使用顺序，超限时淘汰最久未使用的玩家窗口。 */
    private final LinkedHashMap<UUID, CommandWindow> commandWindows =
            new LinkedHashMap<>(64, 0.75f, true);

    private record CommandWindow(long windowStart, int count) {
    }

    record RateCheck(boolean allowed, int retrySeconds) {
    }

    public XrWarpCommand(RtpModule rtp, CrossServerService crossServer) {
        this(rtp, crossServer, null, DEFAULT_MAX_COMMANDS_PER_WINDOW,
                DEFAULT_COMMAND_WINDOW_MILLIS, System::currentTimeMillis);
    }

    public XrWarpCommand(RtpModule rtp, CrossServerService crossServer, XrConfig config) {
        this(rtp, crossServer, config, DEFAULT_MAX_COMMANDS_PER_WINDOW,
                DEFAULT_COMMAND_WINDOW_MILLIS, System::currentTimeMillis);
    }

    XrWarpCommand(RtpModule rtp, CrossServerService crossServer, int maxCommandsPerWindow,
                  long windowMillis, LongSupplier clock) {
        this(rtp, crossServer, null, maxCommandsPerWindow, windowMillis, clock);
    }

    private XrWarpCommand(RtpModule rtp, CrossServerService crossServer, XrConfig config,
                          int maxCommandsPerWindow, long windowMillis, LongSupplier clock) {
        this.rtp = rtp;
        this.crossServer = crossServer;
        this.config = config;
        this.fixedMaxCommandsPerWindow = Math.max(1, maxCommandsPerWindow);
        this.fixedWindowMillis = Math.max(1L, windowMillis);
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

    RateCheck checkRateLimit(Player player) {
        XrConfig.CommandRateLimitSettings settings = config == null ? null : config.commandRateLimit();
        int maxCommandsPerWindow = settings == null
                ? fixedMaxCommandsPerWindow : settings.maxPerWindow();
        long windowMillis = settings == null ? fixedWindowMillis : settings.windowMillis();
        long now = clock.getAsLong();
        UUID id = player.getUniqueId();
        CommandWindow window;
        synchronized (commandWindows) {
            CommandWindow current = commandWindows.get(id);
            if (current == null || now < current.windowStart()
                    || now - current.windowStart() >= windowMillis) {
                window = new CommandWindow(now, 1);
            } else {
                window = new CommandWindow(current.windowStart(), current.count() + 1);
            }
            commandWindows.put(id, window);
            while (commandWindows.size() > MAX_TRACKED_WINDOWS) {
                Iterator<Map.Entry<UUID, CommandWindow>> iterator = commandWindows.entrySet().iterator();
                iterator.next();
                iterator.remove();
            }
        }
        if (window.count() <= maxCommandsPerWindow) return new RateCheck(true, 0);
        long remaining = Math.max(1L, window.windowStart() + windowMillis - now);
        return new RateCheck(false, (int) Math.max(1L, (remaining + 999L) / 1000L));
    }

    /** 当前保留的玩家限速窗口数量，供有界性测试断言；不会超过 {@link #MAX_TRACKED_WINDOWS}。 */
    int trackedWindowCount() {
        synchronized (commandWindows) {
            return commandWindows.size();
        }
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
