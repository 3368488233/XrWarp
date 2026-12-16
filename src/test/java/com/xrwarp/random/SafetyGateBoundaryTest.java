package com.xrwarp.random;

import com.xrwarp.config.XrConfig;
import com.xrwarp.testutil.BukkitBootstrap;
import com.xrwarp.testutil.TestSupport;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.WorldBorder;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** SafetyGate 世界边界、负 min-y、headroom=0、未加载区块与 WorldGuard 规则边界。 */
public final class SafetyGateBoundaryTest {

    @Test
    void worldBorderZeroAndInvalidValuesFailClosed() {
        assertFalse(SafetyGate.insideBorder(0, 0, 0, 0, 0, 0), "边界尺寸 0 必须失败关闭");
        assertFalse(SafetyGate.insideBorder(0, 0, 0, 0, -1, 0));
        assertFalse(SafetyGate.insideBorder(0, 0, 0, 0, Double.NaN, 0));
        assertFalse(SafetyGate.insideBorder(0, 0, 0, 0, Double.POSITIVE_INFINITY, 0));
        assertFalse(SafetyGate.insideBorder(Double.NaN, 0, 0, 0, 100, 0));
        assertFalse(SafetyGate.insideBorder(0, Double.POSITIVE_INFINITY, 0, 0, 100, 0));
        assertFalse(SafetyGate.insideBorder(0, 0, Double.NaN, 0, 100, 0));
        assertFalse(SafetyGate.insideBorder(0, 0, 0, 0, 100, -1));
        assertFalse(SafetyGate.insideBorder(0, 0, 0, 0, 100, Double.NaN));
        assertFalse(SafetyGate.insideBorder(0, 0, 0, 0, 100, 60), "边界余量超过半径不能通过");
        assertTrue(SafetyGate.insideBorder(50, -50, 0, 0, 100, 0), "x/z 在闭区间边界上合法");
        assertFalse(SafetyGate.insideBorder(50.0001, 0, 0, 0, 100, 0));
        assertTrue(SafetyGate.insideBorder(0, 0, 0, 0, 100, 50));
        assertFalse(SafetyGate.insideBorder(1, 0, 0, 0, 100, 50));
        assertTrue(SafetyGate.insideBorder(0, 0, 0, 0, 100, 0));
    }

    @Test
    void negativeMinHeightAndZeroHeadroomNeedTwoBlocks() {
        assertTrue(SafetyGate.fitsWorldFeet(-64, -64, 320));
        assertFalse(SafetyGate.fitsWorldFeet(-64.5, -64, 320));
        assertFalse(SafetyGate.fitsWorldFeet(-65, -64, 320));
        assertTrue(SafetyGate.fitsWorldFeet(318, -64, 320));
        assertFalse(SafetyGate.fitsWorldFeet(318.5, -64, 320));

        assertFalse(SafetyGate.fitsWorldHeight(318, 0, 320), "headroom=0 仍必须给脚和头留两格");
        assertTrue(SafetyGate.fitsWorldHeight(317, 0, 320));
        assertFalse(SafetyGate.fitsWorldHeight(318, -3, 320), "负 headroom 按两格处理");
        assertTrue(SafetyGate.fitsWorldHeight(317, -3, 320));
        assertTrue(SafetyGate.fitsWorldHeight(316, 3, 320));
        assertFalse(SafetyGate.fitsWorldHeight(317, 3, 320));
        assertFalse(SafetyGate.fitsWorldHeight(-64, 0, -62));
        assertTrue(SafetyGate.fitsWorldHeight(-64, 0, -61));
    }

