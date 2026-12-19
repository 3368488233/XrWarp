package com.xrwarp;

import com.xrwarp.animation.AnimationRecovery;
import com.xrwarp.module.FirstJoinService;
import org.bukkit.event.Event;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.logging.Level;

/**
 * P1-01 启动事件补偿执行器：按玩家原始事件顺序重放早登录事件。
 *
 * <p>prelogin 在启动 IO 线程（位于首登存储加载之后）执行，出生/进服事件回到主线程执行；
 * 没有 prelogin 但确认为新玩家的链路先补跑一次登录计划，保证首次进服只处理一次。
 * 所有执行步骤都重新检查插件 active（未停用且已就绪），启动取消/失败时不处理缓存。</p>
 */
final class StartupReplayCoordinator {

    private final XrWarpPlugin plugin;

    StartupReplayCoordinator(XrWarpPlugin plugin) {
        this.plugin = plugin;
    }

    void replay(List<StartupEventBuffer.PlayerEvents> events) {
        if (events == null) return;
        for (StartupEventBuffer.PlayerEvents playerEvents : events) {
            if (playerEvents == null || playerEvents.playerId() == null) continue;
            List<StartupEventBuffer.BufferedEvent> list = playerEvents.events();
            if (list == null || list.isEmpty()) continue;
            boolean hasPreLogin = false;
            boolean hasNewHint = false;
            for (StartupEventBuffer.BufferedEvent event : list) {
                if (event.kind() == StartupEventBuffer.Kind.PRELOGIN) hasPreLogin = true;
                if (event.newPlayerHint()) hasNewHint = true;
            }
            if (!hasPreLogin && hasNewHint) {
                runPreLogin(playerEvents.playerId(), null,
                        () -> plugin.replayRunMain(() -> replayOnMain(playerEvents.playerId(), list, 0)));
            } else {
                plugin.replayRunMain(() -> replayOnMain(playerEvents.playerId(), list, 0));
            }
        }
    }

    private void replayOnMain(UUID playerId, List<StartupEventBuffer.BufferedEvent> events, int index) {
        if (!plugin.replayActive()) return;
        while (index < events.size()) {
            StartupEventBuffer.BufferedEvent event = events.get(index++);
            if (event.kind() == StartupEventBuffer.Kind.PRELOGIN) {
                int nextIndex = index;
                runPreLogin(playerId, event.event(), () -> plugin.replayRunMain(
                        () -> replayOnMain(playerId, events, nextIndex)));
                return;
            }
            dispatch(playerId, event);
        }
    }

    private void dispatch(UUID playerId, StartupEventBuffer.BufferedEvent event) {
        try {
            FirstJoinService firstJoin = plugin.replayFirstJoin();
            if (event.kind() == StartupEventBuffer.Kind.SPAWN && firstJoin != null) {
                firstJoin.replayStartupSpawn(event.event());
            } else if (event.kind() == StartupEventBuffer.Kind.JOIN
                    && event.event() instanceof PlayerJoinEvent join) {
                AnimationRecovery recovery = plugin.replayAnimationRecovery();
                if (recovery != null) recovery.onJoin(join);
                if (firstJoin != null) firstJoin.onJoin(join);
            } else if (event.kind() == StartupEventBuffer.Kind.QUIT
                    && event.event() instanceof PlayerQuitEvent quit) {
                if (firstJoin != null) firstJoin.onQuit(quit);
            } else if (event.kind() == StartupEventBuffer.Kind.PRELOGIN
                    && event.event() instanceof AsyncPlayerPreLoginEvent preLogin) {
                if (firstJoin != null) firstJoin.onPreLogin(preLogin);
            }
        } catch (Throwable replayError) {
            plugin.getLogger().log(Level.WARNING,
                    "补偿早登录事件失败（player=" + playerId + "，kind=" + event.kind() + "）："
                            + plugin.replayRootMessage(replayError), replayError);
        }
    }

    private void runPreLogin(UUID playerId, Event event, Runnable after) {
        Runnable task = () -> {
            if (!plugin.replayActive()) return;
            try {
                FirstJoinService firstJoin = plugin.replayFirstJoin();
                if (firstJoin == null) return;
                if (event instanceof AsyncPlayerPreLoginEvent preLogin) {
                    firstJoin.onPreLogin(preLogin);
                } else {
                    firstJoin.replayPreLoginForStartup(playerId);
                }
            } catch (Throwable replayError) {
                plugin.getLogger().log(Level.WARNING,
                        "补偿早登录 prelogin 失败（player=" + playerId + "）："
                                + plugin.replayRootMessage(replayError), replayError);
            } finally {
                if (after != null) after.run();
            }
        };
        ExecutorService io = plugin.replayIoExecutor();
        if (io != null) {
            try {
                io.execute(task);
                return;
            } catch (RejectedExecutionException ignored) {
                // IO 已关闭时尝试调度器异步线程兜底。
            }
        }
        try {
            if (plugin.replayScheduler() != null) {
                plugin.replayScheduler().runAsync(task);
                return;
            }
        } catch (Throwable scheduleError) {
            plugin.getLogger().log(Level.FINE,
                    "补偿 prelogin 无法调度（player=" + playerId + "）", scheduleError);
        }
        if (after != null) after.run();
    }
}
