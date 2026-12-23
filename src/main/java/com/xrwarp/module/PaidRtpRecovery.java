package com.xrwarp.module;

import com.xrwarp.economy.EconomyBridge;
import com.xrwarp.scheduler.SchedulerAdapter;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Logger;

/**
 * 收费 RTP 未决记录恢复状态机。
 *
 * <p>线程约束：WAL 读写只经 {@link PaidRtpJournal} 的专用 IO 写线程与注入的 IO 执行器；
 * 所有 Bukkit 玩家查询、落点核对和 Vault 经济调用都调度到服务器主线程（Paper）或
 * 目标玩家实体线程/全局区域线程（Folia）。IO 线程从不直接调用 Vault 或 Bukkit 玩家 API。</p>
 *
 * <p>状态顺序：PAID 先核对玩家是否已在目标点（命中补写 SUCCESS，不退款）；
 * 玩家离线无法核对时保留未决并告警；确认未到达目标才先在 IO 线程持久化 REFUNDING，
 * 再切回主线程/实体线程调用 Vault 退款，拿到回执后再提交 IO 线程落盘 REFUNDED。</p>
 */
public final class PaidRtpRecovery {

    /** 落点核对：在主线程/玩家实体线程执行，只读取在线玩家位置。 */
    public interface TargetCheck {
        boolean atTarget(Player player, PaidRtpJournal.Operation operation);
    }

    private final EconomyBridge economy;
    private final PaidRtpJournal journal;
    private final Logger logger;
    private final SchedulerAdapter scheduler;
    private final TargetCheck targetCheck;
    private final Set<String> inFlight = ConcurrentHashMap.newKeySet();

    public PaidRtpRecovery(EconomyBridge economy, PaidRtpJournal journal, Logger logger,
                           SchedulerAdapter scheduler, TargetCheck targetCheck) {
        this.economy = economy;
        this.journal = journal;
        this.logger = logger == null ? Logger.getLogger("XrWarp") : logger;
        this.scheduler = scheduler;
        this.targetCheck = targetCheck;
    }

    /**
     * 扫描未决记录并异步推进。返回的 future 在本次扫描涉及的每条记录完成（到达终态或
     * 确认保留未决）后完成；值为 true 表示仍有未决记录需要后续退避重试。
     */
    public CompletableFuture<Boolean> recoverPendingAsync(Executor ioExecutor) {
        CompletableFuture<Boolean> result = new CompletableFuture<>();
        if (ioExecutor == null) {
            result.completeExceptionally(new IllegalArgumentException("ioExecutor 不能为空"));
            return result;
        }
        try {
            ioExecutor.execute(() -> scan(result, ioExecutor));
        } catch (RejectedExecutionException rejected) {
            result.completeExceptionally(rejected);
        }
        return result;
    }

    private void scan(CompletableFuture<Boolean> result, Executor ioExecutor) {
        List<PaidRtpJournal.Operation> pending = journal.pending();
        List<PaidRtpJournal.Operation> work = new ArrayList<>();
        for (PaidRtpJournal.Operation operation : pending) {
            if (inFlight.add(operation.operationId())) work.add(operation);
        }
        if (work.isEmpty()) {
            result.complete(!pending.isEmpty());
            return;
        }
        if (!economy.hasEconomy() && work.stream()
                .anyMatch(op -> op.state() == PaidRtpJournal.State.PAID)) {
            logger.warning("收费 RTP 恢复：经济服务（Vault）未启用，PAID 未决记录保留等待重试："
                    + work.size() + " 条");
        }
        AtomicInteger remaining = new AtomicInteger(work.size());
        AtomicReference<Boolean> retryNeeded = new AtomicReference<>(false);
        for (PaidRtpJournal.Operation operation : work) {
            OpContext context = new OpContext(operation, result, remaining, retryNeeded);
            try {
                processOperation(context, ioExecutor);
            } catch (Throwable t) {
                logger.warning("收费 RTP 恢复调度失败，保留记录 " + operation.operationId()
                        + "：" + t.getMessage());
                context.finish(true);
            }
        }
    }

