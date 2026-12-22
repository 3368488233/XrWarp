package com.xrwarp.economy;

import com.xrwarp.testutil.Fakes;
import com.xrwarp.testutil.TestSupport;
import net.milkbowl.vault.economy.Economy;
import net.milkbowl.vault.economy.EconomyResponse;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.Server;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.RegisteredServiceProvider;
import org.bukkit.plugin.ServicePriority;
import org.bukkit.plugin.ServicesManager;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 经济桥真实反射路径：Vault 成功、失败响应、异常隔离、无 Vault 降级。 */
public final class EconomyBridgeTest {

    @BeforeAll
    static void bootstrap() {
        com.xrwarp.testutil.BukkitBootstrap.install();
    }

    @Test
    void vaultProviderBalanceWithdrawDepositAndFailureResponses() {
        FakeEconomy fake = new FakeEconomy();
        Plugin vault = Fakes.fakePlugin("Vault", true);
        Map<String, Plugin> plugins = Map.of("Vault", vault);
        ServicesManager services = servicesManager(vault, fake.proxy());
        Runnable restore = Fakes.installServer(new HashMap<>(), new HashMap<>(), plugins, services);
        try {
            Plugin plugin = Fakes.plugin(Fakes.tempFolder(), TestSupport.defaultYaml());
            EconomyBridge bridge = new EconomyBridge(plugin);
            assertTrue(bridge.hasEconomy());
            Fakes.FakePlayer player = new Fakes.FakePlayer(UUID.randomUUID(), "Eco",
                    Fakes.world("world").proxy(), 0, 64, 0, 0, 0);

            assertEquals(50.0, bridge.balance(player.proxy()), 1e-9);
            assertTrue(bridge.withdraw(player.proxy(), 20));
            assertEquals(30.0, fake.balance, 1e-9);
            assertFalse(bridge.withdraw(player.proxy(), 100), "余额不足必须失败");
            assertEquals(30.0, fake.balance, 1e-9);
            assertTrue(bridge.deposit(player.proxy(), 5));
            assertEquals(35.0, fake.balance, 1e-9);
            assertTrue(bridge.withdraw(player.proxy(), 0));
            assertTrue(bridge.deposit(player.proxy(), -1));
            assertEquals(35.0, fake.balance, 1e-9);

            // 服务返回 transactionSuccess=false 时不能误判成功。
            fake.withdrawSuccess = false;
            fake.depositSuccess = false;
            assertFalse(bridge.withdraw(player.proxy(), 1));
            assertFalse(bridge.deposit(player.proxy(), 1));
            fake.withdrawSuccess = true;
            fake.depositSuccess = true;

            // 经济实现抛异常必须被隔离，不能把异常带进命令线程。
            fake.throwOnBalance = true;
            assertEquals(0.0, bridge.balance(player.proxy()), 1e-9);
            fake.throwOnWithdraw = true;
            assertFalse(bridge.withdraw(player.proxy(), 1));
            fake.throwOnDeposit = true;
            assertFalse(bridge.deposit(player.proxy(), 1));

            // 响应为 null 也必须按失败处理。
            fake.nullResponse = true;
            assertFalse(bridge.withdraw(player.proxy(), 1));
            assertFalse(bridge.deposit(player.proxy(), 1));

            // reload 在已拿到 provider 时不应换掉现有 economy。
            bridge.reload();
            assertTrue(bridge.hasEconomy());
        } finally {
            restore.run();
        }
    }

