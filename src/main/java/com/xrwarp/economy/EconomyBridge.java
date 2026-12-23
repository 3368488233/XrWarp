package com.xrwarp.economy;

import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.RegisteredServiceProvider;
import com.xrwarp.util.CatchLog;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 经济桥：通过 Vault 注册的 Economy 服务扣费（CMI 等在装有 Vault 时会向 Vault 注册经济）。
 * 没有可用经济服务时，收费入口会被 precheck/doTeleport 拒绝，避免把收费传送变成免费；
 * 免费入口（cost=0）不受影响。
 */
public final class EconomyBridge {

    private final Plugin plugin;
    private Object economy;
    private Method getBalanceMethod;
    private Method withdrawMethod;
    private Method depositMethod;
    private Method transactionSuccessMethod;
    private Method transactionIdMethod;
    private Method responseBalanceMethod;
    private Class<?> transactionResponseClass;
    private volatile boolean withdrawalQueryEnabled;
    private volatile BooleanMeaning withdrawalBooleanMeaning = BooleanMeaning.UNKNOWN;
    private boolean warned;
    /**
     * 实例级按 UUID 细粒度锁：同一 UUID 的扣费、余额查询、退款与交易核验必须串行，
     * 不同 UUID 互不阻塞。锁只属于当前 EconomyBridge 实例，不使用跨实例静态锁状态；
     * 空闲条目按最近使用时间淘汰并设置硬上限，避免长期运行或热重载泄漏。
     */
    static final int MAX_ACCOUNT_LOCKS = 1024;
    private static final UUID ZERO_UUID = new UUID(0L, 0L);
    private final Object accountLocksMonitor = new Object();
    private final Map<UUID, AccountLock> accountLocks = new HashMap<>();

    private static final class AccountLock {
        final ReentrantLock lock = new ReentrantLock();
        int users;
        long lastUsedNanos;

        AccountLock(long lastUsedNanos) {
            this.lastUsedNanos = lastUsedNanos;
        }
    }

    private AccountLock acquireAccountLock(OfflinePlayer player) {
        UUID id = player == null || player.getUniqueId() == null
                ? ZERO_UUID : player.getUniqueId();
        synchronized (accountLocksMonitor) {
            AccountLock entry = accountLocks.get(id);
            if (entry == null) {
                if (accountLocks.size() >= MAX_ACCOUNT_LOCKS) {
                    pruneAccountLocksLocked(MAX_ACCOUNT_LOCKS - 1);
                }
                entry = new AccountLock(System.nanoTime());
                accountLocks.put(id, entry);
            }
            entry.users++;
            entry.lastUsedNanos = System.nanoTime();
            return entry;
        }
    }

    private void releaseAccountLock(AccountLock entry) {
        synchronized (accountLocksMonitor) {
            entry.users = Math.max(0, entry.users - 1);
            entry.lastUsedNanos = System.nanoTime();
            if (accountLocks.size() > MAX_ACCOUNT_LOCKS) {
                pruneAccountLocksLocked(MAX_ACCOUNT_LOCKS);
            }
        }
    }

    private void pruneAccountLocksLocked(int targetSize) {
        if (accountLocks.size() <= targetSize) return;
        List<Map.Entry<UUID, AccountLock>> idle = new ArrayList<>();
        for (Map.Entry<UUID, AccountLock> entry : accountLocks.entrySet()) {
            if (entry.getValue().users == 0) idle.add(entry);
        }
        idle.sort(Comparator.comparingLong(item -> item.getValue().lastUsedNanos));
        for (Map.Entry<UUID, AccountLock> entry : idle) {
            if (accountLocks.size() <= targetSize) break;
            accountLocks.remove(entry.getKey());
        }
    }

    /** 当前实例跟踪的账户锁数量，受 {@link #MAX_ACCOUNT_LOCKS} 限制；仅供诊断与测试。 */
    int trackedAccountLocks() {
        synchronized (accountLocksMonitor) {
            return accountLocks.size();
        }
    }

    public EconomyBridge(Plugin plugin) {
        this.plugin = plugin;
        setup();
    }

