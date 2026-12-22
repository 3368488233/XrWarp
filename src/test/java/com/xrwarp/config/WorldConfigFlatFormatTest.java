package com.xrwarp.config;

import com.xrwarp.random.BiomeRules;
import com.xrwarp.random.RegionSpec;
import com.xrwarp.testutil.TestSupport;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 新版 worlds.yml：顶层 key 就是真实世界名，一个世界一个配置块，
 * 该世界的 RTP、首次进入和单独传送费用全部写在下面，复制整块改世界名即可。
 */
public final class WorldConfigFlatFormatTest {

    @Test
    void bundledWorldsUseFlatPerWorldBlocksWithSwitches() throws Exception {
        YamlConfiguration bundled = YamlConfiguration.loadConfiguration(
                new File("src/main/resources/worlds.yml"));
        assertTrue(bundled.isConfigurationSection("world"), "顶层 world 就是一个完整世界配置块");
        assertTrue(bundled.contains("world.rtp-enabled"), "世界块应有独立 RTP 开关");
        assertTrue(bundled.contains("world.first-entry-enabled"), "世界块应有独立首次进入开关");
        assertFalse(bundled.contains("world.world"), "顶层 key 已是世界名，不再重复写 world 字段");
        assertFalse(bundled.isConfigurationSection("first-entry"), "不再使用顶层 first-entry 段");
        assertFalse(bundled.contains("world.enabled"), "不应再使用旧式无前缀 enabled");
        assertTrue(bundled.isConfigurationSection("world_nether"), "下界块应可直接复制修改");
        assertTrue(bundled.isConfigurationSection("world_the_end"), "末地块应可直接复制修改");
        String text = java.nio.file.Files.readString(java.nio.file.Path.of("src/main/resources/worlds.yml"));
        assertTrue(text.contains("rtp-cost:"), "默认模板应清楚展示每世界费用配置项");
        assertTrue(bundled.contains("world.rtp-cost"), "默认模板应显式展示单世界费用项");
        assertEquals(0.0, bundled.getDouble("world.rtp-cost"), 1e-9);
        assertTrue(bundled.contains("world.first-entry-shape"));

        XrConfig config = TestSupport.config(TestSupport.defaultYaml()).config();
        RegionSpec world = config.rtpRegions().get("world");
        assertNotNull(world);
        assertEquals("world", world.world());
        assertEquals(RegionSpec.Shape.SQUARE, world.shape());
        assertEquals(5000, world.centerX());
        assertEquals(5000, world.centerZ());
        assertEquals(0, world.minRadius());
        assertEquals(5000, world.maxRadius());
        assertTrue(world.contains(0, 0));
        assertTrue(world.contains(10000, 10000));
        assertFalse(world.contains(-1, 0));
        assertFalse(world.contains(10001, 5000));
        assertEquals(30, world.minY());
        assertEquals(200, world.maxY());
        assertFalse(config.rtpRegions().containsKey("world_nether"), "默认下界 RTP 应关闭");
        assertFalse(config.rtpRegions().containsKey("world_the_end"), "默认末地 RTP 应关闭");
        assertTrue(config.worldFirstEntries().isEmpty(), "默认不自动开启按世界首次进入");
        assertEquals(0.0, config.rtpCost("world", "world"), 1e-9);
        // 旧配置残留全局费用也必须被忽略：没有全局默认价，世界自己写 0 就是免费。
        YamlConfiguration legacyGlobal = TestSupport.defaultYaml();
        legacyGlobal.set("rtp.cost", 77.0);
        XrConfig legacyConfig = TestSupport.config(legacyGlobal).config();
        assertEquals(0.0, legacyConfig.rtpCost("world", "world"), 1e-9,
                "已移除的全局 rtp.cost 不得影响世界自己的 rtp-cost");
        assertEquals(0, config.teleportDelaySeconds("world", "world"));
        assertEquals(Boolean.TRUE, config.animationOverride("world", "world"));
    }

