package com.xrwarp.random;

import com.xrwarp.claim.ClaimRegistry;
import com.xrwarp.config.XrConfig;
import com.xrwarp.scheduler.SchedulerAdapter;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.Biome;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadLocalRandom;

    /** 候选列按区块归属串行检查，全部结束后再异步查领地并完成 check。 */
    final class ProbeChunk {
        private final XrConfig config;
        private final SafetyGate safety;
        private final ClaimRegistry registry;
        private final BadSpotLedger ledger;
        private final SchedulerAdapter scheduler;
        private final SearchDiagnostics diagnostics;
        private final World world;
        private final int x;
        private final int z;
        private final int minY;
        private final int maxYLimit;
        private final BiomeRules biomeRules;
        private final int[][] candidates;
        private final int tried;
        private final CompletableFuture<?> owner;
        private final CompletableFuture<ProbeOutcome> check;
        private final int columns;
        private final int[] hitX;
        private final int[] hitY;
        private final int[] hitZ;
        private int hits;
        private int index;
        private boolean terrainFailed;
        private boolean biomeFailed;

        ProbeChunk(XrConfig config, SafetyGate safety, ClaimRegistry registry,
                   BadSpotLedger ledger, SchedulerAdapter scheduler,
                   SearchDiagnostics diagnostics, World world, int x, int z, int minY,
                   int maxYLimit, BiomeRules biomeRules, int[][] candidates, int tried,
                   CompletableFuture<?> owner, CompletableFuture<ProbeOutcome> check) {
            this.config = config;
            this.safety = safety;
            this.registry = registry;
            this.ledger = ledger;
            this.scheduler = scheduler;
            this.diagnostics = diagnostics;
            this.world = world;
            this.x = x;
            this.z = z;
            this.minY = minY;
            this.maxYLimit = maxYLimit;
            this.biomeRules = biomeRules;
            this.candidates = candidates;
            this.tried = tried;
            this.owner = owner;
            this.check = check;
            this.columns = Math.max(1, config.search().columnsPerChunk());
            this.hitX = new int[columns];
            this.hitY = new int[columns];
            this.hitZ = new int[columns];
        }

        void advance() {
            if (check.isDone() || owner.isDone()) return;
            if (index >= tried) {
                finish();
                return;
            }
            int[] col = candidates[index++];
            int cx = col[0];
            int cz = col[1];
            safety.inspectLocalAsync(world, cx, cz, minY, maxYLimit, scheduler)
                    .whenComplete((result, error) -> {
                if (check.isDone() || owner.isDone()) return;
                if (error != null || result == null || !result.safe()) {
                    terrainFailed = true;
                    advance();
                    return;
                }
                final int groundY = result.groundY();
                try {
                    scheduler.runAtChunk(world, cx >> 4, cz >> 4, () -> {
                        if (check.isDone() || owner.isDone()) return;
                        try {
                            if (biomeRules.filterEnabled() || biomeRules.weightEnabled()) {
                                Biome biome = world.getBiome(cx, groundY + 1, cz);
                                String biomeKey = biome == null ? "" : biome.getKey().getKey();
                                if ((biomeRules.filterEnabled() && !biomeRules.allows(biomeKey))
                                        || (biomeRules.weightEnabled()
                                        && ThreadLocalRandom.current().nextDouble()
                                        > biomeRules.acceptance(biomeKey))) {
                                    biomeFailed = true;
                                    advance();
                                    return;
                                }
                            }
                            hitX[hits] = cx;
                            hitY[hits] = groundY;
                            hitZ[hits] = cz;
                            hits++;
                            advance();
                        } catch (Throwable t) {
                            check.complete(ProbeOutcome.none(SearchDiagnostics.Reason.OTHER));
                        }
                    });
                } catch (Throwable t) {
                    check.complete(ProbeOutcome.none(SearchDiagnostics.Reason.OTHER));
                }
            });
        }

        private void finish() {
            diagnostics.columnsChecked(tried);
            if (hits == 0) {
                if (terrainFailed && ledger != null) {
                    ledger.recordFailure(world.getName(), x, z,
                            config.pool().badTtlSeconds(), config.pool().badFailureThreshold());
                }
                check.complete(ProbeOutcome.none(terrainFailed
                        ? SearchDiagnostics.Reason.TERRAIN
                        : biomeFailed ? SearchDiagnostics.Reason.BIOME
                        : SearchDiagnostics.Reason.TERRAIN));
                return;
            }
            final int hitCount = hits;
            try {
                scheduler.runAsync(() -> {
                    try {
                        for (int i = 0; i < hitCount; i++) {
                            if (owner.isDone() || check.isDone()) return;
                            Location location = new Location(world, hitX[i] + 0.5,
                                    hitY[i] + 1.0, hitZ[i] + 0.5);
                            if (!safety.wgAllows(registry, location)) continue;
                            if (registry.claimAtNonRegion(location).isPresent()) continue;
                            if (ledger != null) ledger.recordSuccess(world.getName(), hitX[i], hitZ[i]);
                            check.complete(ProbeOutcome.found(hitX[i], hitZ[i], hitY[i]));
                            return;
                        }
                        check.complete(ProbeOutcome.none(SearchDiagnostics.Reason.CLAIM));
                    } catch (Throwable t) {
                        check.complete(ProbeOutcome.none(SearchDiagnostics.Reason.OTHER));
                    }
                });
            } catch (Throwable t) {
                check.complete(ProbeOutcome.none(SearchDiagnostics.Reason.OTHER));
            }
        }
    }
