package com.xrwarp.module;

import com.xrwarp.animation.RtpAnimationService;
import com.xrwarp.config.XrConfig;
import com.xrwarp.economy.EconomyBridge;
import com.xrwarp.random.SafetyGate;
import com.xrwarp.scheduler.SchedulerAdapter;
import com.xrwarp.util.CombatTracker;
import com.xrwarp.util.Messages;
import com.xrwarp.util.SelfTeleportGuard;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerTeleportEvent;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Logger;

/**
 * RTP 唯一传送流程：前置校验 → 最终复核 → 扣费 → teleportAsync → 扣费/冷却结算。
 *
 * <p>本类只负责随机传送：不保留固定入口预热、单点冷却、国家冷却；
 * 跨服传送由独立的 CrossServerService 处理。这样也去掉了移动取消监听与预热令牌表，
 * 减少主线程事件负担。</p>
 *
 * <p>收费 RTP 在扣费前写持久化 WAL（BEGIN），扣费成功写 PAID，成功传送或失败退款后写终态；
 * 启动恢复未决记录，余额不可确认或经济服务不可用时保留记录重试，同一 operationId
 * 不会重复扣费或退款。</p>
 */
public final class TeleportService {
    private static final long COOLDOWN_RETENTION_MS = 7L * 24L * 60L * 60L * 1000L;
    private static final long TELEPORT_WATCHDOG_TICKS = 20L * 20L;
    private static final long TELEPORT_TIMEOUT_SECONDS = 15L;
    private static final long RECOVERY_RETRY_TICKS = 400L;
    private static final double BALANCE_EPSILON = 1e-4;
    private final XrConfig config;
    private final SchedulerAdapter scheduler;
    private final EconomyBridge economy;
    private final CombatTracker combat;
    private final RtpAnimationService animation;
    private final PaidRtpJournal paidJournal;
    private final Logger logger;
    private final Map<UUID, Long> rtpCooldown = new ConcurrentHashMap<>();
    private final Map<UUID, Object> teleporting = new ConcurrentHashMap<>();
    /** 每次在途传送的结算器；关服时按真实结果结算，避免成功传送被误退款。 */
    private final Map<UUID, Failure> failures = new ConcurrentHashMap<>();
    private final Object recoveryLock = new Object();
    private final AtomicBoolean recoveryRetryScheduled = new AtomicBoolean();
    private volatile long nextCooldownPruneAt;
    private volatile boolean shuttingDown;
    private record Failure(Object token, Runnable success, Runnable failure,
                           AtomicBoolean succeeded) {
    }

    public TeleportService(XrConfig config, SchedulerAdapter scheduler,
                           EconomyBridge economy, CombatTracker combat,
                           RtpAnimationService animation) {
        this(config, scheduler, economy, combat, animation,
                PaidRtpJournal.inMemory(), Logger.getLogger("XrWarp"));
    }

