package com.xrwarp.config;

import com.xrwarp.random.BiomeRules;
import com.xrwarp.random.RegionSpec;
import com.xrwarp.testutil.TestSupport;
import com.xrwarp.util.Messages;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 配置拆分：config.yml 主配置 + worlds.yml 世界配置 + 旧 rtp.worlds / rtp.regions 兼容。 */
public final class WorldConfigSplitTest {

    @AfterEach
    void resetMessages() {
        Messages.configure(Messages.Settings.defaults(), Map.of());
    }

    @Test
    void bundledSplitConfigLoadsWorldsAndMessages() {
        XrConfig config = TestSupport.config(TestSupport.defaultYaml()).config();

        assertTrue(config.rtpRegions().containsKey("world"), "默认 worlds.yml 应包含 world 目标");
        assertFalse(config.rtpRegions().containsKey("join"), "RTP 区域永远不能包含保留的 join");
        RegionSpec spec = config.rtpRegions().get("world");
        assertEquals("world", spec.world());
        assertEquals(RegionSpec.Shape.SQUARE, spec.shape());
        assertEquals(0, spec.minRadius());
        assertEquals(5000, spec.maxRadius());
        assertTrue(spec.contains(0, 0));
        assertTrue(spec.contains(10000, 10000));
        assertFalse(spec.contains(10001, 10000));
        assertEquals(30, spec.minY());
        assertEquals(200, spec.maxY());
        assertTrue(config.regions().containsKey("join"));
        assertTrue(config.regions().containsKey("world"));

        XrConfig.RtpWorld world = config.rtp().worlds().get("world");
        assertNotNull(world);
        assertTrue(world.enabled());
        assertEquals("world", world.worldName());
        assertEquals(0, world.teleportDelaySeconds());
        assertEquals(Boolean.TRUE, world.animationEnabled());

        assertEquals(0, config.teleportDelaySeconds("world", "world"));
        assertEquals(0, config.teleportDelaySeconds("unknown", "unknown_world"));
        assertTrue(config.animationDisabledForWorld("unknown", "unknown_world") == false);
        assertEquals(Boolean.TRUE, config.animationOverride("world", "world"));
        assertNull(config.animationOverride("unknown", "unknown_world"));

        XrConfig.TeleportDelaySettings delay = config.teleportDelay();
        assertEquals(0, delay.defaultSeconds());
        assertTrue(delay.cancelOnMove());
        assertTrue(delay.cancelOnDamage());
        assertEquals(3000, delay.commandWindowMs());
        assertEquals(3, delay.cooldownSeconds());
        assertFalse(delay.takeover().anyEnabled());
        assertTrue(delay.takeover().cmiCommands());
        assertTrue(delay.takeover().cmiPortals());
        assertTrue(delay.takeover().multiverseCommands());
        assertTrue(delay.takeover().multiversePortals());

        Messages.Settings settings = config.messageSettings();
        assertEquals(Messages.DisplayPosition.ACTIONBAR, settings.position());
        assertEquals("&b[XrWarp] &r", settings.prefix());
        assertEquals(0, settings.titleFadeInMs());
        assertEquals(1500, settings.titleStayMs());
        assertEquals(300, settings.titleFadeOutMs());
        Map<String, String> templates = config.messageTemplates();
        assertTrue(templates.containsKey("rtp.success"));
        assertTrue(templates.containsKey("countdown.rtp"));
        assertTrue(templates.containsKey("teleport.withdraw-unknown"));
        assertEquals("已随机传送到 {target}（{x}, {z}）", templates.get("rtp.success"));
    }