    private void processOperation(OpContext context, Executor ioExecutor) {
        PaidRtpJournal.Operation operation = context.operation;
        switch (operation.state()) {
            case BEGIN -> {
                warnRetain(operation, "BEGIN 缺少扣费回执，不按余额推断，保留未决等待人工核验"
                        + "（/xrwarpadmin journal）");
                context.finish(true);
            }
            case REFUNDING -> {
                warnRetain(operation, "REFUNDING 缺少退款回执，为避免重复退款保留未决等待人工核验"
                        + "（/xrwarpadmin journal）");
                context.finish(true);
            }
            case PAID -> {
                if (operation.credential() == null || operation.credential().isBlank()) {
                    warnRetain(operation, "PAID 缺少扣费凭据，保留未决等待人工核验");
                    context.finish(true);
                    return;
                }
                if (!economy.hasEconomy()) {
                    context.finish(true);
                    return;
                }
                dispatchToPlayer(operation, context, ioExecutor);
            }
            default -> context.finish(false);
        }
    }

    /** 先到全局线程查在线玩家，再切到目标玩家实体线程执行落点核对（Folia 安全）。 */
    private void dispatchToPlayer(PaidRtpJournal.Operation operation, OpContext context,
                                  Executor ioExecutor) {
        Runnable onGlobal = () -> {
            Player online;
            try {
                online = Bukkit.getPlayer(operation.playerUuid());
            } catch (Throwable t) {
                online = null;
            }
            if (online == null || !online.isOnline()) {
                warnRetain(operation, "玩家离线无法核对落点，保留未决记录不退款");
                context.finish(true);
                return;
            }
            Player target = online;
            try {
                scheduler.runAtEntity(target, () -> verifyOnServerThread(operation, context, ioExecutor));
            } catch (Throwable scheduleError) {
                try {
                    scheduler.runGlobal(() -> verifyOnServerThread(operation, context, ioExecutor));
                } catch (Throwable fallbackError) {
                    warnRetain(operation, "无法调度到主线程/实体线程核对落点，保留未决："
                            + fallbackError.getMessage());
                    context.finish(true);
                }
            }
        };
        try {
            scheduler.runGlobal(onGlobal);
        } catch (Throwable scheduleError) {
            warnRetain(operation, "无法调度到全局线程核对落点，保留未决：" + scheduleError.getMessage());
            context.finish(true);
        }
    }

    /** 在主线程（Paper）或目标玩家实体线程（Folia）执行：读取位置，决定补写成功或发起退款。 */
    private void verifyOnServerThread(PaidRtpJournal.Operation operation, OpContext context,
                                      Executor ioExecutor) {
        Player online;
        try {
            online = Bukkit.getPlayer(operation.playerUuid());
        } catch (Throwable t) {
            online = null;
        }
        if (online == null || !online.isOnline()) {
            warnRetain(operation, "玩家在核对前离线，保留未决记录不退款");
            context.finish(true);
            return;
        }
        boolean landed;
        try {
            landed = targetCheck != null && targetCheck.atTarget(online, operation);
        } catch (Throwable t) {
            warnRetain(operation, "落点核对异常，保留未决记录不退款：" + t.getMessage());
            context.finish(true);
            return;
        }
        if (landed) {
            persistSuccess(operation, context, ioExecutor);
        } else {
            persistRefundingThenRefund(operation, context, ioExecutor);
        }
    }

    private void persistSuccess(PaidRtpJournal.Operation operation, OpContext context,
                                Executor ioExecutor) {
        dispatchIo(ioExecutor, () -> {
            if (journal.operation(operation.operationId()) == null) {
                context.finish(true);
                return;
            }
            journal.markSuccess(operation.operationId()).whenComplete((ignored, error) -> {
                if (error != null) {
                    warnRetain(operation, "玩家已在目标点但补写 SUCCESS 失败，保留未决："
                            + error.getMessage());
                    context.finish(true);
                } else {
                    logger.info("收费 RTP 恢复：玩家已在目标点，补写 SUCCESS 且不退款："
                            + operation.operationId());
                    context.finish(false);
                }
            });
        }, context);
    }

    private void persistRefundingThenRefund(PaidRtpJournal.Operation operation, OpContext context,
                                            Executor ioExecutor) {
        dispatchIo(ioExecutor, () -> {
            if (journal.operation(operation.operationId()) == null) {
                context.finish(true);
                return;
            }
            journal.markRefunding(operation.operationId(), "refund:" + operation.operationId())
                    .whenComplete((ignored, error) -> {
                        if (error != null) {
                            warnRetain(operation, "REFUNDING 意图落盘失败，保留 PAID 未决："
                                    + error.getMessage());
                            context.finish(true);
                            return;
                        }
                        dispatchRefundOnServerThread(operation, context, ioExecutor);
                    });
        }, context);
    }

