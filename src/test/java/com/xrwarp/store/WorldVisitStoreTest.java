package com.xrwarp.store;

import com.xrwarp.config.XrConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 按世界首次进入存储：UUID+世界唯一、原子抢占、过期接管、释放与异步排空。 */
public final class WorldVisitStoreTest {

    private static final Logger LOG = Logger.getLogger("WorldVisitStoreTest");

    static {
        LOG.setLevel(Level.OFF);
    }

    private Path folder;
    private Database database;
    private WorldVisitStore store;

    @BeforeEach
    void open() throws Exception {
        LOG.setLevel(Level.OFF);
        folder = Files.createTempDirectory("xrwarp-world-visit");
        XrConfig.StorageSettings storage = new XrConfig.StorageSettings("h2", "wv_",
                "mem:xrwarp_wv_" + UUID.randomUUID().toString().replace("-", ""),
                false, "127.0.0.1", 3306, "minecraft", "root", "", false, "UTC",
                6, 1, 5000);
        database = Database.open(storage, folder, LOG);
        store = new WorldVisitStore(database, LOG, 1_000L);
        assertTrue(store.load(), "world_visits 表应由 Database.createSchema 自动创建");
    }

    @AfterEach
    void close() {
        if (store != null) store.close();
        if (database != null) database.close();
    }

    @Test
    void uniquePerPlayerAndWorldWithClaimCompleteAndRelease() {
        UUID player = UUID.randomUUID();
        long now = 100_000L;
        WorldVisitStore.ClaimOutcome first = store.claim(player, "world_nether", "claim-1", now);
        assertTrue(first.ok() && first.acquired());
        assertEquals(1L, first.revision());
        assertEquals("PENDING", store.visitState(player, "WORLD_NETHER"), "世界名需归一化匹配");

        // 同一玩家同一世界的新鲜 PENDING / 已 DONE 都不能被再次抢占。
        WorldVisitStore.ClaimOutcome duplicate = store.claim(player, "world_nether", "claim-2", now + 100);
        assertTrue(duplicate.ok() && !duplicate.acquired());
        // 同一玩家另一个世界互相独立。
        WorldVisitStore.ClaimOutcome otherWorld = store.claim(player, "world_the_end", "claim-e", now);
        assertTrue(otherWorld.ok() && otherWorld.acquired());
        // 另一个玩家同一世界也互相独立。
        WorldVisitStore.ClaimOutcome otherPlayer = store.claim(UUID.randomUUID(), "world_nether", "claim-x", now);
        assertTrue(otherPlayer.ok() && otherPlayer.acquired());

        assertFalse(store.complete(player, "world_nether", "wrong-claim", 1, 2, 3, now + 200));
        assertTrue(store.complete(player, "world_nether", "claim-1", 12.5, 80, -33.5, now + 300));
        assertEquals("DONE", store.visitState(player, "world_nether"));
        assertTrue(store.visited(player, "world_nether"));
        assertFalse(store.visited(player, "world"));

        WorldVisitStore.ClaimOutcome afterDone = store.claim(player, "world_nether", "claim-3", now + 999_999);
        assertTrue(afterDone.ok() && !afterDone.acquired(), "DONE 永远不能被抢占覆盖");
        // release 只删除匹配 claim_id 的 PENDING，不影响 DONE。
        assertFalse(store.release(player, "world_nether", "claim-1"));
        assertEquals("DONE", store.visitState(player, "world_nether"));

        // 释放另一个世界的 PENDING 后可立即重新认领。
        assertTrue(store.release(player, "world_the_end", "claim-e"));
        assertEquals("", store.visitState(player, "world_the_end"));
        assertTrue(store.claim(player, "world_the_end", "claim-e2", now + 500).acquired());
        assertFalse(store.release(player, "world_the_end", "stale-owner"));
    }

