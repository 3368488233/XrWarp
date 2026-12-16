package com.xrwarp.scheduler;

import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

/**
 * 调度抽象：Paper/Spigot 主线程、Folia 区域线程、测试用同步调度三套实现统一到本接口。
 * 业务代码只依赖本接口，不直接触碰 BukkitScheduler 或 Folia Scheduler。
 */
public interface SchedulerAdapter {

    /** 在全局主线程 / 全局区域线程执行。 */
    void runGlobal(Runnable runnable);

    /** 在玩家所属实体线程 / 区域线程执行（Folia）；非 Folia 退回主线程。 */
    void runAtEntity(Player player, Runnable runnable);

    /** 在拥有该区块的区域线程 / 主线程执行；Folia 下不能跨区域读区块。 */
    void runAtChunk(World world, int chunkX, int chunkZ, Runnable runnable);

    /** 延迟 ticks 后在玩家所属实体线程执行；Folia 下用于预热、延时交互。 */
    void runAtEntityLater(Player player, Runnable runnable, long delayTicks);

    /** 异步线程执行。 */
    void runAsync(Runnable runnable);

    /**
     * 临时持有区块票据，直到调用方完成区块读取。
     * Folia 的异步区块加载完成回调与区域任务之间可能隔着一次区块卸载；
     * 没有票据时会出现“未来已完成，但区域线程检查时 isLoaded=false”。
     * 默认实现不做任何事，Paper/Spigot 不需要额外票据。
     */
    default boolean holdChunkTicket(World world, int chunkX, int chunkZ) {
        return false;
    }

    /** 释放 {@link #holdChunkTicket} 持有的区块票据。 */
    default void releaseChunkTicket(World world, int chunkX, int chunkZ) {
    }

    /** 延迟 ticks 后在全局线程执行。 */
    void runLater(Runnable runnable, long delayTicks);

    /**
     * 固定周期执行，用于后台补货；delay 与 period 单位为 ticks。
     *
     * @return 取消句柄；点池重载/关服必须主动取消，不能只靠插件卸载时统一清理。
     */
    Runnable runTimer(Runnable runnable, long delayTicks, long periodTicks);

    boolean isFolia();

    void shutdown();

    static SchedulerAdapter create(Plugin plugin) {
        if (detectFolia()) {
            return new FoliaSchedulerAdapter(plugin);
        }
        return new BukkitSchedulerAdapter(plugin);
    }

    static boolean detectFolia() {
        try {
            Class.forName("io.papermc.paper.threadedregions.RegionizedServer");
            return true;
        } catch (ClassNotFoundException e) {
            return false;
        }
    }
}
