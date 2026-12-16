import com.xrwarp.config.XrConfig;
import com.xrwarp.model.FirstJoinRecord;
import com.xrwarp.store.Database;
import com.xrwarp.store.FirstJoinStore;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

/**
 * 首次进服 SQL 存储测试：H2 建表、PENDING/DONE、重启恢复、删除、覆盖和并发写。
 */
public final class FirstJoinStoreTest {

    private static int passed;
    private static int failed;

    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory("xrwarp-first-join-sql-test");
        Logger log = Logger.getLogger("XrWarpFirstJoinStoreTest");
        Database database = openDatabase(dir, "test_first_");
        try {
            FirstJoinStore store = new FirstJoinStore(database, log);
            check("空表可载入", store.load() && store.available());
            check("空表数量为 0", store.count() == 0);

            UUID a = UUID.randomUUID();
            FirstJoinRecord pending = new FirstJoinRecord(a, "world", 1.5, 64, -2.5, 90f, 0f,
                    FirstJoinRecord.State.PENDING, 1000L);
            check("PENDING 同步写入成功", store.put(pending));
            check("PENDING 可立即读取",
                    store.get(a).orElseThrow().state() == FirstJoinRecord.State.PENDING);

            store.close();
            FirstJoinStore reloaded = new FirstJoinStore(database, log);
            check("重启后 PENDING 可读", reloaded.load()
                    && reloaded.get(a).orElseThrow().state() == FirstJoinRecord.State.PENDING);
            check("重启后坐标一致", reloaded.get(a).orElseThrow().x() == 1.5);

            FirstJoinRecord done = new FirstJoinRecord(a, "world", 1.5, 64, -2.5, 90f, 0f,
                    FirstJoinRecord.State.DONE, 2000L);
            reloaded.putAsync(done);
            reloaded.close();
            FirstJoinStore afterDone = new FirstJoinStore(database, log);
            check("DONE 异步写入可读", afterDone.load()
                    && afterDone.get(a).orElseThrow().state() == FirstJoinRecord.State.DONE);

            UUID b = UUID.randomUUID();
            FirstJoinRecord second = new FirstJoinRecord(b, "world_nether", 3.5, 70, 4.5, 0f, 10f,
                    FirstJoinRecord.State.DONE, 3000L);
            check("第二条记录写入", afterDone.put(second) && afterDone.count() == 2);
            check("删除记录成功", afterDone.remove(a) && afterDone.count() == 1);
            afterDone.close();
            FirstJoinStore afterRemove = new FirstJoinStore(database, log);
            check("删除后重启不复活", afterRemove.load()
                    && afterRemove.get(a).isEmpty() && afterRemove.get(b).isPresent());

            FirstJoinRecord invalid = new FirstJoinRecord(UUID.randomUUID(), "bad\tworld",
                    0, 64, 0, 0f, 0f, FirstJoinRecord.State.DONE, 1L);
            check("非法世界名拒绝写入", !afterRemove.put(invalid));

            UUID c = UUID.randomUUID();
            FirstJoinRecord first = new FirstJoinRecord(c, "world", 1.0, 64, 1.0, 0f, 0f,
                    FirstJoinRecord.State.PENDING, 100L);
            FirstJoinRecord overwrite = new FirstJoinRecord(c, "world", 9.0, 65, 9.0, 45f, 0f,
                    FirstJoinRecord.State.DONE, 200L);
            check("同 UUID 可覆盖", afterRemove.put(first) && afterRemove.put(overwrite)
                    && afterRemove.get(c).orElseThrow().x() == 9.0);
            afterRemove.close();
            FirstJoinStore afterOverwrite = new FirstJoinStore(database, log);
            check("覆盖后重启仍为新值", afterOverwrite.load()
                    && afterOverwrite.get(c).orElseThrow().state() == FirstJoinRecord.State.DONE
                    && afterOverwrite.get(c).orElseThrow().x() == 9.0);
            afterOverwrite.close();
            FirstJoinStore concurrentStore = new FirstJoinStore(database, log);
            check("并发测试存储可载入", concurrentStore.load());

            // 并发写入：PENDING 同步 + DONE 异步，最终每条记录都应是 DONE。
            int threads = 8;
            int perThread = 8;
            List<UUID> uuids = new ArrayList<>();
            ExecutorService pool = Executors.newFixedThreadPool(threads);
            CountDownLatch start = new CountDownLatch(1);
            CountDownLatch doneLatch = new CountDownLatch(threads);
            for (int t = 0; t < threads; t++) {
                pool.execute(() -> {
                    try {
                        start.await();
                        for (int i = 0; i < perThread; i++) {
                            UUID id = UUID.randomUUID();
                            synchronized (uuids) {
                                uuids.add(id);
                            }
                            FirstJoinRecord p = new FirstJoinRecord(id, "world", 1, 64, 1,
                                    0f, 0f, FirstJoinRecord.State.PENDING,
                                    System.currentTimeMillis());
                            if (!concurrentStore.put(p)) {
                                throw new IllegalStateException("PENDING 写入失败");
                            }
                            FirstJoinRecord d = new FirstJoinRecord(id, "world", 2, 65, 2,
                                    0f, 0f, FirstJoinRecord.State.DONE,
                                    System.currentTimeMillis());
                            concurrentStore.putAsync(d);
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } finally {
                        doneLatch.countDown();
                    }
                });
            }
            start.countDown();
            doneLatch.await(30, TimeUnit.SECONDS);
            pool.shutdown();
            concurrentStore.close();
            FirstJoinStore concurrent = new FirstJoinStore(database, log);
            boolean concurrentOk = concurrent.load()
                    && uuids.stream().allMatch(id -> concurrent.get(id)
                    .map(r -> r.state() == FirstJoinRecord.State.DONE).orElse(false));
            check("并发 PENDING/DONE 最终为 DONE", concurrentOk);
            check("并发后总数正确", concurrent.count() == 2 + threads * perThread);
            concurrent.close();

            // 竞态回归：异步 DONE 排队后立刻删除/被新 PENDING 覆盖，旧任务不得写回数据库。
            FirstJoinStore raceStore = new FirstJoinStore(database, log);
            check("竞态测试存储可载入", raceStore.load());
            List<UUID> removed = new ArrayList<>();
            List<UUID> overwritten = new ArrayList<>();
            for (int i = 0; i < 40; i++) {
                UUID removedId = UUID.randomUUID();
                removed.add(removedId);
                raceStore.put(new FirstJoinRecord(removedId, "world", 1, 64, 1, 0f, 0f,
                        FirstJoinRecord.State.PENDING, System.currentTimeMillis()));
                raceStore.putAsync(new FirstJoinRecord(removedId, "world", 2, 65, 2, 0f, 0f,
                        FirstJoinRecord.State.DONE, System.currentTimeMillis()));
                raceStore.remove(removedId);

                UUID overwriteId = UUID.randomUUID();
                overwritten.add(overwriteId);
                raceStore.put(new FirstJoinRecord(overwriteId, "world", 3, 66, 3, 0f, 0f,
                        FirstJoinRecord.State.PENDING, System.currentTimeMillis()));
                raceStore.putAsync(new FirstJoinRecord(overwriteId, "world", 4, 67, 4, 0f, 0f,
                        FirstJoinRecord.State.DONE, System.currentTimeMillis()));
                raceStore.put(new FirstJoinRecord(overwriteId, "world", 5, 68, 5, 0f, 0f,
                        FirstJoinRecord.State.PENDING, System.currentTimeMillis()));
            }
            raceStore.close();
            FirstJoinStore raceReload = new FirstJoinStore(database, log);
            boolean raceLoaded = raceReload.load();
            check("异步 DONE 不会复活已删除记录", raceLoaded
                    && removed.stream().allMatch(id -> raceReload.get(id).isEmpty()));
            check("旧异步 DONE 不覆盖更新的 PENDING", raceLoaded
                    && overwritten.stream().allMatch(id -> raceReload.get(id)
                    .map(r -> r.state() == FirstJoinRecord.State.PENDING && r.x() == 5.0)
                    .orElse(false)));
            raceReload.close();

            UUID legacyId = UUID.randomUUID();
            Path legacy = dir.resolve("first-join.tsv");
            Files.writeString(legacy, "# header\n"
                    + legacyId + "\tDONE\tworld\t12.5\t70.0\t-3.5\t90.0\t0.0\t12345\n"
                    + "not-a-uuid\tDONE\tworld\t0\t0\t0\t0\t0\t1\n");
            FirstJoinStore migratedStore = new FirstJoinStore(database, log);
            check("迁移前存储可载入", migratedStore.load());
            check("旧 TSV 迁移一条", migratedStore.migrateLegacy(legacy) == 1);
            check("旧 TSV 记录可读", migratedStore.get(legacyId).isPresent()
                    && migratedStore.get(legacyId).orElseThrow().y() == 70.0);
            check("迁移后旧文件改名", !Files.exists(legacy)
                    && Files.exists(dir.resolve("first-join.tsv.migrated")));
            check("重复迁移不重复写入", migratedStore.migrateLegacy(legacy) == 0);
            migratedStore.close();
        } finally {
            database.close();
        }

        System.out.println("通过 " + passed + " 项，失败 " + failed + " 项");
        if (failed > 0) System.exit(1);
    }

    private static Database openDatabase(Path dir, String prefix) throws Exception {
        String file = dir.resolve("data/xrwarp").toString();
        return Database.open(new XrConfig.StorageSettings(
                "h2", prefix, file, false, "127.0.0.1", 3306,
                "minecraft", "root", "", false, "UTC", 4, 1, 5000
        ), dir, Logger.getLogger("XrWarpFirstJoinStoreTest"));
    }

    private static void check(String name, boolean ok) {
        if (ok) {
            passed++;
            System.out.println("[通过] " + name);
        } else {
            failed++;
            System.out.println("[失败] " + name);
        }
    }
}
