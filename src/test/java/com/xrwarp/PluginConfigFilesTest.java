package com.xrwarp;

import com.xrwarp.config.XrConfig;
import com.xrwarp.testutil.Fakes;
import com.xrwarp.testutil.TestSupport;
import com.xrwarp.testsupport.UnsafeAllocator;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
        assertTrue(worldsText.contains("legacy:"), "旧 rtp.worlds 必须迁移");
        assertTrue(worldsText.contains("arena:"), "旧 rtp.regions 必须迁移");
        assertFalse(worldsText.contains("must_not_migrate"), "保留区域 join 不得迁移");
        assertTrue(worldsText.startsWith("# 从旧版 config.yml"), "迁移文件应有来源说明表头");

        YamlConfiguration migrated = YamlConfiguration.loadConfiguration(worlds.toFile());
        assertEquals("legacy_world", migrated.getString("legacy.world"));
        assertEquals(100, migrated.getInt("legacy.min-distance"));
        assertEquals(500, migrated.getInt("legacy.max-distance"));
        assertEquals(4, migrated.getInt("legacy.teleport-delay-seconds"));
        assertEquals("arena_world", migrated.getString("arena.world"));
        assertEquals("square", migrated.getString("arena.shape"));
        assertEquals(50, migrated.getInt("arena.min-radius"));
        assertEquals(150, migrated.getInt("arena.max-radius"));
        assertFalse(migrated.getBoolean("arena.animation", true));
        assertFalse(migrated.contains("join"));

        // 迁移完成后，正常读盘快照应看到迁移后的世界配置与默认消息模板。
        XrConfig config = new XrConfig(Fakes.plugin(dir, YamlConfiguration.loadConfiguration(
                dir.resolve("config.yml").toFile())));
        config.applySnapshot(config.loadSnapshotFromDisk());
        assertTrue(config.rtpRegions().containsKey("legacy"));
        assertTrue(config.rtpRegions().containsKey("arena"));
        assertFalse(config.rtpRegions().containsKey("world"), "迁移后不得额外注入内置示例世界");
        assertEquals(4, config.teleportDelaySeconds("legacy", "legacy_world"));
        assertEquals(Boolean.FALSE, config.animationOverride("arena", "arena_world"));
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
        assertTrue(worldsText.contains("teleport-delay-seconds:"), "全新安装应复制带注释的示例 worlds.yml");
        assertTrue(worldsText.contains("animation:"));
        YamlConfiguration parsed = YamlConfiguration.loadConfiguration(worlds.toFile());
        assertEquals("world", parsed.getString("world.world"));
        assertTrue(parsed.getBoolean("world.enabled", false));
        assertEquals(0, parsed.getInt("world.teleport-delay-seconds"));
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
