package com.xrwarp.random;

import com.xrwarp.config.XrConfig;
import com.xrwarp.testutil.BukkitBootstrap;
import com.xrwarp.testutil.TestSupport;
import org.bukkit.HeightMap;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.WorldBorder;
import org.bukkit.block.Block;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 维度感知安全落点、落脚/身体双规则与边界交集测试。 */
public final class DimensionSafetyTest {

    @Test
    void overworldSkipsLooseCoverAndRejectsForbiddenGround() {
        SafetyGate gate = new SafetyGate(config());

        FakeWorld flat = new FakeWorld(World.Environment.NORMAL, -64, 320);
        flat.height(0, 0, 64);
        flat.block(0, 64, 0, Material.SHORT_GRASS);
        flat.block(0, 63, 0, Material.GRASS_BLOCK);
        SafetyGate.LocalCheck ok = gate.inspectLocal(flat.proxy(), 0, 0, 30, 200);
        assertTrue(ok.safe());
        assertEquals(63, ok.groundY());
        assertEquals(SafetyGate.FailReason.NONE, ok.reason());

        FakeWorld water = new FakeWorld(World.Environment.NORMAL, -64, 320);
        water.height(0, 0, 64);
        water.block(0, 64, 0, Material.WATER);
        assertEquals(SafetyGate.FailReason.GROUND_FORBIDDEN,
                gate.inspectLocal(water.proxy(), 0, 0, 30, 200).reason());

        FakeWorld snow = new FakeWorld(World.Environment.NORMAL, -64, 320);
        snow.height(0, 0, 64);
        snow.block(0, 64, 0, Material.SNOW);
        snow.block(0, 63, 0, Material.STONE);
        assertEquals(63, gate.inspectLocal(snow.proxy(), 0, 0, 30, 200).groundY(),
                "薄雪层不是地面，应继续向下找到石头");
    }

    @Test
    void bodyRuleIsSeparateFromGroundRule() {
        SafetyGate gate = new SafetyGate(config());

        // 甜浆果丛不在落脚黑名单里，但占据身体格，必须在身体规则里被拦下。
        FakeWorld berryFeet = new FakeWorld(World.Environment.NORMAL, -64, 320);
        berryFeet.height(0, 0, 63);
        berryFeet.block(0, 63, 0, Material.GRASS_BLOCK);
        berryFeet.block(0, 64, 0, Material.SWEET_BERRY_BUSH);
        SafetyGate.LocalCheck blocked = gate.inspectLocal(berryFeet.proxy(), 0, 0, 30, 200);
        assertFalse(blocked.safe());
        assertEquals(SafetyGate.FailReason.BODY_BLOCKED, blocked.reason(),
                "身体黑名单方块必须独立于落脚黑名单拦下");
    }

    @Test
    void fencesCannotBeGroundAndSnowLayerDoesNotBlockFeet() {
        SafetyGate gate = new SafetyGate(config());
        FakeWorld fence = new FakeWorld(World.Environment.NORMAL, -64, 320);
        fence.height(0, 0, 64);
        fence.block(0, 64, 0, Material.OAK_FENCE);
        assertEquals(SafetyGate.FailReason.GROUND_FORBIDDEN,
                gate.inspectLocal(fence.proxy(), 0, 0, 30, 200).reason());

        FakeWorld snowy = new FakeWorld(World.Environment.NORMAL, -64, 320);
        snowy.height(0, 0, 64);
        snowy.block(0, 64, 0, Material.SNOW);
        snowy.block(0, 63, 0, Material.GRASS_BLOCK);
        snowy.block(0, 65, 0, Material.AIR);
        assertEquals(63, gate.inspectLocal(snowy.proxy(), 0, 0, 30, 200).groundY(),
                "厚雪下的草方块应可落脚，薄雪层按可穿过覆盖物处理");
    }

    @Test
    void neighborClearanceAndHeightLimits() {
        SafetyGate gate = new SafetyGate(config());

        FakeWorld neighbor = new FakeWorld(World.Environment.NORMAL, -64, 320);
        neighbor.height(0, 0, 64);
        neighbor.block(0, 64, 0, Material.SHORT_GRASS);
        neighbor.block(0, 63, 0, Material.GRASS_BLOCK);
        neighbor.height(1, 0, 65);
        neighbor.block(1, 64, 0, Material.STONE);
        assertEquals(SafetyGate.FailReason.NEIGHBOR_BLOCKED,
                gate.inspectLocal(neighbor.proxy(), 0, 0, 30, 200).reason());

        FakeWorld high = new FakeWorld(World.Environment.NORMAL, -64, 320);
        high.height(0, 0, 319);
        high.block(0, 319, 0, Material.STONE);
        assertEquals(SafetyGate.FailReason.SURFACE_OUT_OF_RANGE,
                gate.inspectLocal(high.proxy(), 0, 0, 30, 200).reason());
        assertEquals(SafetyGate.FailReason.HEIGHT_LIMIT,
                gate.inspectLocal(high.proxy(), 0, 0, 30, 320).reason());
    }

