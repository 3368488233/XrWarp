package com.xrwarp.config;

import com.xrwarp.testutil.TestSupport;
import org.bukkit.Material;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 新增配置域测试：维度边界、双黑名单兼容、同区块多列、背压阈值、点池需求/退避、权限冷却修正。 */
public final class ConfigExtensionsTest {

    @Test
    void defaultsMatchDocumentedValues() {
        XrConfig config = TestSupport.config(TestSupport.defaultYaml()).config();
        XrConfig.SearchSettings search = config.search();
        assertEquals(3, search.columnsPerChunk());
        assertEquals(24, search.maxGlobalChunkLoads());
        assertEquals(17.0, search.pressureLowTps());
        assertEquals(40.0, search.pressureHighMspt());

        XrConfig.PoolSettings pool = config.pool();
        assertEquals(2, pool.badFailureThreshold());
        assertTrue(pool.demandOnly());
        assertEquals(60, pool.demandWindowSeconds());
        assertEquals(30, pool.failureBackoffSeconds());

        XrConfig.EnvironmentBounds env = config.environmentBounds();
        assertEquals(5, env.netherMinY());
        assertEquals(120, env.netherMaxY());
        assertEquals(30, env.endMinY());
        assertEquals(200, env.endMaxY());

        Set<Material> ground = config.forbiddenBlocks();
        assertTrue(ground.contains(Material.BEDROCK));
        assertTrue(ground.contains(Material.LAVA));
        assertTrue(ground.contains(Material.POWDER_SNOW));
        Set<Material> body = config.unsafeBodyBlocks();
        assertTrue(body.contains(Material.SWEET_BERRY_BUSH));
        assertTrue(body.contains(Material.CAMPFIRE));
        assertTrue(body.contains(Material.SOUL_CAMPFIRE));
        assertTrue(body.contains(Material.LAVA));
        assertFalse(body.contains(Material.BEDROCK), "基岩在落脚名单而非身体名单");
    }

    @Test
    void legacyGroundListStillWorksAndUnknownNamesAreIgnored() {
        YamlConfiguration yaml = TestSupport.defaultYaml();
        yaml.set("safety.unsafe-ground-blocks", null);
        yaml.set("safety.forbidden-blocks", List.of("STONE", "NOT_A_BLOCK", "  "));
        XrConfig config = TestSupport.config(yaml).config();
        assertEquals(Set.of(Material.STONE), config.forbiddenBlocks());
        assertTrue(config.unsafeBodyBlocks().contains(Material.SWEET_BERRY_BUSH),
                "旧配置没有 body 键时仍使用内置危险身体方块");

        YamlConfiguration yaml2 = TestSupport.defaultYaml();
        yaml2.set("safety.unsafe-ground-blocks", null);
        yaml2.set("safety.forbidden-blocks", null);
        XrConfig config2 = TestSupport.config(yaml2).config();
        assertTrue(config2.forbiddenBlocks().contains(Material.BEDROCK),
                "两个键都缺失时使用完整默认黑名单");

        YamlConfiguration yaml3 = TestSupport.defaultYaml();
        yaml3.set("safety.unsafe-ground-blocks", List.of("stone"));
        yaml3.set("safety.unsafe-body-blocks", List.of());
        XrConfig config3 = TestSupport.config(yaml3).config();
        assertEquals(Set.of(Material.STONE), config3.forbiddenBlocks());
        assertTrue(config3.unsafeBodyBlocks().isEmpty(), "显式空列表代表不启用身体黑名单");
    }

    @Test
    void valuesAreClampedToSafeRanges() {
        YamlConfiguration yaml = TestSupport.defaultYaml();
        yaml.set("search.columns-per-chunk", 99);
        yaml.set("search.max-global-chunk-loads", 0);
        yaml.set("search.pressure-low-tps", 99.0);
        yaml.set("search.pressure-high-mspt", 1.0);
        yaml.set("rtp.pool.bad-failure-threshold", 99);
        yaml.set("rtp.pool.demand-only", false);
        yaml.set("rtp.pool.demand-window-seconds", 0);
        yaml.set("rtp.pool.failure-backoff-seconds", 99999);
        yaml.set("safety.environment.nether.min-y", -9999);
        yaml.set("safety.environment.nether.max-y", 9999);
        yaml.set("safety.environment.end.min-y", 90);
        yaml.set("safety.environment.end.max-y", 90);
        XrConfig config = TestSupport.config(yaml).config();
        assertEquals(16, config.search().columnsPerChunk());
        assertEquals(1, config.search().maxGlobalChunkLoads());
        assertEquals(20.0, config.search().pressureLowTps());
        assertEquals(5.0, config.search().pressureHighMspt());
        assertEquals(10, config.pool().badFailureThreshold());
        assertFalse(config.pool().demandOnly());
        assertEquals(1, config.pool().demandWindowSeconds());
        assertEquals(3600, config.pool().failureBackoffSeconds());
        assertEquals(-4096, config.environmentBounds().netherMinY());
        assertEquals(4097, config.environmentBounds().netherMaxY());
        assertEquals(90, config.environmentBounds().endMinY());
        assertEquals(91, config.environmentBounds().endMaxY(), "max 必须大于 min");
    }

