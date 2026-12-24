package com.xrwarp;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** P2-3：仓库内 JitPack 坐标必须统一为可用坐标，不得残留失败的 v2.3.5 坐标。 */
public final class JitPackCoordinateConsistencyTest {

    private static final String VALID_COORDINATE = "com.github.3368488233:XrWarp:2.3.5-r19";
    private static final Pattern COORDINATE =
            Pattern.compile("com\\.github\\.3368488233:XrWarp:([A-Za-z0-9._-]+)");
    private static final Pattern BAD_COORDINATE =
            Pattern.compile("com\\.github\\.3368488233:XrWarp:v2\\.3\\.5\\b");
    private static final Set<String> TEXT_EXTENSIONS = Set.of(
            ".java", ".yml", ".yaml", ".md", ".txt", ".sh", ".xml", ".properties", ".log");

    @Test
    void allJitPackCoordinatesMatchPublishedUsableTag() throws IOException {
        Path root = Path.of("").toAbsolutePath();
        List<String> bad = new ArrayList<>();
        List<String> mismatched = new ArrayList<>();
        List<String> found = new ArrayList<>();
        try (Stream<Path> paths = Files.walk(root)) {
            for (Path path : paths.filter(Files::isRegularFile).toList()) {
                String relative = root.relativize(path).toString().replace('\\', '/');
                if (relative.startsWith(".git/") || relative.startsWith("target/")
                        || relative.startsWith("verification/logs/")) continue;
                String name = path.getFileName().toString();
                int dot = name.lastIndexOf('.');
                String ext = dot < 0 ? "" : name.substring(dot).toLowerCase();
                if (!TEXT_EXTENSIONS.contains(ext)) continue;
                String text;
                try {
                    text = Files.readString(path, StandardCharsets.UTF_8);
                } catch (IOException binary) {
                    continue;
                }
                if (BAD_COORDINATE.matcher(text).find()) bad.add(relative);
                Matcher matcher = COORDINATE.matcher(text);
                while (matcher.find()) {
                    String coordinate = matcher.group();
                    found.add(relative + " -> " + coordinate);
                    if (!coordinate.equals(VALID_COORDINATE)) {
                        mismatched.add(relative + " -> " + coordinate);
                    }
                }
            }
        }
        assertTrue(bad.isEmpty(), "仓库内不得残留不可用旧坐标：" + bad);
        assertTrue(mismatched.isEmpty(), "JitPack 坐标必须统一为 " + VALID_COORDINATE + "：" + mismatched);
        assertTrue(found.stream().anyMatch(item -> item.startsWith("src/main/resources/config.yml -> ")),
                "config.yml 必须包含公共 JitPack 坐标：" + found);
        assertTrue(found.stream().anyMatch(item -> item.startsWith(
                        "src/main/java/com/xrwarp/economy/WithdrawalQuery.java -> ")),
                "WithdrawalQuery.java 必须包含公共 JitPack 坐标：" + found);
    }

    @Test
    void configAndJavadocExplainVersionAndLocalInstallFallback() throws IOException {
        String config = Files.readString(Path.of("src/main/resources/config.yml"));
        String javadoc = Files.readString(Path.of(
                "src/main/java/com/xrwarp/economy/WithdrawalQuery.java"));
        for (String text : List.of(config, javadoc)) {
            assertTrue(text.contains(VALID_COORDINATE), "缺少可用 JitPack 坐标");
            assertTrue(text.contains("版本需与运行中插件一致"), "缺少版本一致说明");
            assertTrue(text.contains("Release 资产 JAR") && text.contains("install-file"),
                    "缺少 JitPack 不可用时改用 Release JAR 本地 install-file 说明");
        }
        assertEquals("com.github.3368488233:XrWarp:2.3.5-r19", VALID_COORDINATE);
    }
}
