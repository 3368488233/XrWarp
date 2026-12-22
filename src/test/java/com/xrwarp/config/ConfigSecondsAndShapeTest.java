package com.xrwarp.config;

import com.xrwarp.random.RegionSpec;
import com.xrwarp.testutil.TestSupport;
import com.xrwarp.util.Messages;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 2.3.5 配置统一：时间配置全部用秒（支持小数）、旧毫秒键只读兼容、
 * 全服首登/世界 RTP/按世界首次进入默认方形 0..10000 且四形状齐全。
 */
public final class ConfigSecondsAndShapeTest {

    private static final Path RESOURCES = Path.of("src/main/resources");

    @Test
    void bundledConfigUsesSecondsOnlyAndDefaultSquareRangesEverywhere() throws Exception {
        String configText = Files.readString(RESOURCES.resolve("config.yml"));
        String worldsText = Files.readString(RESOURCES.resolve("worlds.yml"));
        Pattern oldMsKey = Pattern.compile("(?m)^\\s*[a-z0-9-]+-ms\\s*:");
        assertFalse(oldMsKey.matcher(configText).find(), "默认 config.yml 不应再展示任何 *-ms 配置项");
        assertFalse(oldMsKey.matcher(worldsText).find(), "默认 worlds.yml 不应再展示任何 *-ms 配置项");
        assertTrue(configText.contains("pressure-high-mspt:"), "MSPT 是性能指标，不是时间配置，应保留原名");

        for (String key : List.of(
                "prepare-timeout-seconds:", "acquire-timeout-seconds:",
                "segment-duration-seconds:", "descent-duration-seconds:",
                "top-hold-seconds:", "far-apex-hold-seconds:", "takeoff-look-seconds:",
                "connection-timeout-seconds:", "request-timeout-seconds:", "timeout-seconds:",
                "fade-in-seconds:", "stay-seconds:", "fade-out-seconds:")) {
            assertTrue(configText.contains(key), "默认 config.yml 缺少秒配置项：" + key);
        }
        assertTrue(configText.contains("command-window-seconds:"), "两处命令窗口都应改为秒");

        XrConfig config = TestSupport.config(TestSupport.defaultYaml()).config();
        XrConfig.JoinSettings join = config.join();
        assertEquals(RegionSpec.Shape.SQUARE, join.shape());
        assertTrue(join.region().contains(0, 0));
        assertTrue(join.region().contains(10000, 10000));
        assertFalse(join.region().contains(-1, 0));
        assertFalse(join.region().contains(10001, 10000));
        assertEquals(5000, join.prepareTimeoutMs());
        assertEquals(5000, config.pool().acquireTimeoutMs());
        assertEquals(800, config.rtpAnimation().segmentDurationMs());
        assertEquals(2400, config.rtpAnimation().descentDurationMs());
        assertEquals(100, config.rtpAnimation().topHoldMs());
        assertEquals(1500, config.rtpAnimation().farApexHoldMs());
        assertEquals(700, config.rtpAnimation().takeoffLookMs());
        assertEquals(3000, config.teleportDelay().commandWindowMs());
        assertEquals(3000, config.integrations().commandWindowMs());
        assertEquals(0, config.messageSettings().titleFadeInMs());
        assertEquals(1500, config.messageSettings().titleStayMs());
        assertEquals(300, config.messageSettings().titleFadeOutMs());
        assertEquals(5000, config.storage().connectionTimeoutMs());
        assertEquals(5000, config.crossServer().requestTimeoutMs());
        assertEquals(3000, config.redis().timeoutMs());

        // worlds.yml 三个世界块：RTP 与按世界首次进入都是 square 0..10000，并展示全部形状写法。
        YamlConfiguration worlds = YamlConfiguration.loadConfiguration(RESOURCES.resolve("worlds.yml").toFile());
        for (String world : List.of("world", "world_nether", "world_the_end")) {
            assertEquals("square", worlds.getString(world + ".rtp-shape"), world + " rtp 默认形状");
            assertEquals(0, worlds.getInt(world + ".rtp-min-x"));
            assertEquals(10000, worlds.getInt(world + ".rtp-max-x"));
            assertEquals(0, worlds.getInt(world + ".rtp-min-z"));
            assertEquals(10000, worlds.getInt(world + ".rtp-max-z"));
            assertEquals("square", worlds.getString(world + ".first-entry-shape"), world + " first-entry 默认形状");
            assertEquals(0, worlds.getInt(world + ".first-entry-min-x"));
            assertEquals(10000, worlds.getInt(world + ".first-entry-max-x"));
            assertEquals(0, worlds.getInt(world + ".first-entry-min-z"));
            assertEquals(10000, worlds.getInt(world + ".first-entry-max-z"));
            assertEquals(3.0, worlds.getDouble(world + ".first-entry-timeout-seconds"), 1e-9);
            assertFalse(worlds.getBoolean(world + ".first-entry-enabled"), "默认不自动开启按世界首次进入");
        }
        for (String example : List.of("# rtp-center-x", "# rtp-polygon", "rtp-min-x:",
                "# first-entry-center-x", "# first-entry-polygon", "first-entry-min-x:")) {
            assertTrue(worldsText.contains(example), "worlds.yml 应展示形状示例/配置项：" + example);
        }
        assertTrue(worldsText.contains("# 矩形写法"), "worlds.yml 应说明 rectangle 用法");
    }

