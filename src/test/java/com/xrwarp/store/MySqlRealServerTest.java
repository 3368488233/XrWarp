package com.xrwarp.store;

import com.xrwarp.config.XrConfig;
import com.xrwarp.model.FirstJoinRecord;
import com.xrwarp.model.TransferRecord;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 真实外部数据库（MySQL 8.4 / MariaDB 11.4）存储冒烟：由
 * verification/run-ci-storage-smoke.sh 显式启用并注入连接参数后执行。
 * 未提供参数直接失败，不跳过、不伪造通过；默认 verify 由 surefire 排除。
 */
public final class MySqlRealServerTest {

    @TempDir
    Path tempDir;

    @Test
    void realDatabaseSmokeCoversSchemaMigrationFirstJoinAndCrossServerAudit() throws Exception {
        String type = requiredProperty("xrwarp.real.db.type");
        if (!type.equalsIgnoreCase("mysql") && !type.equalsIgnoreCase("mariadb")) {
            throw new IllegalStateException("系统属性 -Dxrwarp.real.db.type 非法：" + type
                    + "；只允许 mysql 或 mariadb。示例："
                    + "mvn -B -s .mvn/settings.xml -Dxrwarp.real.mysql.exclude=none "
                    + "-Dxrwarp.real.db.type=mysql -Dxrwarp.real.db.port=3306 test -Dtest=MySqlRealServerTest");
        }
        String port = requiredProperty("xrwarp.real.db.port");
        int portNumber;
        try {
            portNumber = Integer.parseInt(port);
        } catch (NumberFormatException e) {
            throw new IllegalStateException("系统属性 -Dxrwarp.real.db.port 必须是 1..65535 整数，实际：" + port);
        }
        if (portNumber < 1 || portNumber > 65535) {
            throw new IllegalStateException("系统属性 -Dxrwarp.real.db.port 超出 1..65535：" + port);
        }
        String host = System.getProperty("xrwarp.real.db.host", "127.0.0.1");
        String database = System.getProperty("xrwarp.real.db.name", "xrwarp_smoke");
        String user = System.getProperty("xrwarp.real.db.user", "root");
        String password = System.getProperty("xrwarp.real.db.password", "test");
        String prefix = "xrwarp_it_";
        String protocol = type.equalsIgnoreCase("mariadb") ? "mariadb" : "mysql";
        Logger logger = quietLogger("RealDbSmoke-" + protocol + "-" + System.nanoTime());
        String legacyUuid = UUID.randomUUID().toString();
        UUID playerUuid = UUID.randomUUID();
        String url = Database.sqlUrl(protocol, host, portNumber, database, false, "UTC");

        Class.forName(protocol.equals("mysql")
                ? "com.mysql.cj.jdbc.Driver" : "org.mariadb.jdbc.Driver");
        try (Connection raw = DriverManager.getConnection(url, user, password);
             Statement statement = raw.createStatement()) {
            statement.executeUpdate("DROP TABLE IF EXISTS " + prefix + "first_join");
            statement.executeUpdate("DROP TABLE IF EXISTS " + prefix + "transfers");
            statement.executeUpdate("DROP TABLE IF EXISTS " + prefix + "world_visits");
            // 旧版表结构故意缺少 revision 列，验证 Database.open 自动迁移保留旧数据。
            statement.executeUpdate("CREATE TABLE " + prefix + "first_join ("
                    + "player_uuid VARCHAR(36) NOT NULL,"
                    + "record_state VARCHAR(16) NOT NULL,"
                    + "world_name VARCHAR(128) NOT NULL,"
                    + "pos_x DOUBLE NOT NULL,"
                    + "pos_y DOUBLE NOT NULL,"
                    + "pos_z DOUBLE NOT NULL,"
                    + "yaw DOUBLE NOT NULL,"
                    + "pitch DOUBLE NOT NULL,"
                    + "updated_at BIGINT NOT NULL,"
                    + "PRIMARY KEY (player_uuid))");
            statement.executeUpdate("INSERT INTO " + prefix + "first_join VALUES ('"
                    + legacyUuid + "','DONE','world',1.5,64.0,2.5,0.0,0.0,1700000000000)");
        }

        XrConfig.StorageSettings settings = new XrConfig.StorageSettings(
                protocol, prefix, "", false, host, portNumber, database,
                user, password, false, "UTC", 4, 1, 5000);
        Database db = Database.open(settings, tempDir, logger);
        FirstJoinStore firstJoin = null;
        FirstJoinStore otherServer = null;
        TransferRepository transfers = null;
        try {
            assertTrue(db.healthy(), "真实 " + protocol + " 连接池必须健康");
            try (Connection connection = db.connection(); Statement statement = connection.createStatement()) {
                try (ResultSet rs = statement.executeQuery("SELECT revision FROM "
                        + db.table("first_join") + " WHERE player_uuid='" + legacyUuid + "'")) {
                    assertTrue(rs.next(), "旧数据必须在迁移后保留");
                    assertEquals(1L, rs.getLong(1), "ensureColumn 必须把 revision 迁移为默认 1");
                }
                try (ResultSet rs = statement.executeQuery("SELECT COUNT(*) FROM "
                        + db.table("transfers"))) {
                    assertTrue(rs.next());
                    assertEquals(0, rs.getInt(1), "transfers 表必须已创建");
                }
                try (ResultSet rs = statement.executeQuery("SELECT COUNT(*) FROM "
                        + db.table("world_visits"))) {
                    assertTrue(rs.next());
                    assertEquals(0, rs.getInt(1), "world_visits 表必须已创建");
                }
            }

            firstJoin = new FirstJoinStore(db, logger);
            assertTrue(firstJoin.load(), "首次进服存储必须加载成功");
            assertEquals(1, firstJoin.count(), "旧数据行计数必须保留");
            FirstJoinRecord pending = new FirstJoinRecord(playerUuid, "world",
                    12.5, 70.0, -3.5, 0f, 0f, FirstJoinRecord.State.PENDING,
                    System.currentTimeMillis());
            assertTrue(firstJoin.claimPending(pending), "首次进服 PENDING 必须写入外部数据库");
            assertFalse(firstJoin.claimPending(new FirstJoinRecord(playerUuid, "world",
                            99.0, 70.0, 99.0, 0f, 0f, FirstJoinRecord.State.PENDING,
                            System.currentTimeMillis())),
                    "跨服共享外部数据库时同一 UUID 不得被再次抢占");
            FirstJoinRecord done = new FirstJoinRecord(playerUuid, "world",
                    12.5, 70.0, -3.5, 0f, 0f, FirstJoinRecord.State.DONE,
                    System.currentTimeMillis() + 100L);
            assertTrue(firstJoin.putAsyncFuture(done).get(5, TimeUnit.SECONDS),
                    "首登 DONE 异步写入必须成功");
            firstJoin.flushWrites(5000);
            FirstJoinStore.LookupResult lookup = firstJoin.lookup(playerUuid);
            assertTrue(lookup.ok(), "首次进服查询必须成功");
            assertNotNull(lookup.record(), "首次进服 DONE 记录必须可查");
            assertEquals(FirstJoinRecord.State.DONE, lookup.record().state());
            assertEquals(12.5, lookup.record().x(), 1e-9);
            assertEquals(70.0, lookup.record().y(), 1e-9);
            assertEquals(-3.5, lookup.record().z(), 1e-9);

            // 模拟另一台服务器：新 Store 实例直接读共享数据库应看到同一 DONE 记录。
            otherServer = new FirstJoinStore(db, logger);
            assertTrue(otherServer.load());
            assertEquals(2, otherServer.count());
            FirstJoinStore.LookupResult remote = otherServer.lookup(playerUuid);
            assertTrue(remote.ok());
            assertNotNull(remote.record(), "跨服节点必须能读取首登 DONE 记录");
            assertEquals(FirstJoinRecord.State.DONE, remote.record().state());
            assertEquals(12.5, remote.record().x(), 1e-9);
            FirstJoinStore.LookupResult legacy = otherServer.lookup(UUID.fromString(legacyUuid));
            assertTrue(legacy.ok());
            assertNotNull(legacy.record(), "迁移后的旧记录必须仍可读取");
            assertEquals(FirstJoinRecord.State.DONE, legacy.record().state());

            transfers = new TransferRepository(db, logger);
            String requestId = UUID.randomUUID().toString();
            long now = System.currentTimeMillis();
            transfers.record(new TransferRecord(requestId, playerUuid, "RealDbUser",
                    "lobby", "survival", TransferRecord.State.REQUESTED, "requested",
                    now, now));
            transfers.record(new TransferRecord(requestId, playerUuid, "RealDbUser",
                    "lobby", "survival", TransferRecord.State.SUCCESS, "cross-server ok",
                    now, now + 25L));
            transfers.close();
            transfers = null;
            try (Connection connection = db.connection();
                 PreparedStatement statement = connection.prepareStatement(
                         "SELECT transfer_state, detail, source_server, target_server, player_uuid"
                                 + " FROM " + db.table("transfers") + " WHERE request_id=?")) {
                statement.setString(1, requestId);
                try (ResultSet rs = statement.executeQuery()) {
                    assertTrue(rs.next(), "跨服审计记录必须落库");
                    assertEquals("SUCCESS", rs.getString(1),
                            "跨服审计必须收敛到终态 SUCCESS");
                    assertEquals("cross-server ok", rs.getString(2));
                    assertEquals("lobby", rs.getString(3));
                    assertEquals("survival", rs.getString(4));
                    assertEquals(playerUuid.toString(), rs.getString(5));
                    assertFalse(rs.next(), "同一 request_id 不得产生重复审计行");
                }
            }
            System.out.println("XRW2-EVIDENCE real-db: backend=" + protocol
                    + " schema=OK migration_revision=OK first_join=PENDING+DONE cross_server_audit=SUCCESS");
        } finally {
            if (transfers != null) transfers.close();
            if (otherServer != null) otherServer.close();
            if (firstJoin != null) firstJoin.close();
            try (Connection raw = DriverManager.getConnection(url, user, password);
                 Statement statement = raw.createStatement()) {
                statement.executeUpdate("DROP TABLE IF EXISTS " + prefix + "first_join");
                statement.executeUpdate("DROP TABLE IF EXISTS " + prefix + "transfers");
                statement.executeUpdate("DROP TABLE IF EXISTS " + prefix + "world_visits");
            } catch (Exception ignored) {
                // 清理尽力而为，不影响断言结果
            }
            db.close();
        }
    }

