package com.xrwarp.store;

import com.xrwarp.config.XrConfig;
import com.xrwarp.model.TransferRecord;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** P1-5：跨服审计写入失败时必须整体回滚，不得留下半条记录。 */
final class TransferRepositoryTransactionTest {

    @Test
    void failedInsertLeavesNoPartialRecord() throws Exception {
        Path dir = Files.createTempDirectory("xrwarp-transfer-tx");
        Logger log = Logger.getLogger("XrWarpTransferTxTest");
        try (Database database = Database.open(new XrConfig.StorageSettings(
                "h2", "tx_transfer_", dir.resolve("db/store").toString(), false,
                "127.0.0.1", 3306, "minecraft", "root", "", false, "UTC",
                2, 1, 5000), dir, log)) {
            try (Connection connection = database.connection();
                 Statement statement = connection.createStatement()) {
                statement.executeUpdate("ALTER TABLE " + database.table("transfers")
                        + " ADD CONSTRAINT force_fail CHECK (detail <> 'FORCE_FAIL')");
            }
            TransferRepository repository = new TransferRepository(database, log);
            long now = System.currentTimeMillis();
            repository.record(new TransferRecord(UUID.randomUUID().toString(), UUID.randomUUID(),
                    "TxPlayer", "lobby", "survival", TransferRecord.State.REQUESTED,
                    "FORCE_FAIL", now, now));
            repository.close();
            try (Connection connection = database.connection();
                 Statement statement = connection.createStatement();
                 ResultSet result = statement.executeQuery(
                         "SELECT COUNT(*) FROM " + database.table("transfers"))) {
                result.next();
                assertEquals(0, result.getInt(1), "失败写入不得留下任何残留行");
            }
        }
    }
}