    @Test
    void teleportDelaySettingsClampAndTakeoverFlagsAreIndependent() {
        YamlConfiguration yaml = TestSupport.defaultYaml();
        yaml.set("teleport-delay.default-seconds", 99999);
        yaml.set("teleport-delay.cancel-on-move", false);
        yaml.set("teleport-delay.cancel-on-damage", false);
        yaml.set("teleport-delay.command-window-seconds", 0.05);
        yaml.set("teleport-delay.cooldown-seconds", 9999);
        yaml.set("teleport-delay.takeover.cmi.enabled", true);
        yaml.set("teleport-delay.takeover.cmi.commands", false);
        yaml.set("teleport-delay.takeover.cmi.portals", true);
        yaml.set("teleport-delay.takeover.multiverse.enabled", true);
        yaml.set("teleport-delay.takeover.multiverse.commands", true);
        yaml.set("teleport-delay.takeover.multiverse.portals", false);
        yaml.set("teleport-delay.takeover.other.enabled", true);
        XrConfig.TeleportDelaySettings delay = TestSupport.config(yaml).config().teleportDelay();
        assertEquals(3600, delay.defaultSeconds());
        assertFalse(delay.cancelOnMove());
        assertFalse(delay.cancelOnDamage());
        assertEquals(200, delay.commandWindowMs());
        assertEquals(600, delay.cooldownSeconds());
        assertTrue(delay.takeover().anyEnabled());
        assertFalse(delay.takeover().cmiCommands());
        assertTrue(delay.takeover().cmiPortals());
        assertTrue(delay.takeover().multiverseCommands());
        assertFalse(delay.takeover().multiversePortals());
        assertTrue(delay.takeover().otherEnabled());

        YamlConfiguration negative = TestSupport.defaultYaml();
        negative.set("teleport-delay.default-seconds", -5);
        negative.set("teleport-delay.cooldown-seconds", -3);
        XrConfig.TeleportDelaySettings clamped = TestSupport.config(negative).config().teleportDelay();
        assertEquals(0, clamped.defaultSeconds());
        assertEquals(0, clamped.cooldownSeconds());
    }

    @Test
    void worldsYmlOverridesLegacySectionsAndSupportsAllShapes() {
        YamlConfiguration yaml = TestSupport.defaultYaml();
        // 旧版 rtp.worlds：简单圆环目标
        yaml.set("rtp.worlds.legacy.world", "legacy_world");
        yaml.set("rtp.worlds.legacy.min-distance", 100);
        yaml.set("rtp.worlds.legacy.max-distance", 200);
        yaml.set("rtp.worlds.legacy.enabled", true);
        yaml.set("rtp.worlds.legacyonly.world", "legacy_only_world");
        yaml.set("rtp.worlds.legacyonly.min-distance", 300);
        yaml.set("rtp.worlds.legacyonly.max-distance", 400);
        yaml.set("rtp.worlds.legacyonly.teleport-delay-seconds", 8);
        yaml.set("rtp.worlds.legacyonly.enabled", true);
        yaml.set("rtp.worlds.same.world", "same_old");
        yaml.set("rtp.worlds.same.min-distance", 10);
        yaml.set("rtp.worlds.same.max-distance", 20);
        yaml.set("rtp.worlds.same.enabled", true);
        // 旧版 rtp.regions：高级区域，同名 id 会被 worlds.yml 覆盖
        yaml.set("rtp.regions.legacy.world", "old_world");
        yaml.set("rtp.regions.legacy.shape", "CIRCLE");
        yaml.set("rtp.regions.legacy.biomes", List.of("plains"));
        yaml.set("rtp.regions.advanced.world", "adv_world");
        yaml.set("rtp.regions.advanced.shape", "polygon");
        yaml.set("rtp.regions.advanced.polygon", List.of("0,0", "100,0", "0,100"));
        yaml.set("rtp.regions.advanced.biomes", List.of("desert"));
        yaml.set("rtp.regions.advanced.biome-weights.desert", 2.5);
        yaml.set("rtp.regions.join.world", "bad_join");

        YamlConfiguration worlds = new YamlConfiguration();
        worlds.set("version", 1);
        worlds.set("join.world", "should_be_ignored");
        worlds.set("legacy.world", "new_world");
        worlds.set("legacy.center-x", 5);
        worlds.set("legacy.center-z", 6);
        worlds.set("legacy.min-distance", 300);
        worlds.set("legacy.max-distance", 400);
        worlds.set("legacy.teleport-delay-seconds", 9);
        worlds.set("legacy.animation", false);
        worlds.set("same.world", "same_new");
        worlds.set("same.enabled", false);
        worlds.set("same.teleport-delay-seconds", 4);
        worlds.set("custom.world", "custom_world");
        worlds.set("custom.enabled", true);
        worlds.set("custom.shape", "square");
        worlds.set("custom.min-radius", 50);
        worlds.set("custom.max-radius", 150);
        worlds.set("custom.min-y", 40);
        worlds.set("custom.max-y", 100);
        worlds.set("custom.pool-size", 5);
        worlds.set("custom.teleport-delay-seconds", 6);
        worlds.set("custom.animation", true);
        worlds.set("custom.biomes", List.of("taiga"));
        worlds.set("custom.biome-weights.taiga", 3.0);

        XrConfig base = TestSupport.config(yaml).config();
        base.applySnapshot(base.prepareSnapshot(yaml, worlds, new YamlConfiguration()));
        XrConfig config = base;

        Map<String, RegionSpec> regions = config.rtpRegions();
        assertFalse(regions.containsKey("join"), "worlds.yml/旧段的 join 必须被忽略");
        assertFalse(regions.containsKey("same"), "worlds.yml 中 enabled=false 必须禁用同名旧目标");

        RegionSpec legacy = regions.get("legacy");
        assertNotNull(legacy);
        assertEquals("new_world", legacy.world(), "worlds.yml 同名 id 必须覆盖旧 rtp.worlds / rtp.regions");
        assertEquals(5, legacy.centerX());
        assertEquals(6, legacy.centerZ());
        assertEquals(300, legacy.minRadius());
        assertEquals(400, legacy.maxRadius());
        assertEquals(RegionSpec.Shape.CIRCLE, legacy.shape());

        RegionSpec legacyOnly = regions.get("legacyonly");
        assertNotNull(legacyOnly, "未被 worlds.yml 覆盖的旧 rtp.worlds 必须继续可用");
        assertEquals("legacy_only_world", legacyOnly.world());
        assertEquals(8, config.teleportDelaySeconds("legacyonly", "legacy_only_world"));

        RegionSpec advanced = regions.get("advanced");
        assertNotNull(advanced);
        assertEquals(RegionSpec.Shape.POLYGON, advanced.shape());
        assertTrue(advanced.contains(10, 10));
        assertFalse(advanced.contains(90, 90));

        RegionSpec custom = regions.get("custom");
        assertNotNull(custom);
        assertEquals("custom_world", custom.world());
        assertEquals(RegionSpec.Shape.SQUARE, custom.shape());
        assertEquals(50, custom.minRadius());
        assertEquals(150, custom.maxRadius());
        assertEquals(40, custom.minY());
        assertEquals(100, custom.maxY());
        assertEquals(5, custom.targetSize());

        assertEquals(9, config.teleportDelaySeconds("legacy", "new_world"));
        assertEquals(6, config.teleportDelaySeconds("custom", "custom_world"));
        assertEquals(0, config.teleportDelaySeconds(null, "same_new"),
                "禁用目标的延迟不应生效，应回退全局默认 0");
        assertEquals(Boolean.FALSE, config.animationOverride("legacy", "new_world"));
        assertTrue(config.animationDisabledForWorld("legacy", "new_world"));
        assertEquals(Boolean.TRUE, config.animationOverride("custom", "custom_world"));
        assertFalse(config.animationDisabledForWorld("custom", "custom_world"));

        BiomeRules legacyRules = config.biomeRules("legacy");
        assertTrue(legacyRules.allows("plains"));
        assertFalse(legacyRules.allows("desert"));
        BiomeRules customRules = config.biomeRules("custom");
        assertTrue(customRules.allows("taiga"));
        assertFalse(customRules.allows("plains"));
        assertTrue(customRules.weightEnabled());
    }

