package com.xrwarp;

import com.xrwarp.store.LegacyH2Migrator;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

import static com.xrwarp.StartupErrors.rootMessage;

/** 管理命令的数据清理与旧库迁移：所有档案查询/磁盘 IO 都在启动 IO 线程执行。 */
final class PluginDataAdmin {
    private PluginDataAdmin() {
    }

    private record LookupOutcome(XrWarpPlugin.PlayerProfile profile, Throwable error) {
    }

    static void clearPlayerDataByNameAsync(XrWarpPlugin plugin, String name,
                                           Runnable onSuccess, Consumer<String> onFailure) {
        if (name == null || name.isBlank()) {
            onFailure.accept("玩家名不能为空");
            return;
        }
        ExecutorService io = plugin.ioExecutor;
        if (io == null || plugin.disabling.get()) {
            onFailure.accept("插件正在关闭或尚未启用");
            return;
        }
        XrWarpPlugin.PlayerProfileLookup lookup = plugin.playerProfileLookup;
        if (lookup == null) lookup = plugin::resolveBukkitProfileOnIo;
        final long timeoutMillis = plugin.profileLookupTimeoutMillis > 0
                ? plugin.profileLookupTimeoutMillis : 5_000L;
        final XrWarpPlugin.PlayerProfileLookup resolver = lookup;
        try {
            CompletableFuture.supplyAsync(() -> {
                try {
                    return new LookupOutcome(resolver.resolve(name), null);
                } catch (Throwable error) {
                    return new LookupOutcome(null, error);
                }
            }, io).orTimeout(timeoutMillis, TimeUnit.MILLISECONDS)
                    .whenComplete((outcome, error) -> plugin.runMain(() -> {
                        if (error != null) {
                            Throwable cause = rootCause(error);
                            if (cause instanceof TimeoutException) {
                                onFailure.accept("玩家档案查询超时（" + timeoutMillis + "ms），请稍后重试");
                            } else {
                                onFailure.accept("查询玩家档案失败：" + rootMessage(error));
                            }
                            return;
                        }
                        if (outcome.error() != null) {
                            onFailure.accept("查询玩家档案失败：" + rootMessage(outcome.error()));
                            return;
                        }
                        XrWarpPlugin.PlayerProfile profile = outcome.profile();
                        if (profile == null || profile.uuid() == null) {
                            onFailure.accept("找不到该玩家（服务器里没有进服记录）");
                            return;
                        }
                        clearPlayerDataAsync(plugin, profile.uuid(),
                                profile.name() == null ? name : profile.name(), onSuccess, onFailure);
                    }));
        } catch (RejectedExecutionException rejected) {
            onFailure.accept("插件正在关闭，无法清除");
        }
    }

    private static Throwable rootCause(Throwable error) {
        Throwable current = error;
        while (current != null && current.getCause() != null
                && !(current instanceof TimeoutException)) {
            current = current.getCause();
        }
        return current;
    }

    static XrWarpPlugin.PlayerProfile resolveBukkitProfileOnIo(String name) {
        OfflinePlayer target = Bukkit.getOfflinePlayer(name);
        if (target == null || target.getUniqueId() == null) return null;
        if (!target.hasPlayedBefore() && !target.isOnline()) return null;
        return new XrWarpPlugin.PlayerProfile(target.getUniqueId(), name);
    }

    static void clearPlayerDataAsync(XrWarpPlugin plugin, UUID uuid, String displayName,
                                     Runnable onSuccess, Consumer<String> onFailure) {
        ExecutorService io = plugin.ioExecutor;
        if (io == null || plugin.disabling.get()) {
            onFailure.accept("插件正在关闭或尚未启用");
            return;
        }
        try {
            io.execute(() -> {
                boolean cleared;
                try {
                    cleared = plugin.firstJoinStore != null && plugin.firstJoinStore.remove(uuid);
                } catch (Throwable t) {
                    plugin.getLogger().warning("清除首次进服记录失败：" + rootMessage(t));
                    cleared = false;
                }
                boolean clearedVisits = true;
                if (plugin.worldFirstEntry != null) plugin.worldFirstEntry.forget(uuid);
                try {
                    if (plugin.worldVisitStore != null) {
                        Integer removed = plugin.worldVisitStore.removeAllAsync(uuid)
                                .get(5, TimeUnit.SECONDS);
                        clearedVisits = removed != null && removed >= 0;
                    }
                } catch (Throwable t) {
                    plugin.getLogger().warning("清除按世界首次进入记录失败：" + rootMessage(t));
                    clearedVisits = false;
                }
                try {
                    if (plugin.animationRecovery != null) plugin.animationRecovery.clearAsync(uuid);
                } catch (Throwable t) {
                    plugin.getLogger().warning("清除动画中断记录失败：" + rootMessage(t));
                }
                final boolean result = cleared && clearedVisits;
                plugin.runMain(() -> {
                    if (result) onSuccess.run();
                    else onFailure.accept("清除失败，请查看控制台");
                });
            });
        } catch (RejectedExecutionException e) {
            onFailure.accept("插件正在关闭，无法清除");
        }
    }

    static void migrateLegacyH2Async(XrWarpPlugin plugin,
                                     Consumer<LegacyH2Migrator.Report> onSuccess,
                                     Consumer<String> onFailure) {
        ExecutorService io = plugin.ioExecutor;
        if (io == null || plugin.disabling.get()) {
            onFailure.accept("插件正在关闭或尚未启用");
            return;
        }
        try {
            io.execute(() -> {
                try {
                    LegacyH2Migrator.Report report = plugin.migrateLegacyH2Now();
                    plugin.runMain(() -> onSuccess.accept(report));
                } catch (Throwable t) {
                    plugin.runMain(() -> onFailure.accept("迁移旧 H2 失败：" + rootMessage(t)));
                }
            });
        } catch (RejectedExecutionException e) {
            onFailure.accept("插件正在关闭，无法迁移");
        }
    }
}
