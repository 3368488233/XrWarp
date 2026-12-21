package com.xrwarp;

import com.xrwarp.config.XrConfig;
import com.xrwarp.testutil.Fakes;
import com.xrwarp.testutil.TestSupport;
import com.xrwarp.testsupport.UnsafeAllocator;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 插件启动时的独立配置文件准备：messages.yml/worlds.yml 生成与旧 rtp.worlds/rtp.regions 自动迁移。 */
public final class PluginConfigFilesTest {

    @Test
    void migratesLegacySectionsIntoWorldsYmlAndKeepsLegacyConfigReadable() throws Exception {
        Path dir = Files.createTempDirectory("xrwarp-migrate-");
        YamlConfiguration legacy = TestSupport.defaultYaml();
        legacy.set("rtp.worlds.legacy.world", "legacy_world");
        legacy.set("rtp.worlds.legacy.min-distance", 100);
        legacy.set("rtp.worlds.legacy.max-distance", 500);
        legacy.set("rtp.worlds.legacy.teleport-delay-seconds", 4);
        legacy.set("rtp.regions.arena.world", "arena_world");
        legacy.set("rtp.regions.arena.shape", "square");
        legacy.set("rtp.regions.arena.min-radius", 50);
        legacy.set("rtp.regions.arena.max-radius", 150);
        legacy.set("rtp.regions.arena.animation", false);
        legacy.set("rtp.regions.arena.biomes", java.util.List.of("taiga"));
        legacy.set("rtp.regions.arena.biome-weights.taiga", 2.5);
        legacy.set("rtp.regions.join.world", "must_not_migrate");
        legacy.set("rtp.worlds.join.world", "must_not_migrate");
        legacy.save(dir.resolve("config.yml").toFile());

        XrWarpPlugin plugin = allocatePlugin(dir, legacy);
        plugin.prepareConfigFiles();

        Path messages = dir.resolve("messages.yml");
        Path worlds = dir.resolve("worlds.yml");
        assertTrue(Files.isRegularFile(messages), "messages.yml 必须自动生成");
        assertTrue(Files.readString(messages).contains("rtp:"), "生成的 messages.yml 应包含默认文案");
        assertTrue(Files.isRegularFile(worlds), "worlds.yml 必须由旧配置迁移生成");
        String worldsText = Files.readString(worlds, StandardCharsets.UTF_8);
        assertTrue(worldsText.contains("legacy_world:"), "旧 rtp.worlds 必须迁移到以真实世界名为 key 的配置块");
        assertTrue(worldsText.contains("arena_world:"), "旧 rtp.regions 必须迁移到以真实世界名为 key 的配置块");
        assertFalse(worldsText.contains("must_not_migrate"), "保留区域 join 不得迁移");
        assertTrue(worldsText.startsWith("# 已从旧版 config.yml"), "迁移文件应有来源说明表头");

        YamlConfiguration migrated = YamlConfiguration.loadConfiguration(worlds.toFile());
        assertTrue(migrated.getBoolean("legacy_world.rtp-enabled", false));
        assertEquals(100, migrated.getInt("legacy_world.rtp-min-distance"));
        assertEquals(500, migrated.getInt("legacy_world.rtp-max-distance"));
        assertEquals(4, migrated.getInt("legacy_world.rtp-teleport-delay-seconds"));
        assertTrue(migrated.getBoolean("arena_world.rtp-enabled", false));
        assertEquals("square", migrated.getString("arena_world.rtp-shape"));
        assertEquals(50, migrated.getInt("arena_world.rtp-min-radius"));
        assertEquals(150, migrated.getInt("arena_world.rtp-max-radius"));
        assertFalse(migrated.getBoolean("arena_world.rtp-animation", true));
        assertEquals(java.util.List.of("taiga"), migrated.getStringList("arena_world.rtp-biomes"));
        assertEquals(2.5, migrated.getDouble("arena_world.rtp-biome-weights.taiga"), 1e-9);
        assertFalse(migrated.contains("join"));
        assertFalse(migrated.contains("legacy_world.world"), "新版世界块顶层 key 即世界名，不再重复写 world");

        // 迁移完成后，正常读盘快照应看到迁移后的世界配置与默认消息模板。
        XrConfig config = new XrConfig(Fakes.plugin(dir, YamlConfiguration.loadConfiguration(
                dir.resolve("config.yml").toFile())));
        config.applySnapshot(config.loadSnapshotFromDisk());
        assertTrue(config.rtpRegions().containsKey("legacy_world"));
        assertTrue(config.rtpRegions().containsKey("arena_world"));
        assertFalse(config.rtpRegions().containsKey("world"), "迁移后不得额外注入内置示例世界");
        assertEquals(4, config.teleportDelaySeconds("legacy_world", "legacy_world"));
        assertEquals(Boolean.FALSE, config.animationOverride("arena_world", "arena_world"));
        com.xrwarp.random.BiomeRules arenaBiomes = config.biomeRules("arena_world");
        assertTrue(arenaBiomes.filterEnabled());
        assertTrue(arenaBiomes.allows("taiga"));
        assertFalse(arenaBiomes.allows("plains"));
        assertTrue(arenaBiomes.weightEnabled());
        assertEquals("已随机传送到 {target}（{x}, {z}）", config.messageTemplates().get("rtp.success"));

        // 幂等：已有 worlds.yml/messages.yml 时再次准备不得覆盖用户修改。
        Files.writeString(messages, "# user edited\n");
        Files.writeString(worlds, "# user worlds\n");
        plugin.prepareConfigFiles();
        assertEquals("# user edited\n", Files.readString(messages));
        assertEquals("# user worlds\n", Files.readString(worlds));
    }

