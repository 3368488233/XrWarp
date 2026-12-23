package vaultmatrix;

import com.xrwarp.economy.EconomyBridge;
import com.xrwarp.economy.WithdrawalQuery;
import net.milkbowl.vault.economy.AbstractEconomy;
import net.milkbowl.vault.economy.Economy;
import net.milkbowl.vault.economy.EconomyResponse;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.plugin.ServicePriority;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * 真实服务端矩阵用第三方 Vault 经济提供者：
 * 1. 由独立 PluginClassLoader 加载，plugin.yml depend [Vault, XrWarp]，直接实现 XrWarp 的
 *    WithdrawalQuery SPI（用于验证公共依赖坐标与类加载器可达性）；
 * 2. 余额与行为模式落盘到插件数据目录，重启后恢复；支持正常扣费、扣费后抛异常（响应未知）、
 *    扣费前抛异常、拒绝扣费，以及 query.txt 控制的 SPI 返回值（true/false/charged/not_charged/
 *    string_CHARGED/bad/unknown）；
 * 3. 所有事件追加写 events.log，供矩阵脚本断言。
 */
public final class VaultMatrixProviderPlugin extends JavaPlugin {
    private Path dataDir;
    private MatrixEconomy economy;

    @Override
    public void onEnable() {
        dataDir = getDataFolder().toPath();
        try {
            Files.createDirectories(dataDir);
            ensure("balance.txt", "1000.0");
            ensure("mode.txt", "normal");
            ensure("query.txt", "unknown");
        } catch (IOException e) {
            getLogger().severe("VaultMatrixProvider 初始化状态文件失败：" + e);
        }
        economy = new MatrixEconomy();
        getServer().getServicesManager().register(Economy.class, economy, this, ServicePriority.Normal);
        logLine("ENABLED provider=" + economy.getClass().getName()
                + " spi=" + (economy instanceof WithdrawalQuery)
                + " balance=" + economy.getBalance("ClaimBot"));
    }

    private void ensure(String name, String value) throws IOException {
        Path p = dataDir.resolve(name);
        if (!Files.exists(p)) Files.writeString(p, value + System.lineSeparator(), StandardCharsets.UTF_8);
    }

    private String readState(String name, String fallback) {
        try {
            Path p = dataDir.resolve(name);
            if (!Files.exists(p)) return fallback;
            String value = Files.readString(p, StandardCharsets.UTF_8).trim();
            return value.isEmpty() ? fallback : value;
        } catch (IOException e) {
            return fallback;
        }
    }

