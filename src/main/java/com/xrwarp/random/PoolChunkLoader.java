package com.xrwarp.random;

import com.xrwarp.scheduler.SchedulerAdapter;
import org.bukkit.Chunk;
import org.bukkit.World;

import java.util.concurrent.CompletableFuture;

/** 候选区块加载：Paper/Folia 走异步接口，旧服务端没有该 API 时回退到区块线程同步加载。 */
final class PoolChunkLoader {

    private PoolChunkLoader() {
    }

    static CompletableFuture<Chunk> load(SchedulerAdapter scheduler, World world,
                                         int chunkX, int chunkZ) {
        try {
            return world.getChunkAtAsync(chunkX, chunkZ, true);
        } catch (Throwable t) {
            CompletableFuture<Chunk> future = new CompletableFuture<>();
            try {
                scheduler.runAtChunk(world, chunkX, chunkZ, () -> {
                    try {
                        future.complete(world.getChunkAt(chunkX, chunkZ));
                    } catch (Throwable error) {
                        future.completeExceptionally(error);
                    }
                });
            } catch (Throwable error) {
                future.completeExceptionally(error);
            }
            return future;
        }
    }
}