    @Test
    void missingVaultAndMissingRegistrationDegradeSafely() {
        Map<String, Plugin> plugins = Map.of("Vault", Fakes.fakePlugin("Vault", true));
        Runnable restore = Fakes.installServer(new HashMap<>(), new HashMap<>(), plugins,
                servicesManager(vaultPlugin(), null));
        try {
            Plugin plugin = Fakes.plugin(Fakes.tempFolder(), TestSupport.defaultYaml());
            EconomyBridge bridge = new EconomyBridge(plugin);
            assertFalse(bridge.hasEconomy(), "Vault 在但未注册 Economy 服务应视为不可用");
            Fakes.FakePlayer player = new Fakes.FakePlayer(UUID.randomUUID(), "NoEco",
                    Fakes.world("world").proxy(), 0, 64, 0, 0, 0);
            assertEquals(Double.MAX_VALUE, bridge.balance(player.proxy()), 1e-9);
            assertFalse(bridge.withdraw(player.proxy(), 1));
            assertFalse(bridge.withdraw(player.proxy(), 1), "重复调用只警告一次且仍拒绝");
            assertTrue(bridge.withdraw(player.proxy(), 0), "0 元不依赖经济服务");
            assertFalse(bridge.deposit(player.proxy(), 1));
            assertTrue(bridge.deposit(player.proxy(), 0));
            bridge.reload();
            assertFalse(bridge.hasEconomy());
        } finally {
            restore.run();
        }

        Runnable restore2 = Fakes.installServer(new HashMap<>(), new HashMap<>());
        try {
            Plugin plugin = Fakes.plugin(Fakes.tempFolder(), TestSupport.defaultYaml());
            EconomyBridge bridge = new EconomyBridge(plugin);
            assertFalse(bridge.hasEconomy());
        } finally {
            restore2.run();
        }
    }

    @Test
    void registrationProviderMissingAndSetupExceptionAreIsolated() {
        Plugin vault = vaultPlugin();
        // getRegistration 返回 null 触发 setup 提前返回；另一组让 ServicesManager 直接抛异常。
        Runnable restore = Fakes.installServer(new HashMap<>(), new HashMap<>(),
                Map.of("Vault", vault), servicesManager(vault, null));
        try {
            EconomyBridge bridge = new EconomyBridge(Fakes.plugin(Fakes.tempFolder(),
                    TestSupport.defaultYaml()));
            assertFalse(bridge.hasEconomy());
        } finally {
            restore.run();
        }
        ServicesManager broken = (ServicesManager) Proxy.newProxyInstance(
                ServicesManager.class.getClassLoader(), new Class<?>[]{ServicesManager.class},
                (p, method, args) -> {
                    throw new IllegalStateException("services unavailable");
                });
        Runnable restoreBroken = Fakes.installServer(new HashMap<>(), new HashMap<>(),
                Map.of("Vault", vault), broken);
        try {
            EconomyBridge bridge = new EconomyBridge(Fakes.plugin(Fakes.tempFolder(),
                    TestSupport.defaultYaml()));
            assertFalse(bridge.hasEconomy());
        } finally {
            restoreBroken.run();
        }
    }

    private static Plugin vaultPlugin() {
        return (Plugin) Proxy.newProxyInstance(Plugin.class.getClassLoader(),
                new Class<?>[]{Plugin.class}, (p, method, args) -> switch (method.getName()) {
                    case "getName" -> "Vault";
                    case "isEnabled" -> true;
                    default -> Fakes.defaultValue(method.getReturnType());
                });
    }

    private static ServicesManager servicesManager(Plugin vault, Economy economy) {
        RegisteredServiceProvider<Economy> registration = economy == null ? null
                : new RegisteredServiceProvider<>(Economy.class, economy,
                ServicePriority.Normal, vault);
        return (ServicesManager) Proxy.newProxyInstance(ServicesManager.class.getClassLoader(),
                new Class<?>[]{ServicesManager.class}, (p, method, args) -> switch (method.getName()) {
                    case "getRegistration" -> registration;
                    case "getProvider" -> economy;
                    case "toString" -> "FakeServicesManager";
                    case "hashCode" -> System.identityHashCode(p);
                    case "equals" -> p == args[0];
                    default -> Fakes.defaultValue(method.getReturnType());
                });
    }

