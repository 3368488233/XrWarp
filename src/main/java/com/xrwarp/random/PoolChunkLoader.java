package com.xrwarp.random;

import com.xrwarp.scheduler.SchedulerAdapter;
import org.bukkit.Chunk;
import org.bukkit.World;

import java.util.concurrent.CompletableFuture;

/** 候选区块加载：在目标区块所属线程发起异步加载，旧服务端没有该 API 时在同线程同步加载。 */
final class PoolChunkLoader {

    private PoolChunkLoader() {
    }

    static CompletableFuture<Chunk> load(SchedulerAdapter scheduler, World world,
                                         int chunkX, int chunkZ) {
        CompletableFuture<Chunk> future = new CompletableFuture<>();
        try {
            scheduler.runAtChunk(world, chunkX, chunkZ, () -> {
                try {
                    CompletableFuture<Chunk> async = world.getChunkAtAsync(chunkX, chunkZ, true);
                    if (async == null) {
                        future.completeExceptionally(new IllegalStateException("getChunkAtAsync returned null"));
                        return;
                    }
                    async.whenComplete((chunk, error) -> {
                        if (error != null) future.completeExceptionally(error);
                        else future.complete(chunk);
                    });
                } catch (Throwable unsupported) {
                    try {
                        future.complete(world.getChunkAt(chunkX, chunkZ));
                    } catch (Throwable error) {
                        future.completeExceptionally(error);
                    }
                }
            });
        } catch (Throwable error) {
            future.completeExceptionally(error);
        }
        return future;
    }
}