    @Test
    void stalePendingIsTakenOverAtomicallyAndOldClaimCannotComplete() {
        UUID player = UUID.randomUUID();
        long t0 = 100_000L;
        assertTrue(store.claim(player, "world", "old-claim", t0).acquired());
        assertFalse(store.claim(player, "world", "too-early", t0 + 500).acquired(),
                "未过期的 PENDING 不可接管");
        WorldVisitStore.ClaimOutcome takeover = store.claim(player, "world", "new-claim", t0 + 1_500);
        assertTrue(takeover.ok() && takeover.acquired());
        assertTrue(takeover.revision() >= 2);
        assertFalse(store.complete(player, "world", "old-claim", 1, 2, 3, t0 + 1_600),
                "旧节点迟到完成必须被拒绝");
        assertFalse(store.release(player, "world", "old-claim"));
        assertEquals("PENDING", store.visitState(player, "world"));
        assertTrue(store.complete(player, "world", "new-claim", 7, 90, 8, t0 + 1_700));
        assertEquals("DONE", store.visitState(player, "world"));
    }

    @Test
    void concurrentClaimsOnlyOneWins() throws Exception {
        UUID player = UUID.randomUUID();
        int workers = 8;
        ExecutorService pool = Executors.newFixedThreadPool(workers);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<WorldVisitStore.ClaimOutcome>> futures = new ArrayList<>();
        try {
            WorldVisitStore shared = new WorldVisitStore(database, LOG, 1_000L);
            assertTrue(shared.load());
            for (int i = 0; i < workers; i++) {
                String claimId = "parallel-" + i;
                futures.add(pool.submit(() -> {
                    start.await();
                    return shared.claim(player, "world", claimId, 200_000L);
                }));
            }
            start.countDown();
            int acquired = 0;
            for (Future<WorldVisitStore.ClaimOutcome> future : futures) {
                WorldVisitStore.ClaimOutcome outcome = future.get(5, TimeUnit.SECONDS);
                assertTrue(outcome.ok(), "并发抢占不应出现数据库错误：" + outcome.error());
                if (outcome.acquired()) acquired++;
            }
            assertEquals(1, acquired, "跨线程/跨服原子抢占必须恰好一个成功");
            assertEquals("PENDING", store.visitState(player, "world"));
            shared.close();
            // 关闭自己的 store 后再用新实例验证数据仍在共享库。
            WorldVisitStore reopened = new WorldVisitStore(database, LOG);
            assertTrue(reopened.load());
            assertTrue(reopened.visitState(player, "world").equals("PENDING"));
            reopened.close();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void markDoneIsIdempotentAndRemoveAllClearsEveryWorldForPlayerOnly() {
        UUID a = UUID.randomUUID();
        UUID b = UUID.randomUUID();
        long now = 300_000L;
        assertTrue(store.markDone(a, "world", 1, 70, 2, now));
        assertTrue(store.markDone(a, "world", 1, 70, 2, now + 1), "已 DONE 再登记应返回成功且不重复写");
        assertTrue(store.markDone(a, "world_nether", 3, 40, 4, now));
        assertTrue(store.markDone(b, "world", 5, 70, 6, now));
        assertEquals(3, store.count());

        assertEquals(2, store.removeAll(a));
        assertEquals("", store.visitState(a, "world"));
        assertEquals("", store.visitState(a, "world_nether"));
        assertEquals("DONE", store.visitState(b, "world"), "只清除指定玩家");
    }

    @Test
    void asyncOperationsRunInOrderAndCloseDrainsQueuedWrite() throws Exception {
        UUID player = UUID.randomUUID();
        String claimId = UUID.randomUUID().toString();
        CompletableFuture<WorldVisitStore.ClaimOutcome> claim =
                store.claimAsync(player, "world", claimId, 400_000L);
        assertTrue(claim.get(3, TimeUnit.SECONDS).acquired());
        CompletableFuture<Boolean> complete =
                store.completeAsync(player, "world", claimId, 9, 80, 10, 400_100L);
        store.close();
        assertTrue(Boolean.TRUE.equals(complete.get(1, TimeUnit.SECONDS)),
                "close 必须排空已提交的 DONE 写入而不是丢弃");

        WorldVisitStore reopened = new WorldVisitStore(database, LOG);
        assertTrue(reopened.load());
        assertTrue(reopened.visited(player, "world"), "排空后重开数据库记录必须为 DONE");
        reopened.close();
        store = null;
    }
}
