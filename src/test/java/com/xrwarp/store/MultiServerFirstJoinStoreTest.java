package com.xrwarp.store;

import com.xrwarp.config.XrConfig;
import com.xrwarp.model.FirstJoinRecord;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** P0-04：多服共享库权威读取、原子首登抢占、DONE 不可回退与 fail-closed。 */
public final class MultiServerFirstJoinStoreTest {

    @Test
    void sharedDatabaseIsAuthoritativeAndConcurrentFirstJoinHasSingleWinner() throws Exception {
        String dbName = "xrwarp_multi_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        Path dir = Path.of(System.getProperty("java.io.tmpdir"));
        Logger log = Logger.getLogger("XrWarpMultiServerStoreTest");
        log.setUseParentHandlers(false);
        Database dbA = open(dir, dbName);
        Database dbB = open(dir, dbName);
        FirstJoinStore a = new FirstJoinStore(dbA, log, 256, 60_000L, 300_000L);
        FirstJoinStore b = new FirstJoinStore(dbB, log, 256, 60_000L, 300_000L);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            assertTrue(a.load());
            assertTrue(b.load());

            // A 初始写 PENDING；B 读过并缓存后，A 完成 DONE，B 必须立即以库为准看到 DONE。
            UUID player = UUID.randomUUID();
            FirstJoinRecord pending = new FirstJoinRecord(player, "world", 10, 64, 20, 0f, 0f,
                    FirstJoinRecord.State.PENDING, System.currentTimeMillis());
            assertTrue(a.claimPending(pending));
            assertEquals(FirstJoinRecord.State.PENDING, b.lookup(player).record().state());
            FirstJoinRecord done = new FirstJoinRecord(player, "world", 10.5, 65, 20.5, 0f, 0f,
                    FirstJoinRecord.State.DONE, System.currentTimeMillis());
            assertTrue(a.putAsyncFuture(done).get(5, TimeUnit.SECONDS));
            FirstJoinStore.LookupResult readByB = b.lookup(player);
            assertTrue(readByB.ok());
            assertEquals(FirstJoinRecord.State.DONE, readByB.record().state(),
                    "B 必须立即读到 A 写入的 DONE，不能命中旧 PENDING 缓存");

            // 新 PENDING 绝不能覆盖已有 DONE（无论直接写还是首登抢占）。
            assertFalse(b.claimPending(pending), "DONE 后不能再抢占 PENDING");
            assertFalse(b.put(pending), "DONE 后通用写也不能退回 PENDING");
            assertEquals(FirstJoinRecord.State.DONE, a.lookup(player).record().state());

            // 多服并发首登：5000 轮 x 2 服 = 10000 次 claim，每轮恰好一个成功。
            int rounds = 5000;
            AtomicInteger winners = new AtomicInteger();
            AtomicInteger badRounds = new AtomicInteger();
            CyclicBarrier barrier = new CyclicBarrier(2);
            List<UUID> ids = new ArrayList<>(rounds);
            for (int i = 0; i < rounds; i++) {
                UUID id = UUID.randomUUID();
                ids.add(id);
                FirstJoinRecord p1 = new FirstJoinRecord(id, "world", i, 64, i, 0f, 0f,
                        FirstJoinRecord.State.PENDING, System.currentTimeMillis());
                FirstJoinRecord p2 = new FirstJoinRecord(id, "world", i + 0.25, 64, i + 0.25,
                        0f, 0f, FirstJoinRecord.State.PENDING, System.currentTimeMillis());
                Future<Boolean> f1 = pool.submit(() -> {
                    barrier.await(5, TimeUnit.SECONDS);
                    return a.claimPending(p1);
                });
                Future<Boolean> f2 = pool.submit(() -> {
                    barrier.await(5, TimeUnit.SECONDS);
                    return b.claimPending(p2);
                });
                boolean first = f1.get(15, TimeUnit.SECONDS);
                boolean second = f2.get(15, TimeUnit.SECONDS);
                if (first ^ second) {
                    winners.incrementAndGet();
                } else {
                    badRounds.incrementAndGet();
                }
            }
            assertEquals(rounds, winners.get(), "每轮并发首登必须恰好一个 PENDING 计划");
            assertEquals(0, badRounds.get(), "10000 次 claim 不得出现竞态失败");
            assertEquals(10000, rounds * 2, "claim 调用总次数应为 10000");
            assertEquals(rounds + 1, a.count(), "两服共享库应只有每 UUID 一条记录");

            // 读取失败必须 fail-closed（!ok），调用方不能把失败当“无记录”而重新随机。
            dbB.close();
            FirstJoinStore.LookupResult failed = b.lookup(ids.get(0));
            assertFalse(failed.ok(), "数据库不可用时读取必须返回失败");
        } finally {
            pool.shutdownNow();
            try { a.close(); } catch (Throwable ignored) { }
            try { b.close(); } catch (Throwable ignored) { }
            try { dbA.close(); } catch (Throwable ignored) { }
            try { dbB.close(); } catch (Throwable ignored) { }
        }
    }

    private static Database open(Path dir, String memName) throws Exception {
        return Database.open(new XrConfig.StorageSettings(
                "h2", "xrwarp_", "mem:" + memName, false, "127.0.0.1", 3306,
                "minecraft", "root", "", false, "UTC", 8, 2, 5000
        ), dir, Logger.getLogger("XrWarpMultiServerStoreTest"));
    }
}
