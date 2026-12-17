package net.milkbowl.vault.economy;

import org.bukkit.OfflinePlayer;

/** 单测用最小 Vault Economy 契约，只覆盖 EconomyBridge 反射用到的三个方法。 */
public interface Economy {
    double getBalance(OfflinePlayer player);

    EconomyResponse withdrawPlayer(OfflinePlayer player, double amount);

    EconomyResponse depositPlayer(OfflinePlayer player, double amount);
}