    @Test
    void flatWorldBlockConfiguresRtpFirstEntryDelayAnimationBiomesAndOwnCost() {
        YamlConfiguration yaml = TestSupport.defaultYaml();
        yaml.set("modules.join", false);
        yaml.set("modules.rtp", true);

        YamlConfiguration worlds = new YamlConfiguration();
        // 主世界：RTP 使用 square -5000..5000，单独定价 150，首次进入也开启。
        worlds.set("world.rtp-enabled", true);
        worlds.set("world.rtp-shape", "square");
        worlds.set("world.rtp-min-x", -5000);
        worlds.set("world.rtp-max-x", 5000);
        worlds.set("world.rtp-min-z", -5000);
        worlds.set("world.rtp-max-z", 5000);
        worlds.set("world.rtp-min-y", 30);
        worlds.set("world.rtp-max-y", 200);
        worlds.set("world.rtp-pool-size", 9);
        worlds.set("world.rtp-cost", 150.0);
        worlds.set("world.rtp-teleport-delay-seconds", 2);
        worlds.set("world.rtp-animation", false);
        worlds.set("world.rtp-biomes", List.of("plains", "forest"));
        worlds.set("world.rtp-biome-weights.plains", 3.0);
        worlds.set("world.first-entry-enabled", true);
        worlds.set("world.first-entry-shape", "square");
        worlds.set("world.first-entry-min-x", -4000);
        worlds.set("world.first-entry-max-x", 4000);
        worlds.set("world.first-entry-min-z", -4000);
        worlds.set("world.first-entry-max-z", 4000);
        worlds.set("world.first-entry-min-y", 40);
        worlds.set("world.first-entry-max-y", 180);
        worlds.set("world.first-entry-pool-size", 6);
        worlds.set("world.first-entry-timeout-seconds", 2.5);
        worlds.set("world.first-entry-send-message", false);
        worlds.set("world.first-entry-biomes", List.of("plains"));

        // 下界：只开 RTP，中心/半径写法，免费，继承全局延迟。
        worlds.set("world_nether.rtp-enabled", true);
        worlds.set("world_nether.rtp-center-x", 10);
        worlds.set("world_nether.rtp-center-z", -20);
        worlds.set("world_nether.rtp-min-distance", 100);
        worlds.set("world_nether.rtp-max-distance", 900);
        worlds.set("world_nether.rtp-min-y", 20);
        worlds.set("world_nether.rtp-max-y", 110);
        worlds.set("world_nether.rtp-cost", 0.0);
        worlds.set("world_nether.first-entry-enabled", false);

        // 末地：只开首次进入，RTP 关闭；未写费用不参与 RTP。
        worlds.set("world_the_end.rtp-enabled", false);
        worlds.set("world_the_end.first-entry-enabled", true);
        worlds.set("world_the_end.first-entry-shape", "rectangle");
        worlds.set("world_the_end.first-entry-min-x", -1000);
        worlds.set("world_the_end.first-entry-max-x", 1000);
        worlds.set("world_the_end.first-entry-min-z", 0);
        worlds.set("world_the_end.first-entry-max-z", 2000);

        // 全关世界：两套配置都不生效。
        worlds.set("world_disabled.rtp-enabled", false);
        worlds.set("world_disabled.first-entry-enabled", false);

        XrConfig config = TestSupport.config(yaml).config();
        config.applySnapshot(config.prepareSnapshot(yaml, worlds, new YamlConfiguration()));

        RegionSpec world = config.rtpRegions().get("world");
        assertNotNull(world);
        assertEquals("world", world.world());
        assertEquals(RegionSpec.Shape.SQUARE, world.shape());
        assertTrue(world.contains(-5000, -5000));
        assertTrue(world.contains(5000, 5000));
        assertFalse(world.contains(5001, 0));
        assertEquals(9, world.targetSize());
        assertEquals(30, world.minY());
        assertEquals(200, world.maxY());
        assertEquals(150.0, config.rtpCost("world", "world"), 1e-9);
        assertEquals(2, config.teleportDelaySeconds("world", "world"));
        assertEquals(Boolean.FALSE, config.animationOverride("world", "world"));
        assertTrue(config.animationDisabledForWorld("world", "world"));
        BiomeRules rules = config.biomeRules("world");
        assertTrue(rules.filterEnabled());
        assertTrue(rules.allows("plains"));
        assertTrue(rules.allows("minecraft:forest"));
        assertFalse(rules.allows("desert"));
        assertTrue(rules.weightEnabled());

        RegionSpec nether = config.rtpRegions().get("world_nether");
        assertNotNull(nether);
        assertEquals("world_nether", nether.world());
        assertEquals(10, nether.centerX());
        assertEquals(-20, nether.centerZ());
        assertEquals(100, nether.minRadius());
        assertEquals(900, nether.maxRadius());
        assertEquals(20, nether.minY());
        assertEquals(110, nether.maxY());
        assertEquals(0.0, config.rtpCost("world_nether", "world_nether"), 1e-9,
                "显式 rtp-cost: 0 表示该世界免费");
        assertEquals(0, config.teleportDelaySeconds("world_nether", "world_nether"));
        assertNull(config.animationOverride("world_nether", "world_nether"),
                "未写 rtp-animation 时应返回 null 跟随全局开关");

        assertFalse(config.rtpRegions().containsKey("world_the_end"));
        assertFalse(config.rtpRegions().containsKey("world_disabled"));
        assertEquals(0.0, config.rtpCost("world_the_end", "world_the_end"), 1e-9,
                "未写 rtp-cost 的世界默认免费");

        XrConfig.WorldFirstEntrySettings fe = config.worldFirstEntry("world");
        assertNotNull(fe);
        assertEquals("first-entry:world", fe.regionId());
        assertEquals("world", fe.worldName());
        assertEquals(2500, fe.timeoutMs());
        assertFalse(fe.sendMessage());
        assertEquals(RegionSpec.Shape.SQUARE, fe.region().shape());
        assertTrue(fe.region().contains(-4000, -4000));
        assertTrue(fe.region().contains(4000, 4000));
        assertFalse(fe.region().contains(4001, 0));
        assertEquals(40, fe.region().minY());
        assertEquals(180, fe.region().maxY());
        assertEquals(6, fe.region().targetSize());
        assertTrue(config.biomeRules("first-entry:world").allows("plains"));
        assertFalse(config.biomeRules("first-entry:world").allows("desert"));

        XrConfig.WorldFirstEntrySettings end = config.worldFirstEntry("world_the_end");
        assertNotNull(end);
        assertEquals("first-entry:world_the_end", end.regionId());
        assertEquals(RegionSpec.Shape.RECTANGLE, end.region().shape());
        assertTrue(end.region().contains(-1000, 0));
        assertTrue(end.region().contains(1000, 2000));
        assertFalse(end.region().contains(1001, 2000));
        assertNull(config.worldFirstEntry("world_nether"));
        assertNull(config.worldFirstEntry("world_disabled"));
        // 首次进入配置绝不能混进 RTP 区域。
        assertFalse(config.rtpRegions().containsKey("first-entry"));
        assertFalse(config.rtp().worlds().containsKey("first-entry"));
    }

