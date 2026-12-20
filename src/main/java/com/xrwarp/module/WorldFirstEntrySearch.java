package com.xrwarp.module;

import com.xrwarp.model.SearchTicket;
import com.xrwarp.random.PoolSpot;
import com.xrwarp.random.RandomEngine;
import com.xrwarp.random.RegionSpec;
import com.xrwarp.random.SpotPoolManager;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** 按世界首次进入的安全落点来源：优先预检点池，点池无货/超时再回退实时搜索。 */
final class WorldFirstEntrySearch {
    private WorldFirstEntrySearch() {
    }

    static WorldFirstEntryService.SpotSource defaultSource(SpotPoolManager pools, RandomEngine engine) {
        return (player, uuid, region, timeoutMs) -> {
            if (region == null) return CompletableFuture.completedFuture(null);
            long timeout = Math.max(200L, timeoutMs);
            long started = System.currentTimeMillis();
            if (pools != null && !pools.isClosed() && pools.has(region.id())) {
                CompletableFuture<SearchTicket.LocationHolder> out = new CompletableFuture<>();
                findWithPool(pools, engine, uuid, region, 0, started, timeout, out);
                return out.orTimeout(timeout + 150L, TimeUnit.MILLISECONDS)
                        .exceptionally(error -> null);
            }
            return liveSearch(engine, uuid, region, timeout);
        };
    }

    private static void findWithPool(SpotPoolManager pools, RandomEngine engine, UUID uuid,
                                     RegionSpec region, int attempt, long started, long timeout,
                                     CompletableFuture<SearchTicket.LocationHolder> out) {
        if (out.isDone()) return;
        if (pools == null || pools.isClosed() || !pools.has(region.id())) {
            long remaining = timeout - (System.currentTimeMillis() - started);
            if (remaining > 200L && engine != null) {
                liveSearch(engine, uuid, region, Math.min(remaining, timeout))
                        .whenComplete((holder, error) -> out.complete(holder));
            } else {
                out.complete(null);
            }
            return;
        }
        pools.acquire(region.id(), 600L).thenCompose(spot -> {
            if (spot == null) return CompletableFuture.completedFuture((PoolSpot) null);
            return pools.confirm(spot).thenApply(ok -> ok ? spot : null);
        }).whenComplete((spot, error) -> {
            if (out.isDone()) return;
            if (spot != null) {
                out.complete(new SearchTicket.LocationHolder(spot.world(), spot.x(), spot.y(), spot.z(),
                        spot.yaw(), spot.pitch()));
                return;
            }
            long remaining = timeout - (System.currentTimeMillis() - started);
            if (attempt + 1 < 2 && remaining > 600L) {
                findWithPool(pools, engine, uuid, region, attempt + 1, started, timeout, out);
            } else if (remaining > 200L && engine != null) {
                liveSearch(engine, uuid, region, Math.min(remaining, timeout))
                        .whenComplete((holder, err) -> out.complete(holder));
            } else {
                out.complete(null);
            }
        });
    }

    private static CompletableFuture<SearchTicket.LocationHolder> liveSearch(
            RandomEngine engine, UUID uuid, RegionSpec region, long timeoutMs) {
        if (engine == null) return CompletableFuture.completedFuture(null);
        try {
            return engine.searchRegionFor(uuid, region, Math.max(1L, timeoutMs))
                    .exceptionally(error -> null);
        } catch (Throwable t) {
            return CompletableFuture.completedFuture(null);
        }
    }
}
