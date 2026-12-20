package com.xrwarp;

import com.xrwarp.animation.AnimationRecovery;
import com.xrwarp.module.FirstJoinService;
import com.xrwarp.module.WorldFirstEntryService;
import org.bukkit.event.Event;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;

/**
 * P1-01 启动事件补偿执行器：按玩家原始事件顺序重放早登录事件。
 *
 * <p>prelogin 在启动 IO 线程执行，出生/进服/退出事件回到主线程执行；没有 prelogin 但
 * 确认为新玩家的链路先补跑一次登录计划，保证首次进服只处理一次。启动期已经派发完毕的
 * 出生事件只登记“改写已过期、需进服后补偿传送”，绝不对旧事件对象调用 setter。
 * 每批全部处理完成后通知门控继续排空重放期间新入队的事件，队列清空才切入实时直通。</p>
 */
final class StartupReplayCoordinator {

    private final XrWarpPlugin plugin;

    StartupReplayCoordinator(XrWarpPlugin plugin) {
        this.plugin = plugin;
    }

    void replay(List<StartupEventBuffer.PlayerEvents> events) {
        if (events == null) return;
        List<StartupEventBuffer.PlayerEvents> chains = new ArrayList<>();
        for (StartupEventBuffer.PlayerEvents playerEvents : events) {
            if (playerEvents == null || playerEvents.playerId() == null) continue;
            List<StartupEventBuffer.BufferedEvent> list = playerEvents.events();
            if (list != null && !list.isEmpty()) chains.add(playerEvents);
        }
        if (chains.isEmpty()) {
            plugin.replayBatchComplete();
            return;
        }
        AtomicInteger remaining = new AtomicInteger(chains.size());
        Runnable batchDone = () -> {
            if (remaining.decrementAndGet() == 0) plugin.replayBatchComplete();
        };
        for (StartupEventBuffer.PlayerEvents playerEvents : chains) {
            List<StartupEventBuffer.BufferedEvent> list = playerEvents.events();
            boolean hasPreLogin = false;
            boolean hasNewHint = false;
            for (StartupEventBuffer.BufferedEvent event : list) {
                if (event.kind() == StartupEventBuffer.Kind.PRELOGIN) hasPreLogin = true;
                if (event.newPlayerHint()) hasNewHint = true;
            }
            UUID playerId = playerEvents.playerId();
            boolean knownNew = hasNewHint;
            if (!hasPreLogin && knownNew) {
                runPreLogin(playerId, null, true, () -> plugin.replayRunMain(
                        () -> replayOnMain(playerId, list, 0, knownNew, batchDone)));
            } else {
                plugin.replayRunMain(() -> replayOnMain(playerId, list, 0, knownNew, batchDone));
            }
        }
    }

    private void replayOnMain(UUID playerId, List<StartupEventBuffer.BufferedEvent> events,
                              int index, boolean knownNewPlayer, Runnable batchDone) {
        if (!plugin.replayActive()) {
            batchDone.run();
            return;
        }
        int cursor = index;
        while (cursor < events.size()) {
            StartupEventBuffer.BufferedEvent event = events.get(cursor++);
            if (event.kind() == StartupEventBuffer.Kind.PRELOGIN) {
                int nextIndex = cursor;
                runPreLogin(playerId, event.event(), knownNewPlayer, () -> plugin.replayRunMain(
                        () -> replayOnMain(playerId, events, nextIndex, knownNewPlayer, batchDone)));
                return;
            }
            dispatch(playerId, event);
        }
        batchDone.run();
    }

    private void dispatch(UUID playerId, StartupEventBuffer.BufferedEvent event) {
        try {
            FirstJoinService firstJoin = plugin.replayFirstJoin();
            if (event.kind() == StartupEventBuffer.Kind.SPAWN && firstJoin != null) {
                // 启动期事件已经派发结束，旧 setter 不再生效；只登记过期事实，
                // join 时通过真实传送补偿并核对实际位置，绝不伪报已改写/DONE。
                firstJoin.observeStartupSpawn(event.event(), event.newPlayerHint());
            } else if (event.kind() == StartupEventBuffer.Kind.JOIN
                    && event.event() instanceof PlayerJoinEvent join) {
                AnimationRecovery recovery = plugin.replayAnimationRecovery();
                if (recovery != null) recovery.onJoin(join);
                if (firstJoin != null) firstJoin.onJoin(join);
                WorldFirstEntryService worldFirst = plugin.replayWorldFirstEntry();
                if (worldFirst != null) worldFirst.onJoin(join);
            } else if (event.kind() == StartupEventBuffer.Kind.QUIT
                    && event.event() instanceof PlayerQuitEvent quit) {
                if (firstJoin != null) firstJoin.onQuit(quit);
                WorldFirstEntryService worldFirst = plugin.replayWorldFirstEntry();
                if (worldFirst != null) worldFirst.onQuit(quit);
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

    private void runPreLogin(UUID playerId, Event event, boolean knownNewPlayer, Runnable after) {
        Runnable task = () -> {
            try {
                if (!plugin.replayActive()) return;
                FirstJoinService firstJoin = plugin.replayFirstJoin();
                if (firstJoin == null) return;
                if (event instanceof AsyncPlayerPreLoginEvent preLogin) {
                    firstJoin.replayPreLoginEventForStartup(preLogin, knownNewPlayer);
                } else {
                    firstJoin.replayPreLoginForStartup(playerId, knownNewPlayer);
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
