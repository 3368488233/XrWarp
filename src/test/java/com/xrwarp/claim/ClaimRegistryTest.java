package com.xrwarp.claim;

import com.xrwarp.model.ClaimRef;
import com.xrwarp.testutil.BukkitBootstrap;
import com.xrwarp.testutil.Fakes;
import com.xrwarp.testutil.TestSupport;
import org.bukkit.Location;
import org.bukkit.World;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 多领地 provider 查询契约：任一命中即拒绝，查询异常必须 fail-closed 成哨兵 claim。 */
public final class ClaimRegistryTest {

    @BeforeAll
    static void bootstrap() {
        BukkitBootstrap.install();
    }

    @Test
    void queriesAllProvidersSkipsWorldGuardForNonRegionAndFailClosesOnError() {
        ClaimRegistry registry = new ClaimRegistry(Fakes.plugin(Fakes.tempFolder(),
                TestSupport.defaultYaml()));
        registry.register(null);
        AtomicBoolean available = new AtomicBoolean(true);
        registry.register(provider("broken-available", () -> {
            if (!available.get()) throw new IllegalStateException("availability boom");
            return true;
        }, false, loc -> Optional.empty()));
        registry.register(provider("lands", () -> true, true,
                loc -> Optional.of(new ClaimRef("lands", "land-1"))));
        registry.register(provider("worldguard", () -> true, true,
                loc -> Optional.of(new ClaimRef("worldguard", "spawn"))));
        registry.register(provider("disabled", () -> false, false, loc -> Optional.empty()));

        Fakes.FakeWorld world = Fakes.world("world");
        Map<String, World> worlds = new HashMap<>();
        worlds.put("world", world.proxy());
        Runnable restore = Fakes.installServer(worlds, new HashMap<>());
        try {
        Location loc = new Location(world.proxy(), 1, 64, 1);
        assertEquals(List.of("broken-available", "lands", "worldguard"),
                registry.availableProviders().stream().map(ClaimProvider::id).toList());
        assertTrue(registry.hasAvailableProvider());
        assertEquals(3, registry.availableProviderCount());
        assertTrue(registry.byId("lands").isPresent());
        assertTrue(registry.byId("missing").isEmpty());
        assertTrue(registry.byId(null).isEmpty());

        // 非区域查询跳过 worldguard，命中的第一个 claim 立即返回。
        ClaimRef nonRegion = registry.claimAtNonRegion(loc).orElseThrow();
        assertEquals("lands", nonRegion.providerId());
        assertEquals("land-1", nonRegion.claimId());
        assertEquals("land-1", registry.claimAt(loc).orElseThrow().claimId());

        ClaimRegistry wgOnly = new ClaimRegistry(Fakes.plugin(Fakes.tempFolder(),
                TestSupport.defaultYaml()));
        wgOnly.register(provider("worldguard", () -> true, true,
                l -> Optional.of(new ClaimRef("worldguard", "spawn"))));
        assertTrue(wgOnly.claimAtNonRegion(loc).isEmpty(), "WorldGuard 由 SafetyGate 单独处理");
        assertEquals("spawn", wgOnly.claimAt(loc).orElseThrow().claimId());
        available.set(false);
        // 缓存过期前不重新调用 available；清空缓存通过重新注册触发。
        registry.register(provider("late", () -> false, false, l -> Optional.empty()));
        assertFalse(registry.availableProviders().isEmpty());
        } finally {
            restore.run();
        }
    }

    @Test
    void providerExceptionBecomesSentinelAndNoProviderLookupIsSafe() {
        ClaimRegistry registry = new ClaimRegistry(Fakes.plugin(Fakes.tempFolder(),
                TestSupport.defaultYaml()));
        registry.register(provider("towny", () -> true, true, loc -> {
            throw new IllegalStateException("towny exploded");
        }));
        Runnable restore = Fakes.installServer(new HashMap<>(), new HashMap<>());
        try {
        Location loc = new Location(Fakes.world("world").proxy(), 5, 64, 5);
        ClaimRef ref = registry.claimAt(loc).orElseThrow();
        assertEquals("towny", ref.providerId());
        assertEquals("__provider_error__", ref.claimId());
        // 第二次异常累计连续错误计数，仍然 fail-closed。
        assertEquals("__provider_error__", registry.claimAtNonRegion(loc).orElseThrow().claimId());
        List<Map<String, Object>> diagnostics = registry.diagnostics();
        assertEquals(1, diagnostics.size());
        assertEquals("towny", diagnostics.get(0).get("id"));
        assertEquals(2, diagnostics.get(0).get("errors"));

        assertTrue(registry.claimAt(null).isEmpty());
        assertTrue(registry.claimAt(new Location(null, 0, 64, 0)).isEmpty());
        assertTrue(registry.claimAtNonRegion(null).isEmpty());
        } finally {
            restore.run();
        }
    }

    @Test
    void installedButUnavailableProviderStillFailsClosedAndDoesNotCountAsUsable() {
        ClaimRegistry registry = new ClaimRegistry(Fakes.plugin(Fakes.tempFolder(),
                TestSupport.defaultYaml()));
        registry.register(new ClaimProvider() {
            @Override public String id() { return "api-broken"; }
            @Override public boolean available() { return false; }
            @Override public boolean installed() { return true; }
            @Override public Optional<ClaimRef> claimAt(Location location) {
                throw new IllegalStateException("API broken");
            }
        });
        Runnable restore = Fakes.installServer(new HashMap<>(), new HashMap<>());
        try {
        assertFalse(registry.hasAvailableProvider(), "API 坏的 provider 不能算可查询");
        assertEquals(0, registry.availableProviderCount());
        Location loc = new Location(Fakes.world("world").proxy(), 0, 64, 0);
        assertEquals("__provider_error__", registry.claimAt(loc).orElseThrow().claimId());
        assertEquals("__provider_error__", registry.claimAtNonRegion(loc).orElseThrow().claimId());
        } finally {
            restore.run();
        }
    }

    private static ClaimProvider provider(String id, java.util.function.BooleanSupplier available,
                                          boolean installed,
                                          java.util.function.Function<Location, Optional<ClaimRef>> claim) {
        return new ClaimProvider() {
            @Override public String id() { return id; }
            @Override public boolean available() { return available.getAsBoolean(); }
            @Override public boolean installed() { return installed; }
            @Override public Optional<ClaimRef> claimAt(Location location) { return claim.apply(location); }
        };
    }
}