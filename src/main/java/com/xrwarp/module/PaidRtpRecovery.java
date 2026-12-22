package com.xrwarp.module;

import com.xrwarp.economy.EconomyBridge;
import org.bukkit.OfflinePlayer;

import java.lang.reflect.Proxy;
import java.util.List;
import java.util.UUID;
import java.util.logging.Logger;

/**
 * 收费 RTP WAL 崩溃恢复器。
 *
 * <p>恢复只认可持久化凭据，不再用“当前余额是否刚好等于某个值”推断扣费/退款结果：
 * BEGIN 表示提供者响应尚未落盘（无法证明是否扣款）；PAID 携带扣费回执，退款前先写
 * REFUNDING 并串行落盘，退款成功后写 REFUNDED + 退款回执。余额被第三方插件改动时，
 * 无法核验的记录保留未决并告警，绝不自动退款、误扣费或标记失败。</p>
 */
public final class PaidRtpRecovery {

    @FunctionalInterface
    public interface AccountResolver {
        OfflinePlayer resolve(PaidRtpJournal.Operation operation);
    }

    @FunctionalInterface
    public interface TargetCheck {
        boolean atTarget(OfflinePlayer account, PaidRtpJournal.Operation operation);
    }

    private PaidRtpRecovery() {
    }

    public static boolean recoverPending(EconomyBridge economy, PaidRtpJournal journal,
                                         Logger logger, AccountResolver resolver,
                                         TargetCheck targetCheck) {
        if (journal == null) return false;
        List<PaidRtpJournal.Operation> pending = journal.pending();
        if (pending.isEmpty()) return false;
        if (!journal.available()) {
            warn(logger, "收费 RTP 有 " + pending.size()
                    + " 条未决记录，但操作日志不可用；保留记录等待重试");
            return true;
        }
        if (economy == null || !economy.hasEconomy()) {
            warn(logger, "收费 RTP 有 " + pending.size()
                    + " 条未决记录，但经济服务不可启用；保留记录等待重试（不视为已退款）");
            return true;
        }
        boolean retry = false;
        for (PaidRtpJournal.Operation operation : pending) {
            try {
                if (!recoverOne(economy, journal, logger, resolver, targetCheck, operation)) {
                    retry = true;
                }
            } catch (Throwable failure) {
                retry = true;
                warn(logger, "收费 RTP 恢复操作失败，保留记录等待重试："
                        + operation.operationId() + "：" + failure.getMessage());
            }
        }
        return retry && !journal.pending().isEmpty();
    }

    /** 启动 IO 线程专用入口：不访问 Bukkit 世界/插件管理器，使用纯 UUID/名称经济账户代理。 */
    public static boolean recoverPendingOnIo(EconomyBridge economy, PaidRtpJournal journal,
                                             Logger logger) {
        return recoverPending(economy, journal, logger, PaidRtpRecovery::offlineAccount,
                (account, operation) -> false);
    }

    private static boolean recoverOne(EconomyBridge economy, PaidRtpJournal journal,
                                      Logger logger, AccountResolver resolver,
                                      TargetCheck targetCheck,
                                      PaidRtpJournal.Operation operation) {
        return switch (operation.state()) {
            case BEGIN -> recoverBegin(logger, operation);
            case PAID -> recoverPaid(economy, journal, logger, resolver, targetCheck, operation);
            case REFUNDING -> recoverRefunding(logger, operation);
            default -> true;
        };
    }

    private static boolean recoverBegin(Logger logger, PaidRtpJournal.Operation operation) {
        // BEGIN 只说明扣费前意图已写盘，没有提供者回执/冻结凭据可以证明扣费是否发生。
        // 任何余额推断都可能被第三方经济变动误导，因此保留未决并显式告警。
        retain(logger, operation, "BEGIN 缺少可核验扣费回执，保留未决记录并告警（不自动退款/不标记失败）");
        return false;
    }