    @Test
    void legacyRegionTakesPrecedenceOverLegacyWorldForDelayAndAnimation() {
        YamlConfiguration yaml = TestSupport.defaultYaml();
        yaml.set("rtp.worlds.shared.world", "shared_world");
        yaml.set("rtp.worlds.shared.teleport-delay-seconds", 2);
        yaml.set("rtp.worlds.shared.animation", true);
        yaml.set("rtp.regions.shared.world", "shared_world");
        yaml.set("rtp.regions.shared.teleport-delay-seconds", 5);
        yaml.set("rtp.regions.shared.animation", false);
        yaml.set("rtp.regions.other.world", "shared_world");
        yaml.set("rtp.regions.other.teleport-delay-seconds", 7);
        XrConfig config = TestSupport.config(yaml).config();
        assertEquals(5, config.teleportDelaySeconds("shared", "shared_world"),
                "旧 rtp.regions 同名 id 的延迟必须压过旧 rtp.worlds");
        assertEquals(5, config.teleportDelaySeconds(null, "shared_world"));
        assertEquals(Boolean.FALSE, config.animationOverride("shared", "shared_world"));
        assertTrue(config.animationDisabledForWorld(null, "shared_world"));

        // worlds.yml 显式禁用同名目标后，旧段延迟不得继续生效。
        YamlConfiguration worlds = new YamlConfiguration();
        worlds.set("shared.world", "shared_world");
        worlds.set("shared.enabled", false);
        config.applySnapshot(config.prepareSnapshot(yaml, worlds, new YamlConfiguration()));
        assertEquals(0, config.teleportDelaySeconds("shared", "shared_world"));
    }