    private void setup() {
        try {
            Plugin vault = Bukkit.getPluginManager().getPlugin("Vault");
            if (vault == null) return;
            // Vault 是独立插件，XrWarp 的类加载器通常看不到它；必须从 Vault 自己的
            // PluginClassLoader 解析 Economy 与 EconomyResponse，否则真实服务端会误判“无经济”。
            ClassLoader vaultLoader = vault.getClass().getClassLoader();
            Class<?> econClass = Class.forName("net.milkbowl.vault.economy.Economy",
                    true, vaultLoader);
            RegisteredServiceProvider<?> registration = Bukkit.getServicesManager().getRegistration(econClass);
            if (registration == null) return;
            economy = registration.getProvider();
            getBalanceMethod = econClass.getMethod("getBalance", OfflinePlayer.class);
            withdrawMethod = econClass.getMethod("withdrawPlayer", OfflinePlayer.class, double.class);
            depositMethod = econClass.getMethod("depositPlayer", OfflinePlayer.class, double.class);
            // Vault 的 EconomyResponse 是固定 API；缓存方法查找，避免每次收费/退款都做一次反射查询。
            Class<?> responseClass = Class.forName("net.milkbowl.vault.economy.EconomyResponse",
                    true, vaultLoader);
            transactionSuccessMethod = responseClass.getMethod("transactionSuccess");
        } catch (Throwable t) {
            economy = null;
            plugin.getLogger().warning("未检测到可用经济服务（Vault），收费入口将被拒绝：" + t.getMessage());
        }
    }

    /**
     * 服务端使用插件热加载时，Vault 可能晚于 XrWarp 启用。管理命令 reload 会再次探测，
     * 但只会在当前没有经济服务时重试，避免把正常工作的 provider 换掉。
     */
    public void reload() {
        if (economy == null) setup();
    }

    public boolean hasEconomy() {
        return economy != null;
    }

    public double balance(Player player) {
        if (economy == null) return Double.MAX_VALUE;
        Double queried = queryBalance(player);
        return queried != null ? queried : 0;
    }

    /**
     * 查询余额，经济服务未启用、玩家为空或实现抛异常时返回 null，
     * 供崩溃恢复区分“余额读不到”和“余额确实为 0”，避免把未知状态误判为已退款。
     */
    public Double queryBalance(OfflinePlayer player) {
        if (economy == null || player == null) return null;
        AccountLock entry = acquireAccountLock(player);
        entry.lock.lock();
        try {
            Object res = getBalanceMethod.invoke(economy, player);
            if (!(res instanceof Number n)) return null;
            double value = n.doubleValue();
            return Double.isFinite(value) ? value : null;
        } catch (Throwable t) {
            return null;
        } finally {
            entry.lock.unlock();
            releaseAccountLock(entry);
        }
    }

    /** 退款；用于传送失败时把已扣的费用还回去。 */
    public boolean deposit(Player player, double amount) {
        return deposit((OfflinePlayer) player, amount);
    }

    /** 离线玩家退款（崩溃恢复时玩家尚未上线也能按 UUID 退回）。 */
    public boolean deposit(OfflinePlayer player, double amount) {
        return depositReceipt(player, amount, "").success();
    }

    /** 外部经济回执：成功标志 + 可核验交易凭据（提供者交易号或操作回执摘要）。 */
    public record Receipt(boolean success, String credential, boolean providerCredential) {
        public static Receipt failure() {
            return new Receipt(false, "", false);
        }
    }

    /** 退款并返回可持久化核验的回执。 */
    public Receipt depositReceipt(OfflinePlayer player, double amount, String operationId) {
        if (amount <= 0) return new Receipt(true, "zero:" + cleanToken(operationId), false);
        if (economy == null || depositMethod == null || player == null) return Receipt.failure();
        AccountLock entry = acquireAccountLock(player);
        entry.lock.lock();
        try {
            Object res = depositMethod.invoke(economy, player, amount);
            boolean ok = transactionSucceeded(res);
            if (!ok) return Receipt.failure();
            String providerId = extractTransactionId(res);
            String credential = providerId == null || providerId.isBlank()
                    ? receiptDigest("deposit", operationId, player, amount, res)
                    : providerId;
            return new Receipt(true, credential, providerId != null && !providerId.isBlank());
        } catch (Throwable t) {
            plugin.getLogger().warning("退款失败：" + t.getMessage());
            return Receipt.failure();
        } finally {
            entry.lock.unlock();
            releaseAccountLock(entry);
        }
    }