    private static boolean recoverPaid(EconomyBridge economy, PaidRtpJournal journal,
                                       Logger logger, AccountResolver resolver,
                                       TargetCheck targetCheck,
                                       PaidRtpJournal.Operation operation) {
        if (operation.credential() == null || operation.credential().isBlank()) {
            retain(logger, operation, "PAID 缺少经济提供者扣费凭据，无法核验，保留未决记录");
            return false;
        }
        OfflinePlayer target = resolver.resolve(operation);
        if (target == null) {
            retain(logger, operation, "找不到玩家经济账户");
            return false;
        }
        if (targetCheck.atTarget(target, operation)) {
            journal.markSuccess(operation.operationId());
            info(logger, "收费 RTP 恢复：玩家已在目标点，补写 SUCCESS：" + operation.operationId());
            return true;
        }
        String refundToken = "refund:" + operation.operationId();
        try {
            // 先持久化 REFUNDING 意图再调用经济提供者，确保崩溃窗口内绝不重复退款。
            journal.markRefunding(operation.operationId(), refundToken).join();
        } catch (RuntimeException failure) {
            retain(logger, operation, "无法持久化退款意图：" + failure.getMessage());
            return false;
        }
        EconomyBridge.Receipt receipt;
        try {
            receipt = economy.depositReceipt(target, operation.amount(), operation.operationId());
        } catch (Throwable failure) {
            receipt = EconomyBridge.Receipt.failure();
        }
        if (!receipt.success() || receipt.credential() == null || receipt.credential().isBlank()) {
            retain(logger, operation, "退款失败或缺少可核验退款回执，保留 REFUNDING 等待人工/重试核验");
            return false;
        }
        journal.markRefunded(operation.operationId(), receipt.credential());
        info(logger, "收费 RTP 恢复：已按持久化扣费凭据退回费用 "
                + operation.amount() + "：" + operation.operationId());
        return true;
    }

    private static boolean recoverRefunding(Logger logger, PaidRtpJournal.Operation operation) {
        // REFUNDING 已进入退款调用窗口，但没有退款回执落盘；无法证明提供者是否到账。
        // 再调用 deposit 可能重复退款，自动改 PAID 又可能丢退款，因此保留并告警。
        retain(logger, operation, "REFUNDING 缺少可核验退款回执，保留未决记录并告警（禁止重复退款）");
        return false;
    }

    private static OfflinePlayer offlineAccount(PaidRtpJournal.Operation operation) {
        if (operation == null || operation.playerUuid() == null) return null;
        UUID uuid = operation.playerUuid();
        String name = operation.playerName() == null ? "" : operation.playerName();
        try {
            return (OfflinePlayer) Proxy.newProxyInstance(
                    PaidRtpRecovery.class.getClassLoader(),
                    new Class<?>[]{OfflinePlayer.class}, (proxy, method, args) -> {
                        switch (method.getName()) {
                            case "getUniqueId":
                                return uuid;
                            case "getName":
                                return name.isBlank() ? null : name;
                            case "isOnline", "hasPlayedBefore", "isOp", "isBanned", "isWhitelisted":
                                return false;
                            case "getPlayer":
                                return null;
                            case "toString":
                                return "XrWarpOfflinePlayer(" + uuid + ")";
                            case "hashCode":
                                return uuid.hashCode();
                            case "equals":
                                return args != null && args.length == 1
                                        && args[0] instanceof OfflinePlayer other
                                        && uuid.equals(other.getUniqueId());
                            default:
                                return defaultValue(method.getReturnType());
                        }
                    });
        } catch (Throwable failure) {
            return null;
        }
    }

    private static Object defaultValue(Class<?> type) {
        if (!type.isPrimitive()) return null;
        if (type == boolean.class) return false;
        if (type == char.class) return '\0';
        if (type == byte.class) return (byte) 0;
        if (type == short.class) return (short) 0;
        if (type == int.class) return 0;
        if (type == long.class) return 0L;
        if (type == float.class) return 0f;
        if (type == double.class) return 0d;
        return null;
    }

    private static void retain(Logger logger, PaidRtpJournal.Operation operation, String reason) {
        warn(logger, "收费 RTP 未决记录保留并告警：" + operation.operationId()
                + "（" + operation.state() + "）：" + reason);
    }

    private static void warn(Logger logger, String message) {
        if (logger != null) logger.warning(message);
    }

    private static void info(Logger logger, String message) {
        if (logger != null) logger.info(message);
    }
}
