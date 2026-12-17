package com.xrwarp.module;

import com.xrwarp.animation.RtpAnimationService;
import com.xrwarp.config.XrConfig;
import com.xrwarp.economy.EconomyBridge;
import com.xrwarp.random.SafetyGate;
import com.xrwarp.scheduler.SchedulerAdapter;
import com.xrwarp.util.CombatTracker;
import com.xrwarp.util.Messages;
import com.xrwarp.util.SelfTeleportGuard;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerTeleportEvent;

import java.util.ArrayList;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * RTP 唯一传送流程：前置校验 → 最终复核 → 扣费 → teleportAsync → 扣费/冷却结算。
 *
 * <p>本类只负责随机传送：不保留固定入口预热、单点冷却、国家冷却；
 * 跨服传送由独立的 CrossServerService 处理。这样也去掉了移动取消监听与预热令牌表，
 * 减少主线程事件负担。</p>
 */
public final class TeleportService {

    private static final long COOLDOWN_RETENTION_MS = 7L * 24L * 60L * 60L * 1000L;
    private static final long TELEPORT_WATCHDOG_TICKS = 20L * 20L;
    private static final long TELEPORT_TIMEOUT_SECONDS = 15L;

    private final XrConfig config;
    private final SchedulerAdapter scheduler;
    private final EconomyBridge economy;
    private final CombatTracker combat;
    private final RtpAnimationService animation;

    private final Map<UUID, Long> rtpCooldown = new ConcurrentHashMap<>();
    private final Map<UUID, Object> teleporting = new ConcurrentHashMap<>();
    /** 每次在途传送的结算器；关服时按真实结果结算，避免成功传送被误退款。 */
    private final Map<UUID, Failure> failures = new ConcurrentHashMap<>();
    private volatile long nextCooldownPruneAt;
    private volatile boolean shuttingDown;

    private record Failure(Object token, Runnable success, Runnable failure,
                           AtomicBoolean succeeded) {
    }

    public TeleportService(XrConfig config, SchedulerAdapter scheduler,
                           EconomyBridge economy, CombatTracker combat,
                           RtpAnimationService animation) {
        this.config = config;
        this.scheduler = scheduler;
        this.economy = economy;
        this.combat = combat;
        this.animation = animation;
    }

    public record CheckResult(boolean ok, String reason) {
        static CheckResult success() {
            return new CheckResult(true, null);
        }

        static CheckResult failure(String reason) {
            return new CheckResult(false, reason);
        }
    }

    /** 前置校验：不扣费、不写冷却；真正传送前还会再复核一次。 */
    public CheckResult precheck(Player player, double cost, int cooldownSeconds) {
        UUID uuid = player.getUniqueId();
        if (!player.isOnline()) return CheckResult.failure("玩家不在线");
        if (player.isDead()) return CheckResult.failure("死亡状态不能传送");
        if (teleporting.containsKey(uuid)) return CheckResult.failure("正在传送，请稍候");
        if (combat.isTagged(uuid)) {
            return CheckResult.failure("请先脱离战斗（剩余 " + combat.remainingSeconds(uuid) + " 秒）");
        }
        if (player.isInsideVehicle()) return CheckResult.failure("请先下坐骑");
        if (cooldownSeconds > 0) {
            Long last = rtpCooldown.get(uuid);
            if (last != null) {
                long remain = cooldownSeconds * 1000L - (System.currentTimeMillis() - last);
                if (remain > 0) {
                    return CheckResult.failure("冷却中，还需 " + ((remain + 999) / 1000) + " 秒");
                }
            }
        }
        if (cost > 0 && !economy.hasEconomy()) {
            return CheckResult.failure("服务器未启用经济服务，无法支付 "
                    + (long) cost + " " + config.currencyName());
        }
        if (cost > 0) {
            try {
                if (economy.balance(player) < cost) {
                    return CheckResult.failure("余额不足，需要 " + (long) cost + " " + config.currencyName());
                }
            } catch (Throwable t) {
                // 经济插件异常时不能放行扣费传送，也不能让命令线程抛异常。
                return CheckResult.failure("经济服务异常，请稍后再试");
            }
        }
        return CheckResult.success();
    }