    /** 扣费结果：成功、提供者明确拒绝、结果未知（异常/响应不可读，可能已实际扣款）。 */
    public enum WithdrawOutcome {
        SUCCESS,
        REJECTED,
        UNKNOWN
    }

    /** 扣费；余额不足或扣费失败返回 false。费用为 0 时直接放行。 */
    public boolean withdraw(Player player, double amount) {
        return withdrawOutcome(player, amount) == WithdrawOutcome.SUCCESS;
    }

    /**
     * 扣费并区分“确定失败”与“结果未知”。
     *
     * <p>只有经济提供者明确返回 {@code transactionSuccess=false} 才是 REJECTED；
     * 反射调用抛异常、响应为 null 或无法读取 transactionSuccess 时返回 UNKNOWN。
     * 提供者可能在抛异常前已经实际扣款，调用方必须保留未决记录；只有通过提供者
     * 可选交易查询接口核验扣费结果后才能自动退款或终结，否则保留等待人工核验。</p>
     */
    public WithdrawOutcome withdrawOutcome(Player player, double amount) {
        WithdrawOutcome outcome = withdrawReceipt(player, amount, "").outcome();
        return outcome;
    }

    /** 扣费回执：成功时携带提供者交易号或基于操作令牌的回执摘要，供 WAL 崩溃恢复核验。 */
    public record WithdrawReceipt(WithdrawOutcome outcome, String credential,
                                  boolean providerCredential) {
        public Receipt receipt() {
            return outcome == WithdrawOutcome.SUCCESS
                    ? new Receipt(true, credential, providerCredential)
                    : Receipt.failure();
        }
    }

    public WithdrawReceipt withdrawReceipt(Player player, double amount, String operationId) {
        if (amount <= 0) {
            return new WithdrawReceipt(WithdrawOutcome.SUCCESS,
                    "zero:" + cleanToken(operationId), false);
        }
        if (economy == null) {
            if (!warned) {
                warned = true;
                plugin.getLogger().warning("缺少经济服务，收费入口已拒绝。");
            }
            // 预检之后提供者被卸载：无法证明没有发生扣款，按未知处理。
            return new WithdrawReceipt(WithdrawOutcome.UNKNOWN, "", false);
        }
        AccountLock entry = acquireAccountLock(player);
        entry.lock.lock();
        try {
            Object response;
            try {
                response = withdrawMethod.invoke(economy, player, amount);
            } catch (Throwable t) {
                plugin.getLogger().warning("扣费异常，扣费结果未知：" + t);
                return new WithdrawReceipt(WithdrawOutcome.UNKNOWN, "", false);
            }
            if (response == null) {
                plugin.getLogger().warning("扣费响应为空，扣费结果未知");
                return new WithdrawReceipt(WithdrawOutcome.UNKNOWN, "", false);
            }
            try {
                boolean ok = transactionSucceeded(response);
                if (!ok) return new WithdrawReceipt(WithdrawOutcome.REJECTED, "", false);
                String providerId = extractTransactionId(response);
                String credential = providerId == null || providerId.isBlank()
                        ? receiptDigest("withdraw", operationId, player, amount, response)
                        : providerId;
                return new WithdrawReceipt(WithdrawOutcome.SUCCESS, credential,
                        providerId != null && !providerId.isBlank());
            } catch (Throwable t) {
                plugin.getLogger().warning("扣费响应无法解析，扣费结果未知：" + t);
                return new WithdrawReceipt(WithdrawOutcome.UNKNOWN, "", false);
            }
        } finally {
            entry.lock.unlock();
            releaseAccountLock(entry);
        }
    }

    /** 提供者交易查询结果：只有明确 CHARGED 才允许自动退款，明确 NOT_CHARGED 才允许标失败。 */
    public enum WithdrawalVerification {
        CHARGED,
        NOT_CHARGED,
        UNKNOWN
    }

    /** Boolean 返回值语义声明；未声明（默认）时 Boolean 一律按 UNKNOWN 处理。 */
    public enum BooleanMeaning {
        UNKNOWN,
        CHARGED
    }

    /** 交易核验的完整留痕结果：原始返回值、提供者标识与调用时间。 */
    public record WithdrawalCheck(WithdrawalVerification verification, String rawValue,
                                  String provider, long checkedAt) {
    }

