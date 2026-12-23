package com.xrwarp;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertTrue;

/** P2-4：README.md / VERIFICATION.md 中仓库内相对路径与 git show 历史日志引用必须全部有效。 */
public final class DocRelativePathTest {

    private static final List<String> DOCS = List.of("README.md", "VERIFICATION.md");
    private static final List<String> REPO_PREFIXES = List.of(
            "verification/", "src/", "third_party/", ".mvn/", ".github/");
    private static final Pattern CODE = Pattern.compile("`([^`\\n]+)`");
    private static final Pattern GIT_SHOW = Pattern.compile("^git show ([0-9a-fA-F]{7,40}):(.+)$");
    private static final Pattern LINE_SUFFIX = Pattern.compile(":\\d+(?:-\\d+)?$");

    @Test
    void allRepositoryRelativePathsInDocsExist() throws Exception {
        List<String> failures = new ArrayList<>();
        Map<String, List<String>> treeCache = new HashMap<>();
        int checked = 0;
        for (String doc : DOCS) {
            List<String> lines = Files.readAllLines(Path.of(doc), StandardCharsets.UTF_8);
            for (int i = 0; i < lines.size(); i++) {
                Matcher codeMatcher = CODE.matcher(lines.get(i));
                while (codeMatcher.find()) {
                    String code = codeMatcher.group(1);
                    Matcher show = GIT_SHOW.matcher(code);
                    if (show.matches()) {
                        checked++;
                        String commit = show.group(1);
                        String path = show.group(2);
                        if (path.contains("*")) {
                            List<String> files = gitTree(commit, treeCache);
                            String prefix = path.substring(0, path.indexOf('*'));
                            if (files == null || files.stream().noneMatch(item -> item.startsWith(prefix))) {
                                failures.add(doc + ":" + (i + 1) + ": " + code);
                            }
                        } else if (!gitPathExists(commit, path)) {
                            failures.add(doc + ":" + (i + 1) + ": " + code);
                        }
                        continue;
                    }
                    if (REPO_PREFIXES.stream().noneMatch(code::startsWith)) continue;
                    String path = LINE_SUFFIX.matcher(code).replaceFirst("");
                    if (path.chars().anyMatch(ch -> "<>*{}$ ".indexOf(ch) >= 0)) continue;
                    checked++;
                    if (!Files.exists(Path.of(path))) {
                        failures.add(doc + ":" + (i + 1) + ": " + code);
                    }
                }
            }
        }
        assertTrue(failures.isEmpty(), "发现失效相对路径：" + failures);
        System.out.println("无失效相对路径：" + String.join("、", DOCS)
                + "（已校验 " + checked + " 个引用）");
    }

    private static List<String> gitTree(String commit, Map<String, List<String>> cache) {
        if (cache.containsKey(commit)) return cache.get(commit);
        try {
            ProcessResult result = run("git", "ls-tree", "-r", "--name-only", commit);
            List<String> files = result.exit == 0
                    ? result.output.lines().filter(line -> !line.isBlank()).toList() : null;
            cache.put(commit, files);
            return files;
        } catch (Exception e) {
            cache.put(commit, null);
            return null;
        }
    }

    private static boolean gitPathExists(String commit, String path) throws IOException, InterruptedException {
        return run("git", "cat-file", "-e", commit + ":" + stripTrailingSlash(path)).exit == 0;
    }

    private static String stripTrailingSlash(String path) {
        return path.endsWith("/") ? path.substring(0, path.length() - 1) : path;
    }

    private record ProcessResult(int exit, String output) { }

    private static ProcessResult run(String... command) throws IOException, InterruptedException {
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        return new ProcessResult(process.waitFor(), output);
    }
}
