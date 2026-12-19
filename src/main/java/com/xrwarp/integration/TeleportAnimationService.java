package com.xrwarp.integration;

import com.xrwarp.animation.RtpAnimationService;
import com.xrwarp.config.XrConfig;
import com.xrwarp.module.TeleportCountdownService;
import com.xrwarp.scheduler.SchedulerAdapter;
import com.xrwarp.util.CombatTracker;
import com.xrwarp.util.Messages;
import com.xrwarp.util.SelfTeleportGuard;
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
 * 第三方插件传送接管服务：<b>动画接管</b>与<b>时间接管</b>是两个完全独立的开关。
 *
 * <ul>
 *   <li>动画接管（{@code integrations.*}）：取消 CMI / MV 的原传送，交给 RTP 动画引擎，
 *       动画结束后落地；引擎拒绝（Folia、无净空、距离太近等）时直传兜底。</li>
 *   <li>时间接管（{@code teleport-delay.takeover.*}）：只让这次传送先按
 *       {@code worlds.yml} / {@code teleport-delay.default-seconds} 等待倒计时；
 *       倒计时结束后，若动画接管也开启且条件满足就播放动画，否则直接完成传送。</li>
 * </ul>
 *
 * <p>命令传送和传送门传送的区分：CMI/MV 的传送门没有命令，因此用“最近执行过的命令”
 * 做归因窗口——窗口内发生的同来源传送算命令传送，其余算传送门传送，分别受
 * {@code commands} / {@code portals} 开关控制。</p>
 */
public final class TeleportAnimationService implements Listener {

    /** 与引擎里的跳过权限保持一致；这里提前判一次，省掉一次无谓的事件取消。 */
    private static final String BYPASS_PERMISSION = "xrwarp.animation.bypass";
    /** 时间接管跳过权限：拥有者仍按原插件立即传送，不进入等待倒计时。 */
    private static final String DELAY_BYPASS_PERMISSION = "xrwarp.delay.bypass";
    /** 重生静默期：覆盖重生落点传送的派发延迟。 */
    private static final long RESPAWN_GRACE_NANOS = 1_500_000_000L;

    private final Plugin plugin;
    private final XrConfig config;
    private final RtpAnimationService animator;
    private final CombatTracker combat;
    private final SchedulerAdapter scheduler;
    private final TeleportCountdownService countdown;
    /** 只有对应插件真的装了，命令归因才有意义；否则原版 /tp 会被误认成 CMI。 */
    private final boolean cmiInstalled;
    private final boolean multiverseInstalled;

    /** 最近一次命令归因；只在主线程写，读也在主线程，用并发容器只是为了安全可见性。 */
    private final Map<UUID, CommandIntent> intents = new ConcurrentHashMap<>();
    /** 接管冷却，防止在传送门里来回走动时反复触发。主线程读写。 */
    private final Map<UUID, Long> cooldowns = new ConcurrentHashMap<>();
    /** 重生后的短暂静默期：重生传送的原因也是 PLUGIN，不能把它当第三方传送播动画。 */
    private final Map<UUID, Long> respawnGrace = new ConcurrentHashMap<>();

    /** 旧构造器兼容：未注入倒计时服务时只保留动画接管能力。 */
    public TeleportAnimationService(Plugin plugin, XrConfig config, RtpAnimationService animator,
                                    CombatTracker combat, SchedulerAdapter scheduler) {
        this(plugin, config, animator, combat, scheduler, null);
    }

    public TeleportAnimationService(Plugin plugin, XrConfig config, RtpAnimationService animator,
                                    CombatTracker combat, SchedulerAdapter scheduler,
                                    TeleportCountdownService countdown) {
        this.plugin = plugin;
        this.config = config;
        this.animator = animator;
        this.combat = combat;
        this.scheduler = scheduler;
        this.countdown = countdown;
        this.cmiInstalled = isPluginInstalled("CMI");
        this.multiverseInstalled = isPluginInstalled("Multiverse-Core");
    }

