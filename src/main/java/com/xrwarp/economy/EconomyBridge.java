package com.xrwarp.economy;

import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.RegisteredServiceProvider;

import java.lang.reflect.Method;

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
    private boolean warned;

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
        try {
            Object res = getBalanceMethod.invoke(economy, player);
            if (!(res instanceof Number n)) return null;
            double value = n.doubleValue();
            return Double.isFinite(value) ? value : null;
        } catch (Throwable t) {
            return null;
        }
    }

    /** 退款；用于传送失败时把已扣的费用还回去。 */
    public boolean deposit(Player player, double amount) {
        return deposit((OfflinePlayer) player, amount);
    }

    /** 离线玩家退款（崩溃恢复时玩家尚未上线也能按 UUID 退回）。 */
    public boolean deposit(OfflinePlayer player, double amount) {
        if (amount <= 0) return true;
        if (economy == null || depositMethod == null || player == null) return false;
        try {
            Object res = depositMethod.invoke(economy, player, amount);
            return transactionSucceeded(res);
        } catch (Throwable t) {
            plugin.getLogger().warning("退款失败：" + t.getMessage());
            return false;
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
     * 提供者可能在抛异常前已经实际扣款，调用方必须把 UNKNOWN 当作未决状态保留，
     * 交给持久化日志按余额核对，不能直接判定失败。</p>
     */
    public WithdrawOutcome withdrawOutcome(Player player, double amount) {
        if (amount <= 0) return WithdrawOutcome.SUCCESS;
        if (economy == null) {
            if (!warned) {
                warned = true;
                plugin.getLogger().warning("缺少经济服务，收费入口已拒绝。");
            }
            // 预检之后提供者被卸载：无法证明没有发生扣款，按未知处理。
            return WithdrawOutcome.UNKNOWN;
        }
        Object response;
        try {
            response = withdrawMethod.invoke(economy, player, amount);
        } catch (Throwable t) {
            plugin.getLogger().warning("扣费异常，扣费结果未知：" + t);
            return WithdrawOutcome.UNKNOWN;
        }
        if (response == null) {
            plugin.getLogger().warning("扣费响应为空，扣费结果未知");
            return WithdrawOutcome.UNKNOWN;
        }
        try {
            return transactionSucceeded(response)
                    ? WithdrawOutcome.SUCCESS : WithdrawOutcome.REJECTED;
        } catch (Throwable t) {
            plugin.getLogger().warning("扣费响应无法解析，扣费结果未知：" + t);
            return WithdrawOutcome.UNKNOWN;
        }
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
