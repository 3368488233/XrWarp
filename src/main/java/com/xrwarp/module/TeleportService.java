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
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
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
    private static final long RECOVERY_RETRY_BASE_TICKS = 200L;
    private static final int RECOVERY_RETRY_MAX_ATTEMPTS = 5;
    private final XrConfig config;
    private final SchedulerAdapter scheduler;
    private final EconomyBridge economy;
    private final CombatTracker combat;
    private final RtpAnimationService animation;
    private final PaidRtpJournal paidJournal;
    private final Logger logger;
    private final Executor recoveryExecutor;
    private final PaidRtpRecovery recovery;
    private final Map<UUID, Long> rtpCooldown = new ConcurrentHashMap<>();
    private final Map<UUID, Object> teleporting = new ConcurrentHashMap<>();
    /** 每次在途传送的结算器；关服时按真实结果结算，避免成功传送被误退款。 */
    private final Map<UUID, Failure> failures = new ConcurrentHashMap<>();
    private final AtomicBoolean recoveryRetryScheduled = new AtomicBoolean();
    private final AtomicInteger recoveryRetryAttempts = new AtomicInteger();
    private final AtomicBoolean recoveryMaxWarned = new AtomicBoolean();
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
        this(config, scheduler, economy, combat, animation, paidJournal, logger,
                Runnable::run);
    }
    /**
     * 生产启动入口：构造函数只提交异步恢复扫描到 IO 执行器，不在主线程读取日志文件或
     * 调用 Vault；所有落点核对与经济调用由恢复状态机调度回主线程/实体线程。
     */
    public TeleportService(XrConfig config, SchedulerAdapter scheduler,
                           EconomyBridge economy, CombatTracker combat,
                           RtpAnimationService animation, PaidRtpJournal paidJournal,
                           Logger logger, Executor recoveryExecutor) {
        this.config = config;
        this.scheduler = scheduler;
        this.economy = economy;
        this.combat = combat;
        this.animation = animation;
        this.paidJournal = paidJournal == null ? PaidRtpJournal.inMemory() : paidJournal;
        this.logger = logger == null ? Logger.getLogger("XrWarp") : logger;
        this.recoveryExecutor = recoveryExecutor == null ? Runnable::run : recoveryExecutor;
        this.recovery = new PaidRtpRecovery(economy, this.paidJournal, this.logger,
                scheduler, TeleportService::atTarget);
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
                // 扣费结果未知：保留带冻结凭据的 BEGIN，由恢复经提供者交易查询核验或人工核验处置。
                logger.warning("收费 RTP 扣费结果未知，保留未决记录等待恢复核对：" + operationId);
                resetRecoveryBackoff();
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
                    PaidRtpJournal.State.BEGIN, System.currentTimeMillis(), "freeze:" + operationId);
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
        String chargeCredential = "";
        try {
            EconomyBridge.WithdrawReceipt receipt = economy.withdrawReceipt(player, cost, operationId);
            outcome = receipt.outcome();
            chargeCredential = receipt.credential() == null ? "" : receipt.credential();
        } catch (Throwable t) {
            logger.warning("收费 RTP 扣费调用异常，结果未知：" + t);
            outcome = EconomyBridge.WithdrawOutcome.UNKNOWN;
        }
        if (outcome == EconomyBridge.WithdrawOutcome.UNKNOWN) {
            // 未核验前不得写终态 FAILED；保留冻结凭据供恢复核验，无法核验时交管理员 journal 终结。
            withdrawUnknown.set(true);
            if (player.isOnline()) {
                Messages.notifyError(player, "teleport.withdraw-unknown",
                        "扣费状态未确认，已记录为待核验（操作编号：{operationId}），请联系管理员执行 /xrwarpadmin journal 核验",
                        "operationId", operationId);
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
        final String receiptCredential = chargeCredential.isBlank()
                ? "withdraw:" + operationId : chargeCredential;
        paidJournal.markPaid(operationId, receiptCredential).whenComplete((ignored, error) -> {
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
        } catch (RuntimeException | LinkageError suppressedError) {
            com.xrwarp.util.CatchLog.suppressed("TeleportService", "可选兼容或清理路径", suppressedError);
            // 插件关闭阶段调度器拒绝任务；shutdown() 会统一结算。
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
            } catch (RuntimeException | LinkageError suppressedError) {
                com.xrwarp.util.CatchLog.suppressed("TeleportService", "可选兼容或清理路径", suppressedError);
                // 单个结算失败不能阻止其余传送结算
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
     * 启动恢复与重试入口：未决收费记录只认可持久化外部凭据，不再凭当前余额推断。
     *
     * <p>恢复扫描在指定 IO 执行器运行，落点核对与 Vault 经济调用一律调度回主线程
     * （Paper）或目标玩家实体线程/全局区域线程（Folia）。重试采用有上限的指数退避，
     * 达到上限后升级告警并停止自动重试，等待管理员用 {@code /xrwarpadmin journal} 核验终结。</p>
     */
    public void recoverPendingPaidOperations() {
        if (shuttingDown) return;
        CompletableFuture<Boolean> scan;
        try {
            scan = recovery.recoverPendingAsync(recoveryExecutor);
        } catch (Throwable t) {
            logger.warning("收费 RTP 恢复扫描提交失败，保留未决记录：" + t.getMessage());
            scheduleRecoveryRetry();
            return;
        }
        scan.whenComplete((retry, error) -> {
            if (shuttingDown) return;
            boolean retryNeeded = Boolean.TRUE.equals(retry);
            if (error != null) {
                logger.warning("收费 RTP 恢复扫描失败，保留未决记录等待重试：" + error.getMessage());
                retryNeeded = true;
            }
            if (retryNeeded && !paidJournal.pending().isEmpty()) {
                scheduleRecoveryRetry();
            } else if (!retryNeeded) {
                recoveryRetryAttempts.set(0);
                recoveryMaxWarned.set(false);
            }
        });
    }
    /** 管理员核验后终结未决记录；只允许终态，凭据写入人工核验说明。 */
    public CompletableFuture<PaidRtpJournal.Operation> resolveJournalOperation(
            String operationId, PaidRtpJournal.State target, String note) {
        if (operationId == null || operationId.isBlank())
            return CompletableFuture.failedFuture(new IllegalArgumentException("operationId 不能为空"));
        if (target == null || !target.terminal())
            return CompletableFuture.failedFuture(new IllegalArgumentException("目标状态必须是 SUCCESS/REFUNDED/FAILED"));
        if (note == null || note.isBlank())
            return CompletableFuture.failedFuture(new IllegalArgumentException("人工核验必须填写说明"));
        PaidRtpJournal.Operation before = paidJournal.operation(operationId);
        if (before == null) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("未找到收费记录：" + operationId));
        }
        if (before.state().terminal()) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("记录已是终态：" + before.state()));
        }
        recoveryRetryAttempts.set(0);
        recoveryMaxWarned.set(false);
        return paidJournal.resolveManually(operationId, target, note)
                .thenApply(ignored -> paidJournal.operation(operationId));
    }

    /** 管理员受控覆盖终态记录；校验、审计与已 REFUNDED 防重由 WAL 统一执行并持久化。 */
    public CompletableFuture<PaidRtpJournal.Operation> overrideJournalOperation(
            String operationId, PaidRtpJournal.State target, String note, String operator) {
        return paidJournal.overrideTerminal(operationId, target, note, operator);
    }
    /** 供管理命令只读查询收费日志快照（不读盘、不触碰经济服务）。 */
    public List<PaidRtpJournal.Operation> journalOperations() {
        return paidJournal.operations();
    }
    public List<PaidRtpJournal.Operation> pendingJournalOperations() {
        return paidJournal.pending();
    }
    /** 供测试与诊断查询当前自动恢复退避重试次数。 */
    public int recoveryRetryAttempts() {
        return recoveryRetryAttempts.get();
    }
    public static int maxRecoveryRetryAttempts() {
        return RECOVERY_RETRY_MAX_ATTEMPTS;
    }
    private void resetRecoveryBackoff() {
        recoveryRetryAttempts.set(0);
        recoveryMaxWarned.set(false);
    }
    private void scheduleRecoveryRetry() {
        if (shuttingDown) return;
        if (recoveryRetryAttempts.get() >= RECOVERY_RETRY_MAX_ATTEMPTS) {
            warnRecoveryExhausted();
            return;
        }
        if (!recoveryRetryScheduled.compareAndSet(false, true)) return;
        try {
            // 调度器调用切回全局线程，避免从 WAL/IO 回调线程直接操作 Folia/Bukkit 调度器。
            scheduler.runGlobal(() -> {
                if (shuttingDown) {
                    recoveryRetryScheduled.set(false);
                    return;
                }
                int attempt = recoveryRetryAttempts.get();
                long delay = RECOVERY_RETRY_BASE_TICKS << Math.min(4, attempt);
                try {
                    scheduler.runLater(() -> {
                        recoveryRetryScheduled.set(false);
                        if (shuttingDown) return;
                        int current = recoveryRetryAttempts.incrementAndGet();
                        if (current > RECOVERY_RETRY_MAX_ATTEMPTS) {
                            warnRecoveryExhausted();
                            return;
                        }
                        logger.info("收费 RTP 恢复按退避计划重试第 " + current + "/"
                                + RECOVERY_RETRY_MAX_ATTEMPTS + " 次，剩余未决 "
                                + paidJournal.pending().size() + " 条");
                        try {
                            recoveryExecutor.execute(this::recoverPendingPaidOperations);
                        } catch (RejectedExecutionException rejected) {
                            logger.warning("收费 RTP 恢复重试提交失败，保留记录：" + rejected.getMessage());
                        }
                    }, delay);
                } catch (RuntimeException | LinkageError suppressedError) {
                    recoveryRetryScheduled.set(false);
                    logger.warning("收费 RTP 恢复重试调度失败，保留记录："
                            + suppressedError.getMessage());
                }
            });
        } catch (RuntimeException | LinkageError suppressedError) {
            recoveryRetryScheduled.set(false);
            logger.warning("收费 RTP 恢复重试调度失败，保留记录：" + suppressedError.getMessage());
        }
    }
    private void warnRecoveryExhausted() {
        if (recoveryMaxWarned.compareAndSet(false, true)) {
            logger.severe("收费 RTP 恢复已达到最大自动重试次数 " + RECOVERY_RETRY_MAX_ATTEMPTS
                    + "，停止自动重试；仍保留 " + paidJournal.pending().size()
                    + " 条未决记录，请使用 /xrwarpadmin journal 核验并终结");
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
    private void refundPaidOperation(Player player, String operationId, double cost,
                                     Runnable after) {
        Runnable depositTask = () -> {
            EconomyBridge.Receipt receipt;
            try {
                receipt = economy.depositReceipt(player, cost, operationId);
            } catch (Throwable t) {
                receipt = EconomyBridge.Receipt.failure();
            }
            if (receipt.success() && receipt.credential() != null && !receipt.credential().isBlank()) {
                final String refundCredential = receipt.credential();
                dispatchJournalOnIo(() -> paidJournal.markRefunded(operationId, refundCredential)
                        .whenComplete((ignored, error) -> {
                            if (error != null) {
                                logger.warning("收费 RTP 退款终态写入失败，将由启动恢复按回执补齐："
                                        + operationId + "：" + error.getMessage());
                            }
                            after.run();
                        }), after);
            } else {
                logger.warning("收费 RTP 退款失败或缺少回执，保留 REFUNDING 未决记录等待核验："
                        + operationId);
                resetRecoveryBackoff();
                scheduleRecoveryRetry();
                after.run();
            }
        };
        Runnable markIntent = () -> paidJournal.markRefunding(operationId, "refund:" + operationId)
                .whenComplete((ignored, error) -> {
                    if (error != null) {
                        logger.warning("收费 RTP 退款意图写入失败，保留 PAID 等待恢复："
                                + operationId + "：" + error.getMessage());
                        after.run();
                        return;
                    }
                    dispatchEconomy(player, depositTask, after);
                });
        dispatchJournalOnIo(markIntent, after);
    }
    /** 退款意图WAL落盘任务必须在 IO 执行器运行，主线程/实体线程只提交不等待。 */
    private void dispatchJournalOnIo(Runnable task, Runnable after) {
        try {
            recoveryExecutor.execute(task);
        } catch (RejectedExecutionException rejected) {
            logger.warning("收费 RTP 状态落盘提交失败，保留未决记录：" + rejected.getMessage());
            if (after != null) after.run();
        }
    }
    /** 经济调用只允许在主线程/实体线程执行；调度失败时绝不在 IO 线程直接调用 Vault。 */
    private void dispatchEconomy(Player player, Runnable task, Runnable after) {
        try {
            if (player != null && player.isOnline()) {
                scheduler.runAtEntity(player, task);
            } else {
                scheduler.runGlobal(task);
            }
        } catch (RuntimeException | LinkageError scheduleError) {
            logger.warning("收费 RTP 经济调用调度失败，保留未决记录等待恢复：" + scheduleError.getMessage());
            if (after != null) after.run();
        }
    }
    /** 异步日志回调回到实体/全局线程继续扣费或启动传送；禁止在 IO 回调线程直接执行。 */
    private void runOnEntity(Player player, Runnable task) {
        if (task == null) return;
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
                // 关闭阶段调度器已拒绝任务：保留 WAL 未决状态，绝不在 IO 线程调用 Vault 或传送 API。
                logger.warning("收费 RTP 主线程回调调度失败，保留未决记录等待下次启动恢复："
                        + suppressedError.getMessage());
            }
        }
    }
    /** 成功/失败回调统一回实体线程执行；回调会发消息、释放点池令牌。 */
    private void dispatchCallback(Player player, Runnable callback) {
        if (callback == null) return;
        try {
            scheduler.runAtEntity(player, () -> runQuietly(callback));
        } catch (Throwable t) {
            try {
                scheduler.runGlobal(() -> runQuietly(callback));
            } catch (RuntimeException | LinkageError suppressedError) {
                // 关闭阶段调度器已拒绝：不把玩家 API 回调放到 IO 线程执行。
                com.xrwarp.util.CatchLog.suppressed("TeleportService", "关闭回调", suppressedError);
            }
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
        } catch (RuntimeException | LinkageError suppressedError) {
            com.xrwarp.util.CatchLog.suppressed("TeleportService", "可选兼容或清理路径", suppressedError);
            // 回调失败不能影响传送主流程
        }
    }
}
