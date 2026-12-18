package com.xrwarp.claim.provider;

import com.xrwarp.claim.ClaimProvider;
import com.xrwarp.model.ClaimRef;
import com.xrwarp.testutil.BukkitBootstrap;
import com.xrwarp.testutil.Fakes;
import org.bukkit.Location;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 验证 RedProtect 8.x 与 Residence 新版 API 的反射兼容分支，同时保留旧版分支。 */
public final class ClaimProviderModernApiTest {

    @BeforeAll
    static void bootstrap() {
        BukkitBootstrap.install();
    }

    @Test
    void redProtectUsesModernApiGetRegion() {
        Fakes.FakeWorld fakeWorld = Fakes.world("world");
        Location loc = new Location(fakeWorld.proxy(), 1, 64, 1);
        FakeRegion region = new FakeRegion("modern-claim");
        RedProtectProvider provider = new RedProtectProvider(owner(),
                () -> new FakeRedProtectModernPlugin(new FakeRedProtectApi(region)));
        Optional<ClaimRef> claim = provider.claimAt(loc);
        assertTrue(claim.isPresent());
        assertEquals("redprotect", claim.get().providerId());
        assertEquals("modern-claim", claim.get().claimId());
    }

    @Test
    void redProtectFallsBackToManagerTopRegionAndLegacyGetRegion() {
        Fakes.FakeWorld fakeWorld = Fakes.world("world");
        Location loc = new Location(fakeWorld.proxy(), 1, 64, 1);
        FakeRegion topRegion = new FakeRegion("top-claim");
        ClaimProvider modernManager = new RedProtectProvider(owner(),
                () -> new FakeRedProtectManagerPlugin(new FakeTopRegionManager(topRegion)));
        assertEquals("top-claim", modernManager.claimAt(loc).orElseThrow().claimId());

        FakeRegion legacyRegion = new FakeRegion("legacy-claim");
        ClaimProvider legacyManager = new RedProtectProvider(owner(),
                () -> new FakeRedProtectManagerPlugin(new FakeLegacyRegionManager(legacyRegion)));
        assertEquals("legacy-claim", legacyManager.claimAt(loc).orElseThrow().claimId());
    }

    @Test
    void redProtectNoRegionAndIncompatibleApi() {
        Fakes.FakeWorld fakeWorld = Fakes.world("world");
        Location loc = new Location(fakeWorld.proxy(), 1, 64, 1);
        RedProtectProvider empty = new RedProtectProvider(owner(),
                () -> new FakeRedProtectModernPlugin(new FakeRedProtectApi(null)));
        assertTrue(empty.claimAt(loc).isEmpty());

        Map<String, Plugin> plugins = new HashMap<>();
        plugins.put("RedProtect", Fakes.fakePlugin("RedProtect", true));
        Runnable restore = Fakes.installServer(Map.of("world", fakeWorld.proxy()), new HashMap<>(), plugins, null);
        try {
            RedProtectProvider incompatible = new RedProtectProvider(owner(), FakeIncompatiblePlugin::new);
            assertThrows(IllegalStateException.class, () -> incompatible.claimAt(loc));
        } finally {
            restore.run();
        }
    }

    @Test
    void residenceUsesModernGetByLocAndLegacyGetResidence() {
        Fakes.FakeWorld fakeWorld = Fakes.world("world");
        Location loc = new Location(fakeWorld.proxy(), 1, 64, 1);
        UUID ownerId = UUID.fromString("12345678-1234-5678-9abc-def012345678");
        FakeResidence residence = new FakeResidence("home", ownerId);

        ResidenceProvider modern = new ResidenceProvider(owner(),
                () -> new FakeResidencePlugin(new FakeModernResidenceManager(residence)));
        ClaimRef modernRef = modern.claimAt(loc).orElseThrow();
        assertEquals("residence", modernRef.providerId());
        assertEquals("home:" + ownerId, modernRef.claimId());

        ResidenceProvider legacy = new ResidenceProvider(owner(),
                () -> new FakeResidencePlugin(new FakeLegacyResidenceManager(residence)));
        assertEquals("home:" + ownerId, legacy.claimAt(loc).orElseThrow().claimId());
    }