    @Test
    void unloadedChunkAndWorldBorderProxyPathsReturnUnsafe() throws Exception {
        XrConfig config = TestSupport.config(TestSupport.defaultYaml()).config();
        SafetyGate gate = new SafetyGate(config);
        assertEquals(SafetyGate.UNSAFE, gate.checkLocal(null, 0, 0, -64, 320));

        World borderMissing = worldProxy(null, 0, 1000, -64, 320, false);
        assertEquals(SafetyGate.UNSAFE, gate.checkLocal(borderMissing, 0, 0, -64, 320));

        World zeroBorder = worldProxy(border(0, 0, 0), 0, 0, -64, 320, true);
        assertEquals(SafetyGate.UNSAFE, gate.checkLocal(zeroBorder, 0, 0, -64, 320),
                "零边界必须在加载区块之前失败关闭");

        World unloadedChunk = worldProxy(border(0, 0, 1000), 0, 1000, -64, 320, false);
        assertEquals(SafetyGate.UNSAFE, gate.checkLocal(unloadedChunk, 123, -200, -64, 320),
                "区块未加载时绝不能同步读盘，直接判不安全");

        assertFalse(SafetyGate.fitsWorldFeet(null, 64));
        assertTrue(SafetyGate.fitsWorldFeet(worldProxy(border(0, 0, 1000), 0, 1000, -64, 320, false), 64));
        assertFalse(SafetyGate.fitsWorldFeet(worldProxy(border(0, 0, 1000), 0, 1000, -64, 320, false), -64.1));

        assertFalse(SafetyGate.insideBorder(null, 0, 0, 0));
        assertFalse(SafetyGate.insideBorder(worldProxy(null, 0, 1000, -64, 320, false), 0, 0, 0));
        assertFalse(SafetyGate.insideBorder(worldProxy(border(Double.NaN, 0, 1000), 0, 1000, -64, 320, true), 0, 0, 0));
        assertTrue(SafetyGate.insideBorder(worldProxy(border(0, 0, 1000), 0, 1000, -64, 320, true), 10, 10, 5));
    }

    @Test
    void worldGuardModesRespectBlockedAndAllowLists() {
        assertTrue(SafetyGate.wgRegionAllowed("allow-all", null, Set.of(), Set.of()));
        assertTrue(SafetyGate.wgRegionAllowed("allow-all", "  ", Set.of(), Set.of("spawn")));
        assertFalse(SafetyGate.wgRegionAllowed("allow-all", "spawn", Set.of(), Set.of("spawn")),
                "allow-all 下 blocked 仍然优先");
        assertTrue(SafetyGate.wgRegionAllowed("allow-all", "other", Set.of(), Set.of("spawn")));
        assertFalse(SafetyGate.wgRegionAllowed("block-all", "other", Set.of("spawn"), Set.of()),
                "block-all 下不在白名单必须拒绝");
        assertTrue(SafetyGate.wgRegionAllowed("block-all", "spawn", Set.of("spawn"), Set.of()));
        assertFalse(SafetyGate.wgRegionAllowed("block-all", "spawn", Set.of("spawn"), Set.of("spawn")));
        assertTrue(SafetyGate.wgRegionAllowed("block-all", "spawn,other", Set.of("spawn", "other"), Set.of()));
        assertTrue(SafetyGate.wgRegionAllowed("unknown", "spawn", null, null));
        assertFalse(SafetyGate.wgRegionAllowed("unknown", "spawn", null, Set.of("spawn")));
    }

    private static WorldBorder border(double centerX, double centerZ, double size) {
        return (WorldBorder) Proxy.newProxyInstance(WorldBorder.class.getClassLoader(),
                new Class<?>[]{WorldBorder.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "getCenter" -> new Location(null, centerX, 0, centerZ);
                    case "getSize" -> size;
                    case "toString" -> "FakeBorder";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> null;
                });
    }

    private static World worldProxy(WorldBorder border, int centerX, int centerZ,
                                    int minHeight, int maxHeight, boolean chunkLoaded) {
        BukkitBootstrap.install();
        return (World) Proxy.newProxyInstance(World.class.getClassLoader(),
                new Class<?>[]{World.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "getWorldBorder" -> border;
                    case "isChunkLoaded" -> chunkLoaded;
                    case "getMinHeight" -> minHeight;
                    case "getMaxHeight" -> maxHeight;
                    case "getName" -> "world";
                    case "toString" -> "FakeWorld";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> null;
                });
    }
}