    @Test
    void joinSupportsAllFourShapesFromConfig() {
        for (String shape : List.of("circle", "square", "rectangle", "polygon")) {
            YamlConfiguration yaml = TestSupport.defaultYaml();
            yaml.set("join.shape", shape);
            if ("circle".equals(shape)) {
                yaml.set("join.center-x", 100);
                yaml.set("join.center-z", -50);
                yaml.set("join.min-distance", 10);
                yaml.set("join.max-distance", 30);
                XrConfig.JoinSettings join = TestSupport.config(yaml).config().join();
                assertEquals(RegionSpec.Shape.CIRCLE, join.shape());
                assertTrue(join.region().contains(110, -50));
                assertFalse(join.region().contains(100, -50), "圆环应排除最小半径以内");
                assertFalse(join.region().contains(131, -50));
            } else if ("square".equals(shape)) {
                yaml.set("join.min-x", -500);
                yaml.set("join.max-x", 500);
                yaml.set("join.min-z", -250);
                yaml.set("join.max-z", 250);
                // 宽高不等时按较小边生成正方形并告警，仍保持 square 数学语义。
                XrConfig.JoinSettings join = TestSupport.config(yaml).config().join();
                assertEquals(RegionSpec.Shape.SQUARE, join.shape());
                assertTrue(join.region().contains(-250, -250));
                assertFalse(join.region().contains(500, 250), "较小边 500 只能覆盖中心 ±250");
                assertFalse(join.region().contains(-500, 0), "较小边 500 从中心两侧各取 250");
            } else if ("rectangle".equals(shape)) {
                yaml.set("join.min-x", -1000);
                yaml.set("join.max-x", 1000);
                yaml.set("join.min-z", 0);
                yaml.set("join.max-z", 2000);
                XrConfig.JoinSettings join = TestSupport.config(yaml).config().join();
                assertEquals(RegionSpec.Shape.RECTANGLE, join.shape());
                assertTrue(join.region().contains(-1000, 0));
                assertTrue(join.region().contains(1000, 2000));
                assertFalse(join.region().contains(1001, 2000));
                assertFalse(join.region().contains(0, -1));
            } else {
                yaml.set("join.polygon", List.of("0,0", "100,0", "100,100", "0,100"));
                XrConfig.JoinSettings join = TestSupport.config(yaml).config().join();
                assertEquals(RegionSpec.Shape.POLYGON, join.shape());
                assertTrue(join.region().contains(50, 50));
                assertFalse(join.region().contains(150, 50));
            }
            assertNotNull(TestSupport.config(yaml).config().regions().get("join"));
        }
    }

    @Test
    void legacyJoinWithoutShapeStaysCircleEvenWhenBundledDefaultsAreMerged() {
        YamlConfiguration old = new YamlConfiguration();
        old.set("join.world", "world");
        old.set("join.center-x", 123);
        old.set("join.center-z", -456);
        old.set("join.min-distance", 1000);
        old.set("join.max-distance", 7000);
        old.set("join.prepare-timeout-ms", 4321);
        old.set("join.min-y", 40);
        old.set("join.max-y", 180);
        old.setDefaults(YamlConfiguration.loadConfiguration(RESOURCES.resolve("config.yml").toFile()));

        XrConfig config = TestSupport.config(old).config();
        XrConfig.JoinSettings join = config.join();
        assertEquals(RegionSpec.Shape.CIRCLE, join.shape(), "旧 join 缺 shape 必须继续按圆形，不能被新默认值改成方形");
        assertEquals(123, join.centerX());
        assertEquals(-456, join.centerZ());
        assertEquals(1000, join.minDistance());
        assertEquals(7000, join.maxDistance());
        assertEquals(4321, join.prepareTimeoutMs(), "旧 prepare-timeout-ms 必须继续读取");
        assertTrue(config.regions().get("join").contains(123 + 1000, -456));
        assertFalse(config.regions().get("join").contains(123, -456));
    }

