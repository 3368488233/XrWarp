package com.xrwarp.config;

import com.xrwarp.random.BiomeRules;
import com.xrwarp.random.RegionSpec;
import com.xrwarp.testutil.TestSupport;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** worlds.yml 的按世界首次进入：三个世界独立、square 边界 10000×10000、且不污染 RTP 目标。 */
public final class WorldFirstEntryConfigTest {

    @Test
    void bundledConfigHasNoActiveFirstEntryAndMessagesProvideDefaultKey() {
        XrConfig config = TestSupport.config(TestSupport.defaultYaml()).config();
        assertTrue(config.worldFirstEntries().isEmpty(), "默认配置不应自动开启按世界首次进入");
        assertTrue(config.worldFirstEntryRegions().isEmpty());
        assertNull(config.worldFirstEntry("world"));
        String messages = readText("src/main/resources/messages.yml");
        assertTrue(messages.contains("world-first-entry:"), "messages.yml 应包含独立成功文案段");
        assertTrue(messages.contains("你第一次来到这个世界"), "成功文案键应可外部化配置");
    }

    @Test
    void threeWorldsAreIndependentAndSquareBoundsCoverExactSide() {
        YamlConfiguration yaml = TestSupport.defaultYaml();
        yaml.set("modules.join", false);
        yaml.set("modules.rtp", false);
        YamlConfiguration worlds = new YamlConfiguration();
        worlds.set("world.world", "world");
        worlds.set("world.shape", "circle");
        worlds.set("world.min-radius", 100);
        worlds.set("world.max-radius", 500);
        worlds.set("world.world", "world");
        // 主世界：square + 绝对边界 -5000..5000 = 边长 10000 的正方形。
        worlds.set("first-entry.world.world", "world");
        worlds.set("first-entry.world.shape", "square");
        worlds.set("first-entry.world.min-x", -5000);
        worlds.set("first-entry.world.max-x", 5000);
        worlds.set("first-entry.world.min-z", -5000);
        worlds.set("first-entry.world.max-z", 5000);
        worlds.set("first-entry.world.min-y", 30);
        worlds.set("first-entry.world.max-y", 200);
        worlds.set("first-entry.world.pool-size", 6);
        worlds.set("first-entry.world.timeout-ms", 2000);
        worlds.set("first-entry.world.send-message", false);
        worlds.set("first-entry.world.biomes", java.util.List.of("plains", "forest"));
        // 下界：center/radius 形式（0..5000 切比雪夫半径），高度压到安全区。
        worlds.set("first-entry.nether.world", "world_nether");
        worlds.set("first-entry.nether.shape", "square");
        worlds.set("first-entry.nether.center-x", 0);
        worlds.set("first-entry.nether.center-z", 0);
        worlds.set("first-entry.nether.min-radius", 0);
        worlds.set("first-entry.nether.max-radius", 5000);
        worlds.set("first-entry.nether.min-y", 20);
        worlds.set("first-entry.nether.max-y", 110);
        // 末地：rectangle 形式独立工作。
        worlds.set("first-entry.end.world", "world_the_end");
        worlds.set("first-entry.end.shape", "rectangle");
        worlds.set("first-entry.end.min-x", -1000);
        worlds.set("first-entry.end.max-x", 1000);
        worlds.set("first-entry.end.min-z", 0);
        worlds.set("first-entry.end.max-z", 2000);
        worlds.set("first-entry.end.min-y", 40);
        worlds.set("first-entry.end.max-y", 180);
        // 禁用项不进入活动表。
        worlds.set("first-entry.disabled.world", "world_disabled");
        worlds.set("first-entry.disabled.enabled", false);

        XrConfig config = TestSupport.config(TestSupport.defaultYaml()).config();
        config.applySnapshot(config.prepareSnapshot(yaml, worlds,
                YamlConfiguration.loadConfiguration(new File("src/main/resources/messages.yml"))));

        Map<String, XrConfig.WorldFirstEntrySettings> entries = config.worldFirstEntries();
        assertEquals(3, entries.size());
        assertTrue(entries.containsKey("first-entry:world"));
        assertTrue(entries.containsKey("first-entry:nether"));
        assertTrue(entries.containsKey("first-entry:end"));
        assertFalse(entries.containsKey("first-entry:disabled"));

        // first-entry 绝不能成为普通 RTP 目标或 /xrwarp rtp 可选项。
        assertFalse(config.rtpRegions().containsKey("first-entry"));
        assertFalse(config.rtp().worlds().containsKey("first-entry"));
        assertFalse(config.regions().containsKey("first-entry:world"));
        assertTrue(config.worldFirstEntryRegions().containsKey("first-entry:world"));
        assertTrue(config.rtp().worlds().containsKey("world"), "同文件普通 RTP 目标仍正常解析");

        XrConfig.WorldFirstEntrySettings world = config.worldFirstEntry("WORLD");
        assertNotNull(world);
        assertEquals("first-entry:world", world.regionId());
        assertEquals(2000, world.timeoutMs());
        assertFalse(world.sendMessage());
        RegionSpec worldRegion = world.region();
        assertEquals(RegionSpec.Shape.SQUARE, worldRegion.shape());
        assertEquals("world", worldRegion.world());
        assertEquals(0, worldRegion.centerX());
        assertEquals(0, worldRegion.centerZ());
        assertEquals(0, worldRegion.minRadius());
        assertEquals(5000, worldRegion.maxRadius());
        assertEquals(6, worldRegion.targetSize());
        assertTrue(worldRegion.contains(-5000, -5000));
        assertTrue(worldRegion.contains(5000, 5000));
        assertFalse(worldRegion.contains(5001, 0));
        assertFalse(worldRegion.contains(0, -5001));

        XrConfig.WorldFirstEntrySettings nether = config.worldFirstEntry("world_nether");
        assertNotNull(nether);
        assertEquals(3000, nether.timeoutMs());
        assertTrue(nether.sendMessage());
        assertEquals("first-entry:nether", nether.regionId());
        assertEquals(5000, nether.region().maxRadius());
        assertEquals(110, nether.region().maxY());
        assertEquals(Math.min(8, config.pool().targetSize()), nether.region().targetSize(),
                "未显式配置时应使用较轻的首次进入默认库存");

        XrConfig.WorldFirstEntrySettings end = config.worldFirstEntry("world_the_end");
        assertNotNull(end);
        assertEquals(RegionSpec.Shape.RECTANGLE, end.region().shape());
        assertTrue(end.region().contains(-1000, 0));
        assertTrue(end.region().contains(1000, 2000));
        assertFalse(end.region().contains(1001, 2000));
        assertFalse(end.region().contains(0, -1));
        assertNull(config.worldFirstEntry("world_disabled"));

        // 采样 2000 次都必须在正方形内（边长 10000）。
        RegionSpec worldSpec = config.worldFirstEntryRegions().get("first-entry:world");
        int[] point = new int[2];
        ThreadLocalRandom random = ThreadLocalRandom.current();
        boolean sawOuter = false;
        for (int i = 0; i < 2000; i++) {
            assertTrue(worldSpec.sampleInto(random, point));
            assertTrue(point[0] >= -5000 && point[0] <= 5000, "x 越界：" + point[0]);
            assertTrue(point[1] >= -5000 && point[1] <= 5000, "z 越界：" + point[1]);
            if (Math.abs(point[0]) > 4000 || Math.abs(point[1]) > 4000) sawOuter = true;
        }
        assertTrue(sawOuter, "采样应覆盖到方形外圈，而不是全部堆在中心");

        // 群系规则按 first-entry 区域 id 找到对应子段。
        BiomeRules rules = config.biomeRules("first-entry:world");
        assertTrue(rules.filterEnabled());
        assertTrue(rules.allows("plains"));
        assertTrue(rules.allows("minecraft:forest"));
        assertFalse(rules.allows("desert"));
    }

    private static String readText(String path) {
        try {
            return java.nio.file.Files.readString(java.nio.file.Path.of(path));
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
