package com.xrwarp.scheduler;

import org.bukkit.World;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Folia 候选区块的临时票据租约。
 *
 * <p>Folia 的异步区块加载 Future 完成与区域线程任务执行之间可能隔着一次卸载，
 * 区块会被卸载导致 SafetyGate 的 {@code isChunkLoaded} 检查全部失败。
 * 异步加载完成时区块仍在内存中，此时补一张插件区块票据即可挡住这次卸载；
 * 使用完毕后必须 close 释放，不能长期占住远离玩家的区块。</p>
 *
 * <p>Paper/Spigot 下 {@link SchedulerAdapter#holdChunkTicket} 返回 false，
 * 本租约退化为无操作，不改变原有区块生命周期。</p>
 */
public final class ChunkTicketLease implements AutoCloseable {

    private static final ChunkTicketLease NONE = new ChunkTicketLease(null, null, 0, 0);

    private final SchedulerAdapter scheduler;
    private final World world;
    private final int chunkX;
    private final int chunkZ;
    private final AtomicBoolean closed = new AtomicBoolean();

    private ChunkTicketLease(SchedulerAdapter scheduler, World world, int chunkX, int chunkZ) {
        this.scheduler = scheduler;
        this.world = world;
        this.chunkX = chunkX;
        this.chunkZ = chunkZ;
    }

    public static ChunkTicketLease acquire(SchedulerAdapter scheduler, World world, int chunkX, int chunkZ) {
        if (scheduler == null || world == null
                || !scheduler.holdChunkTicket(world, chunkX, chunkZ)) {
            return NONE;
        }
        return new ChunkTicketLease(scheduler, world, chunkX, chunkZ);
    }

    @Override
    public void close() {
        if (world == null || !closed.compareAndSet(false, true)) return;
        scheduler.releaseChunkTicket(world, chunkX, chunkZ);
    }
}