    @Test
    void legacyMillisecondKeysFallbackAndSecondsSupportDecimals() {
        YamlConfiguration yaml = TestSupport.defaultYaml();
        // 去掉默认模板里的新键，模拟 2.3.4 旧配置只写了毫秒键。
        for (String key : List.of(
                "join.prepare-timeout-seconds", "rtp.pool.acquire-timeout-seconds",
                "rtp.animation.segment-duration-seconds", "rtp.animation.descent-duration-seconds",
                "rtp.animation.top-hold-seconds", "rtp.animation.far-apex-hold-seconds",
                "rtp.animation.takeoff-look-seconds",
                "teleport-delay.command-window-seconds", "integrations.command-window-seconds",
                "messages.title.fade-in-seconds", "messages.title.stay-seconds",
                "messages.title.fade-out-seconds",
                "storage.pool.connection-timeout-seconds",
                "cross-server.request-timeout-seconds", "redis.timeout-seconds")) {
            yaml.set(key, null);
        }
        yaml.set("join.prepare-timeout-ms", 2500);
        yaml.set("rtp.pool.acquire-timeout-ms", 1500);
        yaml.set("rtp.animation.segment-duration-ms", 600);
        yaml.set("rtp.animation.descent-duration-ms", 3000);
        yaml.set("rtp.animation.top-hold-ms", 120);
        yaml.set("rtp.animation.far-apex-hold-ms", 1800);
        yaml.set("rtp.animation.takeoff-look-ms", 650);
        yaml.set("teleport-delay.command-window-ms", 2200);
        yaml.set("integrations.command-window-ms", 2100);
        yaml.set("messages.title.fade-in-ms", 100);
        yaml.set("messages.title.stay-ms", 1700);
        yaml.set("messages.title.fade-out-ms", 250);
        yaml.set("storage.pool.connection-timeout-ms", 4200);
        yaml.set("cross-server.request-timeout-ms", 3600);
        yaml.set("redis.timeout-ms", 2800);
        XrConfig legacy = TestSupport.config(yaml).config();
        assertEquals(2500, legacy.join().prepareTimeoutMs());
        assertEquals(1500, legacy.pool().acquireTimeoutMs());
        // 旧默认 600/3000 仍按原规则迁移成 800/2400；其他旧毫秒键等额换算。
        assertEquals(800, legacy.rtpAnimation().segmentDurationMs());
        assertEquals(2400, legacy.rtpAnimation().descentDurationMs());
        assertEquals(120, legacy.rtpAnimation().topHoldMs());
        assertEquals(1800, legacy.rtpAnimation().farApexHoldMs());
        assertEquals(650, legacy.rtpAnimation().takeoffLookMs());
        assertEquals(2200, legacy.teleportDelay().commandWindowMs());
        assertEquals(2100, legacy.integrations().commandWindowMs());
        assertEquals(100, legacy.messageSettings().titleFadeInMs());
        assertEquals(1700, legacy.messageSettings().titleStayMs());
        assertEquals(250, legacy.messageSettings().titleFadeOutMs());
        assertEquals(4200, legacy.storage().connectionTimeoutMs());
        assertEquals(3600, legacy.crossServer().requestTimeoutMs());
        assertEquals(2800, legacy.redis().timeoutMs());

        // 秒配置支持小数：0.05 秒 = 50ms 被下限收紧到 200ms；1.1 秒 = 1100ms；非法值回退默认。
        YamlConfiguration decimals = TestSupport.defaultYaml();
        decimals.set("join.prepare-timeout-seconds", 1.1);
        decimals.set("rtp.animation.segment-duration-seconds", 0.9);
        decimals.set("rtp.animation.descent-duration-seconds", 2.7);
        decimals.set("rtp.animation.top-hold-seconds", 0.15);
        decimals.set("rtp.animation.far-apex-hold-seconds", 1.2);
        decimals.set("rtp.animation.takeoff-look-seconds", 0.65);
        decimals.set("teleport-delay.command-window-seconds", 0.05);
        decimals.set("messages.title.stay-seconds", 1.2);
        decimals.set("cross-server.request-timeout-seconds", "bad");
        decimals.set("redis.timeout-seconds", "-1e308");
        XrConfig decimalConfig = TestSupport.config(decimals).config();
        assertEquals(1100, decimalConfig.join().prepareTimeoutMs());
        assertEquals(900, decimalConfig.rtpAnimation().segmentDurationMs());
        assertEquals(2700, decimalConfig.rtpAnimation().descentDurationMs());
        assertEquals(150, decimalConfig.rtpAnimation().topHoldMs());
        assertEquals(1200, decimalConfig.rtpAnimation().farApexHoldMs());
        assertEquals(650, decimalConfig.rtpAnimation().takeoffLookMs());
        assertEquals(200, decimalConfig.teleportDelay().commandWindowMs(), "过小值按下限 clamp");
        assertEquals(1200, decimalConfig.messageSettings().titleStayMs());
        assertEquals(5000, decimalConfig.crossServer().requestTimeoutMs(), "非法秒字符串回退默认");
        assertEquals(500, decimalConfig.redis().timeoutMs(), "负无穷溢出必须落到下限而不是上限");
    }

