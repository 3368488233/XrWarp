package com.xrwarp;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** P0-07：每个 shade 运行时依赖都必须在 NOTICE 中声明并附带完整许可正文。 */
public final class LicenseNoticeTest {

    private static final Map<String, List<String>> REQUIRED = new LinkedHashMap<>();

    static {
        REQUIRED.put("com.zaxxer:HikariCP:5.1.0", List.of("licenses/Apache-2.0.txt"));
        REQUIRED.put("com.h2database:h2:2.3.232", List.of("licenses/MPL-2.0.txt", "licenses/EPL-1.0.txt"));
        REQUIRED.put("com.mysql:mysql-connector-j:8.4.0", List.of(
                "licenses/mysql-connector-j-LICENSE.txt", "licenses/GPL-2.0.txt"));
        REQUIRED.put("com.google.protobuf:protobuf-java:3.25.1", List.of("licenses/BSD-3-Clause.txt"));
        REQUIRED.put("org.mariadb.jdbc:mariadb-java-client:3.5.11", List.of(
                "licenses/LGPL-2.1.txt", "licenses/GPL-2.0.txt"));
    }

    @Test
    void shadedDependenciesHaveNoticesAndFullLicenseTexts() throws IOException {
        Path resources = Path.of("src/main/resources");
        String notices = Files.readString(resources.resolve("THIRD_PARTY_NOTICES.txt"),
                StandardCharsets.UTF_8);
        for (Map.Entry<String, List<String>> entry : REQUIRED.entrySet()) {
            assertTrue(notices.contains(entry.getKey()),
                    "THIRD_PARTY_NOTICES 缺少运行时依赖坐标：" + entry.getKey());
            for (String license : entry.getValue()) {
                Path file = resources.resolve(license);
                assertTrue(Files.isRegularFile(file), "缺少许可证正文：" + license);
                assertTrue(Files.size(file) > 1000, "许可证正文不完整：" + license);
            }
        }
        assertFalse(notices.contains("com.google.code.gson:gson"),
                "Gson 仅为 provided 依赖，不应声明为 shaded 运行时组件");
    }

    @Test
    void jarRootLicenseIsProjectGplv3AndCopiesMatchRoot() throws IOException {
        Path root = Path.of("LICENSE");
        Path resource = Path.of("src/main/resources/LICENSE");
        String project = Files.readString(root, StandardCharsets.UTF_8);
        assertTrue(project.contains("GNU GENERAL PUBLIC LICENSE\n                       Version 3, 29 June 2007"));
        assertEquals(project, Files.readString(resource, StandardCharsets.UTF_8),
                "资源 LICENSE 必须与仓库根 GPLv3 正文完全一致");
        assertTrue(Files.size(root) < 40_000, "根 LICENSE 不应是 MySQL 手册（82KB）");
        assertTrue(Files.readString(Path.of("src/main/resources/licenses/GPL-3.0.txt"),
                StandardCharsets.UTF_8).contains("GNU GENERAL PUBLIC LICENSE"));
    }
}
