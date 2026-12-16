package com.xrwarp.config;

import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.lang.reflect.Proxy;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 配置域拆分后的快照语义回归：reload 前拿到的设置对象与区域映射必须保持旧值，
 * reload 后新加载器从新配置构建，旧快照不可被后续修改污染。
 */
public final class ConfigSnapshotTest {

    @Test
    void reloadSwapsDomainSnapshotsWithoutMutatingOldOnes() throws Exception {
        File configFile = new File("src/main/resources/config.yml");
        YamlConfiguration first = YamlConfiguration.loadConfiguration(configFile);
        YamlConfiguration second = YamlConfiguration.loadConfiguration(configFile);
        second.set("rtp.cooldown-seconds", 77);
        second.set("rtp.animation.segments", 5);
        second.set("rtp.pool.target-size", 9);
        second.set("storage.sql.server-timezone", "Asia/Shanghai");
        second.set("rtp.worlds.world.biomes", java.util.List.of("desert"));

        AtomicReference<YamlConfiguration> current = new AtomicReference<>(first);
        Logger logger = Logger.getLogger("XrWarpConfigSnapshotTest");
        Plugin plugin = (Plugin) Proxy.newProxyInstance(Plugin.class.getClassLoader(),
                new Class<?>[]{Plugin.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "getConfig" -> current.get();
                    case "reloadConfig" -> null;
                    case "getLogger" -> logger;
                    case "getName" -> "XrWarpSnapshotTest";
                    case "toString" -> "XrWarpSnapshotTestPlugin";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> null;
                });

        XrConfig config = new XrConfig(plugin);
        XrConfig.RtpSettings oldRtp = config.rtp();
        XrConfig.RtpAnimationSettings oldAnimation = config.rtpAnimation();
        XrConfig.PoolSettings oldPool = config.pool();
        XrConfig.StorageSettings oldStorage = config.storage();
        var oldRegions = config.regions();
        var oldBiomeRules = config.biomeRules("world");

        // 未 reload 时即使底层 yaml 对象被改，已缓存的设置仍保持旧快照。
        first.set("rtp.cooldown-seconds", 12);
        assertEquals(30, config.rtp().cooldownSeconds());
        assertEquals(30, oldRtp.cooldownSeconds());

        current.set(second);
        config.reload();

        assertEquals(77, config.rtp().cooldownSeconds());
        assertEquals(5, config.rtpAnimation().segments());
        assertEquals(9, config.pool().targetSize());
        assertEquals("Asia/Shanghai", config.storage().serverTimezone());
        assertTrue(config.biomeRules("world").allows("desert"));
        assertFalse(config.biomeRules("world").allows("minecraft:plains"));

        // reload 前持有的旧快照完全不变，区域映射也不可被新配置影响。
        assertEquals(30, oldRtp.cooldownSeconds());
        assertEquals(3, oldAnimation.segments());
        assertEquals(4, oldPool.targetSize());
        assertEquals("UTC", oldStorage.serverTimezone());
        assertEquals(oldRegions, config.regions().isEmpty() ? null : oldRegions);
        assertNotSame(oldRegions, config.regions());
        assertFalse(oldBiomeRules.filterEnabled());
        assertTrue(oldBiomeRules.allows("minecraft:plains"));
        assertTrue(oldBiomeRules.allows("desert"));
        assertThrows(UnsupportedOperationException.class, () -> config.regions().clear());
    }
}