    private static boolean isPluginInstalled(String name) {
        try {
            return Bukkit.getPluginManager() != null
                    && Bukkit.getPluginManager().isPluginEnabled(name);
        } catch (Throwable t) {
            return false;
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onCommand(PlayerCommandPreprocessEvent event) {
        XrConfig.IntegrationSettings settings = config.integrations();
        XrConfig.TeleportDelaySettings delay = config.teleportDelay();
        if (!settings.anyEnabled() && !delay.takeover().anyEnabled()) return;
        TeleportSource source = TeleportCommands.of(event.getMessage());
        if (source == TeleportSource.NONE) return;
        if (source == TeleportSource.CMI && !cmiInstalled) return;
        if (source == TeleportSource.MULTIVERSE && !multiverseInstalled) return;
        intents.put(event.getPlayer().getUniqueId(), new CommandIntent(source, System.nanoTime()));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onTeleport(PlayerTeleportEvent event) {
        XrConfig.IntegrationSettings settings = config.integrations();
        XrConfig.TeleportDelaySettings delaySettings = config.teleportDelay();
        boolean animationFeatureOn = !scheduler.isFolia() && settings.anyEnabled();
        boolean timingFeatureOn = countdown != null && delaySettings.takeover().anyEnabled();
        if (!animationFeatureOn && !timingFeatureOn) return;
        // 动画是逐 tick 的主线程状态机；Folia 只允许时间接管（倒计时走实体调度）。
        if (!scheduler.isFolia() && !Bukkit.isPrimaryThread()) return;

        Player player = event.getPlayer();
        if (player == null) return;
        UUID uuid = player.getUniqueId();
        if (animator != null && animator.isAnimating(uuid)) return;
        if (!player.isOnline() || player.isDead()) return;
        if (countdown != null && countdown.isActive(player)) {
            // 新的有效传送到来：旧倒计时让位（LOWEST 监听通常已处理，这里兜底直接调用场景）。
            countdown.cancelSilently(uuid);
        }

        if (skipCause(event.getCause())) return;

        Location from = event.getFrom();
        Location to = event.getTo();
        if (from == null || to == null || to.getWorld() == null) return;
        if (from.getWorld() == null) return;

        long now = System.nanoTime();
        CommandIntent intent = intents.get(uuid);
        long animationWindowNanos = settings.commandWindowMs() * 1_000_000L;
        long timingWindowNanos = delaySettings.commandWindowMs() * 1_000_000L;
        boolean animationWindow = animationFeatureOn && intent != null
                && now - intent.atNanos() <= animationWindowNanos;
        boolean timingWindow = timingFeatureOn && intent != null
                && now - intent.atNanos() <= timingWindowNanos;

        if (SelfTeleportGuard.consume(player, to)) return;
        Long grace = respawnGrace.get(uuid);
        if (grace != null) {
            if (grace >= now) return;
            respawnGrace.remove(uuid, grace);
        }

        // 动画与时间各有独立命令归因窗口；两者都开且窗口不同时不能互相污染。
        TeleportSource threadSource = TeleportSource.classifyCurrentThread();
        if (threadSource == TeleportSource.SELF) return;
        TeleportSource animationSource;
        TeleportSource timingSource;
        boolean animationCommand = false;
        boolean timingCommand = false;
        if (threadSource != TeleportSource.NONE) {
            animationSource = threadSource;
            timingSource = threadSource;
            if (intent != null && intent.source() == threadSource) {
                animationCommand = animationWindow;
                timingCommand = timingWindow;
            }
        } else {
            // 原版 /tp 的 cause 是 COMMAND，不能因为命令表里有 "tp" 就被 CMI 归因接管。
            boolean pluginCause = event.getCause() == PlayerTeleportEvent.TeleportCause.PLUGIN
                    || event.getCause() == PlayerTeleportEvent.TeleportCause.UNKNOWN;
            if (!pluginCause) return;
            if (animationWindow) {
                animationSource = intent.source();
                animationCommand = true;
            } else {
                animationSource = TeleportSource.OTHER;
            }
            if (timingWindow) {
                timingSource = intent.source();
                timingCommand = true;
            } else {
                timingSource = TeleportSource.OTHER;
            }
        }

        boolean animationAllowed = animationFeatureOn
                && IntegrationPolicy.allowed(settings, animationSource, animationCommand)
                && !Boolean.FALSE.equals(config.animationOverride(null, to.getWorld().getName()))
                && !hasBypass(player, BYPASS_PERMISSION);
        boolean timingAllowed = timingFeatureOn
                && IntegrationPolicy.timingAllowed(delaySettings.takeover(), timingSource, timingCommand)
                && !hasBypass(player, DELAY_BYPASS_PERMISSION);
        if (!animationAllowed && !timingAllowed) return;
        if (animationCommand || timingCommand) intents.remove(uuid);

        int delaySeconds = timingAllowed
                ? config.teleportDelaySeconds(null, to.getWorld().getName()) : 0;
        if (timingAllowed && delaySeconds > 0) {
            if (cooldownActive(uuid, now, delaySettings.cooldownSeconds())) return;
            Location target = to.clone();
            boolean animateAfter = animationAllowed;
            event.setCancelled(true);
            boolean started;
            try {
                started = countdown.start(player, delaySeconds, "countdown.third-party",
                        "&e传送将在 &c{seconds} &e秒后开始，请保持不动…",
                        Map.of("world", to.getWorld().getName(), "target", to.getWorld().getName()),
                        () -> completeIntegratedTeleport(player, target, animateAfter, settings),
                        () -> { });
            } catch (Throwable t) {
                plugin.getLogger().log(Level.WARNING, "第三方时间接管启动失败，改为直接传送", t);
                started = false;
            }
            if (!started) {
                // 事件已取消，必须把原传送补上，不能把玩家卡在原地。
                direct(player, target);
                return;
            }
            cooldowns.put(uuid, now);
            return;
        }

        if (!animationAllowed) return;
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

    /** 倒计时结束后：动画接管开启且当前仍满足视觉条件就播动画，否则直接落地。 */
    private void completeIntegratedTeleport(Player player, Location target,
                                            boolean animationAllowed,
                                            XrConfig.IntegrationSettings settings) {
        if (player == null || !player.isOnline() || player.isDead()) return;
        boolean sameWorld = player.getWorld().equals(target.getWorld());
        if (animationAllowed && canAnimateNow(player, target, settings, sameWorld)) {
            try {
                boolean started = animator.play(player, target, new Fallback(player, target),
                        animator.integrationPolicy(!sameWorld));
                if (started) {
                    cooldowns.put(player.getUniqueId(), System.nanoTime());
                    return;
                }
            } catch (Throwable t) {
                plugin.getLogger().log(Level.WARNING, "第三方传送动画启动失败，改为直接传送", t);
            }
        }
        direct(player, target);
    }

    private boolean canAnimateNow(Player player, Location target,
                                  XrConfig.IntegrationSettings settings, boolean sameWorld) {
        if (scheduler.isFolia() || animator == null) return false;
        if (animator.isAnimating(player.getUniqueId())) return false;
        if (player.isInsideVehicle() || player.isGliding() || player.isSleeping()) return false;
        if (settings.ignoreCombat() && combat.isTagged(player.getUniqueId())) return false;
        if (sameWorld) {
            double distance = player.getLocation().distance(target);
            if (distance < 0.01) return false;
            if (distance < settings.minDistance()) return false;
            if (settings.maxDistance() > 0 && distance > settings.maxDistance()) return false;
            return true;
        }
        return settings.crossWorldArrival();
    }

    private static boolean hasBypass(Player player, String permission) {
        try {
            return player.isPermissionSet(permission) && player.hasPermission(permission);
        } catch (Throwable t) {
            return false;
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onRespawn(PlayerRespawnEvent event) {
        if (event == null || event.getPlayer() == null) return;
        respawnGrace.put(event.getPlayer().getUniqueId(), System.nanoTime() + RESPAWN_GRACE_NANOS);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        if (event == null || event.getPlayer() == null) return;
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
     */
    private void direct(Player player, Location target) {
        if (!player.isOnline()) return;
        SelfTeleportGuard.mark(player, target);
        try {
            player.teleportAsync(target, PlayerTeleportEvent.TeleportCause.PLUGIN)
                    .whenComplete((moved, error) -> {
                        if (error != null || !Boolean.TRUE.equals(moved)) {
                            SelfTeleportGuard.clear(player.getUniqueId());
                            notifyFailure(player);
                        }
                    });
        } catch (Throwable t) {
            SelfTeleportGuard.clear(player.getUniqueId());
            plugin.getLogger().log(Level.WARNING, "第三方传送兜底失败", t);
            notifyFailure(player);
        }
    }

    private void notifyFailure(Player player) {
        try {
            scheduler.runAtEntity(player, () -> Messages.notifyError(player,
                    "integration.teleport-failed", "传送失败，请重试或联系管理员"));
        } catch (Throwable t) {
            Messages.notifyError(player, "integration.teleport-failed", "传送失败，请重试或联系管理员");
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