    /** 从任意回调线程切到主线程/实体线程（离线则全局线程）执行 Vault 退款。 */
    private void dispatchRefundOnServerThread(PaidRtpJournal.Operation operation, OpContext context,
                                              Executor ioExecutor) {
        Runnable refund = () -> executeRefund(operation, context, ioExecutor);
        Runnable onGlobal = () -> {
            Player online;
            try {
                online = Bukkit.getPlayer(operation.playerUuid());
            } catch (Throwable t) {
                online = null;
            }
            if (online != null && online.isOnline()) {
                try {
                    scheduler.runAtEntity(online, refund);
                    return;
                } catch (Throwable scheduleError) {
                    com.xrwarp.util.CatchLog.suppressed("PaidRtpRecovery", "实体退款调度回退全局", scheduleError);
                }
            }
            refund.run();
        };
        try {
            scheduler.runGlobal(onGlobal);
        } catch (Throwable scheduleError) {
            warnRetain(operation, "无法调度到主线程/实体线程退款，保留 REFUNDING 未决："
                    + scheduleError.getMessage());
            context.finish(true);
        }
    }

    private void executeRefund(PaidRtpJournal.Operation operation, OpContext context,
                               Executor ioExecutor) {
        OfflinePlayer account;
        try {
            // 统一使用 Bukkit 提供的正式 OfflinePlayer，禁止向第三方 Vault API 传入动态代理。
            account = Bukkit.getOfflinePlayer(operation.playerUuid());
        } catch (Throwable t) {
            account = null;
        }
        if (account == null) {
            warnRetain(operation, "无法解析玩家经济账户，保留 REFUNDING 未决：" + operation.operationId());
            context.finish(true);
            return;
        }
        EconomyBridge.Receipt receipt;
        try {
            receipt = economy.depositReceipt(account, operation.amount(), operation.operationId());
        } catch (Throwable t) {
            receipt = EconomyBridge.Receipt.failure();
        }
        if (!receipt.success() || receipt.credential() == null || receipt.credential().isBlank()) {
            warnRetain(operation, "退款失败或缺少提供者回执，保留 REFUNDING 未决：" + operation.operationId());
            context.finish(true);
            return;
        }
        String credential = receipt.credential();
        dispatchIo(ioExecutor, () -> {
            if (journal.operation(operation.operationId()) == null) {
                context.finish(true);
                return;
            }
            journal.markRefunded(operation.operationId(), credential).whenComplete((ignored, error) -> {
                if (error != null) {
                    warnRetain(operation, "退款回执落盘失败，保留 REFUNDING 未决：" + error.getMessage());
                    context.finish(true);
                } else {
                    logger.info("收费 RTP 恢复：退款完成并写入 REFUNDED 回执：" + operation.operationId());
                    context.finish(false);
                }
            });
        }, context);
    }

    private void dispatchIo(Executor ioExecutor, Runnable task, OpContext context) {
        try {
            ioExecutor.execute(task);
        } catch (RejectedExecutionException rejected) {
            warnRetain(context.operation, "IO 执行器已拒绝任务，保留未决：" + rejected.getMessage());
            context.finish(true);
        } catch (Throwable t) {
            warnRetain(context.operation, "IO 任务提交失败，保留未决：" + t.getMessage());
            context.finish(true);
        }
    }

    private void warnRetain(PaidRtpJournal.Operation operation, String reason) {
        logger.warning("收费 RTP 未决记录保留：" + operation.operationId()
                + " 状态=" + operation.state() + " 玩家=" + operation.playerName()
                + "（" + operation.playerUuid() + "）金额=" + operation.amount() + "：" + reason);
    }

    private final class OpContext {
        final PaidRtpJournal.Operation operation;
        final CompletableFuture<Boolean> result;
        final AtomicInteger remaining;
        final AtomicReference<Boolean> retryNeeded;
        final AtomicBoolean finished = new AtomicBoolean();

        OpContext(PaidRtpJournal.Operation operation, CompletableFuture<Boolean> result,
                  AtomicInteger remaining, AtomicReference<Boolean> retryNeeded) {
            this.operation = operation;
            this.result = result;
            this.remaining = remaining;
            this.retryNeeded = retryNeeded;
        }

        void finish(boolean retry) {
            if (!finished.compareAndSet(false, true)) return;
            inFlight.remove(operation.operationId());
            if (retry) retryNeeded.set(true);
            if (remaining.decrementAndGet() == 0) {
                result.complete(retryNeeded.get());
            }
        }
    }
}
