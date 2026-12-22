package com.xrwarp.random;

import com.xrwarp.model.ClaimRef;
import org.bukkit.Bukkit;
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
        World world = Bukkit.getWorld(spot.world());
        if (world == null) {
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
        return result;
    }
}