    @Test
    void legacyOnlyConfigDoesNotInjectBundledWorldExample() {
        YamlConfiguration yaml = TestSupport.defaultYaml();
        yaml.set("rtp.worlds.legacy.world", "legacy_world");
        yaml.set("rtp.worlds.legacy.min-distance", 100);
        yaml.set("rtp.worlds.legacy.max-distance", 200);
        yaml.set("rtp.regions.old.world", "old_world");
        yaml.set("rtp.regions.old.min-radius", 10);
        yaml.set("rtp.regions.old.max-radius", 20);
        yaml.set("rtp.regions.old.teleport-delay-seconds", 7);
        yaml.set("rtp.regions.old.animation", false);

        XrConfig config = TestSupport.config(yaml).config();
        assertTrue(config.rtpRegions().containsKey("legacy"));
        assertTrue(config.rtpRegions().containsKey("old"));
        assertFalse(config.rtpRegions().containsKey("world"),
                "使用旧段时不得凭空混入内置 worlds.yml 的示例世界");
        assertEquals(7, config.teleportDelaySeconds("old", "old_world"));
        assertEquals(7, config.teleportDelaySeconds(null, "old_world"));
        assertEquals(Boolean.FALSE, config.animationOverride("old", "old_world"));
        assertTrue(config.animationDisabledForWorld(null, "old_world"));
        assertEquals(10, config.rtpRegions().get("old").minRadius());
        assertEquals(20, config.rtpRegions().get("old").maxRadius());
    }

    @Test
    void diskFilesOverrideBundledAndApplySnapshotPublishesMessages() throws Exception {
        java.nio.file.Path dir = java.nio.file.Files.createTempDirectory("xrwarp-split-");
        YamlConfiguration main = TestSupport.defaultYaml();
        main.set("rtp.default-world", "world");
        main.set("messages.position", "chat");
        main.set("messages.prefix", "&6[测试] &r");
        main.set("teleport-delay.default-seconds", 5);
        main.set("teleport-delay.takeover.cmi.enabled", true);
        main.save(dir.resolve("config.yml").toFile());

        YamlConfiguration worlds = new YamlConfiguration();
        worlds.set("arena.world", "arena_world");
        worlds.set("arena.teleport-delay-seconds", 12);
        worlds.set("arena.animation", false);
        worlds.save(dir.resolve("worlds.yml").toFile());

        YamlConfiguration messages = new YamlConfiguration();
        messages.set("rtp.success", "&a到达 {target} 的 {x},{z}");
        messages.set("custom.line", "hello {player}");
        messages.save(dir.resolve("messages.yml").toFile());

        XrConfig config = new XrConfig(com.xrwarp.testutil.Fakes.plugin(dir, main));
        XrConfig.Snapshot snapshot = config.loadSnapshotFromDisk();
        config.applySnapshot(snapshot);

        assertEquals(Messages.DisplayPosition.CHAT, config.messageSettings().position());
        assertEquals("&6[测试] &r", config.messageSettings().prefix());
        assertEquals("&a到达 {target} 的 {x},{z}", config.messageTemplates().get("rtp.success"));
        assertEquals("hello {player}", config.messageTemplates().get("custom.line"));
        assertEquals(12, config.teleportDelaySeconds("arena", "arena_world"));
        assertEquals(5, config.teleportDelaySeconds("unknown", "other"));
        assertTrue(config.animationDisabledForWorld("arena", "arena_world"));
        assertEquals(Messages.DisplayPosition.CHAT, Messages.settings().position());
        assertEquals("&6[测试] &r", Messages.settings().prefix());
    }