    private static String requiredProperty(String key) {
        String value = System.getProperty(key);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(missingPropertyMessage(key));
        }
        return value.trim();
    }

    /** 缺参数时的可执行修复指引（包级可见，供回归测试断言清单与示例命令完整）。 */
    static String missingPropertyMessage(String missingKey) {
        return "未提供真实外部数据库参数 -" + missingKey
                + "：存储冒烟不会跳过，也不会伪造通过。"
                + "必需系统属性：-Dxrwarp.real.db.type=mysql|mariadb、"
                + "-Dxrwarp.real.db.port=<1..65535>；"
                + "可选属性：-Dxrwarp.real.db.host=127.0.0.1、"
                + "-Dxrwarp.real.db.name=xrwarp_smoke、-Dxrwarp.real.db.user=root、"
                + "-Dxrwarp.real.db.password=test。"
                + "示例命令：mvn -B -s .mvn/settings.xml -Dxrwarp.real.mysql.exclude=none "
                + "-Dxrwarp.real.db.type=mysql -Dxrwarp.real.db.host=127.0.0.1 "
                + "-Dxrwarp.real.db.port=3306 -Dxrwarp.real.db.name=xrwarp_smoke "
                + "-Dxrwarp.real.db.user=root -Dxrwarp.real.db.password=test "
                + "test -Dtest=MySqlRealServerTest。"
                + "CI 由 verification/run-ci-storage-smoke.sh 注入全部参数并强制断言真实执行，绝不被跳过。";
    }

    private static Logger quietLogger(String name) {
        Logger logger = Logger.getLogger(name);
        logger.setUseParentHandlers(false);
        logger.setLevel(Level.OFF);
        return logger;
    }
}
