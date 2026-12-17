package com.xrwarp.store;

import com.xrwarp.config.XrConfig;
import com.xrwarp.model.FirstJoinRecord;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** P2-01：百万行历史记录不常驻内存；有界 LRU/TTL 缓存淘汰后 DONE 仍是 DONE。 */
public final class FirstJoinStoreMemoryTest {

    @Test
    void millionRowsKeepMemoryBoundedAndEvictionNeverResurrectsPending() throws Exception {
        String dbName = "xrwarp_mem_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        Logger log = Logger.getLogger("XrWarpFirstJoinMemoryTest");
        log.setUseParentHandlers(false);
        Database db = Database.open(new XrConfig.StorageSettings(
                "h2", "xrwarp_", "mem:" + dbName, false, "127.0.0.1", 3306,
                "minecraft", "root", "", false, "UTC", 4, 1, 5000
        ), Path.of(System.getProperty("java.io.tmpdir")), log);
        FirstJoinStore store = null;
        try (Connection c = db.connection(); Statement st = c.createStatement()) {
            long insertStart = System.nanoTime();
            int inserted = st.executeUpdate("INSERT INTO " + db.table("first_join")
                    + " (player_uuid, record_state, world_name, pos_x, pos_y, pos_z, yaw, pitch,"
                    + " updated_at, revision) "
                    + "SELECT CONCAT('00000000-0000-0000-0000-',"
                    + " RIGHT(CONCAT('000000000000', CAST(\"X\" AS VARCHAR)), 12)),"
                    + " 'DONE', 'world', 0, 64, 0, 0, 0, 1000, 1"
                    + " FROM SYSTEM_RANGE(1, 1000000)");
            assertEquals(1_000_000, inserted, "应写入 100 万条历史 DONE 记录");
            long insertMs = (System.nanoTime() - insertStart) / 1_000_000L;
            System.out.println("FirstJoinStoreMemoryTest 准备 1,000,000 行耗时 " + insertMs + " ms");
        }
        try {
            store = new FirstJoinStore(db, log, 128, 60_000L, 300_000L);
            assertTrue(store.load());
            assertEquals(1_000_000L, store.cachedCount(), "只记录总数，不预载全表");
            assertEquals(0, store.cacheSize(), "load 后缓存应为空，证明不是全量常驻");

            UUID first = UUID.fromString("00000000-0000-0000-0000-000000000001");
            UUID middle = UUID.fromString("00000000-0000-0000-0000-000000500000");
            UUID last = UUID.fromString("00000000-0000-0000-0000-000000999999");
            assertEquals(FirstJoinRecord.State.DONE, store.lookup(first).record().state());
            assertEquals(FirstJoinRecord.State.DONE, store.lookup(middle).record().state());
            assertEquals(FirstJoinRecord.State.DONE, store.lookup(last).record().state());

            // 2000 次随机/顺序查询后缓存不得超过配置上限（128），旧条目被淘汰。
            for (int i = 1; i <= 2000; i++) {
                UUID id = UUID.fromString(String.format(
                        "00000000-0000-0000-0000-%012d", (i * 499L) % 1_000_000 + 1));
                FirstJoinStore.LookupResult r = store.lookup(id);
                assertTrue(r.ok());
                assertEquals(FirstJoinRecord.State.DONE, r.record().state());
                assertTrue(store.cacheSize() <= 128, "缓存不得突破有界上限");
            }
            assertTrue(store.cacheSize() <= 128);

            // first 已被淘汰出缓存；重新查库仍是 DONE，且新 PENDING 不能覆盖/重新随机。
            FirstJoinRecord pending = new FirstJoinRecord(first, "world", 999, 70, 999, 0f, 0f,
                    FirstJoinRecord.State.PENDING, System.currentTimeMillis());
            assertFalse(store.claimPending(pending), "历史 DONE 淘汰后不能再被抢占为 PENDING");
            assertFalse(store.put(pending), "历史 DONE 不得被通用写退回 PENDING");
            FirstJoinRecord after = store.lookup(first).record();
            assertEquals(FirstJoinRecord.State.DONE, after.state());
            assertEquals(0.0, after.x());
        } finally {
            if (store != null) store.close();
            db.close();
        }
    }
}
