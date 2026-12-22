package com.xrwarp.random;

import com.xrwarp.claim.ClaimRegistry;
import com.xrwarp.config.XrConfig;
import com.xrwarp.scheduler.SchedulerAdapter;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.Biome;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 候选列并发检查：同区块多列同时投递到所属区域线程，哪一列先通过本地规则就先异步查领地，
 * 第一列通过即完成 check。所有方块/群系读取仍固定在区块所属线程，不跨区域读世界。
 */
final class ProbeChunk {
    private final XrConfig config;
    private final SafetyGate safety;
    private final ClaimRegistry registry;
    private final BadSpotLedger ledger;
    private final SchedulerAdapter scheduler;
    private final SearchDiagnostics diagnostics;
    private final World world;
    private final SearchWorldSnapshot snapshot;
    private final int x;
    private final int z;
    private final int minY;
    private final int maxYLimit;
    private final BiomeRules biomeRules;
    private final int[][] candidates;
    private final int tried;
    private final CompletableFuture<?> owner;
    private final CompletableFuture<ProbeOutcome> check;
    private final AtomicInteger remaining;
    private final AtomicBoolean finished = new AtomicBoolean();
    private final AtomicBoolean terrainFailed = new AtomicBoolean();
    private final AtomicBoolean biomeFailed = new AtomicBoolean();
    private final AtomicBoolean claimFailed = new AtomicBoolean();

    ProbeChunk(XrConfig config, SafetyGate safety, ClaimRegistry registry,
               BadSpotLedger ledger, SchedulerAdapter scheduler,
               SearchDiagnostics diagnostics, World world, int x, int z, int minY,
               int maxYLimit, BiomeRules biomeRules, int[][] candidates, int tried,
               CompletableFuture<?> owner, CompletableFuture<ProbeOutcome> check) {
        this(config, safety, registry, ledger, scheduler, diagnostics, world,
                SearchWorldSnapshot.capture(world), x, z, minY, maxYLimit, biomeRules,
                candidates, tried, owner, check);
    }

    ProbeChunk(XrConfig config, SafetyGate safety, ClaimRegistry registry,
               BadSpotLedger ledger, SchedulerAdapter scheduler,
               SearchDiagnostics diagnostics, World world, SearchWorldSnapshot snapshot,
               int x, int z, int minY, int maxYLimit, BiomeRules biomeRules,
               int[][] candidates, int tried, CompletableFuture<?> owner,
               CompletableFuture<ProbeOutcome> check) {
        this.config = config;
        this.safety = safety;
        this.registry = registry;
        this.ledger = ledger;
        this.scheduler = scheduler;
        this.diagnostics = diagnostics;
        this.world = world;
        this.snapshot = snapshot;
        this.x = x;
        this.z = z;
        this.minY = minY;
        this.maxYLimit = maxYLimit;
        this.biomeRules = biomeRules;
        this.candidates = candidates;
        this.tried = tried;
        this.owner = owner;
        this.check = check;
        this.remaining = new AtomicInteger(Math.max(0, tried));
    }

    void advance() {
        if (check.isDone() || owner.isDone()) return;
        if (tried <= 0) {
            finishNoHit();
            return;
        }
        for (int i = 0; i < tried; i++) {
            int[] col = candidates[i];
            if (col == null) {
                columnDone();
                continue;
            }
            startColumn(col[0], col[1]);
        }
    }

    private void startColumn(int cx, int cz) {
        if (check.isDone() || owner.isDone()) {
            columnDone();
            return;
        }
        safety.inspectLocalAsync(world, cx, cz, minY, maxYLimit, scheduler)
                .whenComplete((result, error) -> {
            if (check.isDone() || owner.isDone()) {
                columnDone();
                return;
            }
            if (error != null || result == null || !result.safe()) {
                terrainFailed.set(true);
                columnDone();
                return;
            }
            final int groundY = result.groundY();
            try {
                // 无论 Paper 还是 Folia，都调度到目标区块所属线程再读群系与查询领地。
                scheduler.runAtChunk(world, cx >> 4, cz >> 4,
                        () -> evaluateColumn(cx, cz, groundY));
            } catch (Throwable t) {
                failOther();
            }
        });
    }

    private void evaluateColumn(int cx, int cz, int groundY) {
        if (check.isDone() || owner.isDone()) {
            columnDone();
            return;
        }
        try {
            if (biomeRules.filterEnabled() || biomeRules.weightEnabled()) {
                Biome biome = world.getBiome(cx, groundY + 1, cz);
                String biomeKey = biome == null ? "" : biome.getKey().getKey();
                if ((biomeRules.filterEnabled() && !biomeRules.allows(biomeKey))
                        || (biomeRules.weightEnabled()
                        && ThreadLocalRandom.current().nextDouble()
                        > biomeRules.acceptance(biomeKey))) {
                    biomeFailed.set(true);
                    columnDone();
                    return;
                }
            }
            // 已在目标区块所属区域线程（Paper 为主线程）：直接查询领地，避免异步访问第三方 API。
            checkClaim(cx, cz, groundY);
        } catch (Throwable t) {
            failOther();
        }
    }

    private void checkClaim(int cx, int cz, int groundY) {
        if (check.isDone() || owner.isDone()) {
            columnDone();
            return;
        }
        try {
            Location location = new Location(world, cx + 0.5, groundY + 1.0, cz + 0.5);
            if (!safety.wgAllows(registry, location)
                    || registry.claimAtNonRegion(location).isPresent()) {
                claimFailed.set(true);
                columnDone();
                return;
            }
            if (ledger != null) ledger.recordSuccess(snapshot.worldName(), cx, cz);
            finishFound(cx, cz, groundY);
        } catch (Throwable t) {
            failOther();
        }
    }

    private void columnDone() {
        if (remaining.decrementAndGet() == 0) finishNoHit();
    }

    private void finishFound(int cx, int cz, int groundY) {
        if (!finished.compareAndSet(false, true)) return;
        diagnostics.columnsChecked(tried);
        check.complete(ProbeOutcome.found(cx, cz, groundY));
    }

    private void finishNoHit() {
        if (!finished.compareAndSet(false, true)) return;
        diagnostics.columnsChecked(tried);
        if (check.isDone() || owner.isDone()) return;
        if (terrainFailed.get() && ledger != null) {
            ledger.recordFailure(snapshot.worldName(), x, z,
                    config.pool().badTtlSeconds(), config.pool().badFailureThreshold());
        }
        SearchDiagnostics.Reason reason = terrainFailed.get()
                ? SearchDiagnostics.Reason.TERRAIN
                : biomeFailed.get() ? SearchDiagnostics.Reason.BIOME
                : claimFailed.get() ? SearchDiagnostics.Reason.CLAIM
                : SearchDiagnostics.Reason.TERRAIN;
        check.complete(ProbeOutcome.none(reason));
    }

    private void failOther() {
        if (!finished.compareAndSet(false, true)) return;
        diagnostics.columnsChecked(tried);
        check.complete(ProbeOutcome.none(SearchDiagnostics.Reason.OTHER));
    }
}