    @Test
    void freshInstallCopiesBundledMessagesAndSampleWorlds() throws Exception {
        Path dir = Files.createTempDirectory("xrwarp-fresh-");
        YamlConfiguration fresh = TestSupport.defaultYaml();
        fresh.save(dir.resolve("config.yml").toFile());
        XrWarpPlugin plugin = allocatePlugin(dir, fresh);
        plugin.prepareConfigFiles();

        Path messages = dir.resolve("messages.yml");
        Path worlds = dir.resolve("worlds.yml");
        assertTrue(Files.isRegularFile(messages));
        assertTrue(Files.isRegularFile(worlds));
        String worldsText = Files.readString(worlds);
        assertTrue(worldsText.contains("rtp-teleport-delay-seconds:"), "全新安装应复制一世界一配置块的示例 worlds.yml");
        assertTrue(worldsText.contains("rtp-animation:"));
        YamlConfiguration parsed = YamlConfiguration.loadConfiguration(worlds.toFile());
        assertFalse(parsed.contains("world.world"), "顶层 world 就是世界名，不再重复 world 字段");
        assertTrue(parsed.getBoolean("world.rtp-enabled", false));
        assertEquals(0, parsed.getInt("world.rtp-teleport-delay-seconds"));
        assertTrue(parsed.isConfigurationSection("world.first-entry-enabled") == false);
        assertFalse(parsed.getBoolean("world.first-entry-enabled", true));
        assertFalse(parsed.isConfigurationSection("first-entry"), "不再使用顶层 first-entry 段");
    }

