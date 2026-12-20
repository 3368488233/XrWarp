package com.xrwarp.module;

import com.xrwarp.config.XrConfig;
import com.xrwarp.model.SearchTicket;
import com.xrwarp.scheduler.SchedulerAdapter;
import org.bukkit.World;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.logging.Level;

/**
 * Folia 兜底世界变化守护：Folia 26.3 的 teleportAsync 跨世界可能不派发 PlayerChangedWorldEvent，
 * 且区域转移期间投递到实体线程的任务可能被静默退休，因此每秒读取玩家真实世界并要求服务自愈。
 */
final class WorldFirstEntryWatchdog {
    private final WorldFirstEntryService service;
    private final SchedulerAdapter scheduler;

    WorldFirstEntryWatchdog(WorldFirstEntryService service, SchedulerAdapter scheduler) {
        this.service = service;
        this.scheduler = scheduler;
    }

    /** 按阶段自愈：Folia 区域转移期间任一实体线程任务都可能被静默退休，不能只恢复首投递。 */
    void recoverStalled(Player player, World world, WorldFirstEntryService.Attempt attempt, long now) {
        if (service.isClosed() || attempt.finished || attempt.cancelled) return;
        long age = now - attempt.stageAt;
        switch (attempt.stage) {
            case CLAIMING, SEARCH_QUEUED -> {
                if (age > 2000L) resetStalled(player, world, attempt);
            }
            case SEARCHING -> {
                XrConfig.WorldFirstEntrySettings settings = service.config.worldFirstEntry(attempt.worldName);
                long limit = (settings == null ? 3000L : settings.timeoutMs()) + 3500L;
                if (age > limit) resetStalled(player, world, attempt);
            }
            case CHUNK_WAIT -> {
                if (age > 7000L) resetStalled(player, world, attempt);
            }
            case TELEPORTING -> {
                if (age > 12_000L) service.failTeleport(attempt, player.getName());
            }
            case VERIFYING -> {
                if (age > 1500L) retryVerify(player, attempt);
            }
            default -> {
            }
        }
    }

    private void resetStalled(Player player, World world, WorldFirstEntryService.Attempt attempt) {
        if (attempt.stage == WorldFirstEntryService.Stage.TELEPORTING
                || attempt.stage == WorldFirstEntryService.Stage.VERIFYING) return;
        service.cancelAttempt(attempt);
        service.scheduleEntry(player, world, 1L);
    }

    private void retryVerify(Player player, WorldFirstEntryService.Attempt attempt) {
        XrConfig.WorldFirstEntrySettings settings = service.config.worldFirstEntry(attempt.worldName);
        SearchTicket.LocationHolder holder = attempt.targetHolder;
        World world = attempt.targetWorld;
        if (settings == null || holder == null || world == null) {
            service.cancelAttempt(attempt);
            return;
        }
        attempt.markStage(WorldFirstEntryService.Stage.VERIFYING);
        try {
            service.scheduler.runAtEntity(player, () -> service.verifyTeleportResult(player, attempt,
                    settings, holder, world, player.getName()));
        } catch (Throwable retryError) {
            service.logger.log(Level.FINE, "按世界首次进入守护重投递失败，下一次周期重试", retryError);
        }
    }

    private volatile int cursor;

    void poll() {
        if (service.isClosed()) return;
        List<? extends Player> players = new ArrayList<>(Bukkit.getOnlinePlayers());
        int total = players.size();
        if (total == 0) {
            cursor = 0;
            return;
        }
        if (!scheduler.isFolia()) {
            // Paper/Spigot：全局定时器就在主线程，直接检查，零额外调度任务。
            for (Player player : players) {
                if (player != null) service.checkWorldChangeFromWatchdog(player, player.getUniqueId());
            }
            return;
        }
        // Folia：按预算轮转分片（小服 <=16 人每秒全量；大服约 10 秒一轮），避免每玩家每秒一个实体任务的风暴；
        // PlayerChangedWorldEvent 与 onJoin 仍然即时触发，本守护只做静默换世界/丢任务的兜底。
        int budget = Math.min(total, Math.max(16, (total + 9) / 10));
        int start = Math.floorMod(cursor, total);
        for (int i = 0; i < budget; i++) {
            Player player = players.get((start + i) % total);
            if (player == null) continue;
            UUID uuid = player.getUniqueId();
            try {
                scheduler.runAtEntity(player, () -> service.checkWorldChangeFromWatchdog(player, uuid));
            } catch (Throwable scheduleError) {
                // 玩家刚离线或调度器正在关闭：下一轮分片再清理/重试。
            }
        }
        cursor = (start + budget) % total;
    }
}
