package com.xrwarp.random;

import com.xrwarp.model.ClaimRef;
import org.bukkit.Location;
import org.bukkit.World;

import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** 池内落点取用前的区域线程二次确认（WorldGuard + 全部领地 provider）。 */
final class SpotPoolConfirmation {

    private SpotPoolConfirmation() {
    }

    static CompletableFuture<Boolean> confirm(SpotPoolManager manager, PoolSpot spot) {
        CompletableFuture<Boolean> future = new CompletableFuture<>();
        if (spot == null || spot.world() == null || spot.world().isBlank()) {
            future.complete(false);
            return future;
        }
        future.orTimeout(5, TimeUnit.SECONDS);
        CompletableFuture<Boolean> result = future.exceptionally(error -> false);
        try {
            if (manager.isClosed()) {
                future.complete(false);
                return result;
            }
            // confirm 可由异步登录线程调用：世界查找与确认任务必须切回全局线程，
            // 再进入目标区块区域线程；异步调用线程零 Bukkit.getWorld 调用。
            manager.scheduler.runGlobal(() -> {
                try {
                    if (manager.isClosed()) {
                        future.complete(false);
                        return;
                    }
                    World world = manager.cachedWorld(spot.world());
                    if (world == null) {
                        future.complete(false);
                        return;
                    }
                    manager.runAtChunkTracked(world,
                            Math.floorDiv((int) Math.floor(spot.x()), 16),
                            Math.floorDiv((int) Math.floor(spot.z()), 16), () -> {
                                try {
                                    if (manager.isClosed()) {
                                        future.complete(false);
                                        return;
                                    }
                                    Location loc = new Location(world, spot.x(), spot.y(), spot.z());
                                    if (!manager.safety().wgAllows(manager.registry(), loc)) {
                                        future.complete(false);
                                        return;
                                    }
                                    Optional<ClaimRef> claim = manager.registry().claimAtNonRegion(loc);
                                    future.complete(claim.isEmpty());
                                } catch (Throwable t) {
                                    future.complete(false);
                                }
                            });
                } catch (Throwable t) {
                    future.complete(false);
                }
            });
        } catch (Throwable t) {
            future.complete(false);
        }
        return result;
    }
}
