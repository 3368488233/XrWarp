package com.xrwarp.animation;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

/**
 * AnimationRecoveryStore 单测：落盘、重读、去重、删除、坏行容错。
 * 纯 Java 实现，不需要服务端。
 */
public final class AnimationRecoveryStoreTest {

    private static int passed;
    private static int failed;

    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory("xrwarp-recovery-test");
        try {
            run(dir);
        } finally {
            deleteTree(dir);
        }
        System.out.println("AnimationRecoveryStoreTest 通过 " + passed + " 项，失败 " + failed + " 项");
        if (failed > 0) System.exit(1);
    }

    private static void run(Path dir) throws Exception {
        Path file = dir.resolve("animation-recovery.tsv");
        UUID alice = UUID.fromString("11111111-2222-3333-4444-555555555555");
        UUID bob = UUID.fromString("66666666-7777-8888-9999-aaaaaaaaaaaa");

        // 1. 文件不存在时是空表，不报错
        AnimationRecoveryStore store = new AnimationRecoveryStore(file);
        check("空表读取成功", store.load());
        check("空表大小为零", store.size() == 0);
        check("空表查询为空", store.get(alice).isEmpty());

        // 2. 写入一条并立即读回
        AnimationRecoveryStore.Entry entry = new AnimationRecoveryStore.Entry(
                alice, "SURVIVAL", "world", 120.5, 64.0, -330.25, 90.0f, -12.5f, 1_700_000_000_000L);
        check("写入成功", store.put(entry));
        check("写入后大小为一", store.size() == 1);
        AnimationRecoveryStore.Entry read = store.get(alice).orElseThrow();
        check("坐标完整保留", read.x() == 120.5 && read.y() == 64.0 && read.z() == -330.25);
        check("朝向完整保留", read.yaw() == 90.0f && read.pitch() == -12.5f);
        check("模式与世界保留", "SURVIVAL".equals(read.gameMode()) && "world".equals(read.world()));
        check("文件已落盘", Files.isRegularFile(file));

        // 3. 重新加载后记录仍在（模拟服务器重启）
        AnimationRecoveryStore reloaded = new AnimationRecoveryStore(file);
        check("重启后读取成功", reloaded.load());
        check("重启后记录仍在", reloaded.get(alice).isPresent());
        check("重启后时间戳一致", reloaded.get(alice).orElseThrow().updatedAt() == 1_700_000_000_000L);

        // 4. 同一玩家重复登记只保留最新一条
        AnimationRecoveryStore.Entry newer = new AnimationRecoveryStore.Entry(
                alice, "CREATIVE", "world_nether", 1.0, 2.0, 3.0, 0.0f, 0.0f, 1_700_000_001_000L);
        check("覆盖写入成功", reloaded.put(newer));
        check("同一玩家仍只有一条", reloaded.size() == 1);
        check("覆盖后取到新记录", "CREATIVE".equals(reloaded.get(alice).orElseThrow().gameMode()));

        // 5. 两个玩家互不影响
        check("第二人写入成功", reloaded.put(new AnimationRecoveryStore.Entry(
                bob, "SURVIVAL", "world", 9.0, 70.0, 9.0, 45.0f, 10.0f, 1L)));
        check("两人各一条", reloaded.size() == 2);

        // 6. 删除一条后另一条还在，且立即落盘
        reloaded.remove(alice);
        check("删除后剩一条", reloaded.size() == 1);
        AnimationRecoveryStore afterRemove = new AnimationRecoveryStore(file);
        afterRemove.load();
        check("删除已落盘", afterRemove.get(alice).isEmpty());
        check("另一条未受影响", afterRemove.get(bob).isPresent());
        afterRemove.remove(UUID.randomUUID());
        check("删除不存在的记录不抛异常", afterRemove.size() == 1);

        // 7. 坏行容错：字段不足、uuid 非法、数字非法都只跳过该行
        Path corrupt = dir.resolve("corrupt.tsv");
        Files.writeString(corrupt, String.join("\n",
                "# 头部注释",
                "",
                "not-a-uuid\tSURVIVAL\tworld\t1\t2\t3\t0\t0\t1",
                alice + "\tSURVIVAL\tworld\t1\t2",
                bob + "\tSURVIVAL\tworld\tabc\t2\t3\t0\t0\t1",
                alice + "\tSURVIVAL\tworld\tNaN\t64\t-10\t30\t5\t123",
                alice + "\tSURVIVAL\tworld\t10\t64\t-10\t30\t5\t123"), StandardCharsets.UTF_8);
        AnimationRecoveryStore tolerant = new AnimationRecoveryStore(corrupt);
        check("坏表仍能加载", tolerant.load());
        check("坏行被跳过只留好行", tolerant.size() == 1);
        check("好行内容正确", tolerant.get(alice).orElseThrow().z() == -10.0
                && tolerant.get(alice).orElseThrow().pitch() == 5.0f);

        // 8. 自动创建父目录
        Path nested = dir.resolve("a/b/c/recovery.tsv");
        AnimationRecoveryStore deep = new AnimationRecoveryStore(nested);
        check("深层目录写入成功", deep.put(entry));
        check("深层文件存在", Files.isRegularFile(nested));

        // 9. 空表删除后文件内容只剩头部
        deep.remove(alice);
        long dataLines = Files.readAllLines(nested, StandardCharsets.UTF_8).stream()
                .filter(line -> !line.isBlank() && !line.startsWith("#")).count();
        check("清空后不留数据行", dataLines == 0);
    }

    private static void check(String name, boolean ok) {
        if (ok) {
            passed++;
        } else {
            failed++;
            System.out.println("失败：" + name);
        }
    }

    private static void deleteTree(Path root) throws IOException {
        if (!Files.exists(root)) return;
        try (var stream = Files.walk(root)) {
            stream.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                    // 临时目录清理失败不影响测试结论。
                }
            });
        }
    }
}