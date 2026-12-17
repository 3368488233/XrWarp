package net.milkbowl.vault.economy;

/** 单测用最小 Vault EconomyResponse；只暴露 transactionSuccess。 */
public final class EconomyResponse {
    private final boolean success;

    public EconomyResponse(boolean success) {
        this.success = success;
    }

    public boolean transactionSuccess() {
        return success;
    }
}
