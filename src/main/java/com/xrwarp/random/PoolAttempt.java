package com.xrwarp.random;

import com.xrwarp.scheduler.ChunkTicketLease;
import org.bukkit.Chunk;
import org.bukkit.World;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

/**
 * 一次补货尝试的结算令牌。Folia 在区域卸载时可能静默丢弃 runAtChunk/runAsync 任务，
 * 没有超时兜底就会永久占用 inFlight，最终把点池容量拖到 0。
 */
final class PoolAttempt {
    private final SpotPool pool;
    private final long chunkKey;
    private final SpotPoolManager manager;
    private final long createdAt = System.currentTimeMillis();
    final AtomicBoolean settled = new AtomicBoolean();
    private volatile CompletableFuture<Chunk> chunkFuture;
    private ChunkTicketLease ticket;

    PoolAttempt(SpotPool pool, long chunkKey, SpotPoolManager manager) {
        this.pool = pool;
        this.chunkKey = chunkKey;
        this.manager = manager;
    }

    /** 区块加载完成后补票据，挡住 Folia 下一次卸载直到区域线程检查结束。 */
    void holdChunk(World world, int chunkX, int chunkZ) {
        synchronized (this) {
            if (settled.get() || ticket != null) return;
            ticket = ChunkTicketLease.acquire(manager.scheduler, world, chunkX, chunkZ);
        }
    }

    void timeoutIfDue(long now) {
        if (now - createdAt > 45_000L) finish(SpotPool.Reason.OTHER);
    }

    /** 绑定正在等待的区块 Future；若 Attempt 已提前结算，立即取消它。 */
    void attachChunkFuture(CompletableFuture<Chunk> future) {
        this.chunkFuture = future;
        if (settled.get()) future.cancel(true);
    }

    /** 在 Attempt 锁内提交入池，与 finish() 互斥；关闭中或已结算时拒绝提交。 */
    synchronized boolean commit(BooleanSupplier action) {
        if (settled.get() || manager.isClosed() || pool.isClosed()) return false;
        return action.getAsBoolean();
    }

    void finish(SpotPool.Reason reason) {
        ChunkTicketLease lease;
        synchronized (this) {
            if (!settled.compareAndSet(false, true)) return;
            lease = ticket;
            ticket = null;
        }
        if (lease != null) lease.close();
        manager.activeAttempts.remove(this);
        // 取消等待中的区块加载，避免关服时 get(8s) 把线程拖住；已完成的 Future cancel 无副作用。
        CompletableFuture<Chunk> future = chunkFuture;
        if (future != null) future.cancel(true);
        // Folia 可能在区域卸载时静默丢弃任务；超时结算也必须释放区块占位，
        // 否则 reservedChunks 会永久增长，后续同区块候选点全部被当成重复。
        pool.release(chunkKey);
        if (reason == null) {
            if (!manager.isClosed()) manager.health.recordSuccess(pool);
        } else {
            pool.fail(reason);
            // 关服/重载期间被取消的在途任务不是世界或调度器故障，不能触发退避与告警。
            if (!manager.isClosed()) manager.health.recordFailure(pool, reason);
        }
        pool.finishAttempt();
    }
}
