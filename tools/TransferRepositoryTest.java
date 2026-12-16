import com.xrwarp.config.XrConfig;
import com.xrwarp.model.TransferRecord;
import com.xrwarp.store.Database;
import com.xrwarp.store.TransferRepository;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.UUID;
import java.util.logging.Logger;

/** 跨服审计表测试：H2 建表、请求/结果覆盖、批量写入、数据库不可用时静默降级。 */
public final class TransferRepositoryTest {

    private static int passed;
    private static int failed;

    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory("xrwarp-transfer-test");
        Logger log = Logger.getLogger("XrWarpTransferTest");
        Database database = Database.open(new XrConfig.StorageSettings(
                "h2", "test_transfer_", dir.resolve("db/store").toString(), false,
                "127.0.0.1", 3306, "minecraft", "root", "", false, "UTC",
                4, 1, 5000), dir, log);
        TransferRepository repository = new TransferRepository(database, log);
        check("审计存储可用", repository.available());

        String id = UUID.randomUUID().toString();
        UUID player = UUID.randomUUID();
        long now = System.currentTimeMillis();
        repository.record(new TransferRecord(id, player, "Steve", "lobby", "survival",
                TransferRecord.State.REQUESTED, "wait", now, now));
        repository.record(new TransferRecord(id, player, "Steve", "lobby", "survival",
                TransferRecord.State.SUCCESS, "accepted", now, now + 10));

        for (int i = 0; i < 100; i++) {
            repository.record(new TransferRecord(UUID.randomUUID().toString(), UUID.randomUUID(),
                    "P" + i, "s" + (i % 4), "t" + (i % 3), TransferRecord.State.SENT,
                    "batch", now, now));
        }
        repository.close();
        check("审计表行数正确", count(database) == 101);
        check("同一请求结果覆盖为 SUCCESS", stateOf(database, id).equals("SUCCESS"));
        check("不可用仓库安全降级", new TransferRepository(null, log).available() == false);

        database.close();
        System.out.println("通过 " + passed + " 项，失败 " + failed + " 项");
        if (failed > 0) System.exit(1);
    }

    private static int count(Database database) throws Exception {
        try (Connection c = database.connection(); Statement s = c.createStatement();
             ResultSet r = s.executeQuery("SELECT COUNT(*) FROM " + database.table("transfers"))) {
            r.next();
            return r.getInt(1);
        }
    }

    private static String stateOf(Database database, String id) throws Exception {
        try (Connection c = database.connection();
             var p = c.prepareStatement("SELECT transfer_state FROM "
                     + database.table("transfers") + " WHERE request_id=?")) {
            p.setString(1, id);
            try (ResultSet r = p.executeQuery()) {
                return r.next() ? r.getString(1) : "";
            }
        }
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
