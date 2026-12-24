package com.xrwarp.command;

import com.xrwarp.XrWarpPlugin;
import com.xrwarp.config.XrConfig;
import com.xrwarp.random.ChunkLoadLimiter;
import com.xrwarp.random.RegionSpec;
import com.xrwarp.random.SafetyGate;
import com.xrwarp.module.PaidRtpJournal;
import com.xrwarp.module.TeleportService;
import com.xrwarp.random.SearchDiagnostics;
import com.xrwarp.util.Messages;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.OfflinePlayer;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.command.RemoteConsoleCommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** 管理命令：reload / status / providers / pool / network / clear / doctor / rtpstats / check / journal。 */
public final class AdminCommand implements CommandExecutor, TabCompleter {
    /** 终态覆盖/用法提示必须重复声明的资金语义，防止运维误以为自动退款。 */
    private static final String JOURNAL_OVERRIDE_NO_FUNDS =
            "本操作只修正记录状态与审计，不执行任何扣费或退款；如需退款请由管理员在 economy 侧手工完成";

    /** 根命令补全列表，供空数组和一级参数共用。 */
    private static final List<String> ROOT_COMMANDS =
            List.of("reload", "status", "providers", "pool", "network", "clear",
                    "doctor", "rtpstats", "check", "migrate", "journal");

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
        if (!hasAdminAccess(sender)) {
            Messages.sendError(sender, "command.no-permission", "你没有管理权限");
            return true;
        }
        if (args.length == 0) {
            Messages.sendMsg(sender, "command.admin-usage",
                    "&b/xrwarpadmin reload|status|providers|pool|network|clear <玩家>"
                            + "|doctor|rtpstats|check <世界> <x> <z> [minY maxY]|migrate"
                            + "|journal [list|resume|resolve <操作编号> <success|refunded|failed> <核验说明>"
                            + "|override <操作编号> <success|refunded|failed> <核验说明>]；"
                            + JOURNAL_OVERRIDE_NO_FUNDS);
            return true;
        }
        switch (args[0].toLowerCase(Locale.ROOT)) {
            case "reload" -> plugin.reloadAllAsync(
                    () -> Messages.sendOk(sender, "command.reload-success",
                            "配置、点池、领地 provider、跨服通道已重载；storage 段修改需要重启"),
                    error -> sender.sendMessage(Messages.error(error)));
            case "status" -> status(sender);
            case "providers" -> providers(sender);
            case "pool" -> pool(sender, args);
            case "network" -> network(sender);
            case "clear" -> clear(sender, args);
            case "doctor" -> doctor(sender);
            case "rtpstats" -> rtpStats(sender);
            case "check" -> check(sender, args);
            case "migrate" -> migrateLegacyH2(sender);
            case "journal" -> journal(sender, args);
            default -> Messages.sendError(sender, "command.unknown-subcommand", "未知子命令");
        }
        return true;
    }

    /** 收费 RTP 未决日志：只读列表、人工终结未决，或授权管理员受控覆盖终态并写入审计。 */
    private void journal(CommandSender sender, String[] args) {
        PaidRtpJournal journal = plugin.paidRtpJournal();
        if (journal == null) {
            Messages.sendError(sender, "admin.journal-not-ready", "收费 RTP 日志尚未就绪");
            return;
        }
        if (args.length == 1 || (args.length == 2 && args[1].equalsIgnoreCase("list"))) {
            listJournal(sender, journal);
            return;
        }
        if (args.length == 2 && args[1].equalsIgnoreCase("resume")) {
            resumeJournal(sender, journal);
            return;
        }
        boolean override = args[1].equalsIgnoreCase("override");
        boolean resolve = args[1].equalsIgnoreCase("resolve");
        if (!override && !resolve) {
            Messages.sendError(sender, "admin.journal-usage",
                    "用法：/xrwarpadmin journal [list|resume|resolve <操作编号> <success|refunded|failed> <核验说明>"
                            + "|override <操作编号> <success|refunded|failed> <核验说明>]");
            return;
        }
        if (args.length < 5) {
            Messages.sendError(sender, override ? "admin.journal-override-usage"
                            : "admin.journal-resolve-usage",
                    override
                            ? "用法：/xrwarpadmin journal override <操作编号> <success|refunded|failed> <核验说明>。"
                                    + JOURNAL_OVERRIDE_NO_FUNDS
                            : "用法：/xrwarpadmin journal resolve <操作编号> <success|refunded|failed> <核验说明>");
            return;
        }
        String operationId = args[2];
        PaidRtpJournal.State target;
        try {
            target = PaidRtpJournal.State.valueOf(args[3].toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            Messages.sendError(sender, "admin.journal-state-invalid",
                    "目标状态必须是 success、refunded 或 failed");
            return;
        }
        if (!target.terminal()) {
            Messages.sendError(sender, "admin.journal-state-invalid",
                    "目标状态必须是 success、refunded 或 failed");
            return;
        }
        StringBuilder noteBuilder = new StringBuilder();
        for (int i = 4; i < args.length; i++) {
            if (noteBuilder.length() > 0) noteBuilder.append(' ');
            noteBuilder.append(args[i]);
        }
        String note = noteBuilder.toString().trim();
        if (note.isEmpty() || note.length() > 200) {
            Messages.sendError(sender, "admin.journal-note-invalid", "核验说明长度必须在 1~200 字符之间");
            return;
        }
        final String finalNote = note;
        final PaidRtpJournal.State finalTarget = target;
        PaidRtpJournal.Operation before = journal.operation(operationId);
        PaidRtpJournal.State oldState = before == null ? null : before.state();
        final String actor = sender.getName() == null ? "unknown" : sender.getName();
        CompletableFuture<PaidRtpJournal.Operation> future;
        TeleportService teleport = plugin.teleportService();
        if (teleport != null) {
            future = override
                    ? teleport.overrideJournalOperation(operationId, finalTarget, finalNote, actor)
                    : teleport.resolveJournalOperation(operationId, finalTarget, finalNote);
        } else if (override) {
            future = journal.overrideTerminal(operationId, finalTarget, finalNote, actor);
        } else {
            future = journal.resolveManually(operationId, finalTarget, finalNote)
                    .thenApply(ignored -> journal.operation(operationId));
        }
        future.whenComplete((operation, error) -> {
            if (error != null) {
                Throwable cause = error.getCause() != null ? error.getCause() : error;
                reply(sender, Messages.errorKey(override ? "admin.journal-override-failed"
                                : "admin.journal-resolve-failed",
                        override ? "覆盖收费记录失败：{reason}" : "终结收费记录失败：{reason}",
                        "reason", String.valueOf(cause.getMessage())));
                return;
            }
            if (override) {
                reply(sender, Messages.okKey("admin.journal-overridden",
                        "已由 {operator} 审计覆盖收费记录 {id}：状态={old}->{state}，凭据={credential}。"
                                + JOURNAL_OVERRIDE_NO_FUNDS,
                        "operator", actor, "id", operationId,
                        "old", String.valueOf(oldState),
                        "state", String.valueOf(operation.state()),
                        "credential", operation.credential()));
            } else {
                reply(sender, Messages.okKey("admin.journal-resolved",
                        "已终结收费记录 {id}：状态={state}，凭据={credential}",
                        "id", operationId, "state", String.valueOf(operation.state()),
                        "credential", operation.credential()));
            }
        });
    }

    /** 磁盘恢复后受控解除 WAL fail-closed；仅管理员/控制台/RCON 可达，审计由日志类写入。 */
    private void resumeJournal(CommandSender sender, PaidRtpJournal journal) {
        String actor = sender.getName() == null ? "unknown" : sender.getName();
        boolean changed = journal.resumeAfterFailure(actor);
        if (changed) {
            Messages.sendOk(sender, "admin.journal-resume-success",
                    "已恢复收费 RTP 操作日志可用状态（操作者={operator}）；未决记录完整保留，请继续核验未决记录；"
                            + "本命令仅解除 fail-closed，不自动重试", "operator", actor);
        } else {
            Messages.sendOk(sender, "admin.journal-resume-already",
                    "收费 RTP 操作日志当前已可用，已记录人工恢复审计（操作者={operator}）", "operator", actor);
        }
    }

    private void listJournal(CommandSender sender, PaidRtpJournal journal) {
        sender.sendMessage("§7收费日志压缩：" + journal.compactionStatusLine());
        List<PaidRtpJournal.Operation> pending = journal.pending();
        if (pending.isEmpty()) {
            Messages.sendOk(sender, "admin.journal-empty", "当前没有未决收费 RTP 记录");
            return;
        }
        sender.sendMessage(Messages.msgKey("admin.journal-list",
                "&b收费 RTP 未决记录（{count} 条）", "count", pending.size()));
        for (PaidRtpJournal.Operation operation : pending) {
            String evidence = "";
            if (operation.verification() != null && operation.verification().present()) {
                evidence = " 核验原始值=" + operation.verificationRaw()
                        + " 核验提供者=" + operation.verificationProvider()
                        + " 核验时间=" + operation.verificationAt();
            }
            sender.sendMessage("§7- " + operation.operationId()
                    + " 状态=" + operation.state()
                    + " 玩家=" + operation.playerName() + "(" + operation.playerUuid() + ")"
                    + " 金额=" + operation.amount()
                    + " 落点=" + operation.world() + " " + operation.x() + "," + operation.y() + "," + operation.z()
                    + " 交易前余额=" + operation.balanceBefore()
                    + " 凭据=" + (operation.credential().isBlank() ? "(无)" : operation.credential())
                    + evidence);
        }
    }

    /** 再次扫描插件目录内的旧 2.1 H2 文件；磁盘与数据库操作在后台线程执行后回调主线程。 */
    private void migrateLegacyH2(CommandSender sender) {
        Messages.sendMsg(sender, "admin.migrate-scanning", "&7正在后台扫描并迁移旧 H2 数据，请稍候…");
        plugin.migrateLegacyH2Async(report -> {
            String prefix = report.clean()
                    ? Messages.okKey("admin.migrate-done", "旧 H2 迁移完成：")
                    : Messages.errorKey("admin.migrate-incomplete", "旧 H2 迁移未完全成功：");
            sender.sendMessage(prefix + report.summary());
            for (String error : report.errors()) {
                sender.sendMessage("§7- " + error);
            }
            for (var export : report.exports()) {
                sender.sendMessage("§7导出：" + export.getFileName());
            }
        }, error -> sender.sendMessage(Messages.error(error)));
    }

    /** 配置已开但插件没装时单独提示，避免“开了没反应”的疑问。 */
    private static String state(boolean enabled, boolean installed) {
        if (!enabled) return "关";
        return installed ? "开" : "开（未检测到插件）";
    }

    private void status(CommandSender sender) {
        sender.sendMessage(Messages.msg("&bXrWarp 状态"));
        sender.sendMessage("§7模块：进服=" + plugin.config().joinEnabled()
                + "，随机传送=" + plugin.config().rtpEnabled()
                + "，按世界首次进入=" + plugin.config().worldFirstEntries().size() + " 个世界");
        sender.sendMessage("§7存储：" + plugin.firstJoinStore().backend()
                + "，首次进服记录≈" + plugin.firstJoinStore().cachedCount() + " 条"
                + "，状态=" + (plugin.firstJoinStore().available() ? "正常" : "不可用（进服自动落点已停用）"));
        sender.sendMessage("§7跨服：server-id=" + plugin.crossServer().serverId()
                + "，状态=" + (plugin.crossServer().enabled() ? "启用" : "关闭")
                + "，Redis=" + (plugin.crossServer().redisConnected() ? "已连接" : "未连接/未启用"));
        PaidRtpJournal statusJournal = plugin.paidRtpJournal();
        if (statusJournal != null) {
            sender.sendMessage("§7收费日志压缩：" + statusJournal.compactionStatusLine());
        }
        XrConfig.IntegrationSettings integration = plugin.config().integrations();
        boolean cmiInstalled = plugin.getServer().getPluginManager().isPluginEnabled("CMI");
        boolean mvInstalled = plugin.getServer().getPluginManager().isPluginEnabled("Multiverse-Core");
        sender.sendMessage("§7第三方传送动画：CMI=" + state(integration.cmiEnabled(), cmiInstalled)
                + "，MV=" + state(integration.multiverseEnabled(), mvInstalled)
                + "，其他插件=" + (integration.otherEnabled() ? "开" : "关")
                + "，跨世界=" + (integration.crossWorldArrival() ? "到达下降" : "不播"));
        XrConfig.TeleportDelaySettings delay = plugin.config().teleportDelay();
        XrConfig.TimingTakeoverSettings timing = delay.takeover();
        sender.sendMessage("§7第三方时间接管：CMI=" + state(timing.cmiEnabled(), cmiInstalled)
                + "，MV=" + state(timing.multiverseEnabled(), mvInstalled)
                + "，其他插件=" + (timing.otherEnabled() ? "开" : "关")
                + "，等待冷却=" + delay.cooldownSeconds() + "秒");
        sender.sendMessage("§7传送等待：默认=" + delay.defaultSeconds() + "秒，移动取消="
                + (delay.cancelOnMove() ? "开" : "关") + "，受伤取消="
                + (delay.cancelOnDamage() ? "开" : "关") + "，倒计时中="
                + plugin.countdown().activeCount());
        sender.sendMessage("§7玩家提示位置："
                + plugin.config().messageSettings().position().name().toLowerCase(Locale.ROOT)
                + "，RTP 区域/世界=" + plugin.config().rtpRegions().size() + " 个");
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
                Messages.sendError(sender, "admin.pool-usage", "用法：/xrwarpadmin pool scan <区域> <数量>");
                return;
            }
            try {
                int count = Integer.parseInt(args[3]);
                int submitted = plugin.pools().scan(args[2], count);
                Messages.sendOk(sender, "admin.pool-submitted", "已提交 {count} 个候选点，后台陆续进池",
                        "count", submitted);
            } catch (NumberFormatException e) {
                Messages.sendError(sender, "admin.pool-count-invalid", "数量必须是整数");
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
            Messages.sendError(sender, "admin.clear-usage", "用法：/xrwarpadmin clear <玩家>");
            return;
        }
        // P0-3：名称→UUID 解析与 hasPlayedBefore 读取可能触发磁盘/外部档案查询，
        // 全部交给插件 IO 线程；命令主线程只做参数检查并异步回复。
        plugin.clearPlayerDataByNameAsync(args[1],
                () -> Messages.sendOk(sender, "admin.clear-success",
                        "已清除 {player} 的首次进服、按世界首次进入记录与动画中断记录",
                        "player", args[1]),
                error -> sender.sendMessage(Messages.error(error)));
    }

    /**
     * 只读自检：把最常导致“搜不到点/点池不补货”的配置与运行状态集中列出来。
     * 不写文件、不发网络请求、不打印玩家坐标或任何密钥。
     */
    private void doctor(CommandSender sender) {
        XrConfig config = plugin.config();
        XrConfig.SearchSettings search = config.search();
        XrConfig.PoolSettings pool = config.pool();
        XrConfig.EnvironmentBounds env = config.environmentBounds();
        ChunkLoadLimiter limiter = plugin.chunkLimiter();
        sender.sendMessage(Messages.msg("&bXrWarp 自检（只读）"));
        sender.sendMessage("§7版本：" + plugin.getPluginMeta().getVersion()
                + "，服务端：" + Bukkit.getBukkitVersion());
        sender.sendMessage("§7搜索：高度=" + search.minY() + ".." + search.maxY()
                + "，每区块列=" + search.columnsPerChunk()
                + "，全局区块许可=" + limiter.inFlight() + "/" + limiter.limit()
                + "（压力 " + limiter.pressureLabel() + "）");
        sender.sendMessage("§7维度界限：下界=" + env.netherMinY() + ".." + env.netherMaxY()
                + "，末地=" + env.endMinY() + ".." + env.endMaxY());
        sender.sendMessage("§7搜索队列=" + plugin.engine().queuedSearches()
                + "，坏点=" + plugin.ledger().size() + " 条，连续失败阈值="
                + pool.badFailureThreshold() + "（每区块最多试 " + search.columnsPerChunk() + " 列）");
        sender.sendMessage("§7点池：" + (!pool.enabled() ? "关闭"
                        : plugin.pools().isClosed() ? "重建中/关闭" : "运行中")
                + "，需求补货=" + (pool.demandOnly() ? "开" : "关")
                + "，需求窗口=" + pool.demandWindowSeconds() + "秒"
                + "，故障退避=" + pool.failureBackoffSeconds() + "秒");
        int issues = 0;
        if (config.requireProvider() && plugin.claims().availableProviderCount() == 0) {
            sender.sendMessage("§c[警告] claims.require-provider=true，但没有可用领地 provider，随机传送会暂停");
            issues++;
        }
        List<RegionSpec> specs = new ArrayList<>(config.regions().values());
        specs.addAll(config.worldFirstEntryRegions().values());
        for (RegionSpec spec : specs) {
            World world = Bukkit.getWorld(spec.world());
            if (world == null) {
                sender.sendMessage("§c[警告] 区域 " + spec.id() + " 的世界 " + spec.world() + " 未加载");
                issues++;
                continue;
            }
            SafetyGate.Bounds bounds = plugin.safety().effectiveBounds(
                    world.getEnvironment(), spec.minY(), spec.maxY());
            if (bounds.minY() > bounds.maxY()
                    || bounds.minY() > world.getMaxHeight() - 1
                    || bounds.maxY() < world.getMinHeight()) {
                sender.sendMessage("§c[警告] 区域 " + spec.id() + " 有效高度为空：区域 "
                        + spec.minY() + ".." + spec.maxY() + "，维度 " + world.getEnvironment()
                        + " 有效 " + bounds.minY() + ".." + bounds.maxY()
                        + "，世界 " + world.getMinHeight() + ".." + (world.getMaxHeight() - 1));
                issues++;
                continue;
            }
            long backoff = plugin.pools().backoffRemainingSeconds(spec.id());
            if (pool.enabled() && backoff > 0) {
                sender.sendMessage("§c[警告] 区域 " + spec.id() + " 连续系统失败，退避剩余 " + backoff + " 秒");
                issues++;
            } else {
                sender.sendMessage("§7区域 " + spec.id() + "：" + world.getName()
                        + "（" + world.getEnvironment() + "）有效高度="
                        + Math.max(bounds.minY(), world.getMinHeight()) + ".."
                        + Math.min(bounds.maxY(), world.getMaxHeight() - 1));
            }
        }
        if (issues == 0) {
            Messages.sendOk(sender, "admin.doctor-no-issues", "未发现配置或运行异常");
        } else {
            Messages.sendError(sender, "admin.doctor-issues",
                    "发现 {count} 项需要处理，请按上面警告修改配置或加载世界", "count", issues);
        }
    }

    /** 运行统计只读快照，用于观察搜索成功率、耗时与背压；不包含任何玩家标识。 */
    private void rtpStats(CommandSender sender) {
        SearchDiagnostics.Snapshot snap = plugin.diagnostics().snapshot();
        ChunkLoadLimiter limiter = plugin.chunkLimiter();
        XrConfig.PoolSettings pool = plugin.config().pool();
        sender.sendMessage(Messages.msg("&bRTP 搜索统计（只读，启动以来累计）"));
        sender.sendMessage("§7搜索：开始=" + snap.started() + "，成功=" + snap.succeeded()
                + "，无落点=" + snap.noSafe() + "，超时=" + snap.timedOut()
                + "，取消=" + snap.cancelled() + "，异常=" + snap.errors());
        sender.sendMessage("§7区块：加载=" + snap.chunkLoads() + "，检查列=" + snap.columnsChecked()
                + "，背压跳过=" + snap.backpressureSkips()
                + "，活跃搜索=" + plugin.engine().queuedSearches());
        sender.sendMessage("§7候选：落点=" + snap.reason(SearchDiagnostics.Reason.FOUND)
                + "，地形=" + snap.reason(SearchDiagnostics.Reason.TERRAIN)
                + "，群系=" + snap.reason(SearchDiagnostics.Reason.BIOME)
                + "，领地=" + snap.reason(SearchDiagnostics.Reason.CLAIM)
                + "，边界=" + snap.reason(SearchDiagnostics.Reason.BORDER)
                + "，坏区块=" + snap.reason(SearchDiagnostics.Reason.LEDGER)
                + "，超时=" + snap.reason(SearchDiagnostics.Reason.TIMEOUT)
                + "，其他=" + snap.reason(SearchDiagnostics.Reason.OTHER));
        sender.sendMessage("§7耗时：样本=" + snap.latencySamples() + "，P50=" + snap.p50Millis()
                + "ms，P95=" + snap.p95Millis() + "ms");
        sender.sendMessage("§7背压：" + limiter.pressureLabel() + "，在途=" + limiter.inFlight()
                + "/" + limiter.limit() + "，需求补货=" + (pool.demandOnly() ? "开" : "关")
                + "，坏点=" + plugin.ledger().size() + " 条");
    }

    /** 管理员检查单个坐标为何能或不能落点；只读取区块，不做领地查询。 */
    private void check(CommandSender sender, String[] args) {
        if (args.length < 4 || args.length > 6) {
            Messages.sendError(sender, "admin.check-usage",
                    "用法：/xrwarpadmin check <世界> <x> <z> [minY maxY]");
            return;
        }
        World world = Bukkit.getWorld(args[1]);
        if (world == null) {
            Messages.sendError(sender, "admin.world-not-loaded", "世界未加载：{world}",
                    "world", args[1]);
            return;
        }
        double px;
        double pz;
        try {
            px = Double.parseDouble(args[2]);
            pz = Double.parseDouble(args[3]);
        } catch (NumberFormatException e) {
            Messages.sendError(sender, "admin.check-number", "x/z 必须是数字");
            return;
        }
        if (!Double.isFinite(px) || !Double.isFinite(pz)
                || Math.abs(px) > 30_000_000 || Math.abs(pz) > 30_000_000) {
            Messages.sendError(sender, "admin.check-range", "x/z 超出有限坐标范围");
            return;
        }
        int minY = plugin.config().search().minY();
        int maxY = plugin.config().search().maxY();
        if (args.length >= 5) {
            try {
                minY = Integer.parseInt(args[4]);
                if (args.length == 6) maxY = Integer.parseInt(args[5]);
            } catch (NumberFormatException e) {
                Messages.sendError(sender, "admin.check-y-integer", "minY/maxY 必须是整数");
                return;
            }
        }
        if (maxY <= minY) {
            Messages.sendError(sender, "admin.check-y-order", "maxY 必须大于 minY");
            return;
        }
        final int x = (int) Math.floor(px);
        final int z = (int) Math.floor(pz);
        final int low = minY;
        final int high = maxY;
        final int chunkX = x >> 4;
        final int chunkZ = z >> 4;
        CompletableFuture<Chunk> load;
        try {
            load = world.getChunkAtAsync(chunkX, chunkZ, true);
        } catch (Throwable t) {
            Messages.sendError(sender, "admin.check-async-unsupported",
                    "当前服务端不支持异步区块加载，无法安全检查");
            return;
        }
        if (load == null) {
            Messages.sendError(sender, "admin.check-submit-failed", "区块加载任务提交失败");
            return;
        }
        load.orTimeout(8, TimeUnit.SECONDS).whenComplete((chunk, error) -> {
            if (error != null || chunk == null) {
                reply(sender, Messages.errorKey("admin.check-load-failed", "区块加载失败或超时，请稍后再试"));
                return;
            }
            try {
                plugin.scheduler().runAtChunk(world, chunkX, chunkZ, () -> {
                    SafetyGate.Bounds bounds = plugin.safety().effectiveBounds(
                            world.getEnvironment(), low, high);
                    SafetyGate.LocalCheck result = plugin.safety().inspectLocal(world, x, z, low, high);
                    String prefix = "§7世界 " + world.getName() + "（" + world.getEnvironment()
                            + "）坐标 " + x + "," + z + "，输入高度=" + low + ".." + high
                            + "，维度有效=" + bounds.minY() + ".." + bounds.maxY() + "；";
                    if (result.safe()) {
                        reply(sender, prefix + Messages.okKey("admin.check-safe",
                                "可落点，地面 Y={ground}，脚 Y={feet}",
                                "ground", result.groundY(), "feet", SafetyGate.standingY(result.groundY())));
                    } else {
                        reply(sender, prefix + Messages.errorKey("admin.check-unsafe",
                                "不可落点：{reason}", "reason", SafetyGate.reasonText(result.reason())));
                    }
                });
            } catch (Throwable t) {
                reply(sender, Messages.errorKey("admin.check-task-failed", "检查任务提交失败，请稍后再试"));
            }
        });
    }

    /** 回复管理命令发起者：控制台直接发，玩家回到实体线程再发，兼容 Folia。 */
    private void reply(CommandSender sender, String text) {
        if (sender instanceof Player player) {
            try {
                plugin.scheduler().runAtEntity(player, () -> player.sendMessage(text));
                return;
            } catch (RuntimeException | LinkageError suppressedError) {
                com.xrwarp.util.CatchLog.suppressed("AdminCommand", "可选兼容或清理路径", suppressedError);
                // 调度器关闭时退回直接发送
            }
        }
        sender.sendMessage(text);
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        return complete(sender, args);
    }

    /** 供 Paper Brigadier 命令桥复用；不依赖 Bukkit 的 Command 对象。 */
    public List<String> complete(CommandSender sender, String[] args) {
        if (!hasAdminAccess(sender)) return List.of();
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
        if (args.length == 2 && args[0].equalsIgnoreCase("check")) {
            List<String> worlds = new ArrayList<>();
            for (World world : Bukkit.getWorlds()) worlds.add(world.getName());
            return filter(worlds, args[1]);
        }
        if (args.length == 3 && args[0].equalsIgnoreCase("pool") && args[1].equalsIgnoreCase("scan")) {
            return filter(new ArrayList<>(plugin.pools().regionIds()), args[2]);
        }
        if (args[0].equalsIgnoreCase("journal")) {
            if (args.length == 2) {
                return filter(List.of("list", "resume", "resolve", "override"), args[1]);
            }
            if (args.length == 3 && args[1].equalsIgnoreCase("resolve")) {
                List<String> ids = new ArrayList<>();
                PaidRtpJournal journal = plugin.paidRtpJournal();
                if (journal != null) {
                    for (PaidRtpJournal.Operation operation : journal.pending()) {
                        ids.add(operation.operationId());
                    }
                }
                return filter(ids, args[2]);
            }
            if (args.length == 3 && args[1].equalsIgnoreCase("override")) {
                List<String> ids = new ArrayList<>();
                PaidRtpJournal journal = plugin.paidRtpJournal();
                if (journal != null) {
                    for (PaidRtpJournal.Operation operation : journal.operations()) {
                        if (operation.state().terminal()) ids.add(operation.operationId());
                    }
                }
                return filter(ids, args[2]);
            }
            if (args.length == 4 && (args[1].equalsIgnoreCase("resolve")
                    || args[1].equalsIgnoreCase("override"))) {
                return filter(List.of("success", "refunded", "failed"), args[3]);
            }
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

    /** 控制台与 RCON 属于服务器管理端，保留管理权限语义；玩家（含 OP）必须显式授权。 */
    private static boolean hasAdminAccess(CommandSender sender) {
        return sender instanceof ConsoleCommandSender
                || sender instanceof RemoteConsoleCommandSender
                || sender.hasPermission("xrwarp.admin");
    }
}