    /**
     * 兼容旧调用方：只设置启用开关，Boolean 语义保持默认 UNKNOWN（未声明时一律 UNKNOWN）。
     */
    public void configureWithdrawalQuery(boolean enabled) {
        configureWithdrawalQuery(enabled, BooleanMeaning.UNKNOWN);
    }

    /** 显式应用交易核验 SPI 开关与 Boolean 返回值语义声明。 */
    public void configureWithdrawalQuery(boolean enabled, BooleanMeaning booleanMeaning) {
        this.withdrawalQueryEnabled = enabled;
        this.withdrawalBooleanMeaning = booleanMeaning == null ? BooleanMeaning.UNKNOWN : booleanMeaning;
    }

    public boolean withdrawalQueryEnabled() {
        return withdrawalQueryEnabled;
    }

    public BooleanMeaning withdrawalQueryBooleanMeaning() {
        return withdrawalBooleanMeaning;
    }

    /**
     * 通过显式可选 SPI（{@link WithdrawalQuery}）核验冻结凭据是否已扣款。
     *
     * <p>不做方法名反射探测：只有配置显式启用且当前经济提供者实现 {@link WithdrawalQuery}
     * 时才会调用。返回值严格解析，Boolean 必须在配置中显式声明为 charged 才解释为
     * true=CHARGED / false=NOT_CHARGED；未声明时一律 UNKNOWN。任何非预期类型或未知文本
     * 均返回 UNKNOWN，调用方必须保留未决记录等待人工核验，绝不凭余额推断。</p>
     */
    public WithdrawalVerification verifyWithdrawal(OfflinePlayer player, String token) {
        return verifyWithdrawalDetailed(player, token).verification();
    }

    /**
     * 与 {@link #verifyWithdrawal(OfflinePlayer, String)} 相同，但同时返回可写入 WAL 的
     * 原始返回值、提供者标识与调用时间，供自动终结前留痕和人工覆盖核验。
     */
    public WithdrawalCheck verifyWithdrawalDetailed(OfflinePlayer player, String token) {
        Object current = economy;
        String provider = current == null ? "none" : current.getClass().getName();
        long now = System.currentTimeMillis();
        if (!withdrawalQueryEnabled) {
            return new WithdrawalCheck(WithdrawalVerification.UNKNOWN, "", provider, now);
        }
        if (!(current instanceof WithdrawalQuery query)) {
            return new WithdrawalCheck(WithdrawalVerification.UNKNOWN, "", provider, now);
        }
        provider = providerIdentity(current);
        String finalProvider = provider;
        if (player == null || token == null || token.isBlank()) {
            return new WithdrawalCheck(WithdrawalVerification.UNKNOWN, "", provider, now);
        }
        AccountLock entry = acquireAccountLock(player);
        entry.lock.lock();
        try {
            if (economy == null) {
                return new WithdrawalCheck(WithdrawalVerification.UNKNOWN, "", finalProvider,
                        System.currentTimeMillis());
            }
            Object raw;
            try {
                raw = query.queryWithdrawal(token);
            } catch (Throwable t) {
                plugin.getLogger().warning("经济提供者交易查询失败，扣费结果保留未决：" + t.getMessage());
                return new WithdrawalCheck(WithdrawalVerification.UNKNOWN,
                        "exception:" + t.getClass().getName() + ":" + cleanToken(t.getMessage()),
                        finalProvider, System.currentTimeMillis());
            }
            long checkedAt = System.currentTimeMillis();
            WithdrawalVerification verification =
                    parseWithdrawalVerification(raw, withdrawalBooleanMeaning);
            return new WithdrawalCheck(verification, describeRawValue(raw), finalProvider, checkedAt);
        } finally {
            entry.lock.unlock();
            releaseAccountLock(entry);
        }
    }

    private static String providerIdentity(Object current) {
        if (current == null) return "none";
        String className = current.getClass().getName();
        try {
            Method method = current.getClass().getMethod("getName");
            Object name = method.invoke(current);
            if (name != null) {
                String text = cleanToken(String.valueOf(name)).trim();
                if (!text.isBlank()) {
                    if (text.length() > 80) text = text.substring(0, 80);
                    return text + " (" + className + ")";
                }
            }
        } catch (Throwable suppressedError) {
            CatchLog.suppressed("EconomyBridge", "读取提供者名称", suppressedError);
        }
        return className;
    }