    /**
     * 先扣费再传送，传送失败原路退回，避免“传送成功但扣费失败”的免费传送。
     * onSuccess / onFailure 都只执行一次，供调用方释放点池占位标记。
     */
    public void teleport(Player player, Location target, double cost,
                         Runnable onSuccess, Runnable onFailure) {
        teleport(player, target, cost, 0, onSuccess, onFailure);
    }

    /**
     * 最终授权版传送：扣费/传送前在调用线程重新执行完整前置校验（在线/死亡/坐骑/战斗/
     * 冷却/经济可用与余额），任何失败都不扣费并只回调一次 onFailure。
     */
    public void teleport(Player player, Location target, double cost, int cooldownSeconds,
                         Runnable onSuccess, Runnable onFailure) {
        if (shuttingDown) {
            runQuietly(onFailure);
            return;
        }
        CheckResult finalCheck = precheck(player, cost, cooldownSeconds);
        if (!finalCheck.ok()) {
            if (player != null && player.isOnline() && finalCheck.reason() != null) {
                player.sendMessage(Messages.error(finalCheck.reason()));
            }
            runQuietly(onFailure);
            return;
        }
        if (!validTarget(player, target)) {
            runQuietly(onFailure);
            return;
        }
        UUID uuid = player.getUniqueId();
        if (!player.isOnline() || player.isDead()) {
            runQuietly(onFailure);
            return;
        }
        if (player.isInsideVehicle()) {
            player.sendMessage(Messages.error("请先下坐骑"));
            runQuietly(onFailure);
            return;
        }
        if (cost > 0 && !economy.hasEconomy()) {
            // 最后一道闸：即使调用方绕过 precheck，也不能把收费入口变成免费传送。
            player.sendMessage(Messages.error("服务器未启用经济服务，无法支付 "
                    + (long) cost + " " + config.currencyName()));
            runQuietly(onFailure);
            return;
        }
        // 预检与实际传送之间可能隔着随机搜索；搜索途中进入战斗不能再放行。
        if (combat.isTagged(uuid)) {
            player.sendMessage(Messages.error("请先脱离战斗（剩余 " + combat.remainingSeconds(uuid) + " 秒）"));
            runQuietly(onFailure);
            return;
        }
        Object token = new Object();
        if (teleporting.putIfAbsent(uuid, token) != null) {
            player.sendMessage(Messages.error("正在传送，请稍候"));
            runQuietly(onFailure);
            return;
        }
        AtomicBoolean settled = new AtomicBoolean();
        AtomicBoolean refundable = new AtomicBoolean();
        // 动画启动失败可能同步触发 fallback，外层又判断 !animated；用同一闸门保证只直传一次。
        AtomicBoolean directStarted = new AtomicBoolean();
        // teleportAsync 已确认成功但实体线程回调尚未执行时，watchdog 不能按失败退款。
        AtomicBoolean teleportSucceeded = new AtomicBoolean();
        Runnable done = () -> {
            if (!settled.compareAndSet(false, true)) return;
            failures.computeIfPresent(uuid, (key, current) -> current.token() == token ? null : current);
            if (teleporting.remove(uuid, token)) dispatchCallback(player, onSuccess);
        };
        Runnable failed = () -> {
            if (!settled.compareAndSet(false, true)) return;
            failures.computeIfPresent(uuid, (key, current) -> current.token() == token ? null : current);
            boolean owned = teleporting.remove(uuid, token);
            if (refundable.get()) refund(player, cost);
            if (owned) dispatchCallback(player, onFailure);
        };
        failures.put(uuid, new Failure(token, done, failed, teleportSucceeded));
        if (cost > 0) {
            boolean paid;
            try {
                paid = economy.withdraw(player, cost);
            } catch (Throwable t) {
                paid = false;
            }
            if (!paid) {
                player.sendMessage(Messages.error("扣费失败，传送未开始"));
                failed.run();
                return;
            }
            refundable.set(true);
        }
        Runnable startDirect = () -> {
            if (directStarted.compareAndSet(false, true)) {
                beginDirectTeleport(player, target, uuid, token, done, failed, teleportSucceeded);
            }
        };
        RtpAnimationService.Callback callback = new RtpAnimationService.Callback() {
            @Override
            public void completed() {
                // 动画已经把玩家送到目标点并恢复状态；这里只做传送成功结算。
                teleportSucceeded.set(true);
                rtpCooldown.put(uuid, System.currentTimeMillis());
                pruneCooldowns();
                done.run();
            }

            @Override
            public void fallback() {
                // 动画在启动/执行中失败，但玩家已被恢复；直接传送到同一个落点。
                startDirect.run();
            }

            @Override
            public void failed() {
                failed.run();
            }
        };

        boolean animated;
        try {
            animated = animation != null && animation.play(player, target, callback);
        } catch (Throwable t) {
            // 动画层异常不能吞掉传送：回退到原来的 teleportAsync 路径。
            animated = false;
        }

        long watchdogTicks = TELEPORT_WATCHDOG_TICKS;
        if (animated) {
            // 动画包含目的地区块异步预加载与顶点客户端就绪门，最坏耗时远大于动画本身；
            // 用动画层给出的理论上限，避免超远距离等待客户端加载时被误判为卡死。
            watchdogTicks = Math.max(watchdogTicks, animation.maximumTicks());
        }
        scheduleWatchdog(uuid, token, done, failed, teleportSucceeded, watchdogTicks);
        if (!animated) {
            // 动画层可能在 play() 内同步触发外部传送并已经 failed 结算；这时不能再直传，
            // 否则会变成“已退款又免费传送”。只有失败结算尚未发生才走直传。
            if (failures.get(uuid) != null) {
                startDirect.run();
            }
        }
    }

