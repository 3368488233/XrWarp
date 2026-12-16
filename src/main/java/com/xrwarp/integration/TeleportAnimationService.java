package com.xrwarp.integration;

import com.xrwarp.animation.RtpAnimationService;
import com.xrwarp.config.XrConfig;
import com.xrwarp.scheduler.SchedulerAdapter;
import com.xrwarp.util.CombatTracker;
import com.xrwarp.util.SelfTeleportGuard;
import com.xrwarp.util.Messages;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.plugin.Plugin;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;

/**
 * 把 RTP 动画套到 CMI / Multiverse 的传送上。
 *
 * <p>工作方式：在 {@link PlayerTeleportEvent} 的 MONITOR 阶段（所有保护插件都判完之后）
 * 认出这次传送是不是 CMI / MV 发起的；是的话取消原传送，交给动画引擎，动画结束再由
 * 本插件完成落地。动画引擎拒绝（室内没有净空柱、距离太近、Folia 等）时立即直传兜底，
 * 保证 CMI 的传送意图不会丢。</p>
 *
 * <p>命令传送和传送门传送的区分：CMI/MV 的传送门没有命令，因此用“最近执行过的命令”
 * 做归因窗口——窗口内发生的同来源传送算命令传送，其余算传送门传送，分别受
 * {@code commands} / {@code portals} 开关控制。</p>
 */
public final class TeleportAnimationService implements Listener {

    /** 与引擎里的跳过权限保持一致；这里提前判一次，省掉一次无谓的事件取消。 */
    private static final String BYPASS_PERMISSION = "xrwarp.animation.bypass";
    /** 重生静默期：覆盖重生落点传送的派发延迟。 */
    private static final long RESPAWN_GRACE_NANOS = 1_500_000_000L;

    private final Plugin plugin;
    private final XrConfig config;
    private final RtpAnimationService animator;
    private final CombatTracker combat;
    private final SchedulerAdapter scheduler;
    /** 只有对应插件真的装了，命令归因才有意义；否则原版 /tp 会被误认成 CMI。 */
    private final boolean cmiInstalled;
    private final boolean multiverseInstalled;

    /** 最近一次命令归因；只在主线程写，读也在主线程，用并发容器只是为了安全可见性。 */
    private final Map<UUID, CommandIntent> intents = new ConcurrentHashMap<>();
    /** 动画冷却，防止在传送门里来回走动时反复升空。主线程读写。 */
    private final Map<UUID, Long> cooldowns = new ConcurrentHashMap<>();
    /** 重生后的短暂静默期：重生传送的原因也是 PLUGIN，不能把它当第三方传送播动画。 */
    private final Map<UUID, Long> respawnGrace = new ConcurrentHashMap<>();

