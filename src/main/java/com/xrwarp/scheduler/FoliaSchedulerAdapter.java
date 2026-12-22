package com.xrwarp.scheduler;

import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

/** Folia 实现：全局区域调度、实体调度、异步调度分开，不跨 region 直接改实体位置。 */
final class FoliaSchedulerAdapter implements SchedulerAdapter {

    private final Plugin plugin;

    FoliaSchedulerAdapter(Plugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public void runGlobal(Runnable runnable) {
        Bukkit.getServer().getGlobalRegionScheduler().run(plugin, task -> runnable.run());
    }

    @Override
    public void runAtEntity(Player player, Runnable runnable) {
        player.getScheduler().run(plugin, task -> runnable.run(), null);
    }

    @Override
    public void runAtChunk(World world, int chunkX, int chunkZ, Runnable runnable) {
        Bukkit.getRegionScheduler().execute(plugin, world, chunkX, chunkZ, runnable);
    }

    @Override
    public void runAtEntityLater(Player player, Runnable runnable, long delayTicks) {
        player.getScheduler().runDelayed(plugin, task -> runnable.run(), null, Math.max(1, delayTicks));
    }

    @Override
    public void runAsync(Runnable runnable) {
        Bukkit.getServer().getAsyncScheduler().runNow(plugin, task -> runnable.run());
    }

    @Override
    public void runLater(Runnable runnable, long delayTicks) {
        Bukkit.getServer().getGlobalRegionScheduler()
                .runDelayed(plugin, task -> runnable.run(), Math.max(1, delayTicks));
    }

    @Override
    public Runnable runTimer(Runnable runnable, long delayTicks, long periodTicks) {
        var task = Bukkit.getServer().getGlobalRegionScheduler().runAtFixedRate(plugin,
                scheduled -> runnable.run(), Math.max(1, delayTicks), Math.max(1, periodTicks));
        return task::cancel;
    }

    @Override
    public boolean holdChunkTicket(World world, int chunkX, int chunkZ) {
        if (world == null) return false;
        try {
            return world.addPluginChunkTicket(chunkX, chunkZ, plugin);
        } catch (Throwable t) {
            return false;
        }
    }

    @Override
    public void releaseChunkTicket(World world, int chunkX, int chunkZ) {
        if (world == null) return;
        try {
            world.removePluginChunkTicket(chunkX, chunkZ, plugin);
        } catch (RuntimeException | LinkageError suppressedError) {
            com.xrwarp.util.CatchLog.suppressed("FoliaSchedulerAdapter", "可选兼容或清理路径", suppressedError);
            // 关服/区域卸载时票据存储可能已关闭；清理失败不影响主流程，插件卸载会统一清理。
        }
    }

    @Override
    public boolean isFolia() {
        return true;
    }

    @Override
    public void shutdown() {
        Bukkit.getServer().getGlobalRegionScheduler().cancelTasks(plugin);
        Bukkit.getServer().getAsyncScheduler().cancelTasks(plugin);
    }
}
