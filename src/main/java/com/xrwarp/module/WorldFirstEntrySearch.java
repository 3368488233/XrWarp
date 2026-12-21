package com.xrwarp.module;

import com.xrwarp.config.XrConfig;
import com.xrwarp.model.SearchTicket;
import com.xrwarp.random.PoolSpot;
import com.xrwarp.random.RandomEngine;
import com.xrwarp.random.RegionSpec;
import com.xrwarp.random.SafetyGate;
import com.xrwarp.random.SpotPoolManager;
import org.bukkit.Bukkit;
import org.bukkit.World;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

/** 按世界首次进入的安全落点来源：优先预检点池，点池无货/超时再回退实时搜索。 */
final class WorldFirstEntrySearch {
    private WorldFirstEntrySearch() {
    }

    static boolean validHolder(SearchTicket.LocationHolder holder, String worldName, RegionSpec region) {
        if (holder == null || holder.world == null || !holder.world.equalsIgnoreCase(worldName)
                || !Double.isFinite(holder.x) || !Double.isFinite(holder.y) || !Double.isFinite(holder.z)
                || !Float.isFinite(holder.yaw) || !Float.isFinite(holder.pitch) || region == null) {
            return false;
        }
        if (!region.contains(holder.x, holder.z)) return false;
        if (holder.y < region.minY() - 1 || holder.y > region.maxY() + 1) return false;
        World world = Bukkit.getWorld(holder.world);
        return world != null && holder.y >= world.getMinHeight() && holder.y < world.getMaxHeight()
                && SafetyGate.insideBorder(world, holder.x, holder.z, 0);
    }

    /** 启动/重载后按需提交少量点池候选；未配置 first-entry 时零操作。 */
    static void prewarm(XrConfig config, SpotPoolManager pools, Logger logger) {
        if (config == null || pools == null || pools.isClosed()) return;
        for (XrConfig.WorldFirstEntrySettings settings : config.worldFirstEntries().values()) {
            RegionSpec region = settings.region();
            if (Bukkit.getWorld(region.world()) == null || !pools.has(region.id())) continue;
            try {
                pools.scan(region.id(), Math.min(32, region.targetSize()));
            } catch (Throwable t) {
                logger.warning("按世界首次进入点池预热失败：" + region.id() + "：" + t.getMessage());
            }
        }
    }

    static void warnMissingWorlds(XrConfig config, Logger logger) {
        for (XrConfig.WorldFirstEntrySettings settings : config.worldFirstEntries().values()) {
            if (Bukkit.getWorld(settings.worldName()) == null) {
                logger.warning("按世界首次进入配置 " + settings.id() + " 的世界 "
                        + settings.worldName() + " 未加载，进入该世界时暂不触发");
            }
        }
    }

    static WorldFirstEntryService.SpotSource defaultSource(SpotPoolManager pools, RandomEngine engine) {
        return (player, uuid, region, timeoutMs) -> {
            if (region == null) return CompletableFuture.completedFuture(null);
            long timeout = Math.max(200L, timeoutMs);
            long started = System.currentTimeMillis();
            if (pools != null && !pools.isClosed() && pools.has(region.id())) {
                CompletableFuture<SearchTicket.LocationHolder> out = new CompletableFuture<>();
                findWithPool(pools, engine, uuid, region, started, timeout, out);
                return out.orTimeout(timeout + 150L, TimeUnit.MILLISECONDS)
                        .exceptionally(error -> null);
            }
            return liveSearch(engine, uuid, region, timeout);
        };
    }

    private static void findWithPool(SpotPoolManager pools, RandomEngine engine, UUID uuid,
                                     RegionSpec region, long started, long timeout,
                                     CompletableFuture<SearchTicket.LocationHolder> out) {
        if (out.isDone()) return;
        if (pools == null || pools.isClosed() || !pools.has(region.id())) {
            finishWithLive(engine, uuid, region, started, timeout, out);
            return;
        }
        PoolSpot ready;
        try {
            // 点池空时立即转实时搜索，不再先白等 600ms。
            ready = pools.acquireReady(region.id());
        } catch (Throwable t) {
            ready = null;
        }
        if (ready == null) {
            finishWithLive(engine, uuid, region, started, timeout, out);
            return;
        }
        final PoolSpot spot = ready;
        pools.confirm(spot).whenComplete((ok, error) -> {
            if (out.isDone()) return;
            if (Boolean.TRUE.equals(ok)) {
                out.complete(new SearchTicket.LocationHolder(spot.world(), spot.x(), spot.y(),
                        spot.z(), spot.yaw(), spot.pitch()));
                return;
            }
            finishWithLive(engine, uuid, region, started, timeout, out);
        });
    }

    private static void finishWithLive(RandomEngine engine, UUID uuid, RegionSpec region,
                                       long started, long timeout,
                                       CompletableFuture<SearchTicket.LocationHolder> out) {
        long remaining = timeout - (System.currentTimeMillis() - started);
        if (remaining > 200L && engine != null) {
            liveSearch(engine, uuid, region, Math.min(remaining, timeout))
                    .whenComplete((holder, err) -> {
                        if (!out.isDone()) out.complete(holder);
                    });
        } else if (!out.isDone()) {
            out.complete(null);
        }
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