    public TeleportAnimationService(Plugin plugin, XrConfig config, RtpAnimationService animator,
                                    CombatTracker combat, SchedulerAdapter scheduler) {
        this.plugin = plugin;
        this.config = config;
        this.animator = animator;
        this.combat = combat;
        this.scheduler = scheduler;
        this.cmiInstalled = Bukkit.getPluginManager().isPluginEnabled("CMI");
        this.multiverseInstalled = Bukkit.getPluginManager().isPluginEnabled("Multiverse-Core");
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onCommand(PlayerCommandPreprocessEvent event) {
        XrConfig.IntegrationSettings settings = config.integrations();
        if (!settings.anyEnabled()) return;
        TeleportSource source = TeleportCommands.of(event.getMessage());
        if (source == TeleportSource.NONE) return;
        if (source == TeleportSource.CMI && !cmiInstalled) return;
        if (source == TeleportSource.MULTIVERSE && !multiverseInstalled) return;
        intents.put(event.getPlayer().getUniqueId(), new CommandIntent(source, System.nanoTime()));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onTeleport(PlayerTeleportEvent event) {
        XrConfig.IntegrationSettings settings = config.integrations();
        if (!settings.anyEnabled()) return;
        // 动画是逐 tick 的主线程状态机；Folia 上直接不接管，保留原插件行为。
        if (scheduler.isFolia()) return;
        if (!Bukkit.isPrimaryThread()) return;

        Player player = event.getPlayer();
        UUID uuid = player.getUniqueId();
        if (animator.isAnimating(uuid)) return;
        if (!player.isOnline() || player.isDead()) return;

        if (skipCause(event.getCause())) return;

        Location from = event.getFrom();
        Location to = event.getTo();
        if (from == null || to == null || to.getWorld() == null) return;
        if (from.getWorld() == null) return;

        long now = System.nanoTime();
        CommandIntent intent = intents.get(uuid);
        boolean commandWindow = intent != null
                && now - intent.atNanos() <= settings.commandWindowMs() * 1_000_000L;

        if (SelfTeleportGuard.consume(player, to)) return;
        Long grace = respawnGrace.get(uuid);
        if (grace != null) {
            if (grace >= now) return;
            respawnGrace.remove(uuid, grace);
        }

        TeleportSource source = TeleportSource.classifyCurrentThread();
        if (source == TeleportSource.SELF) return;
        if (source == TeleportSource.NONE) {
            // 命令窗口内：认成命令发起者的传送；否则插件原因视为“其他插件”。
            // teleportAsync 的事件在后续任务里派发，栈里没有调用方帧，只能按原因兜底。
            // 原版 /tp 的 cause 是 COMMAND，不能因为命令表里有 "tp" 就被 CMI 归因接管。
            boolean pluginCause = event.getCause() == PlayerTeleportEvent.TeleportCause.PLUGIN
                    || event.getCause() == PlayerTeleportEvent.TeleportCause.UNKNOWN;
            if (commandWindow && pluginCause) {
                source = intent.source();
            } else if (pluginCause) {
                source = TeleportSource.OTHER;
            } else {
                return;
            }
        }
        boolean command = commandWindow && intent.source() == source;
        if (!IntegrationPolicy.allowed(settings, source, command)) return;
        if (command) intents.remove(uuid);

        if (player.isPermissionSet(BYPASS_PERMISSION) && player.hasPermission(BYPASS_PERMISSION)) return;
        if (player.isInsideVehicle() || player.isGliding() || player.isSleeping()) return;
        if (settings.ignoreCombat() && combat.isTagged(uuid)) return;
        if (cooldownActive(uuid, now, settings.cooldownSeconds())) return;

        boolean sameWorld = from.getWorld().equals(to.getWorld());
        double distance = sameWorld ? from.distance(to) : 0.0;
        if (sameWorld) {
            if (distance < 0.01) return;
            if (distance < settings.minDistance()) return;
            if (settings.maxDistance() > 0 && distance > settings.maxDistance()) return;
        } else if (!settings.crossWorldArrival()) {
            return;
        }

        Location target = to.clone();
        RtpAnimationService.Policy policy = animator.integrationPolicy(!sameWorld);
        // 先取消原传送，再尝试启动动画；启动失败立刻直传，绝不让玩家卡在原地。
        event.setCancelled(true);
        boolean started;
        try {
            started = animator.play(player, target, new Fallback(player, target), policy);
        } catch (Throwable t) {
            plugin.getLogger().log(Level.WARNING, "第三方传送动画启动失败，改为直接传送", t);
            started = false;
        }
        if (started) {
            cooldowns.put(uuid, now);
        } else {
            direct(player, target);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onRespawn(PlayerRespawnEvent event) {
        respawnGrace.put(event.getPlayer().getUniqueId(), System.nanoTime() + RESPAWN_GRACE_NANOS);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        UUID uuid = event.getPlayer().getUniqueId();
        intents.remove(uuid);
        cooldowns.remove(uuid);
        respawnGrace.remove(uuid);
        SelfTeleportGuard.clear(uuid);
    }

    private boolean cooldownActive(UUID uuid, long now, int cooldownSeconds) {
        if (cooldownSeconds <= 0) return false;
        Long last = cooldowns.get(uuid);
        return last != null && now - last < cooldownSeconds * 1_000_000_000L;
    }

    /**
     * 这些原因不接管：末影珍珠/紫颂果是玩家主动投掷物，旁观和起床是游戏机制，
     * 套动画会打断客户端预测或让视角错位。
     */
    private static boolean skipCause(PlayerTeleportEvent.TeleportCause cause) {
        if (cause == null) return false;
        return switch (cause) {
            case ENDER_PEARL, CHORUS_FRUIT, SPECTATE, EXIT_BED -> true;
            default -> false;
        };
    }

    /**
     * 直传兜底：异步传送，失败时告诉玩家并没有成功，避免“看起来到了其实没到”。
     * 重生静默期结束时间用纳秒保存，不受系统时钟回拨影响。
     */
    private void direct(Player player, Location target) {
        if (!player.isOnline()) return;
        SelfTeleportGuard.mark(player, target);
        try {
            player.teleportAsync(target, PlayerTeleportEvent.TeleportCause.PLUGIN)
                    .whenComplete((moved, error) -> {
                        if (error != null || !Boolean.TRUE.equals(moved)) {
                            scheduler.runAtEntity(player, () -> player.sendMessage(
                                    Messages.error("传送失败，请重试或联系管理员")));
                        }
                    });
        } catch (Throwable t) {
            plugin.getLogger().log(Level.WARNING, "第三方传送兜底失败", t);
            player.sendMessage(Messages.error("传送失败，请重试或联系管理员"));
        }
    }

    /**
     * 动画结算回调：completed 时引擎已把玩家送到落点；fallback 表示动画没能启动/继续，
     * 需要补一次直传；failed 表示被外部传送、死亡、重生或退出打断，此时不能再把玩家
     * 拉回旧目标，否则会和新的传送/重生打架。
     */
    private final class Fallback implements RtpAnimationService.Callback {
        private final Player player;
        private final Location target;

        private Fallback(Player player, Location target) {
            this.player = player;
            this.target = target;
        }

        @Override
        public void completed() {
            // 引擎已落地，无需处理。
        }

        @Override
        public void fallback() {
            direct(player, target);
        }

        @Override
        public void failed() {
            // 外部传送/死亡/重生/退出已经接管，旧目标作废；这里只让动画引擎完成状态恢复。
        }
    }

    private record CommandIntent(TeleportSource source, long atNanos) {
    }
}