    @Test
    void negativeOrInvalidRtpCostFallsBackToFreeWithoutGlobalInheritance() {
        YamlConfiguration yaml = TestSupport.defaultYaml();
        yaml.set("modules.join", false);
        yaml.set("rtp.cost", 33.0); // 旧配置残留：必须被忽略，不能恢复隐式全局价格
        YamlConfiguration worlds = new YamlConfiguration();
        worlds.set("world.rtp-enabled", true);
        worlds.set("world.rtp-cost", -1);
        worlds.set("world_nether.rtp-enabled", true);
        worlds.set("world_nether.rtp-cost", "not-a-number");
        XrConfig config = TestSupport.config(yaml).config();
        config.applySnapshot(config.prepareSnapshot(yaml, worlds, new YamlConfiguration()));
        assertEquals(0.0, config.rtpCost("world", "world"), 1e-9,
                "负数费用不得收费，也不得继承旧全局价格，按免费处理");
        assertEquals(0.0, config.rtpCost("world_nether", "world_nether"), 1e-9,
                "非法费用不得收费，也不得继承旧全局价格，按免费处理");
        assertEquals(0.0, config.rtpCost("unknown", "unknown"), 1e-9);
    }

    @Test
    void flatWorldBlockOverridesLegacyFirstEntryForSameWorld() {
        YamlConfiguration yaml = TestSupport.defaultYaml();
        yaml.set("modules.join", false);
        yaml.set("modules.rtp", false);
        YamlConfiguration worlds = new YamlConfiguration();
        // 旧版顶层 first-entry 仍存在时，新版世界块的显式配置优先，不能新旧混用范围。
        worlds.set("first-entry.world_the_end.world", "world_the_end");
        worlds.set("first-entry.world_the_end.shape", "circle");
        worlds.set("first-entry.world_the_end.min-radius", 10);
        worlds.set("first-entry.world_the_end.max-radius", 20);
        worlds.set("first-entry.world_the_end.min-y", 40);
        worlds.set("first-entry.world_the_end.max-y", 60);
        worlds.set("first-entry.world_the_end.biomes", List.of("desert"));
        worlds.set("world_the_end.first-entry-enabled", true);
        worlds.set("world_the_end.first-entry-shape", "square");
        worlds.set("world_the_end.first-entry-min-x", -100);
        worlds.set("world_the_end.first-entry-max-x", 100);
        worlds.set("world_the_end.first-entry-min-z", -100);
        worlds.set("world_the_end.first-entry-max-z", 100);
        worlds.set("world_the_end.first-entry-min-y", 30);
        worlds.set("world_the_end.first-entry-max-y", 90);
        worlds.set("world_the_end.first-entry-biomes", List.of("plains"));

        XrConfig config = TestSupport.config(yaml).config();
        config.applySnapshot(config.prepareSnapshot(yaml, worlds, new YamlConfiguration()));
        XrConfig.WorldFirstEntrySettings end = config.worldFirstEntry("world_the_end");
        assertNotNull(end);
        assertEquals("first-entry:world_the_end", end.regionId());
        assertEquals(RegionSpec.Shape.SQUARE, end.region().shape());
        assertEquals(100, end.region().maxRadius());
        assertEquals(90, end.region().maxY());
        BiomeRules rules = config.biomeRules("first-entry:world_the_end");
        assertTrue(rules.allows("plains"), "新版 first-entry-biomes 必须覆盖旧版同世界配置");
        assertFalse(rules.allows("desert"), "不得混用被新版覆盖的旧版 first-entry 群系规则");
    }
}
