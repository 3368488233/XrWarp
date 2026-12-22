package com.xrwarp;

import com.xrwarp.scheduler.SchedulerAdapter;
import org.bukkit.event.HandlerList;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static com.xrwarp.StartupErrors.rootMessage;

/** 关服排空协调器：主线程只停提交口，文件/数据库收尾交给启动 IO 线程顺序执行。 */
final class PluginShutdownCoordinator {
    private final XrWarpPlugin plugin;
    private volatile CompletableFuture<Void> shutdownDrain;
    private volatile Thread shutdownDrainHook;

    PluginShutdownCoordinator(XrWarpPlugin plugin) {
        this.plugin = plugin;
    }

    void registerHook() {
        Thread previous = shutdownDrainHook;
        if (previous != null) removeHookQuietly(previous);
        Thread hook = new Thread(() -> {
            CompletableFuture<Void> future = shutdownDrain;
            if (future == null) return;
            try {
                future.get(30, TimeUnit.SECONDS);
            } catch (TimeoutException e) {
                plugin.getLogger().warning("关服排空等待超过 30 秒，JVM 将继续退出");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (Throwable t) {
                plugin.getLogger().fine("关服排空钩子结束时插件已停用：" + rootMessage(t));
            }
        }, "XrWarp-Shutdown-Drain");
        shutdownDrainHook = hook;
        try {
            Runtime.getRuntime().addShutdownHook(hook);
        } catch (IllegalStateException alreadyShuttingDown) {
            shutdownDrainHook = null;
        }
    }

    private static void removeHookQuietly(Thread hook) {
        try {
            Runtime.getRuntime().removeShutdownHook(hook);
        } catch (IllegalStateException ignored) {
            // JVM 正在关闭，钩子会自行等待 drain future。
        }
    }

    CompletableFuture<Void> shutdownDrainFuture() {
        CompletableFuture<Void> future = shutdownDrain;
        return future == null ? CompletableFuture.completedFuture(null) : future;
    }

    void disable() {
        if (!plugin.disabling.compareAndSet(false, true)) return;
        StartupEventBuffer buffer = plugin.startupEventBuffer;
        if (buffer != null) buffer.shutdown();
        try {
            HandlerList.unregisterAll(plugin);
        } catch (Throwable cleanupError) {
            plugin.getLogger().log(java.util.logging.Level.FINE, "停用注销监听器失败", cleanupError);
        }
        synchronized (plugin) {
            plugin.enabled.set(false);
            plugin.startupState = XrWarpPlugin.StartupState.DISABLED;
        }
        CompletableFuture<XrWarpPlugin> ready = plugin.readyFuture;
        if (ready != null && !ready.isDone()) {
            ready.completeExceptionally(new PluginNotReadyException(
                    "XrWarp", "startup", plugin.startupState().name()));
        }
        if (plugin.worldFirstEntry != null) plugin.worldFirstEntry.shutdown();
        if (plugin.firstJoin != null) plugin.firstJoin.shutdown();
        if (plugin.countdown != null) plugin.countdown.shutdown();
        if (plugin.teleport != null) plugin.teleport.shutdown();
        if (plugin.engine != null) plugin.engine.shutdown();
        if (plugin.pools != null) {
            plugin.pools.shutdown();
            plugin.pools.closeLedgerAsync();
        }
        if (plugin.crossServer != null) plugin.crossServer.shutdownNetworkAsync();
        if (plugin.animationRecovery != null) plugin.animationRecovery.shutdown();
        CompletableFuture<Void> drain = new CompletableFuture<>();
        shutdownDrain = drain;
        ExecutorService io = plugin.ioExecutor;
        if (io != null) {
            try {
                io.execute(() -> {
                    try {
                        runDrainStep("动画恢复 flush", () -> {
                            if (plugin.animationRecovery != null) plugin.animationRecovery.flushBlocking();
                        });
                        runDrainStep("FirstJoin 队列", () -> {
                            if (plugin.firstJoinStore != null) plugin.firstJoinStore.close();
                            if (plugin.worldVisitStore != null) plugin.worldVisitStore.close();
                        });
                        runDrainStep("审计", () -> {
                            if (plugin.transferRepository != null) plugin.transferRepository.close();
                        });
                        runDrainStep("数据库", () -> {
                            if (plugin.database != null) plugin.database.close();
                        });
                        runDrainStep("收费 RTP 日志", () -> {
                            if (plugin.teleport != null) plugin.teleport.closePaidJournal();
                        });
                        plugin.getLogger().info("关服存储排空完成：动画恢复 flush、FirstJoin 队列、审计、数据库全部完成");
                    } finally {
                        drain.complete(null);
                    }
                });
            } catch (RejectedExecutionException rejected) {
                drain.complete(null);
            }
            io.shutdown();
        } else {
            drain.complete(null);
        }
        if (plugin.scheduler != null) plugin.scheduler.shutdown();
    }

    private void runDrainStep(String label, Runnable task) {
        try {
            task.run();
            plugin.getLogger().info("关服排空完成：" + label);
        } catch (Throwable t) {
            plugin.getLogger().warning("关服排空失败：" + label + "：" + rootMessage(t));
        }
    }
}
