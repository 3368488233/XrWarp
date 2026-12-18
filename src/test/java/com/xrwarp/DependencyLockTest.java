package com.xrwarp;

import org.junit.jupiter.api.Test;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** P0-06：pom 禁止 SNAPSHOT，Paper 固定归档与全部解析依赖均由锁文件 SHA-256 约束。 */
public final class DependencyLockTest {

    @Test
    void pomHasNoSnapshotAndEveryDependencyMatchesLockHashes() throws Exception {
        String pom = Files.readString(Path.of("pom.xml"), StandardCharsets.UTF_8);
        assertFalse(pom.contains("SNAPSHOT"),
                "pom.xml 不得包含 SNAPSHOT 版本或快照仓库");
        assertTrue(Files.isExecutable(Path.of("verification/update-dependency-lock.sh")),
                "依赖锁更新脚本必须存在且可执行");

        Map<String, String> lock = new LinkedHashMap<>();
        for (String line : Files.readAllLines(Path.of("verification/dependency-lock.properties"), StandardCharsets.UTF_8)) {
            if (line.isBlank() || line.startsWith("#")) continue;
            int eq = line.indexOf('=');
            assertTrue(eq > 0, "非法依赖锁行：" + line);
            lock.put(line.substring(0, eq), line.substring(eq + 1).trim());
        }
        assertTrue(lock.size() > 10, "依赖锁文件内容异常");

        // 固定 Paper 归档在仓库内，直接复算 JAR/POM 哈希。
        Path localRepo = Path.of("third_party/maven-repo/io/papermc/paper/paper-api");
        for (String name : lock.keySet()) {
            if (!name.startsWith("paper.") || !name.endsWith(".jar.sha256")) continue;
            String version = name.substring("paper.".length(), name.length() - ".jar.sha256".length());
            Path dir = localRepo.resolve(version);
            assertTrue(Files.isRegularFile(dir.resolve("paper-api-" + version + ".jar")),
                    "缺少固定 Paper JAR：" + version);
            assertEquals(lock.get(name), sha256(dir.resolve("paper-api-" + version + ".jar")),
                    "固定 Paper JAR 哈希与锁文件不一致：" + version);
            String pomKey = "paper." + version + ".pom.sha256";
            assertTrue(lock.containsKey(pomKey), "缺少固定 Paper POM 哈希：" + version);
            assertEquals(lock.get(pomKey), sha256(dir.resolve("paper-api-" + version + ".pom")),
                    "固定 Paper POM 哈希与锁文件不一致：" + version);
        }

        // 使用 Maven 注入的实际本地仓库（-Dmaven.repo.local 时随 settings.localRepository 变化），
        // 不再硬编码 user.home/.m2；测试不要求 ~/.m2 存在。
        String injectedRepo = System.getProperty("xrwarp.localRepo");
        if (injectedRepo == null || injectedRepo.isBlank()) {
            injectedRepo = System.getProperty("maven.repo.local");
        }
        assertTrue(injectedRepo != null && !injectedRepo.isBlank(),
                "缺少 Maven 本地仓库注入属性 xrwarp.localRepo/maven.repo.local");
        Path mavenRepo = Path.of(injectedRepo);

        // 按当前 JDK 对应的 Paper API 变体选择锁分组：锁文件由更新脚本按 Maven 实际
        // dependency:list 写入 variant.<paperVersion>=...，只强制校验当前变体的依赖集合；
        // 其它变体 JAR 若已在仓库中也必须匹配哈希。
        String paperVersion = System.getProperty("xrwarp.paper.version");
        if (paperVersion == null || paperVersion.isBlank()) {
            paperVersion = Runtime.version().feature() < 21
                    ? "1.20.4-R0.1-pinned176" : "1.20.6-R0.1-pinned127";
        }
        String variantKey = "variant." + paperVersion;
        String variantValue = lock.get(variantKey);
        assertTrue(variantValue != null && !variantValue.isBlank(),
                "依赖锁缺少当前 JDK/Paper 变体分组：" + variantKey);
        java.util.Set<String> activeCoords = new java.util.LinkedHashSet<>(
                java.util.Arrays.asList(variantValue.split(",")));

        int checked = 0;
        java.util.List<String> absentActive = new java.util.ArrayList<>();
        java.util.List<String> checkedOtherVariant = new java.util.ArrayList<>();
        for (String coord : activeCoords) {
            String lockKey = "dep." + coord + ":jar.sha256";
            String expected = lock.get(lockKey);
            assertTrue(expected != null, "变体分组依赖未写入锁文件：" + lockKey);
            String[] parts = coord.split(":");
            assertEquals(3, parts.length, "非法依赖锁坐标：" + coord);
            Path jar = mavenRepo.resolve(parts[0].replace('.', '/'))
                    .resolve(parts[1]).resolve(parts[2])
                    .resolve(parts[1] + "-" + parts[2] + ".jar");
            if (!Files.isRegularFile(jar)) {
                absentActive.add(coord);
                continue;
            }
            assertEquals(expected, sha256(jar), "依赖 JAR 哈希与锁文件不一致：" + coord);
            checked++;
        }
        assertTrue(absentActive.isEmpty(),
                "当前 JDK/Paper 变体依赖锁缺失（本地仓库=" + mavenRepo + "）：" + absentActive);
        assertTrue(checked >= 50, "当前 JDK 依赖锁实际校验数量过少：" + checked);
        for (String name : lock.keySet()) {
            if (!name.startsWith("dep.") || !name.endsWith(":jar.sha256")) continue;
            String coord = name.substring("dep.".length(), name.length() - ":jar.sha256".length());
            if (activeCoords.contains(coord)) continue;
            String[] parts = coord.split(":");
            if (parts.length != 3) continue;
            Path jar = mavenRepo.resolve(parts[0].replace('.', '/'))
                    .resolve(parts[1]).resolve(parts[2])
                    .resolve(parts[1] + "-" + parts[2] + ".jar");
            if (!Files.isRegularFile(jar)) continue;
            assertEquals(lock.get(name), sha256(jar), "依赖 JAR 哈希与锁文件不一致：" + coord);
            checkedOtherVariant.add(coord);
        }
        // 非当前变体已存在的 JAR 已逐个匹配哈希，不要求它们必须下载到本地仓库。

        // pom 中每个直接依赖（除固定 Paper 别名外）都必须有锁记录。
        var doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse("pom.xml");
        var deps = doc.getElementsByTagName("dependency");
        int direct = 0;
        for (int i = 0; i < deps.getLength(); i++) {
            var node = deps.item(i);
            if (!(node instanceof org.w3c.dom.Element el)) continue;
            // 跳过排除项之外的嵌套 dependency 仅有 dependencyManagement 不存在；
            String g = text(el, "groupId");
            String a = text(el, "artifactId");
            String v = text(el, "version");
            if ("io.papermc.paper".equals(g) && "paper-api".equals(a)) continue;
            if (g == null || a == null || v == null || v.startsWith("$")) continue;
            String key = "dep." + g + ":" + a + ":" + v + ":jar.sha256";
            assertTrue(lock.containsKey(key), "pom 直接依赖未写入锁文件：" + g + ":" + a + ":" + v);
            direct++;
        }
        assertTrue(direct >= 4, "直接依赖扫描数量异常：" + direct);

        // 已排除的 protobuf 不得再出现在锁文件的依赖清单中。
        assertFalse(lock.containsKey("dep.com.google.protobuf:protobuf-java:3.25.1:jar.sha256"),
                "protobuf 已从依赖树排除，不应继续锁定/分发");
    }

    private static String text(org.w3c.dom.Element el, String tag) {
        var list = el.getElementsByTagName(tag);
        return list.getLength() == 0 ? null : list.item(0).getTextContent().trim();
    }

    private static String sha256(Path file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] bytes = digest.digest(Files.readAllBytes(file));
        StringBuilder hex = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) hex.append(String.format("%02x", b));
        return hex.toString();
    }
}