    private static String describeRawValue(Object raw) {
        if (raw == null) return "null";
        String text;
        try {
            text = String.valueOf(raw);
        } catch (Throwable t) {
            text = "<toString-failed:" + t.getClass().getName() + ">";
        }
        String clean = cleanToken(text);
        if (clean.length() > 200) clean = clean.substring(0, 200);
        return raw.getClass().getName() + ":" + clean;
    }

    /**
     * 严格枚举解析（默认 Boolean 语义未声明）：只接受
     * {@link WithdrawalVerification}、声明为 charged 时的 Boolean，以及与白名单
     * CHARGED / NOT_CHARGED / UNKNOWN 完全相等（大小写无关）的字符串。
     * 未声明 Boolean 语义时 Boolean 一律 UNKNOWN；不做子串匹配、不猜测任意对象语义。
     */
    static WithdrawalVerification parseWithdrawalVerification(Object raw) {
        return parseWithdrawalVerification(raw, BooleanMeaning.UNKNOWN);
    }

    static WithdrawalVerification parseWithdrawalVerification(Object raw, BooleanMeaning booleanMeaning) {
        if (raw instanceof WithdrawalVerification verification) return verification;
        if (raw instanceof Boolean value) {
            if (booleanMeaning != BooleanMeaning.CHARGED) return WithdrawalVerification.UNKNOWN;
            return value ? WithdrawalVerification.CHARGED : WithdrawalVerification.NOT_CHARGED;
        }
        if (!(raw instanceof String value)) return WithdrawalVerification.UNKNOWN;
        if ("CHARGED".equalsIgnoreCase(value)) return WithdrawalVerification.CHARGED;
        if ("NOT_CHARGED".equalsIgnoreCase(value)) return WithdrawalVerification.NOT_CHARGED;
        return WithdrawalVerification.UNKNOWN;
    }

    /** 读取提供者返回的交易号（Vault 标准无此字段，支持扩展实现的可选方法）。 */
    private String extractTransactionId(Object response) {
        if (response == null) return null;
        try {
            if (response.getClass() != transactionResponseClass) {
                transactionResponseClass = response.getClass();
                transactionIdMethod = null;
                responseBalanceMethod = null;
            }
            if (transactionIdMethod == null) {
                for (String name : new String[]{"getTransactionId", "getTransactionID", "getReceiptId"}) {
                    try {
                        transactionIdMethod = response.getClass().getMethod(name);
                        break;
                    } catch (NoSuchMethodException ignored) {
                        // 尝试下一个可选方法名
                    }
                }
            }
            if (transactionIdMethod != null) {
                Object value = transactionIdMethod.invoke(response);
                if (value != null && !value.toString().isBlank()) return value.toString();
            }
            if (responseBalanceMethod == null) {
                try {
                    responseBalanceMethod = response.getClass().getMethod("balance");
                } catch (NoSuchMethodException ignored) {
                    responseBalanceMethod = null;
                }
            }
            if (responseBalanceMethod != null) {
                Object value = responseBalanceMethod.invoke(response);
                if (value instanceof Number n) return "balance:" + n.doubleValue();
            }
        } catch (Throwable suppressedError) {
            CatchLog.suppressed("EconomyBridge", "可选回执字段读取", suppressedError);
            // 可选回执字段不可读时回退到操作令牌摘要
        }
        return null;
    }

    private static String receiptDigest(String kind, String operationId, OfflinePlayer player,
                                        double amount, Object response) {
        String base = kind + "|" + cleanToken(operationId) + "|"
                + (player == null || player.getUniqueId() == null ? "" : player.getUniqueId()) + "|"
                + Double.toString(amount) + "|" + response.getClass().getName();
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return kind + ":" + HexFormat.of().formatHex(
                    digest.digest(base.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            return kind + ":" + Integer.toHexString(base.hashCode());
        }
    }

    private static String cleanToken(String value) {
        if (value == null) return "";
        return value.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ');
    }

    /** 统一读取 Vault EconomyResponse.transactionSuccess()，缺失时回退到响应对象的动态类。 */
    private boolean transactionSucceeded(Object response) throws ReflectiveOperationException {
        if (response == null) return false;
        Method method = transactionSuccessMethod;
        if (method == null) {
            method = response.getClass().getMethod("transactionSuccess");
            transactionSuccessMethod = method;
        }
        return Boolean.TRUE.equals(method.invoke(response));
    }
}
