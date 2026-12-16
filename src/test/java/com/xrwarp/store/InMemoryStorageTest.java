package com.xrwarp.store;

import com.xrwarp.config.XrConfig;
import com.xrwarp.model.FirstJoinRecord;
import com.xrwarp.model.TransferRecord;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** H2 内存库真实驱动测试：FirstJoinStore / TransferRepository / 旧 TSV 不覆盖已有 UUID。 */
public final class InMemoryStorageTest {

    @Test
    void firstJoinStoreWorksAgainstRealH2MemoryDatabase() throws Exception {
        String name = "xrwarp_first_" + UUID.randomUUID().toString().replace("-", "");
        Logger logger = quietLogger();
        Database database = openMemory(name, logger);
        FirstJoinStore store = new FirstJoinStore(database, logger);
        try {
            assertTrue(database.description().startsWith("H2 内存 "));
            assertTrue(database.healthy());
            assertTrue(store.load());
            assertTrue(store.available());

            UUID id = UUID.randomUUID();
            FirstJoinRecord pending = new FirstJoinRecord(id, "world", 1.5, 64, -2.5, 90f, 0f,
                    FirstJoinRecord.State.PENDING, 1000L);
            assertTrue(store.put(pending));
            assertEquals(FirstJoinRecord.State.PENDING, store.get(id).orElseThrow().state());

            FirstJoinRecord done = new FirstJoinRecord(id, "world", 4.5, 65, -6.5, 45f, 5f,
                    FirstJoinRecord.State.DONE, 2000L);
            store.putAsync(done);
            store.remove(UUID.randomUUID());
            assertEquals(1, store.count());
        } finally {
            store.close();
            database.close();
        }
    }

    @Test
    void legacyTsvMigrationDoesNotOverwriteExistingUuid() throws Exception {
        String name = "xrwarp_migrate_" + UUID.randomUUID().toString().replace("-", "");
        Logger logger = quietLogger();
        Database database = openMemory(name, logger);
        Path dir = Files.createTempDirectory("xrwarp-memory-migrate");
        FirstJoinStore store = new FirstJoinStore(database, logger);
        try {
            assertTrue(store.load());
            UUID existing = UUID.randomUUID();
            UUID legacyOnly = UUID.randomUUID();
            FirstJoinRecord current = new FirstJoinRecord(existing, "world", 99.5, 70, -99.5,
                    180f, 15f, FirstJoinRecord.State.DONE, 9000L);
            assertTrue(store.put(current));

            Path legacy = dir.resolve("first-join.tsv");
            Files.writeString(legacy, "# header\n"
                    + existing + "\tDONE\tworld\t1.5\t2.0\t3.5\t0.0\t0.0\t1\n"
                    + legacyOnly + "\tPENDING\tworld_nether\t11.5\t80.0\t-12.5\t45.0\t5.0\t2\n"
                    + "broken-line\n"
                    + "not-a-uuid\tDONE\tworld\t0\t0\t0\t0\t0\t3\n");
            assertEquals(1, store.migrateLegacy(legacy), "只导入 SQL 中不存在的 UUID");
            FirstJoinRecord kept = store.get(existing).orElseThrow();
            assertEquals(99.5, kept.x(), "已有 UUID 不得被旧 TSV 覆盖");
            assertEquals(9000L, kept.updatedAt());
            FirstJoinRecord imported = store.get(legacyOnly).orElseThrow();
            assertEquals("world_nether", imported.world());
            assertEquals(FirstJoinRecord.State.PENDING, imported.state());
            assertFalse(Files.exists(legacy));
            assertTrue(Files.exists(dir.resolve("first-join.tsv.migrated")));
            assertEquals(0, store.migrateLegacy(legacy));
            assertEquals(0, store.migrateLegacy(null));
            assertEquals(0, store.migrateLegacy(dir.resolve("missing.tsv")));

            store.close();
            FirstJoinStore reloaded = new FirstJoinStore(database, logger);
            assertTrue(reloaded.load());
            assertEquals(99.5, reloaded.get(existing).orElseThrow().x());
            assertEquals(2, reloaded.count());
            reloaded.close();
        } finally {
            store.close();
            database.close();
        }
    }

    @Test
    void transferRepositoryPersistsAgainstRealH2MemoryDatabase() throws Exception {
        String name = "xrwarp_transfer_" + UUID.randomUUID().toString().replace("-", "");
        Logger logger = quietLogger();
        Database database = openMemory(name, logger);
        TransferRepository repository = new TransferRepository(database, logger);
        try {
            assertTrue(repository.available());
            String requestId = UUID.randomUUID().toString();
            UUID player = UUID.randomUUID();
            long now = System.currentTimeMillis();
            repository.record(new TransferRecord(requestId, player, "Steve", "lobby", "survival",
                    TransferRecord.State.REQUESTED, "wait", now, now));
            repository.record(new TransferRecord(requestId, player, "Steve", "lobby", "survival",
                    TransferRecord.State.SUCCESS, "目标服已接受传送", now, now + 5L));

            String state = null;
            String detail = null;
            for (int i = 0; i < 100; i++) {
                try (Connection connection = database.connection();
                     PreparedStatement statement = connection.prepareStatement(
                             "SELECT transfer_state, detail FROM " + database.table("transfers")
                                     + " WHERE request_id=?")) {
                    statement.setString(1, requestId);
                    try (ResultSet rs = statement.executeQuery()) {
                        if (rs.next()) {
                            state = rs.getString(1);
                            detail = rs.getString(2);
                        }
                    }
                }
                if (TransferRecord.State.SUCCESS.name().equals(state)) break;
                Thread.sleep(20);
            }
            assertEquals(TransferRecord.State.SUCCESS.name(), state);
            assertEquals("目标服已接受传送", detail);

            repository.record(null);
            repository.record(new TransferRecord(null, player, "Steve", "lobby", "survival",
                    TransferRecord.State.FAILED, "bad", now, now));
            assertEquals("H2 内存 " + "mem:" + name, database.description());
        } finally {
            repository.close();
            assertFalse(repository.available());
            database.close();
        }
    }

    @Test
    void memoryDatabaseRejectsInvalidNameAndNullSettings() throws Exception {
        Path dir = Files.createTempDirectory("xrwarp-mem-invalid");
        Logger logger = quietLogger();
        XrConfig.StorageSettings invalid = new XrConfig.StorageSettings(
                "h2", "test_", "mem:bad name!", false, "127.0.0.1", 3306,
                "minecraft", "root", "", false, "UTC", 2, 1, 2000);
        assertThrows(IllegalArgumentException.class, () -> Database.open(invalid, dir, logger));
        assertThrows(IllegalArgumentException.class, () -> Database.open(null, dir, logger));
        assertNotNull(dir);
    }

    private static Database openMemory(String name, Logger logger) throws Exception {
        Path dir = Files.createTempDirectory("xrwarp-mem-" + name);
        XrConfig.StorageSettings settings = new XrConfig.StorageSettings(
                "h2", "mem_test_", "mem:" + name, false, "127.0.0.1", 3306,
                "minecraft", "root", "", false, "UTC", 4, 1, 5000);
        return Database.open(settings, dir, logger);
    }

    private static Logger quietLogger() {
        Logger logger = Logger.getLogger("XrWarpInMemoryStorageTest");
        logger.setLevel(Level.OFF);
        logger.setUseParentHandlers(false);
        return logger;
    }
}
