package com.xrwarp;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertTrue;

/** 防止主类再次膨胀到贴线状态；拆分后的门面类设置更严格的上限。 */
public final class ArchitectureGuardTest {

    private static final int MAX_ANY = 800;
    private static final int MAX_POOL_MANAGER = 600;
    private static final int MAX_RANDOM_ENGINE = 400;
    private static final int MAX_PIPELINE = 520;

    @Test
    void mainClassesStayBelowSizeLimits() throws IOException {
        Path root = Path.of("src/main/java/com/xrwarp");
        List<String> violations = new ArrayList<>();
        int count = 0;
        try (Stream<Path> files = Files.walk(root)) {
            for (Path file : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                count++;
                int lines = (int) Files.lines(file).count();
                String name = file.getFileName().toString();
                int limit = switch (name) {
                    case "SpotPoolManager.java" -> MAX_POOL_MANAGER;
                    case "RandomEngine.java" -> MAX_RANDOM_ENGINE;
                    case "SpotPoolCandidatePipeline.java", "RandomSearchRunner.java" -> MAX_PIPELINE;
                    default -> MAX_ANY;
                };
                if (lines > limit) {
                    violations.add(file + "=" + lines + " > " + limit);
                }
            }
        }
        assertTrue(count > 70, "主源码扫描数量异常：" + count);
        assertTrue(violations.isEmpty(), "类行数超出上限：" + violations);
    }
}
