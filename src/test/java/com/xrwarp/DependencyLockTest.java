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

        // 所有 dep.* 坐标的 JAR 哈希必须与本地仓库实际文件一致，更新依赖必须显式改锁文件。
        // 锁文件覆盖 JDK17（Paper 1.20.4）与 JDK21（Paper 1.20.6）两套 API 变体；
        // 当前 JDK 只解析其中一套，另一套的 JAR 在干净仓库中可能尚未下载，允许仅该部分缺省，
        // 但已存在的 JAR 必须逐个匹配哈希，且本套构建至少验证 50 个依赖。
        int checked = 0;
        java.util.List<String> absent = new java.util.ArrayList<>();
        for (String name : lock.keySet()) {
            if (!name.startsWith("dep.") || !name.endsWith(":jar.sha256")) continue;
            String coord = name.substring("dep.".length(), name.length() - ":jar.sha256".length());
            String[] parts = coord.split(":");
            assertEquals(3, parts.length, "非法依赖锁坐标：" + coord);
            Path jar = Path.of(System.getProperty("user.home"), ".m2", "repository",
                    String.join("/", parts[0].split("\\.")), parts[1], parts[2],
                    parts[1] + "-" + parts[2] + ".jar");
            if (!Files.isRegularFile(jar)) {
                absent.add(coord);
                continue;
            }
            assertEquals(lock.get(name), sha256(jar), "依赖 JAR 哈希与锁文件不一致：" + coord);
            checked++;
        }
        assertTrue(checked >= 50, "当前 JDK 依赖锁实际校验数量过少：" + checked + "，缺席：" + absent);
        assertTrue(absent.size() <= 10, "非当前 JDK API 变体的缺席依赖过多：" + absent);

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