    @Test
    void failureAfterTempWriteBeforeMoveLeavesNoPartialWorldsAndRestartRetries() throws Exception {
        Path dir = Files.createTempDirectory("xrwarp-atomic-fail-");
        YamlConfiguration legacy = TestSupport.defaultYaml();
        legacy.set("rtp.worlds.legacy.world", "legacy_world");
        legacy.set("rtp.worlds.legacy.teleport-delay-seconds", 7);
        legacy.save(dir.resolve("config.yml").toFile());
        Path configPath = dir.resolve("config.yml");
        byte[] configBefore = Files.readAllBytes(configPath);

        // 已有 messages.yml 永不被覆盖，哈希保持不变。
        Path messages = dir.resolve("messages.yml");
        Files.writeString(messages, "# custom user messages\nrtp:\n  success: \"自定义\"\n");
        byte[] messagesBefore = Files.readAllBytes(messages);

        XrWarpPlugin plugin = allocatePlugin(dir, legacy);
        Logger logger = Logger.getLogger("XrWarpAtomicFail-" + System.nanoTime());
        logger.setUseParentHandlers(false);
        AtomicBoolean tempFullyWritten = new AtomicBoolean();
        AtomicLong sizeBeforeMove = new AtomicLong(-1);
        ConfigFilePreparer.ResourceLoader resources = name -> {
            try (InputStream in = XrWarpPlugin.class.getClassLoader().getResourceAsStream(name)) {
                if (in == null) throw new IOException("missing " + name);
                return in.readAllBytes();
            }
        };
        ConfigFilePreparer.AtomicMove failBeforeMove = (source, target) -> {
            if (target.getFileName().toString().equals("worlds.yml")) {
                assertEquals("worlds.yml", target.getFileName().toString());
                tempFullyWritten.set(Files.isRegularFile(source) && Files.size(source) > 0);
                sizeBeforeMove.set(Files.size(source));
                assertFalse(Files.exists(target), "临时文件写入完成前不得出现最终 worlds.yml");
                throw new IOException("injected crash before atomic move");
            }
            ConfigFilePreparer.REAL_MOVE.move(source, target);
        };
        assertFalse(new ConfigFilePreparer(plugin, logger, resources, failBeforeMove).prepare(),
                "move 前故障必须返回失败");
        Path worlds = dir.resolve("worlds.yml");
        assertTrue(tempFullyWritten.get(), "故障注入点必须在临时文件全部写完并 force 之后");
        assertTrue(sizeBeforeMove.get() > 0);
        assertFalse(Files.exists(worlds), "move 前失败绝不能留下最终 worlds.yml（即使截断）");
        try (var list = Files.list(dir)) {
            assertTrue(list.noneMatch(p -> p.getFileName().toString().endsWith(".tmp")),
                    "失败路径必须清理临时文件");
        }
        assertEquals(Files.readString(configPath), new String(configBefore, StandardCharsets.UTF_8),
                "失败时旧 config.yml 原样保留，旧 rtp.worlds 段继续可读");
        assertTrue(java.util.Arrays.equals(messagesBefore, Files.readAllBytes(messages)),
                "已有 messages.yml 永远不得被覆盖");
        assertFalse(Files.exists(worlds), "失败后 worlds.yml 保持不存在，下一次启动会重试");

        // 模拟重启：同一旧 config.yml 再次准备 + 真实原子 move 成功迁移。
        assertTrue(new ConfigFilePreparer(plugin).prepare(), "重启重试必须成功");
        assertTrue(Files.isRegularFile(worlds));
        YamlConfiguration parsed = YamlConfiguration.loadConfiguration(worlds.toFile());
        assertTrue(parsed.getBoolean("legacy_world.rtp-enabled", false));
        assertEquals(7, parsed.getInt("legacy_world.rtp-teleport-delay-seconds"));
        assertTrue(java.util.Arrays.equals(configBefore, Files.readAllBytes(configPath)),
                "迁移全过程不得改动旧 config.yml");
        assertTrue(java.util.Arrays.equals(messagesBefore, Files.readAllBytes(messages)),
                "已有 messages.yml 哈希保持不变");

        // 最终配置若被外部损坏，下一轮 prepare 也绝不覆盖/删除它。
        String damaged = "legacy: [unclosed\n";
        Files.writeString(worlds, damaged);
        new ConfigFilePreparer(plugin).prepare();
        assertEquals(damaged, Files.readString(worlds), "损坏的已有 worlds.yml 不得被自动改写");
        XrConfig strict = new XrConfig(com.xrwarp.testutil.Fakes.plugin(dir, legacy));
        assertThrows(IOException.class, strict::loadSnapshotFromDisk);
    }

