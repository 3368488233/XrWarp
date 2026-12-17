package com.xrwarp.store;

import com.xrwarp.config.XrConfig;
import com.xrwarp.model.FirstJoinRecord;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 旧 2.1.0 H2（xrwarp_anchor）自动检测、导出与迁移回归。 */
public final class LegacyH2MigratorTest {

    private static final Logger LOG = Logger.getLogger("XrWarpLegacyH2Test");

    @Test
    void migratesAnchorRowsWithoutOverwritingExistingUuid() throws Exception {
        Path dir = Files.createTempDirectory("xrwarp-legacy-h2-test");
        UUID importedId = UUID.randomUUID();
        UUID existingId = UUID.randomUUID();
        createAnchorDatabase(dir.resolve("xrwarp.mv.db"), importedId, existingId);

        Database database = openDatabase(dir, "u_", "data/xrwarp");
        try {
            FirstJoinStore store = new FirstJoinStore(database, LOG);
            assertTrue(store.load());
            assertTrue(store.put(new FirstJoinRecord(existingId, "new_world", 9, 70, 9,
                    0f, 0f, FirstJoinRecord.State.DONE, 5000L)));

            LegacyH2Migrator.Report report = LegacyH2Migrator.migrateAll(
                    dir, LegacyH2Migrator.targetFile(dir, settings("u_", "data/xrwarp")), store, LOG);
            assertEquals(1, report.scannedFiles());
            assertEquals(1, report.imported(), report.summary());
            assertEquals(1, report.existed(), report.summary());
            assertEquals(0, report.failedFiles(), report.summary());
            assertTrue(report.clean(), report.summary());

            FirstJoinRecord migrated = store.get(importedId).orElseThrow();
            assertEquals(FirstJoinRecord.State.DONE, migrated.state());
            assertEquals("world_nether", migrated.world());
            assertEquals(-240.5, migrated.x(), 1e-9);
            FirstJoinRecord kept = store.get(existingId).orElseThrow();
            assertEquals("new_world", kept.world(), "已有 UUID 不能被旧库覆盖");
            assertEquals(5000L, kept.updatedAt());

            Path export = dir.resolve("xrwarp.mv.db.export.tsv");
            assertTrue(Files.isRegularFile(export), "必须导出可复用 TSV 备份");
            String tsv = Files.readString(export, StandardCharsets.UTF_8);
            assertTrue(tsv.contains(importedId.toString()));
            assertTrue(tsv.contains("world_nether"));

            assertFalse(Files.exists(dir.resolve("xrwarp.mv.db")));
            assertTrue(Files.exists(dir.resolve("xrwarp.mv.db.migrated")));
            LegacyH2Migrator.Report second = LegacyH2Migrator.migrateAll(
                    dir, LegacyH2Migrator.targetFile(dir, settings("u_", "data/xrwarp")), store, LOG);
            assertEquals(0, second.scannedFiles(), "迁移完成后旧文件改名，不应重复导入");

            store.close();
        } finally {
            database.close();
        }
    }

    @Test
    void relocatesLegacyTargetBeforeNewDatabaseOpen() throws Exception {
        Path dir = Files.createTempDirectory("xrwarp-legacy-target-test");
        Path target = dir.resolve("data/xrwarp.mv.db");
        Files.createDirectories(target.getParent());
        UUID id = UUID.randomUUID();
        createAnchorDatabase(target, id, null);

        XrConfig.StorageSettings settings = settings("box_", "data/xrwarp");
        assertTrue(LegacyH2Migrator.relocateLegacyTargetIfNeeded(dir, settings, LOG));
        assertTrue(Files.exists(dir.resolve("data/xrwarp.mv.db.legacy-2.1.mv.db")));
        assertFalse(Files.exists(target));

        Database database = openDatabase(dir, "box_", "data/xrwarp");
        try {
            FirstJoinStore store = new FirstJoinStore(database, LOG);
            assertTrue(store.load());
            LegacyH2Migrator.Report report = LegacyH2Migrator.migrateAll(
                    dir, LegacyH2Migrator.targetFile(dir, settings), store, LOG);
            assertEquals(1, report.imported(), report.summary());
            assertTrue(store.get(id).isPresent());
            store.close();
        } finally {
            database.close();
        }
    }

    @Test
    void corruptedLegacyFileIsKeptAndReported() throws Exception {
        Path dir = Files.createTempDirectory("xrwarp-legacy-corrupt-test");
        Path corrupt = dir.resolve("xrwarp.mv.db");
        Files.write(corrupt, new byte[]{1, 2, 3, 4, 5, 6, 7, 8, 9, 10});
        Database database = openDatabase(dir, "c_", "data/xrwarp");
        try {
            FirstJoinStore store = new FirstJoinStore(database, LOG);
            assertTrue(store.load());
            LegacyH2Migrator.Report report = LegacyH2Migrator.migrateAll(
                    dir, LegacyH2Migrator.targetFile(dir, settings("c_", "data/xrwarp")), store, LOG);
            assertTrue(report.scannedFiles() >= 1);
            assertTrue(report.failedFiles() >= 1, report.summary());
            assertFalse(report.errors().isEmpty());
            assertTrue(Files.exists(corrupt), "损坏旧文件必须保留原样供人工处理");
            store.close();
        } finally {
            database.close();
        }
    }

    private static void createAnchorDatabase(Path file, UUID activeId, UUID pendingId) throws Exception {
        Class.forName("org.h2.Driver");
        String path = file.toAbsolutePath().toString();
        path = path.substring(0, path.length() - 6);
        String url = "jdbc:h2:file:" + path + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE";
        try (Connection connection = DriverManager.getConnection(url, "sa", "");
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE IF NOT EXISTS xrwarp_anchor ("
                    + "uuid VARCHAR(36) PRIMARY KEY, world VARCHAR(64) NOT NULL,"
                    + "x DOUBLE PRECISION NOT NULL, y DOUBLE PRECISION NOT NULL,"
                    + "z DOUBLE PRECISION NOT NULL, yaw REAL DEFAULT 0 NOT NULL,"
                    + "pitch REAL DEFAULT 0 NOT NULL,"
                    + "status VARCHAR(16) DEFAULT 'ACTIVE' NOT NULL,"
                    + "source VARCHAR(16) DEFAULT 'RANDOM' NOT NULL, updated_at BIGINT NOT NULL)");
            statement.execute("INSERT INTO xrwarp_anchor VALUES('" + activeId
                    + "','world_nether',-240.5,128.0,-415.5,90.0,0.0,'ACTIVE','RANDOM',1795345130130)");
            if (pendingId != null) {
                statement.execute("INSERT INTO xrwarp_anchor VALUES('" + pendingId
                        + "','old_world',1.5,64.0,2.5,0.0,0.0,'DONE','RANDOM',1000)");
            }
        }
    }

    private static XrConfig.StorageSettings settings(String prefix, String file) {
        return new XrConfig.StorageSettings("h2", prefix, file, false,
                "127.0.0.1", 3306, "minecraft", "root", "", false, "UTC", 4, 1, 5000);
    }

    private static Database openDatabase(Path dir, String prefix, String file) throws Exception {
        return Database.open(settings(prefix, file), dir, LOG);
    }
}