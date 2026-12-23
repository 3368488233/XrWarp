package com.xrwarp.config;

import com.xrwarp.testutil.TestSupport;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 2.3.3 配置可读性与单世界定价回归：
 * 主配置按功能归组且不再有全局默认扣费；worlds.yml 每个配置项正上方都有中文注释；
 * 默认配置不包含重复键或只在代码中兼容的旧键。
 */
public final class ConfigLayoutAndPricingTest {

    private static final Path RESOURCES = Path.of("src/main/resources");

    @Test
    void configHasNoGlobalRtpCostAndOnlyWorldPriceApplies() throws Exception {
        String text = Files.readString(RESOURCES.resolve("config.yml"));
        YamlConfiguration yaml = YamlConfiguration.loadConfiguration(RESOURCES.resolve("config.yml").toFile());
        assertFalse(yaml.contains("rtp.cost"), "主配置不得再提供全局 rtp.cost");
        assertFalse(text.contains("rtp.cost"), "默认配置与注释中也不得残留全局 rtp.cost 说明");
        assertEquals(0.0, yaml.getDouble("rtp.cost", 0.0), 1e-9);

        // 旧配置残留 rtp.cost 也只能被忽略，不能重新变成隐式全局价格。
        YamlConfiguration legacy = TestSupport.defaultYaml();
        legacy.set("rtp.cost", 77.0);
        XrConfig legacyConfig = TestSupport.config(legacy).config();
        assertEquals(0.0, legacyConfig.rtpCost("world", "world"), 1e-9,
                "未写世界 rtp-cost 时必须免费，不得继承已移除的全局 rtp.cost");

        YamlConfiguration worlds = new YamlConfiguration();
        worlds.set("world.rtp-enabled", true);
        worlds.set("world.rtp-cost", 45.0);
        XrConfig paid = TestSupport.config(legacy).config();
        paid.applySnapshot(paid.prepareSnapshot(legacy, worlds, new YamlConfiguration()));
        assertEquals(45.0, paid.rtpCost("world", "world"), 1e-9,
                "收费只能来自目标世界自己的 rtp-cost");
        assertEquals(0.0, paid.rtpCost("world_nether", "world_nether"), 1e-9,
                "其他未配置费用的世界仍必须免费");
    }

    @Test
    void bundledConfigTopLevelOrderIsGroupedByModule() throws Exception {
        List<String> actual = topLevelKeys(Files.readString(RESOURCES.resolve("config.yml")));
        assertEquals(List.of(
                "modules", "commands", "join", "rtp", "search", "safety", "worldguard", "claims",
                "teleport-delay", "integrations", "economy", "messages",
                "storage", "cross-server", "redis"), actual,
                "主配置应按模块归组，同类配置不能分散在文件各处");
    }

    @Test
    void bundledWorldsOptionsEachHaveCommentDirectlyAbove() throws Exception {
        List<String> lines = Files.readAllLines(RESOURCES.resolve("worlds.yml"));
        int firstTopKey = -1;
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            if (line.isBlank() || line.stripLeading().startsWith("#")) continue;
            if (firstTopKey < 0) firstTopKey = i;
            int indent = leadingSpaces(line);
            String trimmed = line.trim();
            if (trimmed.startsWith("-") || !trimmed.contains(":")) continue;
            String key = trimmed.substring(0, trimmed.indexOf(':')).trim();
            assertTrue(indent == 0 || key.startsWith("rtp-") || key.startsWith("first-entry-"),
                    "worlds.yml 不应出现未约定的嵌套字段: " + line);
            if (indent > 0) {
                boolean documented = key.equals("rtp-polygon") || key.equals("first-entry-polygon");
                if (!documented) {
                    int prev = previousNonBlank(lines, i - 1);
                    assertTrue(prev >= 0 && lines.get(prev).trim().startsWith("#"),
                            "worlds.yml 配置项 " + key + " 上方必须紧贴中文注释，当前第 " + (i + 1) + " 行");
                    assertTrue(containsChinese(lines.get(prev)),
                            "worlds.yml 配置项 " + key + " 上方注释必须是中文: " + lines.get(prev));
                }
            }
        }
        assertTrue(firstTopKey >= 0);
        int headerComments = 0;
        for (int i = 0; i < firstTopKey; i++) {
            if (lines.get(i).trim().startsWith("#")) headerComments++;
        }
        assertTrue(headerComments <= 4,
                "worlds.yml 顶部只保留简短说明，范围/字段说明应逐项写在配置项上方，当前顶部注释行=" + headerComments);
    }

    @Test
    void bundledConfigsHaveNoDuplicateKeyPathsOrLegacyDuplicates() throws Exception {
        for (String name : List.of("config.yml", "worlds.yml")) {
            String text = Files.readString(RESOURCES.resolve(name));
            assertEquals(List.of(), duplicateKeyPaths(text), name + " 不得存在重复配置键路径");
            assertFalse(text.contains("forbidden-blocks"), name + " 默认配置不得重复展示旧键 forbidden-blocks");
            assertFalse(text.contains("rtp.worlds"), name + " 默认配置不得重复展示旧键 rtp.worlds");
            assertFalse(text.contains("rtp.regions"), name + " 默认配置不得重复展示旧键 rtp.regions");
        }
    }

    private static List<String> topLevelKeys(String text) {
        List<String> out = new ArrayList<>();
        for (String line : text.split("\\R")) {
            if (line.isBlank() || line.stripLeading().startsWith("#")) continue;
            if (leadingSpaces(line) == 0 && line.trim().endsWith(":")) {
                out.add(line.trim().substring(0, line.trim().length() - 1));
            }
        }
        return out;
    }

    private static List<String> duplicateKeyPaths(String text) {
        List<String> duplicates = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        List<int[]> indents = new ArrayList<>();
        List<String> keys = new ArrayList<>();
        for (String line : text.split("\\R")) {
            if (line.isBlank() || line.stripLeading().startsWith("#")) continue;
            Matcher m = Pattern.compile("^( *)([^:#][^:]*):(?:\\s.*)?$").matcher(line);
            if (!m.matches()) continue;
            int indent = m.group(1).length();
            String key = m.group(2).trim();
            while (!indents.isEmpty() && indents.get(indents.size() - 1)[0] >= indent) {
                indents.remove(indents.size() - 1);
                keys.remove(keys.size() - 1);
            }
            String path = keys.isEmpty() ? key : String.join(".", keys) + "." + key;
            if (!seen.add(path)) duplicates.add(path);
            indents.add(new int[]{indent});
            keys.add(key);
        }
        return duplicates;
    }

    private static int previousNonBlank(List<String> lines, int from) {
        for (int i = from; i >= 0; i--) {
            if (!lines.get(i).isBlank()) return i;
        }
        return -1;
    }

    private static int leadingSpaces(String line) {
        int n = 0;
        while (n < line.length() && line.charAt(n) == ' ') n++;
        return n;
    }

    private static boolean containsChinese(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c >= '\u4e00' && c <= '\u9fff') return true;
        }
        return false;
    }
}