    @Test
    void worldBlocksSupportAllShapesAndFirstEntrySeconds() {
        YamlConfiguration yaml = TestSupport.defaultYaml();
        yaml.set("modules.join", false);
        yaml.set("modules.rtp", true);
        YamlConfiguration worlds = new YamlConfiguration();
        worlds.set("circle_world.rtp-enabled", true);
        worlds.set("circle_world.rtp-shape", "circle");
        worlds.set("circle_world.rtp-center-x", 10);
        worlds.set("circle_world.rtp-center-z", 20);
        worlds.set("circle_world.rtp-min-distance", 100);
        worlds.set("circle_world.rtp-max-distance", 500);
        worlds.set("circle_world.first-entry-enabled", true);
        worlds.set("circle_world.first-entry-shape", "circle");
        worlds.set("circle_world.first-entry-center-x", -5);
        worlds.set("circle_world.first-entry-center-z", 6);
        worlds.set("circle_world.first-entry-min-distance", 50);
        worlds.set("circle_world.first-entry-max-distance", 400);
        worlds.set("circle_world.first-entry-timeout-seconds", 1.1);

        worlds.set("poly_world.rtp-enabled", true);
        worlds.set("poly_world.rtp-shape", "polygon");
        worlds.set("poly_world.rtp-polygon", List.of("0,0", "100,0", "100,100", "0,100"));
        worlds.set("poly_world.first-entry-enabled", true);
        worlds.set("poly_world.first-entry-shape", "polygon");
        worlds.set("poly_world.first-entry-polygon", List.of("0,0", "200,0", "200,200", "0,200"));
        worlds.set("poly_world.first-entry-timeout-ms", 2500);

        XrConfig config = TestSupport.config(yaml).config();
        config.applySnapshot(config.prepareSnapshot(yaml, worlds, new YamlConfiguration()));

        RegionSpec circle = config.rtpRegions().get("circle_world");
        assertNotNull(circle);
        assertEquals(RegionSpec.Shape.CIRCLE, circle.shape());
        assertEquals(10, circle.centerX());
        assertEquals(20, circle.centerZ());
        assertEquals(100, circle.minRadius());
        assertEquals(500, circle.maxRadius());

        XrConfig.WorldFirstEntrySettings circleEntry = config.worldFirstEntry("circle_world");
        assertNotNull(circleEntry);
        assertEquals(RegionSpec.Shape.CIRCLE, circleEntry.region().shape());
        assertEquals(-5, circleEntry.region().centerX());
        assertEquals(6, circleEntry.region().centerZ());
        assertEquals(50, circleEntry.region().minRadius());
        assertEquals(400, circleEntry.region().maxRadius());
        assertEquals(1100, circleEntry.timeoutMs(), "first-entry-timeout-seconds 支持 1.1 秒小数");

        RegionSpec poly = config.rtpRegions().get("poly_world");
        assertNotNull(poly);
        assertEquals(RegionSpec.Shape.POLYGON, poly.shape());
        assertTrue(poly.contains(50, 50));
        assertFalse(poly.contains(150, 50));

        XrConfig.WorldFirstEntrySettings polyEntry = config.worldFirstEntry("poly_world");
        assertNotNull(polyEntry);
        assertEquals(RegionSpec.Shape.POLYGON, polyEntry.region().shape());
        assertTrue(polyEntry.region().contains(100, 100));
        assertFalse(polyEntry.region().contains(250, 100));
        assertEquals(2500, polyEntry.timeoutMs(), "旧 first-entry-timeout-ms 保持只读兼容");
    }
}