    @Test
    void corruptExistingAuxFilesFailClosedAndKeepPreviousValidSnapshotUntilFixed() throws Exception {
        Path dir = Files.createTempDirectory("xrwarp-corrupt-aux-");
        YamlConfiguration main = TestSupport.defaultYaml();
        main.set("rtp.default-world", "arena");
        main.set("teleport-delay.default-seconds", 1);
        main.set("messages.prefix", "&6[旧前缀] &r");
        main.save(dir.resolve("config.yml").toFile());

        YamlConfiguration worlds = new YamlConfiguration();
        worlds.set("arena.world", "arena_world");
        worlds.set("arena.min-radius", 20);
        worlds.set("arena.max-radius", 80);
        worlds.set("arena.teleport-delay-seconds", 12);
        worlds.save(dir.resolve("worlds.yml").toFile());

        YamlConfiguration messages = new YamlConfiguration();
        messages.set("rtp.success", "&a旧成功 {target} {x},{z}");
        messages.set("custom.line", "旧模板 {player}");
        messages.save(dir.resolve("messages.yml").toFile());

        Path worldsPath = dir.resolve("worlds.yml");
        Path messagesPath = dir.resolve("messages.yml");
        XrConfig config = new XrConfig(com.xrwarp.testutil.Fakes.plugin(dir, main));
        config.applySnapshot(config.loadSnapshotFromDisk());
        long epochBefore = config.reloadEpoch();
        RegionSpec oldArena = config.rtpRegions().get("arena");
        assertNotNull(oldArena);
        assertEquals(12, config.teleportDelaySeconds("arena", "arena_world"));
        assertEquals("&a旧成功 {target} {x},{z}", config.messageTemplates().get("rtp.success"));

        String brokenWorlds = "arena: [unclosed\n";
        Files.writeString(worldsPath, brokenWorlds);
        IOException worldsError = assertThrows(IOException.class, config::loadSnapshotFromDisk,
                "存在但损坏的 worlds.yml 必须 fail-closed，不能静默回退内置示例");
        assertTrue(worldsError.getMessage().contains("worlds.yml"), worldsError.getMessage());
        config.reload();
        assertEquals(epochBefore, config.reloadEpoch(), "损坏配置不得触发快照替换");
        assertEquals(oldArena, config.rtpRegions().get("arena"), "旧区域必须保持");
        assertEquals(12, config.teleportDelaySeconds("arena", "arena_world"), "旧延迟必须保持");
        assertEquals("&a旧成功 {target} {x},{z}", config.messageTemplates().get("rtp.success"));
        assertEquals(brokenWorlds, Files.readString(worldsPath), "不得改写或删除用户损坏文件");

        Files.writeString(worldsPath, worlds.saveToString());
        config.applySnapshot(config.loadSnapshotFromDisk());
        String brokenMessages = "rtp: [unclosed\n";
        Files.writeString(messagesPath, brokenMessages);
        long epochBeforeMessages = config.reloadEpoch();
        IOException messagesError = assertThrows(IOException.class, config::loadSnapshotFromDisk,
                "存在但损坏的 messages.yml 必须 fail-closed，不能静默替换已发布文案");
        assertTrue(messagesError.getMessage().contains("messages.yml"), messagesError.getMessage());
        config.reload();
        assertEquals(epochBeforeMessages, config.reloadEpoch(), "损坏 messages.yml 不得替换旧快照");
        RegionSpec keptArena = config.rtpRegions().get("arena");
        assertNotNull(keptArena);
        assertEquals(oldArena.world(), keptArena.world());
        assertEquals(oldArena.minRadius(), keptArena.minRadius());
        assertEquals(oldArena.maxRadius(), keptArena.maxRadius());
        assertEquals(12, config.teleportDelaySeconds("arena", "arena_world"));
        assertEquals("&a旧成功 {target} {x},{z}", config.messageTemplates().get("rtp.success"),
                "旧消息模板必须保持");
        assertEquals(brokenMessages, Files.readString(messagesPath), "不得覆盖损坏的 messages.yml");

        // 用户修复文件后，下一次磁盘加载才允许发布新快照。
        YamlConfiguration fixedMessages = new YamlConfiguration();
        fixedMessages.set("rtp.success", "&a新成功 {target} {x},{z}");
        fixedMessages.set("custom.line", "新模板 {player}");
        fixedMessages.save(messagesPath.toFile());
        config.applySnapshot(config.loadSnapshotFromDisk());
        assertEquals("&a新成功 {target} {x},{z}", config.messageTemplates().get("rtp.success"));
        assertEquals("新模板 {player}", config.messageTemplates().get("custom.line"));
    }

    @Test
    void invalidMessagesPositionFallsBackToActionbarWithClampedTitleTimes() {
        YamlConfiguration yaml = TestSupport.defaultYaml();
        yaml.set("messages.position", "bogus");
        yaml.set("messages.title.fade-in-seconds", 99.999);
        yaml.set("messages.title.stay-seconds", 0.001);
        yaml.set("messages.title.fade-out-seconds", -0.01);
        XrConfig config = TestSupport.config(yaml).config();
        assertEquals(Messages.DisplayPosition.ACTIONBAR, config.messageSettings().position());
        assertEquals(10_000, config.messageSettings().titleFadeInMs());
        assertEquals(100, config.messageSettings().titleStayMs());
        assertEquals(0, config.messageSettings().titleFadeOutMs());
    }
}