    /** 原有 teleportAsync 路径：动画关闭、动画不适用或动画回退时使用。 */
    private void beginDirectTeleport(Player player, Location target, UUID uuid, Object token,
                                     Runnable done, Runnable failed,
                                     AtomicBoolean teleportSucceeded) {
        if (shuttingDown) {
            failed.run();
            return;
        }
        try {
            SelfTeleportGuard.mark(player, target);
            player.teleportAsync(target, PlayerTeleportEvent.TeleportCause.PLUGIN)
                    .orTimeout(TELEPORT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    .whenComplete((success, error) -> {
                        boolean good = error == null && Boolean.TRUE.equals(success);
                        if (good) teleportSucceeded.set(true);
                        try {
                            scheduler.runAtEntity(player, () -> {
                                if (good) {
                                    rtpCooldown.put(uuid, System.currentTimeMillis());
                                    pruneCooldowns();
                                    done.run();
                                } else {
                                    if (player.isOnline()) {
                                        player.sendMessage(Messages.error("目标点暂不可用"));
                                    }
                                    failed.run();
                                }
                            });
                        } catch (Throwable t) {
                            // 调度回实体线程失败时，传送本身可能已经成功。此时不能再走 failed
                            // 退款并释放失败回调，否则会出现“人已到、钱退回、点池占位泄漏”的
                            // 双重结算；成功则直接结算成功，失败才退款。
                            if (good) {
                                rtpCooldown.put(uuid, System.currentTimeMillis());
                                pruneCooldowns();
                                done.run();
                            } else {
                                failed.run();
                            }
                        }
                    });
        } catch (Throwable t) {
            if (player.isOnline()) {
                player.sendMessage(Messages.error("传送启动失败，费用已退回"));
            }
            failed.run();
        }
    }

    /** 统一 watchdog；动画和普通传送共用同一套结算，避免两套超时逻辑漂移。 */
    private void scheduleWatchdog(UUID uuid, Object token, Runnable done, Runnable failed,
                                  AtomicBoolean teleportSucceeded, long ticks) {
        try {
            scheduler.runLater(() -> {
                // watchdog 只允许结算自己那次传送。旧任务若在玩家发起下一次传送后才触发，
                // 不能取消新动画，也不能拿旧的成功标记去改写新传送的结算。
                Failure current = failures.get(uuid);
                if (current == null || current.token() != token) return;
                if (teleportSucceeded.get()) {
                    rtpCooldown.put(uuid, System.currentTimeMillis());
                    pruneCooldowns();
                    done.run();
                } else {
                    if (animation != null) animation.cancel(uuid);
                    failed.run();
                }
            }, ticks);
        } catch (RuntimeException | LinkageError suppressedError) { com.xrwarp.util.CatchLog.suppressed("TeleportService", "可选兼容或清理路径", suppressedError);// 插件关闭阶段调度器拒绝任务；shutdown() 会统一结算。
        }
    }

    private boolean validTarget(Player player, Location target) {
        if (target == null || target.getWorld() == null
                || !Double.isFinite(target.getX()) || !Double.isFinite(target.getY())
                || !Double.isFinite(target.getZ()) || !Double.isFinite(target.getYaw())
                || !Double.isFinite(target.getPitch())
                || Math.abs(target.getYaw()) > 360.0
                || target.getPitch() < -90.0 || target.getPitch() > 90.0) {
            player.sendMessage(Messages.error("目标点无效或世界未加载"));
            return false;
        }
        // 配置/数据库里的 Y 可能超出当前世界高度；teleportAsync 可能把玩家卡进方块或甩出世界。
        if (!SafetyGate.fitsWorldFeet(target.getWorld(), target.getY())) {
            player.sendMessage(Messages.error("目标点高度超出世界范围"));
            return false;
        }
        if (!SafetyGate.insideBorder(target.getWorld(), target.getX(), target.getZ(), 0)) {
            player.sendMessage(Messages.error("目标点超出世界边界"));
            return false;
        }
        return true;
    }

    /** 关服/重载时按真实结果结算所有在途传送；不依赖 watchdog。 */
    public void shutdown() {
        shuttingDown = true;
        if (animation != null) animation.shutdown();
        for (Failure failure : new ArrayList<>(failures.values())) {
            try {
                if (failure.succeeded().get()) failure.success().run();
                else failure.failure().run();
            } catch (RuntimeException | LinkageError suppressedError) { com.xrwarp.util.CatchLog.suppressed("TeleportService", "可选兼容或清理路径", suppressedError);// 单个结算失败不能阻止其余传送结算
            }
        }
        failures.clear();
        teleporting.clear();
        rtpCooldown.clear();
    }

    /** 退款回到实体线程执行，避免 Vault/CMI 的经济实现被异步线程调用。 */
    private void refund(Player player, double cost) {
        if (cost <= 0) return;
        if (shuttingDown) {
            economy.deposit(player, cost);
            return;
        }
        try {
            if (player.isOnline()) {
                scheduler.runAtEntity(player, () -> economy.deposit(player, cost));
            } else {
                scheduler.runGlobal(() -> economy.deposit(player, cost));
            }
        } catch (Throwable t) {
            try {
                scheduler.runGlobal(() -> economy.deposit(player, cost));
            } catch (RuntimeException | LinkageError suppressedError) { com.xrwarp.util.CatchLog.suppressed("TeleportService", "可选兼容或清理路径", suppressedError);economy.deposit(player, cost);
            }
        }
    }

    /** 成功/失败回调统一回实体线程执行；回调会发消息、释放点池令牌。 */
    private void dispatchCallback(Player player, Runnable callback) {
        if (callback == null) return;
        if (shuttingDown) {
            runQuietly(callback);
            return;
        }
        try {
            scheduler.runAtEntity(player, () -> runQuietly(callback));
        } catch (Throwable t) {
            // 调度器已拒绝且插件未关闭：注册/离线玩家无法再回实体线程，直接执行以释放占位。
            runQuietly(callback);
        }
    }

    private void pruneCooldowns() {
        long now = System.currentTimeMillis();
        if (now < nextCooldownPruneAt) return;
        nextCooldownPruneAt = now + 60_000L;
        rtpCooldown.entrySet().removeIf(entry -> now - entry.getValue() > COOLDOWN_RETENTION_MS);
    }

    private static void runQuietly(Runnable runnable) {
        if (runnable == null) return;
        try {
            runnable.run();
        } catch (RuntimeException | LinkageError suppressedError) { com.xrwarp.util.CatchLog.suppressed("TeleportService", "可选兼容或清理路径", suppressedError);// 回调失败不能影响传送主流程
        }
    }
}