    @Test
    void netherSkipsBedrockRoofAndFindsCaveFloor() {
        SafetyGate gate = new SafetyGate(config());
        FakeWorld nether = new FakeWorld(World.Environment.NETHER, 0, 256);
        // 高度图故意返回基岩顶 120，验证下界不会直接采信高度图。
        nether.height(0, 0, 120);
        nether.block(0, 120, 0, Material.BEDROCK);
        nether.block(0, 110, 0, Material.NETHERRACK);
        nether.block(0, 111, 0, Material.AIR);
        nether.block(0, 112, 0, Material.AIR);
        // 洞顶实心方块 + 上方基岩封死：所有屋顶候选的头/脚被挡，应继续向下找到 110。
        nether.block(0, 116, 0, Material.NETHERRACK);
        nether.block(0, 117, 0, Material.NETHERRACK);
        nether.block(0, 118, 0, Material.NETHERRACK);
        SafetyGate.LocalCheck check = gate.inspectLocal(nether.proxy(), 0, 0, 0, 200);
        assertTrue(check.safe());
        assertEquals(110, check.groundY(), "下界必须避开基岩顶并找到洞穴地面");
        assertEquals(120, gate.effectiveBounds(World.Environment.NETHER, 0, 200).maxY(),
                "区域上限超过维度上限时按配置交集截断");
        assertEquals(5, gate.effectiveBounds(World.Environment.NETHER, 0, 200).minY());
    }

    @Test
    void endVoidAndBoundsIntersectionFailClosed() {
        SafetyGate gate = new SafetyGate(config());
        FakeWorld end = new FakeWorld(World.Environment.THE_END, 0, 256);
        end.height(0, 0, 0);
        assertEquals(SafetyGate.FailReason.SURFACE_OUT_OF_RANGE,
                gate.inspectLocal(end.proxy(), 0, 0, 30, 200).reason(),
                "末地虚空柱高度低于下限必须拒绝");

        SafetyGate.Bounds endBounds = gate.effectiveBounds(World.Environment.THE_END, 60, 300);
        assertEquals(60, endBounds.minY());
        assertEquals(200, endBounds.maxY());
        SafetyGate.Bounds normal = gate.effectiveBounds(World.Environment.NORMAL, 0, 400);
        assertEquals(0, normal.minY());
        assertEquals(400, normal.maxY());
        assertEquals(SafetyGate.FailReason.BOUNDS_INVALID,
                gate.inspectLocal(end.proxy(), 0, 0, 90, 20).reason());
    }

    @Test
    void effectiveBoundsCanBeOverriddenPerDimension() {
        YamlConfiguration yaml = TestSupport.defaultYaml();
        yaml.set("safety.environment.nether.min-y", 8);
        yaml.set("safety.environment.nether.max-y", 100);
        yaml.set("safety.environment.end.min-y", 40);
        yaml.set("safety.environment.end.max-y", 180);
        SafetyGate gate = new SafetyGate(new XrConfig(TestSupport.fakePlugin(yaml)));
        assertEquals(8, gate.effectiveBounds(World.Environment.NETHER, 0, 300).minY());
        assertEquals(100, gate.effectiveBounds(World.Environment.NETHER, 0, 300).maxY());
        assertEquals(40, gate.effectiveBounds(World.Environment.THE_END, 0, 300).minY());
        assertEquals(180, gate.effectiveBounds(World.Environment.THE_END, 0, 300).maxY());
    }

    private static XrConfig config() {
        return TestSupport.config(TestSupport.defaultYaml()).config();
    }

    private static final class FakeWorld {
        private final World.Environment env;
        private final int minY;
        private final int maxY;
        private final Map<String, Material> blocks = new HashMap<>();
        private final Map<String, Integer> heights = new HashMap<>();
        private World proxy;

        private FakeWorld(World.Environment env, int minY, int maxY) {
            this.env = env;
            this.minY = minY;
            this.maxY = maxY;
        }

        void block(int x, int y, int z, Material material) {
            blocks.put(x + "," + y + "," + z, material);
        }

        void height(int x, int z, int y) {
            heights.put(x + "," + z, y);
        }

        World proxy() {
            if (proxy != null) return proxy;
            BukkitBootstrap.install();
            WorldBorder border = (WorldBorder) Proxy.newProxyInstance(WorldBorder.class.getClassLoader(),
                    new Class<?>[]{WorldBorder.class}, (p, method, args) -> switch (method.getName()) {
                        case "getCenter" -> new Location(null, 0, 0, 0);
                        case "getSize" -> 100_000.0;
                        case "toString" -> "FakeBorder";
                        case "hashCode" -> System.identityHashCode(p);
                        case "equals" -> p == args[0];
                        default -> null;
                    });
            proxy = (World) Proxy.newProxyInstance(World.class.getClassLoader(),
                    new Class<?>[]{World.class}, (p, method, args) -> switch (method.getName()) {
                        case "getWorldBorder" -> border;
                        case "isChunkLoaded" -> true;
                        case "getEnvironment" -> env;
                        case "getMinHeight" -> minY;
                        case "getMaxHeight" -> maxY;
                        case "getName" -> "fake";
                        case "getHighestBlockYAt" -> {
                            int x = (Integer) args[0];
                            int z = (Integer) args[1];
                            yield heights.getOrDefault(x + "," + z, 0);
                        }
                        case "getBlockAt" -> blockProxy((Integer) args[0], (Integer) args[1], (Integer) args[2]);
                        case "toString" -> "FakeWorld";
                        case "hashCode" -> System.identityHashCode(p);
                        case "equals" -> p == args[0];
                        default -> null;
                    });
            return proxy;
        }

        private Block blockProxy(int x, int y, int z) {
            Material material = blocks.getOrDefault(x + "," + y + "," + z, Material.AIR);
            boolean passable = switch (material) {
                case AIR, SHORT_GRASS, TALL_GRASS, FERN, WATER, SNOW -> true;
                default -> material == Material.AIR;
            };
            return (Block) Proxy.newProxyInstance(Block.class.getClassLoader(),
                    new Class<?>[]{Block.class}, (p, method, args) -> switch (method.getName()) {
                        case "getType" -> material;
                        case "isPassable" -> passable;
                        case "toString" -> "FakeBlock[" + material + "]";
                        case "hashCode" -> System.identityHashCode(p);
                        case "equals" -> p == args[0];
                        default -> null;
                    });
        }
    }
}