    @Test
    void receiptCredentialsCoverProviderIdsBalanceFallbackAndUnknownOutcomes() throws Exception {
        Plugin vault = Fakes.fakePlugin("Vault", true);
        Runnable restore = Fakes.installServer(new HashMap<>(), new HashMap<>(),
                Map.of("Vault", vault), servicesManager(vault, null));
        try {
            Plugin plugin = Fakes.plugin(Fakes.tempFolder(), TestSupport.defaultYaml());
            EconomyBridge bridge = new EconomyBridge(plugin);
            Fakes.FakePlayer player = new Fakes.FakePlayer(UUID.randomUUID(), "Receipt",
                    Fakes.world("world").proxy(), 0, 64, 0, 0, 0);
            ReceiptProvider raw = new ReceiptProvider();
            setField(bridge, "economy", raw);
            setField(bridge, "getBalanceMethod", ReceiptProvider.class.getMethod("getBalance", OfflinePlayer.class));
            setField(bridge, "withdrawMethod", ReceiptProvider.class.getMethod("withdrawPlayer", OfflinePlayer.class, double.class));
            setField(bridge, "depositMethod", ReceiptProvider.class.getMethod("depositPlayer", OfflinePlayer.class, double.class));
            setField(bridge, "transactionSuccessMethod", Receipt.class.getMethod("transactionSuccess"));

            assertEquals(50.0, bridge.queryBalance(player.proxy()), 1e-9);
            EconomyBridge.WithdrawReceipt tx = bridge.withdrawReceipt(player.proxy(), 10, "op-1");
            assertEquals(EconomyBridge.WithdrawOutcome.SUCCESS, tx.outcome());
            assertTrue(tx.providerCredential());
            assertEquals("tx-123", tx.credential());
            assertTrue(tx.receipt().success());

            raw.response = new PlainResponse(true);
            EconomyBridge.WithdrawReceipt digest = bridge.withdrawReceipt(player.proxy(), 5, "op-2");
            assertEquals(EconomyBridge.WithdrawOutcome.SUCCESS, digest.outcome());
            assertFalse(digest.providerCredential());
            assertTrue(digest.credential().startsWith("withdraw:"));

            raw.response = new TxResponse("dep-tx");
            EconomyBridge.Receipt dep = bridge.depositReceipt(player.proxy(), 5, "op-3");
            assertTrue(dep.success());
            assertTrue(dep.providerCredential());
            assertEquals("dep-tx", dep.credential());
            raw.response = new PlainResponse(true);
            EconomyBridge.Receipt depDigest = bridge.depositReceipt(player.proxy(), 3, "op-4");
            assertTrue(depDigest.success());
            assertFalse(depDigest.providerCredential());
            assertTrue(depDigest.credential().startsWith("deposit:"));

            EconomyBridge.WithdrawReceipt zero = bridge.withdrawReceipt(player.proxy(), 0, "op\t5");
            assertEquals(EconomyBridge.WithdrawOutcome.SUCCESS, zero.outcome());
            assertTrue(zero.credential().startsWith("zero:"));
            assertTrue(bridge.depositReceipt(player.proxy(), 0, "op-6").success());

            raw.response = new BalanceOnlyResponse(9.5);
            EconomyBridge.WithdrawReceipt balanceCred = bridge.withdrawReceipt(player.proxy(), 1, "op-7");
            assertTrue(balanceCred.providerCredential());
            assertEquals("balance:9.5", balanceCred.credential());

            raw.response = new ThrowingResponse();
            assertEquals(EconomyBridge.WithdrawOutcome.UNKNOWN,
                    bridge.withdrawReceipt(player.proxy(), 1, "op-8").outcome());
            assertFalse(bridge.depositReceipt(player.proxy(), 1, "op-9").success());

            raw.response = new TxThrowResponse();
            EconomyBridge.WithdrawReceipt extractFallback = bridge.withdrawReceipt(player.proxy(), 1, "op-10");
            assertEquals(EconomyBridge.WithdrawOutcome.SUCCESS, extractFallback.outcome());
            assertFalse(extractFallback.providerCredential());
            assertTrue(extractFallback.credential().startsWith("withdraw:"));

            raw.response = new PlainResponse(false);
            assertEquals(EconomyBridge.WithdrawOutcome.REJECTED,
                    bridge.withdrawReceipt(player.proxy(), 1, "op-11").outcome());

            raw.throwWithdraw = true;
            assertEquals(EconomyBridge.WithdrawOutcome.UNKNOWN,
                    bridge.withdrawReceipt(player.proxy(), 1, "op-12").outcome());
            raw.throwWithdraw = false;

            raw.response = null;
            assertEquals(EconomyBridge.WithdrawOutcome.UNKNOWN,
                    bridge.withdrawReceipt(player.proxy(), 1, "op-13").outcome());
            assertFalse(bridge.depositReceipt(player.proxy(), 1, "op-14").success());

            raw.balanceMode = "throw";
            assertEquals(null, bridge.queryBalance(player.proxy()));
            raw.balanceMode = "nan";
            assertEquals(null, bridge.queryBalance(player.proxy()));
            raw.balanceMode = "string";
            assertEquals(null, bridge.queryBalance(player.proxy()));
            raw.balanceMode = "ok";
            assertEquals(null, bridge.queryBalance(null));
            raw.throwDeposit = true;
            assertFalse(bridge.depositReceipt(player.proxy(), 1, "op-15").success());
            raw.throwDeposit = false;

            // 无经济服务时扣费按 UNKNOWN 保留未决，不能当作未扣款。
            setField(bridge, "economy", null);
            assertEquals(EconomyBridge.WithdrawOutcome.UNKNOWN,
                    bridge.withdrawReceipt(player.proxy(), 1, "op-16").outcome());
            assertFalse(bridge.depositReceipt(player.proxy(), 1, "op-17").success());
        } finally {
            restore.run();
        }
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        java.lang.reflect.Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    public interface Receipt {
        boolean transactionSuccess();
    }

    public static final class PlainResponse implements Receipt {
        private final boolean success;
        PlainResponse(boolean success) { this.success = success; }
        @Override public boolean transactionSuccess() { return success; }
    }

    public static final class TxResponse implements Receipt {
        private final String tx;
        TxResponse(String tx) { this.tx = tx; }
        @Override public boolean transactionSuccess() { return true; }
        public String getTransactionId() { return tx; }
    }

    public static final class BalanceOnlyResponse implements Receipt {
        private final Number balance;
        BalanceOnlyResponse(Number balance) { this.balance = balance; }
        @Override public boolean transactionSuccess() { return true; }
        public Number balance() { return balance; }
    }

    public static final class ThrowingResponse implements Receipt {
        @Override public boolean transactionSuccess() { throw new IllegalStateException("parse"); }
    }

    public static final class TxThrowResponse implements Receipt {
        @Override public boolean transactionSuccess() { return true; }
        public String getTransactionId() { throw new IllegalStateException("tx"); }
    }

    public static final class ReceiptProvider {
        String balanceMode = "ok";
        boolean throwWithdraw;
        boolean throwDeposit;
        Receipt response = new TxResponse("tx-123");
        public Object getBalance(OfflinePlayer player) {
            return switch (balanceMode) {
                case "throw" -> throw new IllegalStateException("balance");
                case "nan" -> Double.NaN;
                case "string" -> "oops";
                default -> 50.0;
            };
        }
        public Object withdrawPlayer(OfflinePlayer player, double amount) {
            if (throwWithdraw) throw new IllegalStateException("withdraw");
            return response;
        }
        public Object depositPlayer(OfflinePlayer player, double amount) {
            if (throwDeposit) throw new IllegalStateException("deposit");
            return response;
        }
    }

    private static final class FakeEconomy {
        double balance = 50.0;
        boolean withdrawSuccess = true;
        boolean depositSuccess = true;
        boolean throwOnBalance;
        boolean throwOnWithdraw;
        boolean throwOnDeposit;
        boolean nullResponse;
        final AtomicInteger calls = new AtomicInteger();

        Economy proxy() {
            return (Economy) Proxy.newProxyInstance(Economy.class.getClassLoader(),
                    new Class<?>[]{Economy.class}, (p, method, args) -> switch (method.getName()) {
                        case "getBalance" -> {
                            if (throwOnBalance) throw new IllegalStateException("balance exploded");
                            yield balance;
                        }
                        case "withdrawPlayer" -> {
                            calls.incrementAndGet();
                            if (throwOnWithdraw) throw new IllegalStateException("withdraw exploded");
                            double amount = (double) args[1];
                            if (nullResponse) yield null;
                            boolean ok = withdrawSuccess && balance >= amount;
                            if (ok) balance -= amount;
                            yield new EconomyResponse(ok);
                        }
                        case "depositPlayer" -> {
                            calls.incrementAndGet();
                            if (throwOnDeposit) throw new IllegalStateException("deposit exploded");
                            double amount = (double) args[1];
                            if (nullResponse) yield null;
                            if (depositSuccess) balance += amount;
                            yield new EconomyResponse(depositSuccess);
                        }
                        case "toString" -> "FakeEconomy";
                        case "hashCode" -> System.identityHashCode(p);
                        case "equals" -> p == args[0];
                        default -> Fakes.defaultValue(method.getReturnType());
                    });
        }
    }
}