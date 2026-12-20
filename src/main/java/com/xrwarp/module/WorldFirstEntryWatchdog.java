package com.xrwarp.module;

import com.xrwarp.scheduler.SchedulerAdapter;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import java.util.UUID;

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

    void poll() {
        if (service.isClosed()) return;
        for (Player player : Bukkit.getOnlinePlayers()) {
            if (player == null) continue;
            UUID uuid = player.getUniqueId();
            try {
                scheduler.runAtEntity(player, () -> service.checkWorldChangeFromWatchdog(player, uuid));
            } catch (Throwable scheduleError) {
                // 玩家刚离线或调度器正在关闭：下一次周期再清理/重试。
            }
        }
    }
}