    public TeleportService(XrConfig config, SchedulerAdapter scheduler,
                           EconomyBridge economy, CombatTracker combat,
                           RtpAnimationService animation, PaidRtpJournal paidJournal,
                           Logger logger) {
        this.config = config;
        this.scheduler = scheduler;
        this.economy = economy;
        this.combat = combat;
        this.animation = animation;
        this.paidJournal = paidJournal == null ? PaidRtpJournal.inMemory() : paidJournal;
        this.logger = logger == null ? Logger.getLogger("XrWarp") : logger;
        recoverPendingPaidOperations();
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
        if (!player.isOnline()) {
            return CheckResult.failure(Messages.body("teleport.player-offline", "玩家不在线"));
        }
        if (player.isDead()) {
            return CheckResult.failure(Messages.body("teleport.dead", "死亡状态不能传送"));
        }
        if (teleporting.containsKey(uuid)) {
            return CheckResult.failure(Messages.body("teleport.busy", "正在传送，请稍候"));
        }
        if (combat.isTagged(uuid)) {
            return CheckResult.failure(Messages.body("teleport.combat-remaining",
                    "请先脱离战斗（剩余 {seconds} 秒）",
                    "seconds", combat.remainingSeconds(uuid)));
        }
        if (player.isInsideVehicle()) {
            return CheckResult.failure(Messages.body("teleport.vehicle", "请先下坐骑"));
        }
        if (cooldownSeconds > 0) {
            Long last = rtpCooldown.get(uuid);
            if (last != null) {
                long remain = cooldownSeconds * 1000L - (System.currentTimeMillis() - last);
                if (remain > 0) {
                    return CheckResult.failure(Messages.body("teleport.cooldown",
                            "冷却中，还需 {seconds} 秒", "seconds", (remain + 999) / 1000));
                }
            }
        }
        if (cost > 0 && !paidJournal.available()) {
            return CheckResult.failure(Messages.body("teleport.paid-journal",
                    "收费记录存储不可用，收费传送已暂停"));
        }
        if (cost > 0 && !economy.hasEconomy()) {
            return CheckResult.failure(Messages.body("teleport.no-economy",
                    "服务器未启用经济服务，无法支付 {cost} {currency}",
                    "cost", (long) cost, "currency", config.currencyName()));
        }
        if (cost > 0) {
            try {
                if (economy.balance(player) < cost) {
                    return CheckResult.failure(Messages.body("teleport.balance",
                            "余额不足，需要 {cost} {currency}",
                            "cost", (long) cost, "currency", config.currencyName()));
                }
            } catch (Throwable t) {
                // 经济插件异常时不能放行扣费传送，也不能让命令线程抛异常。
                return CheckResult.failure(Messages.body("teleport.economy-error", "经济服务异常，请稍后再试"));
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
        teleport(player, target, cost, 0, true, onSuccess, onFailure);
    }

    /**
     * 最终授权版传送：扣费/传送前在调用线程重新执行完整前置校验（在线/死亡/坐骑/战斗/
     * 冷却/经济可用与余额），任何失败都不扣费并只回调一次 onFailure。
     */
    public void teleport(Player player, Location target, double cost, int cooldownSeconds,
                         Runnable onSuccess, Runnable onFailure) {
        teleport(player, target, cost, cooldownSeconds, true, onSuccess, onFailure);
    }

    /**
     * 最终授权版传送，并允许调用方按世界配置关闭本次动画（{@code animationAllowed=false}
     * 时仍正常扣费/直传，只是不播放升空/下降过场）。
     */
    public void teleport(Player player, Location target, double cost, int cooldownSeconds,
                         boolean animationAllowed, Runnable onSuccess, Runnable onFailure) {
        if (shuttingDown) {
            runQuietly(onFailure);
            return;
        }
        CheckResult finalCheck = precheck(player, cost, cooldownSeconds);
        if (!finalCheck.ok()) {
            if (player != null && player.isOnline() && finalCheck.reason() != null) {
                Messages.notify(player, Messages.error(finalCheck.reason()));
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
            Messages.notifyError(player, "teleport.vehicle", "请先下坐骑");
            runQuietly(onFailure);
            return;
        }
        if (cost > 0 && !paidJournal.available()) {
            Messages.notifyError(player, "teleport.paid-journal", "收费记录存储不可用，收费传送已暂停");
            runQuietly(onFailure);
            return;
        }
        if (cost > 0 && !economy.hasEconomy()) {
            // 最后一道闸：即使调用方绕过 precheck，也不能把收费入口变成免费传送。
            Messages.notifyError(player, "teleport.no-economy",
                    "服务器未启用经济服务，无法支付 {cost} {currency}",
                    "cost", (long) cost, "currency", config.currencyName());
            runQuietly(onFailure);
            return;
        }
        // 预检与实际传送之间可能隔着随机搜索；搜索途中进入战斗不能再放行。
        if (combat.isTagged(uuid)) {
            Messages.notifyError(player, "teleport.combat-remaining",
                    "请先脱离战斗（剩余 {seconds} 秒）", "seconds", combat.remainingSeconds(uuid));
            runQuietly(onFailure);
            return;
        }
        Object token = new Object();
        if (teleporting.putIfAbsent(uuid, token) != null) {
            Messages.notifyError(player, "teleport.busy", "正在传送，请稍候");
            runQuietly(onFailure);
            return;
        }
        AtomicBoolean settled = new AtomicBoolean();
        AtomicBoolean paid = new AtomicBoolean();
        // 提供者抛异常/响应不可读：扣款是否发生未知，必须保留 BEGIN 交给恢复核对。
        AtomicBoolean withdrawUnknown = new AtomicBoolean();
        AtomicBoolean notified = new AtomicBoolean();
        // 动画启动失败可能同步触发 fallback，外层又判断 !animated；用同一闸门保证只直传一次。
        AtomicBoolean directStarted = new AtomicBoolean();
        // teleportAsync 已确认成功但实体线程回调尚未执行时，watchdog 不能按失败退款。
        AtomicBoolean teleportSucceeded = new AtomicBoolean();
        String operationId = cost > 0 ? UUID.randomUUID().toString() : null;

        Runnable done = () -> {
            if (!settled.compareAndSet(false, true)) return;
            if (operationId != null) {
                CompletableFuture<Void> persisted = paid.get()
                        ? paidJournal.markSuccess(operationId)
                        : paidJournal.markFailed(operationId);
                persisted.whenComplete((ignored, error) -> {
                    if (error != null) {
                        logger.warning("收费 RTP 成功终态写入失败，将由启动恢复补齐："
                                + operationId + "：" + error.getMessage());
                    }
                    finishSettlement(player, uuid, token, notified, onSuccess);
                });
            } else {
                finishSettlement(player, uuid, token, notified, onSuccess);
            }
        };
        Runnable failed = () -> {
            if (!settled.compareAndSet(false, true)) return;
            if (operationId != null && paid.get()) {
                refundPaidOperation(player, operationId, cost,
                        () -> finishSettlement(player, uuid, token, notified, onFailure));
            } else if (operationId != null && withdrawUnknown.get()) {
                // 扣费结果未知（提供者可能在抛异常前已扣款）：保留 BEGIN 未决记录，
                // 由启动恢复按余额核对后退款或标记失败，绝不能在这里写 FAILED。
                logger.warning("收费 RTP 扣费结果未知，保留未决记录等待恢复核对：" + operationId);
                scheduleRecoveryRetry();
                finishSettlement(player, uuid, token, notified, onFailure);
            } else {
                Runnable after = () -> finishSettlement(player, uuid, token, notified, onFailure);
                if (operationId != null) {
                    paidJournal.markFailed(operationId)
                            .whenComplete((ignored, error) -> after.run());
                } else {
                    after.run();
                }
            }
        };
        failures.put(uuid, new Failure(token, done, failed, teleportSucceeded));
        if (cost > 0) {
            Double balanceBefore;
            try {
                balanceBefore = economy.queryBalance(player);
            } catch (Throwable t) {
                balanceBefore = null;
            }
            if (balanceBefore == null) {
                if (player.isOnline()) {
                    Messages.notifyError(player, "teleport.economy-error", "经济服务异常，请稍后再试");
                }
                failed.run();
                return;
            }
            final PaidRtpJournal.Operation begin = new PaidRtpJournal.Operation(
                    operationId, uuid, player.getName(), cost, balanceBefore,
                    target.getWorld().getName(), target.getX(), target.getY(), target.getZ(),
                    PaidRtpJournal.State.BEGIN, System.currentTimeMillis());
            paidJournal.begin(begin).whenComplete((ignored, error) -> {
                if (error != null) {
                    if (player.isOnline()) {
                        Messages.notifyError(player, "teleport.paid-journal-write-failed", "收费记录写入失败，传送未开始");
                    }
                    failed.run();
                    return;
                }
                runOnEntity(player, () -> continuePaidTeleport(
                        player, target, cost, uuid, token, operationId, paid, withdrawUnknown,
                        done, failed, directStarted, teleportSucceeded, settled, animationAllowed));
            });
            return;
        }
        startAfterPayment(player, target, uuid, token, done, failed, directStarted,
                teleportSucceeded, animationAllowed);
    }
    private void continuePaidTeleport(Player player, Location target, double cost, UUID uuid,
                                      Object token, String operationId, AtomicBoolean paid,
                                      AtomicBoolean withdrawUnknown,
                                      Runnable done, Runnable failed, AtomicBoolean directStarted,
                                      AtomicBoolean teleportSucceeded, AtomicBoolean settled,
                                      boolean animationAllowed) {
        if (settled.get()) return;
        if (shuttingDown || !player.isOnline()) {
            failed.run();
            return;
        }
        EconomyBridge.WithdrawOutcome outcome;
        try {
            outcome = economy.withdrawOutcome(player, cost);
        } catch (Throwable t) {
            logger.warning("收费 RTP 扣费调用异常，结果未知：" + t);
            outcome = EconomyBridge.WithdrawOutcome.UNKNOWN;
        }
        if (outcome == EconomyBridge.WithdrawOutcome.UNKNOWN) {
            // 提供者可能在抛出异常前已实际扣款：保留 BEGIN，交给恢复按余额核对，
            // 不能把“未知”写成终态 FAILED 导致玩家被扣的钱永远不退。
            withdrawUnknown.set(true);
            if (player.isOnline()) {
                Messages.notifyError(player, "teleport.withdraw-unknown", "扣费状态未确认，费用将在核对后自动退回");
            }
            failed.run();
            return;
        }
        if (outcome == EconomyBridge.WithdrawOutcome.REJECTED) {
            if (player.isOnline()) {
                Messages.notifyError(player, "teleport.withdraw-failed", "扣费失败，传送未开始");
            }
            failed.run();
            return;
        }
        paid.set(true);
        paidJournal.markPaid(operationId).whenComplete((ignored, error) -> {
            if (error != null) {
                logger.warning("收费 RTP PAID 状态写入失败，改为退款：" + operationId
                        + "：" + error.getMessage());
                failed.run();
                return;
            }
            runOnEntity(player, () -> {
                if (settled.get()) return;
                if (shuttingDown || !player.isOnline()) {
                    failed.run();
                    return;
                }
                startAfterPayment(player, target, uuid, token, done, failed,
                        directStarted, teleportSucceeded, animationAllowed);
            });
        });
    }
    private void startAfterPayment(Player player, Location target, UUID uuid, Object token,
                                   Runnable done, Runnable failed,
                                   AtomicBoolean directStarted,
                                   AtomicBoolean teleportSucceeded, boolean animationAllowed) {
        Runnable startDirect = () -> {
            if (directStarted.compareAndSet(false, true)) {
                beginDirectTeleport(player, target, uuid, done, failed, teleportSucceeded);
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
            animated = animationAllowed && animation != null && animation.play(player, target, callback);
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
    private void beginDirectTeleport(Player player, Location target, UUID uuid,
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
                                        Messages.notifyError(player, "teleport.target-unavailable", "目标点暂不可用");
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
                Messages.notifyError(player, "teleport.start-failed-refunded", "传送启动失败，费用已退回");
            }
            failed.run();
        }
    }
    private void finishSettlement(Player player, UUID uuid, Object token,
                                  AtomicBoolean notified, Runnable callback) {
        failures.computeIfPresent(uuid, (key, current) -> current.token() == token ? null : current);
        teleporting.remove(uuid, token);
        if (notified.compareAndSet(false, true)) dispatchCallback(player, callback);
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
            Messages.notifyError(player, "teleport.invalid-target", "目标点无效或世界未加载");
            return false;
        }
        // 配置/数据库里的 Y 可能超出当前世界高度；teleportAsync 可能把玩家卡进方块或甩出世界。
        if (!SafetyGate.fitsWorldFeet(target.getWorld(), target.getY())) {
            Messages.notifyError(player, "teleport.target-height", "目标点高度超出世界范围");
            return false;
        }
        if (!SafetyGate.insideBorder(target.getWorld(), target.getX(), target.getZ(), 0)) {
            Messages.notifyError(player, "teleport.target-border", "目标点超出世界边界");
            return false;
        }
        return true;
    }

    /** 关服/重载时按真实结果结算所有在途传送；不依赖 watchdog。 */
    public void shutdown() {
        shuttingDown = true;
        recoveryRetryScheduled.set(false);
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

    /** 关服排空阶段等待收费 RTP 日志写入全部落盘；只允许在专用 IO 线程调用。 */
    public void closePaidJournal() {
        try {
            paidJournal.close();
        } catch (Throwable t) {
            logger.warning("关闭收费 RTP 操作日志失败：" + t.getMessage());
        }
    }

    /**
     * 启动与重试入口：恢复未决收费记录。
     *
     * <p>BEGIN：余额仍等于扣费前则视为未扣费并写 FAILED；余额等于扣费后则补写 PAID 后退款；
     * 余额不符或经济服务不可用则保留记录重试。扣费调用抛异常或响应不可读时同样保留 BEGIN
     * （WITHDRAW_UNKNOWN），由本方法按余额核对，绝不直接写 FAILED。PAID：玩家已在线且位于
     * 目标点视为传送成功，余额已恢复视为退款已完成，否则只退款一次并写 REFUNDED。任何情况下
     * 都不把“Vault 未启用”当作已退款。</p>
     */
    public void recoverPendingPaidOperations() {
        if (shuttingDown) return;
        synchronized (recoveryLock) {
            List<PaidRtpJournal.Operation> pending = paidJournal.pending();
            if (pending.isEmpty()) return;
            if (!paidJournal.available()) {
                logger.warning("收费 RTP 有 " + pending.size()
                        + " 条未决记录，但操作日志不可用；保留记录等待重试");
                return;
            }
            if (!economy.hasEconomy()) {
                logger.warning("收费 RTP 有 " + pending.size()
                        + " 条未决记录，但经济服务未启用；保留记录等待重试（不视为已退款）");
                scheduleRecoveryRetry();
                return;
            }
            boolean retry = false;
            for (PaidRtpJournal.Operation operation : pending) {
                try {
                    if (!recoverOne(operation)) retry = true;
                } catch (Throwable t) {
                    retry = true;
                    logger.warning("收费 RTP 恢复操作失败，保留记录等待重试："
                            + operation.operationId() + "：" + t.getMessage());
                }
            }
            if (retry && !paidJournal.pending().isEmpty()) scheduleRecoveryRetry();
        }
    }
    private boolean recoverOne(PaidRtpJournal.Operation operation) {
        return switch (operation.state()) {
            case BEGIN -> recoverBegin(operation);
            case PAID -> recoverPaid(operation);
            default -> true;
        };
    }

    private boolean recoverBegin(PaidRtpJournal.Operation operation) {
        OfflinePlayer target = economyTarget(operation);
        if (target == null) {
            retain(operation, "找不到玩家经济账户");
            return false;
        }
        Double current = economy.queryBalance(target);
        if (current == null) {
            retain(operation, "无法查询经济余额");
            return false;
        }
        if (approx(current, operation.balanceBefore())) {
            paidJournal.markFailed(operation.operationId());
            logger.info("收费 RTP 恢复：扣费前中断，标记 FAILED：" + operation.operationId());
            return true;
        }
        if (approx(current, operation.balanceBefore() - operation.amount())) {
            paidJournal.markPaid(operation.operationId());
            PaidRtpJournal.Operation paidOperation = paidJournal.operation(operation.operationId());
            return recoverPaid(paidOperation == null ? operation.withState(PaidRtpJournal.State.PAID,
                    System.currentTimeMillis()) : paidOperation);
        }
        retain(operation, "余额无法确认扣费是否发生（当前=" + current
                + "，扣费前=" + operation.balanceBefore() + "）");
        return false;
    }

    private boolean recoverPaid(PaidRtpJournal.Operation operation) {
        OfflinePlayer target = economyTarget(operation);
        if (target == null) {
            retain(operation, "找不到玩家经济账户");
            return false;
        }
        if (target instanceof Player online && atTarget(online, operation)) {
            paidJournal.markSuccess(operation.operationId());
            logger.info("收费 RTP 恢复：玩家已在目标点，补写 SUCCESS："
                    + operation.operationId());
            return true;
        }
        Double current = economy.queryBalance(target);
        if (current == null) {
            retain(operation, "无法查询经济余额");
            return false;
        }
        if (approx(current, operation.balanceBefore())) {
            paidJournal.markRefunded(operation.operationId());
            logger.info("收费 RTP 恢复：退款已到账但终态未写入，补写 REFUNDED："
                    + operation.operationId());
            return true;
        }
        if (approx(current, operation.balanceBefore() - operation.amount())) {
            boolean deposited;
            try {
                deposited = economy.deposit(target, operation.amount());
            } catch (Throwable t) {
                deposited = false;
            }
            if (!deposited) {
                retain(operation, "退款失败或经济服务状态未知");
                return false;
            }
            paidJournal.markRefunded(operation.operationId());
            logger.info("收费 RTP 恢复：已退回未确认传送的费用 "
                    + operation.amount() + "：" + operation.operationId());
            return true;
        }
        retain(operation, "余额与预期不符（当前=" + current
                + "，扣费前=" + operation.balanceBefore() + "）");
        return false;
    }

    private void retain(PaidRtpJournal.Operation operation, String reason) {
        logger.warning("收费 RTP 未决记录保留重试：" + operation.operationId()
                + "（" + operation.state() + "）：" + reason);
    }

    private OfflinePlayer economyTarget(PaidRtpJournal.Operation operation) {
        if (operation == null || operation.playerUuid() == null) return null;
        try {
            Player online = Bukkit.getPlayer(operation.playerUuid());
            if (online != null) return online;
            return Bukkit.getOfflinePlayer(operation.playerUuid());
        } catch (Throwable t) {
            return null;
        }
    }

    private static boolean atTarget(Player player, PaidRtpJournal.Operation operation) {
        if (player == null || !player.isOnline()) return false;
        Location location = player.getLocation();
        if (location == null || location.getWorld() == null) return false;
        if (!location.getWorld().getName().equals(operation.world())) return false;
        double dx = location.getX() - operation.x();
        double dy = location.getY() - operation.y();
        double dz = location.getZ() - operation.z();
        return dx * dx + dy * dy + dz * dz <= 4.0;
    }

    private static boolean approx(double left, double right) {
        return Math.abs(left - right) <= Math.max(BALANCE_EPSILON,
                Math.abs(right) * 1e-9);
    }

    private void scheduleRecoveryRetry() {
        if (shuttingDown || !recoveryRetryScheduled.compareAndSet(false, true)) return;
        try {
            scheduler.runLater(() -> {
                recoveryRetryScheduled.set(false);
                recoverPendingPaidOperations();
            }, RECOVERY_RETRY_TICKS);
        } catch (RuntimeException | LinkageError suppressedError) {
            recoveryRetryScheduled.set(false);
            com.xrwarp.util.CatchLog.suppressed("TeleportService", "恢复重试调度", suppressedError);
        }
    }

    private void refundPaidOperation(Player player, String operationId, double cost,
                                     Runnable after) {
        Runnable task = () -> {
            boolean deposited;
            try {
                deposited = economy.deposit(player, cost);
            } catch (Throwable t) {
                deposited = false;
            }
            if (deposited) {
                paidJournal.markRefunded(operationId).whenComplete((ignored, error) -> {
                    if (error != null) {
                        logger.warning("收费 RTP 退款终态写入失败，将由启动恢复补齐："
                                + operationId + "：" + error.getMessage());
                    }
                    after.run();
                });
            } else {
                logger.warning("收费 RTP 退款失败，保留未决记录等待重试：" + operationId);
                scheduleRecoveryRetry();
                after.run();
            }
        };
        if (shuttingDown) {
            task.run();
            return;
        }
        try {
            if (player != null && player.isOnline()) {
                scheduler.runAtEntity(player, task);
            } else {
                scheduler.runGlobal(task);
            }
        } catch (Throwable t) {
            try {
                scheduler.runGlobal(task);
            } catch (RuntimeException | LinkageError suppressedError) {
                com.xrwarp.util.CatchLog.suppressed("TeleportService", "可选兼容或清理路径", suppressedError);
                task.run();
            }
        }
    }

    /** 异步日志回调回到实体/全局线程继续扣费或启动传送。 */
    private void runOnEntity(Player player, Runnable task) {
        if (task == null) return;
        if (shuttingDown) {
            task.run();
            return;
        }
        try {
            if (player != null && player.isOnline()) {
                scheduler.runAtEntity(player, task);
            } else {
                scheduler.runGlobal(task);
            }
        } catch (Throwable t) {
            try {
                scheduler.runGlobal(task);
            } catch (RuntimeException | LinkageError suppressedError) {
                com.xrwarp.util.CatchLog.suppressed("TeleportService", "可选兼容或清理路径", suppressedError);
                task.run();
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