    @Test
    void cooldownModifiersAreValidatedSortedAndApplied() {
        YamlConfiguration yaml = TestSupport.defaultYaml();
        yaml.set("rtp.cooldown-seconds", 30);
        setModifier(yaml, "late", "xrwarp.cd.cap", "MULTIPLY", 100000.0, 30);
        setModifier(yaml, "vip", "xrwarp.cd.vip", "multiply", 0.5, 10);
        setModifier(yaml, "helper", "xrwarp.cd.helper", "ADD", -5.0, 20);
        setModifier(yaml, "zero", "xrwarp.cd.zero", "SET", 0.0, 40);
        yaml.set("rtp.cooldown-modifiers.badmode.permission", "xrwarp.cd.bad");
        yaml.set("rtp.cooldown-modifiers.badmode.mode", "DIVIDE");
        yaml.set("rtp.cooldown-modifiers.badmode.value", 2.0);
        yaml.set("rtp.cooldown-modifiers.badvalue.permission", "xrwarp.cd.bad2");
        yaml.set("rtp.cooldown-modifiers.badvalue.mode", "ADD");
        yaml.set("rtp.cooldown-modifiers.badvalue.value", "not-a-number");
        yaml.set("rtp.cooldown-modifiers.noperm.mode", "ADD");
        yaml.set("rtp.cooldown-modifiers.noperm.value", 1.0);

        XrConfig config = TestSupport.config(yaml).config();
        List<XrConfig.CooldownModifier> mods = config.rtp().cooldownModifiers();
        assertEquals(4, mods.size(), "非法项应记录警告并跳过");
        assertEquals(List.of("vip", "helper", "cap", "zero"),
                mods.stream().map(m -> m.permission().substring("xrwarp.cd.".length())).toList());
        assertEquals(XrConfig.CooldownMode.MULTIPLY, mods.get(0).mode());
        assertEquals(XrConfig.CooldownMode.ADD, mods.get(1).mode());
        assertEquals(XrConfig.CooldownMode.SET, mods.get(3).mode());

        XrConfig.RtpSettings rtp = config.rtp();
        assertEquals(30, rtp.effectiveCooldown(p -> false));
        assertEquals(30, rtp.effectiveCooldown(null));
        assertEquals(10, rtp.effectiveCooldown(Set.of("xrwarp.cd.vip", "xrwarp.cd.helper")::contains));
        assertEquals(10, rtp.effectiveCooldown(Set.of("xrwarp.cd.vip", "xrwarp.cd.helper")::contains));
        assertEquals(86_400, rtp.effectiveCooldown(Set.of("xrwarp.cd.vip", "xrwarp.cd.helper", "xrwarp.cd.cap")::contains));
        assertEquals(0, rtp.effectiveCooldown(p -> p.endsWith(".zero")));

        XrConfig.RtpSettings zeroBase = new XrConfig.RtpSettings("world", 0, 0, 0, java.util.Map.of(), List.of());
        assertEquals(0, zeroBase.effectiveCooldown(p -> true));
        XrConfig.RtpSettings negative = new XrConfig.RtpSettings("world", 30, 0, 0, java.util.Map.of(),
                List.of(new XrConfig.CooldownModifier("p", XrConfig.CooldownMode.MULTIPLY, -1, 1)));
        assertEquals(0, negative.effectiveCooldown(p -> true));
        assertTrue(rtp.effectiveCooldown(p -> p.endsWith(".vip")) > 0);
        XrConfig.RtpSettings nullMode = new XrConfig.RtpSettings("world", 30, 0, 0, java.util.Map.of(),
                List.of(new XrConfig.CooldownModifier("p", null, 2, 1)));
        assertEquals(30, nullMode.effectiveCooldown(p -> true), "null mode 必须跳过而不是抛异常");
    }

    private static void setModifier(YamlConfiguration yaml, String id, String permission,
                                    String mode, double value, int priority) {
        String base = "rtp.cooldown-modifiers." + id + ".";
        yaml.set(base + "permission", permission);
        yaml.set(base + "mode", mode);
        yaml.set(base + "value", value);
        yaml.set(base + "priority", priority);
    }
}
