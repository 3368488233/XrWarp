package com.xrwarp;

import com.xrwarp.config.XrConfig;
import org.bukkit.Bukkit;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;

import static com.xrwarp.StartupErrors.configErrorMessage;
import static com.xrwarp.StartupErrors.rootMessage;

/** /xrwarpadmin reload 异步协调器：IO 线程读盘，主线程原子替换快照与刷新运行时。 */
final class PluginReloadCoordinator {
    private PluginReloadCoordinator() {
    }

    static void reloadAllAsync(XrWarpPlugin plugin, Runnable onSuccess, Consumer<String> onError) {
        ExecutorService io = plugin.ioExecutor;
        if (io == null || plugin.disabling.get()) {
            onError.accept("插件正在关闭或尚未启用");
            return;
        }
        try {
            io.execute(() -> {
                final XrConfig.Snapshot snapshot;
                try {
                    snapshot = plugin.config.loadSnapshotFromDisk();
                } catch (Throwable t) {
                    String message = configErrorMessage(t);
                    plugin.getLogger().warning("重载读取配置失败，保留当前有效快照与旧网络：" + message);
                    plugin.runMain(() -> onError.accept("读取配置失败：" + message));
                    return;
                }
                if (plugin.disabling.get()) return;
                try {
                    if (plugin.crossServer != null) plugin.crossServer.shutdownNetworkAsync();
                } catch (Throwable t) {
                    plugin.getLogger().warning("重载关闭旧网络失败：" + rootMessage(t));
                }
                plugin.runMain(() -> {
                    if (plugin.disabling.get()) return;
                    try {
                        applyReloadSnapshot(plugin, snapshot);
                        onSuccess.run();
                    } catch (Throwable t) {
                        plugin.getLogger().warning("重载应用配置失败：" + rootMessage(t));
                        onError.accept("应用配置失败：" + rootMessage(t));
                    }
                });
            });
        } catch (RejectedExecutionException e) {
            onError.accept("插件正在关闭，无法重载");
        }
    }

    private static void applyReloadSnapshot(XrWarpPlugin plugin, XrConfig.Snapshot snapshot) {
        plugin.config.applySnapshot(snapshot);
        if (plugin.chunkLimiter != null) plugin.chunkLimiter.invalidatePressure();
        if (plugin.combat != null) plugin.combat.refresh(plugin.config.rtp().combatTagSeconds());
        if (plugin.economy != null) {
            plugin.economy.reload();
            plugin.economy.configureWithdrawalQuery(plugin.config.withdrawalQueryEnabled(),
                    plugin.config.withdrawalQueryBooleanMeansCharged()
                            ? com.xrwarp.economy.EconomyBridge.BooleanMeaning.CHARGED
                            : com.xrwarp.economy.EconomyBridge.BooleanMeaning.UNKNOWN);
        }
        if (plugin.engine != null) plugin.engine.reload();
        if (plugin.pools != null) plugin.pools.reload();
        if (plugin.config.rtpEnabled() && Bukkit.getServer() != null
                && Bukkit.getOnlinePlayers() != null && !Bukkit.getOnlinePlayers().isEmpty()
                && plugin.pools != null) {
            plugin.pools.noteDemandAll();
        }
        if (plugin.worldFirstEntry != null) plugin.worldFirstEntry.reload();
        if (plugin.config.joinEnabled() && plugin.pools != null) {
            try {
                plugin.pools.scan("join", Math.min(32, plugin.config.join().poolSize()));
            } catch (Throwable t) {
                plugin.getLogger().warning("重载后首次进服点池预热提交失败：" + t.getMessage());
            }
        }
        if (plugin.crossServer != null) plugin.crossServer.reload();
    }
}