    @Test
    void residenceFallsBackToRmanagerFieldWhenGetterIsUnavailable() {
        Fakes.FakeWorld fakeWorld = Fakes.world("world");
        Location loc = new Location(fakeWorld.proxy(), 1, 64, 1);
        UUID ownerId = UUID.fromString("12345678-1234-5678-9abc-def012345678");
        FakeResidence residence = new FakeResidence("field-home", ownerId);
        Map<String, Plugin> plugins = new HashMap<>();
        plugins.put("Residence", Fakes.fakePlugin("Residence", true));
        Runnable restore = Fakes.installServer(Map.of("world", fakeWorld.proxy()), new HashMap<>(), plugins, null);
        try {
            ResidenceProvider provider = new ResidenceProvider(owner(),
                    () -> new FakeResidenceFieldPlugin(new FakeModernResidenceManager(residence)));
            ClaimRef ref = provider.claimAt(loc).orElseThrow();
            assertEquals("field-home:" + ownerId, ref.claimId());
        } finally {
            restore.run();
        }
    }

    @Test
    void residenceNoResidenceAndIncompatibleApi() {
        Fakes.FakeWorld fakeWorld = Fakes.world("world");
        Location loc = new Location(fakeWorld.proxy(), 1, 64, 1);
        ResidenceProvider empty = new ResidenceProvider(owner(),
                () -> new FakeResidencePlugin(new FakeModernResidenceManager(null)));
        assertTrue(empty.claimAt(loc).isEmpty());

        Map<String, Plugin> plugins = new HashMap<>();
        plugins.put("Residence", Fakes.fakePlugin("Residence", true));
        Runnable restore = Fakes.installServer(Map.of("world", fakeWorld.proxy()), new HashMap<>(), plugins, null);
        try {
            ResidenceProvider incompatible = new ResidenceProvider(owner(),
                    () -> new FakeResidencePlugin(new FakeIncompatibleResidenceManager()));
            assertThrows(IllegalStateException.class, () -> incompatible.claimAt(loc));
        } finally {
            restore.run();
        }
    }

    private static Plugin owner() {
        return Fakes.fakePlugin("XrWarp", true);
    }

    public static final class FakeRedProtectApi {
        private final FakeRegion region;

        public FakeRedProtectApi(FakeRegion region) {
            this.region = region;
        }

        public FakeRegion getRegion(Location location) {
            return region;
        }
    }

    public static final class FakeRedProtectModernPlugin {
        private final FakeRedProtectApi api;

        public FakeRedProtectModernPlugin(FakeRedProtectApi api) {
            this.api = api;
        }

        public FakeRedProtectApi getAPI() {
            return api;
        }
    }

    public static final class FakeRedProtectManagerPlugin {
        private final Object manager;

        public FakeRedProtectManagerPlugin(Object manager) {
            this.manager = manager;
        }

        public Object getRegionManager() {
            return manager;
        }
    }

    public static final class FakeTopRegionManager {
        private final FakeRegion region;

        public FakeTopRegionManager(FakeRegion region) {
            this.region = region;
        }

        public FakeRegion getTopRegion(Location location) {
            return region;
        }
    }

    public static final class FakeLegacyRegionManager {
        private final FakeRegion region;

        public FakeLegacyRegionManager(FakeRegion region) {
            this.region = region;
        }

        public FakeRegion getRegion(Location location) {
            return region;
        }
    }

    public static final class FakeRegion {
        private final String name;

        public FakeRegion(String name) {
            this.name = name;
        }

        public String getName() {
            return name;
        }
    }

    public static final class FakeIncompatiblePlugin {
    }

    public static final class FakeResidencePlugin {
        private final Object manager;

        public FakeResidencePlugin(Object manager) {
            this.manager = manager;
        }

        public Object getResidenceManager() {
            return manager;
        }
    }

    /** 模拟直接 getter 不可用（软依赖缺失触发 LinkageError）时只能读 rmanager 字段的 6.x 实例。 */
    public static final class FakeResidenceFieldPlugin {
        private final Object rmanager;

        public FakeResidenceFieldPlugin(Object manager) {
            this.rmanager = manager;
        }
    }

    public static final class FakeModernResidenceManager {
        private final FakeResidence residence;

        public FakeModernResidenceManager(FakeResidence residence) {
            this.residence = residence;
        }

        public FakeResidence getByLoc(Location location) {
            return residence;
        }
    }

    public static final class FakeLegacyResidenceManager {
        private final FakeResidence residence;

        public FakeLegacyResidenceManager(FakeResidence residence) {
            this.residence = residence;
        }

        public FakeResidence getResidence(Location location) {
            return residence;
        }
    }

    public static final class FakeIncompatibleResidenceManager {
    }

    public static final class FakeResidence {
        private final String name;
        private final UUID owner;

        public FakeResidence(String name, UUID owner) {
            this.name = name;
            this.owner = owner;
        }

        public String getName() {
            return name;
        }

        public UUID getOwnerUUID() {
            return owner;
        }
    }
}