    private void writeState(String name, String value) {
        try {
            Files.writeString(dataDir.resolve(name), value + System.lineSeparator(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            getLogger().warning("写状态文件失败 " + name + "：" + e.getMessage());
        }
    }

    synchronized void logLine(String line) {
        getLogger().info("[VaultMatrixProvider] " + line);
        try {
            Files.writeString(dataDir.resolve("events.log"), line + System.lineSeparator(),
                    StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException ignored) {
            // 日志失败不影响经济语义
        }
    }

    synchronized double readBalance() {
        try {
            return Double.parseDouble(readState("balance.txt", "1000.0"));
        } catch (NumberFormatException e) {
            return 0.0;
        }
    }

    synchronized void writeBalance(double value) {
        writeState("balance.txt", Double.toString(value));
    }

    final class MatrixEconomy extends AbstractEconomy implements WithdrawalQuery {
        @Override
        public boolean isEnabled() {
            return true;
        }

        @Override
        public String getName() {
            return "VaultMatrixProvider";
        }

        @Override
        public boolean hasBankSupport() {
            return false;
        }

        @Override
        public int fractionalDigits() {
            return 2;
        }

        @Override
        public String format(double amount) {
            return String.format(Locale.ROOT, "%.2f", amount);
        }

        @Override
        public String currencyNamePlural() {
            return "Coins";
        }

        @Override
        public String currencyNameSingular() {
            return "Coin";
        }

        @Override
        public boolean hasAccount(String playerName) {
            return true;
        }

        @Override
        public boolean hasAccount(String playerName, String worldName) {
            return true;
        }

        @Override
        public double getBalance(String playerName) {
            double balance = readBalance();
            logLine("BALANCE player=" + playerName + " balance=" + balance);
            return balance;
        }

        @Override
        public double getBalance(String playerName, String worldName) {
            return getBalance(playerName);
        }

        @Override
        public boolean has(String playerName, double amount) {
            return readBalance() >= amount;
        }

        @Override
        public boolean has(String playerName, String worldName, double amount) {
            return has(playerName, amount);
        }

        @Override
        public EconomyResponse withdrawPlayer(String playerName, double amount) {
            synchronized (VaultMatrixProviderPlugin.this) {
                String mode = readState("mode.txt", "normal");
                double before = readBalance();
                logLine("WITHDRAW_REQUEST player=" + playerName + " amount=" + amount
                        + " mode=" + mode + " balanceBefore=" + before);
                if (!Double.isFinite(amount) || amount < 0) {
                    logLine("WITHDRAW_FAIL invalid_amount=" + amount);
                    return new EconomyResponse(0, before, EconomyResponse.ResponseType.FAILURE, "invalid amount");
                }
                if (before + 1e-9 < amount) {
                    logLine("WITHDRAW_REJECT insufficient balance=" + before + " amount=" + amount);
                    return new EconomyResponse(0, before, EconomyResponse.ResponseType.FAILURE, "余额不足");
                }
                if ("throw_nocharge".equals(mode)) {
                    logLine("WITHDRAW_THROW_NOCHARGE balance=" + before);
                    throw new IllegalStateException("VaultMatrixProvider 模拟扣款前异常");
                }
                if ("return_null".equals(mode)) {
                    logLine("WITHDRAW_RETURN_NULL balance=" + before);
                    return null;
                }
                double after = before - amount;
                writeBalance(after);
                if ("throw_charge".equals(mode)) {
                    logLine("WITHDRAW_THROW_CHARGED balance=" + after);
                    throw new IllegalStateException("VaultMatrixProvider 模拟扣款后异常");
                }
                logLine("WITHDRAW_OK amount=" + amount + " balance=" + after);
                return new EconomyResponse(amount, after, EconomyResponse.ResponseType.SUCCESS, null);
            }
        }

        @Override
        public EconomyResponse withdrawPlayer(String playerName, String worldName, double amount) {
            return withdrawPlayer(playerName, amount);
        }

        @Override
        public EconomyResponse depositPlayer(String playerName, double amount) {
            synchronized (VaultMatrixProviderPlugin.this) {
                double before = readBalance();
                if (!Double.isFinite(amount) || amount < 0) {
                    logLine("DEPOSIT_FAIL invalid_amount=" + amount);
                    return new EconomyResponse(0, before, EconomyResponse.ResponseType.FAILURE, "invalid amount");
                }
                double after = before + amount;
                writeBalance(after);
                logLine("DEPOSIT_OK player=" + playerName + " amount=" + amount + " balance=" + after);
                return new EconomyResponse(amount, after, EconomyResponse.ResponseType.SUCCESS, null);
            }
        }

        @Override
        public EconomyResponse depositPlayer(String playerName, String worldName, double amount) {
            return depositPlayer(playerName, amount);
        }

        @Override
        public EconomyResponse createBank(String name, String player) {
            return notImplemented();
        }

        @Override
        public EconomyResponse deleteBank(String name) {
            return notImplemented();
        }

        @Override
        public EconomyResponse bankBalance(String name) {
            return notImplemented();
        }

        @Override
        public EconomyResponse bankHas(String name, double amount) {
            return notImplemented();
        }

        @Override
        public EconomyResponse bankWithdraw(String name, double amount) {
            return notImplemented();
        }

        @Override
        public EconomyResponse bankDeposit(String name, double amount) {
            return notImplemented();
        }

        @Override
        public EconomyResponse isBankOwner(String name, String playerName) {
            return notImplemented();
        }

        @Override
        public EconomyResponse isBankMember(String name, String playerName) {
            return notImplemented();
        }

        @Override
        public List<String> getBanks() {
            return Collections.emptyList();
        }

        @Override
        public boolean createPlayerAccount(String playerName) {
            return true;
        }

        @Override
        public boolean createPlayerAccount(String playerName, String worldName) {
            return true;
        }

        private EconomyResponse notImplemented() {
            return new EconomyResponse(0, readBalance(), EconomyResponse.ResponseType.NOT_IMPLEMENTED,
                    "VaultMatrixProvider 不实现银行功能");
        }

        @Override
        public Object queryWithdrawal(String credential) {
            String mode = readState("query.txt", "unknown").trim();
            Object result;
            switch (mode) {
                case "true" -> result = Boolean.TRUE;
                case "false" -> result = Boolean.FALSE;
                case "charged" -> result = EconomyBridge.WithdrawalVerification.CHARGED;
                case "not_charged" -> result = EconomyBridge.WithdrawalVerification.NOT_CHARGED;
                case "string_CHARGED" -> result = "CHARGED";
                case "bad" -> result = "CHARGED_MAYBE";
                default -> result = null;
            }
            logLine("QUERY credential=" + credential + " mode=" + mode
                    + " result=" + (result == null ? "null" : result.getClass().getName() + ":" + result));
            return result;
        }
    }
}