    @Test
    void migrationKeepsLegacyRegionIdsWhenMultipleRegionsShareSameWorld() throws Exception {
        Path dir = Files.createTempDirectory("xrwarp-migrate-duplicate-world-");
        YamlConfiguration legacy = TestSupport.defaultYaml();
        legacy.set("rtp.regions.end_inner.world", "world_the_end");
        legacy.set("rtp.regions.end_inner.shape", "circle");
        legacy.set("rtp.regions.end_inner.min-radius", 0);
        legacy.set("rtp.regions.end_inner.max-radius", 1000);
        legacy.set("rtp.regions.end_outer.world", "world_the_end");
        legacy.set("rtp.regions.end_outer.shape", "circle");
        legacy.set("rtp.regions.end_outer.min-radius", 1000);
        legacy.set("rtp.regions.end_outer.max-radius", 20000);
        legacy.save(dir.resolve("config.yml").toFile());

        XrWarpPlugin plugin = allocatePlugin(dir, legacy);
        plugin.prepareConfigFiles();
        YamlConfiguration parsed = YamlConfiguration.loadConfiguration(dir.resolve("worlds.yml").toFile());
        assertTrue(parsed.contains("end_inner"), "同一世界多个区域时必须保留旧区域 id 格式");
        assertTrue(parsed.contains("end_outer"));
        assertEquals("world_the_end", parsed.getString("end_inner.world"));
        assertEquals("world_the_end", parsed.getString("end_outer.world"));

        XrConfig config = new XrConfig(Fakes.plugin(dir, legacy));
        config.applySnapshot(config.loadSnapshotFromDisk());
        assertTrue(config.rtpRegions().containsKey("end_inner"));
        assertTrue(config.rtpRegions().containsKey("end_outer"), "两个末地区域都不得丢失");
    }

    @Test
    void migrationDoesNotMergeOverriddenLegacyWorldFieldsIntoRegion() throws Exception {
        Path dir = Files.createTempDirectory("xrwarp-migrate-precedence-");
        YamlConfiguration legacy = TestSupport.defaultYaml();
        // 旧运行时：同名 id 存在 rtp.regions 时完全覆盖 rtp.worlds，而不是字段合并。
        legacy.set("rtp.worlds.shared.world", "old_world");
        legacy.set("rtp.worlds.shared.min-distance", 10);
        legacy.set("rtp.worlds.shared.max-distance", 20);
        legacy.set("rtp.worlds.shared.teleport-delay-seconds", 9);
        legacy.set("rtp.regions.shared.world", "new_world");
        legacy.set("rtp.regions.shared.shape", "circle");
        legacy.set("rtp.regions.shared.max-radius", 5000);
        legacy.save(dir.resolve("config.yml").toFile());

        XrWarpPlugin plugin = allocatePlugin(dir, legacy);
        plugin.prepareConfigFiles();
        YamlConfiguration migrated = YamlConfiguration.loadConfiguration(dir.resolve("worlds.yml").toFile());
        assertTrue(migrated.getBoolean("new_world.rtp-enabled", false));
        assertEquals(5000, migrated.getInt("new_world.rtp-max-radius"));
        assertFalse(migrated.contains("new_world.rtp-min-distance"),
                "被 rtp.regions 完全覆盖的旧 rtp.worlds 字段不得混入迁移结果");
        assertFalse(migrated.contains("new_world.rtp-teleport-delay-seconds"),
                "被覆盖的旧延迟不得混入迁移结果");
        assertFalse(migrated.contains("old_world"), "被覆盖的旧世界配置不得残留");

        XrConfig config = new XrConfig(Fakes.plugin(dir, legacy));
        config.applySnapshot(config.loadSnapshotFromDisk());
        assertTrue(config.rtpRegions().containsKey("new_world"));
        assertEquals(1000, config.rtpRegions().get("new_world").minRadius(),
                "只按 rtp.regions 段解析时应回到默认 min-radius 1000");
        assertEquals(5000, config.rtpRegions().get("new_world").maxRadius());
    }

    private static XrWarpPlugin allocatePlugin(Path dataFolder, YamlConfiguration config) throws Exception {
        XrWarpPlugin plugin = UnsafeAllocator.allocate(XrWarpPlugin.class);
        Logger logger = Logger.getLogger("XrWarpConfigFilesTest-" + System.nanoTime());
        logger.setUseParentHandlers(false);
        setJavaPluginField(plugin, "dataFolder", dataFolder.toFile());
        setJavaPluginField(plugin, "logger", logger);
        setJavaPluginField(plugin, "newConfig", config);
        setJavaPluginField(plugin, "classLoader", XrWarpPlugin.class.getClassLoader());
        return plugin;
    }

    private static void setJavaPluginField(JavaPlugin target, String name, Object value) throws Exception {
        Field field = JavaPlugin.class.getDeclaredField(name);
        field.setAccessible(true);
        UnsafeAllocator.putObject(target, field, value);
    }
}
