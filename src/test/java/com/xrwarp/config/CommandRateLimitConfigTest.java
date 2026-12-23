package com.xrwarp.config;

import com.xrwarp.testutil.BukkitBootstrap;
import com.xrwarp.testutil.Fakes;
import com.xrwarp.testutil.TestSupport;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** P3-1 回归：命令限速配置项默认值、合法值生效与越界值拒绝。 */
public final class CommandRateLimitConfigTest {

    @BeforeAll
    static void bootstrap() {
        BukkitBootstrap.install();
    }

    @Test
    void defaultsAndValidValuesAreApplied() {
        XrConfig defaults = new XrConfig(Fakes.plugin(Fakes.tempFolder(), TestSupport.defaultYaml()));
        assertEquals(10, defaults.commandRateLimit().maxPerWindow());
        assertEquals(10_000L, defaults.commandRateLimit().windowMillis());

        var yaml = TestSupport.defaultYaml();
        yaml.set("commands.max-per-window", 25);
        yaml.set("commands.window-seconds", 2.5);
        XrConfig custom = new XrConfig(Fakes.plugin(Fakes.tempFolder(), yaml));
        assertEquals(25, custom.commandRateLimit().maxPerWindow());
        assertEquals(2_500L, custom.commandRateLimit().windowMillis());

        List<String> warnings = new ArrayList<>();
        var boundary = TestSupport.defaultYaml();
        boundary.set("commands.max-per-window", 1);
        boundary.set("commands.window-seconds", 0.1);
        XrConfig.CommandRateLimitSettings low =
                XrConfig.parseCommandRateLimit(boundary, warnings);
        assertEquals(1, low.maxPerWindow());
        assertEquals(100L, low.windowMillis());
        boundary.set("commands.max-per-window", 1000);
        boundary.set("commands.window-seconds", 3600.0);
        XrConfig.CommandRateLimitSettings high =
                XrConfig.parseCommandRateLimit(boundary, warnings);
        assertEquals(1000, high.maxPerWindow());
        assertEquals(3_600_000L, high.windowMillis());
        assertTrue(warnings.isEmpty());
    }

    @Test
    void outOfRangeAndInvalidTypesAreRejectedWithWarnings() {
        List<String> warnings = new ArrayList<>();
        var yaml = TestSupport.defaultYaml();
        yaml.set("commands.max-per-window", 0);
        yaml.set("commands.window-seconds", 0.05);
        XrConfig.CommandRateLimitSettings rejected = XrConfig.parseCommandRateLimit(yaml, warnings);
        assertEquals(10, rejected.maxPerWindow());
        assertEquals(10_000L, rejected.windowMillis());
        assertEquals(2, warnings.size());

        warnings.clear();
        yaml.set("commands.max-per-window", 1001);
        yaml.set("commands.window-seconds", 3601.0);
        XrConfig.CommandRateLimitSettings rejectedHigh = XrConfig.parseCommandRateLimit(yaml, warnings);
        assertEquals(10, rejectedHigh.maxPerWindow());
        assertEquals(10_000L, rejectedHigh.windowMillis());
        assertEquals(2, warnings.size());

        warnings.clear();
        yaml.set("commands.max-per-window", "ten");
        yaml.set("commands.window-seconds", "often");
        XrConfig.CommandRateLimitSettings rejectedTypes =
                XrConfig.parseCommandRateLimit(yaml, warnings);
        assertEquals(10, rejectedTypes.maxPerWindow());
        assertEquals(10_000L, rejectedTypes.windowMillis());
        assertEquals(2, warnings.size());

        warnings.clear();
        yaml.set("commands.max-per-window", 10.5);
        yaml.set("commands.window-seconds", -1.0);
        XrConfig.CommandRateLimitSettings rejectedFractional =
                XrConfig.parseCommandRateLimit(yaml, warnings);
        assertEquals(10, rejectedFractional.maxPerWindow());
        assertEquals(10_000L, rejectedFractional.windowMillis());
        assertEquals(2, warnings.size());
    }
}
