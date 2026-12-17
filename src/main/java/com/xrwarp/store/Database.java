package com.xrwarp.store;

import com.xrwarp.config.XrConfig;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Locale;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * JDBC 连接池与建表。
 *
 * <p>数据库类型只允许 H2、MySQL、MariaDB。H2 是默认的嵌入式后端，适合单服；
 * 多服共享首次进服记录、跨服传送审计时必须把多个服务端指向同一个 MySQL/MariaDB
 * （或同一个 H2 TCP 实例），不能各自使用本地 H2 文件。</p>
 *
 * <p>驱动通过类名探测：开发/测试环境使用原始驱动类，发布 jar 使用 shade 后的
 * {@code com.xrwarp.libs.*} 类。这样既不依赖服务端预装驱动，也不会和其他插件
 * 的 JDBC 驱动发生包名冲突。</p>
 */
public final class Database implements AutoCloseable {

    private final HikariDataSource dataSource;
    private final SqlDialect dialect;
    private final String tablePrefix;
    private final String description;
    private volatile boolean healthy = true;

    private Database(HikariDataSource dataSource, SqlDialect dialect, String tablePrefix,
                     String description) {
        this.dataSource = dataSource;
        this.dialect = dialect;
        this.tablePrefix = tablePrefix;
        this.description = description;
    }

    public static Database open(XrConfig.StorageSettings settings, Path dataFolder,
                                Logger logger) throws Exception {
        if (settings == null) throw new IllegalArgumentException("storage 配置为空");
        SqlDialect dialect = SqlDialect.parse(settings.type());
        String prefix = sanitizePrefix(settings.tablePrefix());
        String url;
        String driverClass;
        String user = settings.username();
        String password = settings.password();
        String shown;
        switch (dialect) {
            case H2 -> {
                String configured = settings.h2File() == null ? "" : settings.h2File().trim();
                if (configured.startsWith("mem:")) {
                    // 内存库只用于单元测试/临时验证；DB_CLOSE_DELAY=-1 防止连接池关闭连接时把库清掉。
                    String name = configured.substring(4);
                    if (!name.matches("[A-Za-z0-9_.-]{1,64}")) {
                        throw new IllegalArgumentException("H2 内存库名非法：" + configured);
                    }
                    url = "jdbc:h2:mem:" + name + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";
                    driverClass = findDriver("org.h2.Driver", "com.xrwarp.libs.h2.Driver");
                    user = "";
                    password = "";
                    shown = "H2 内存 " + configured;
                } else {
                    Path file = Path.of(configured);
                    if (!file.isAbsolute()) file = dataFolder.resolve(file);
                    file = file.toAbsolutePath().normalize();
                    Path parent = file.getParent();
                    if (parent != null) java.nio.file.Files.createDirectories(parent);
                    String path = file.toString().replace('\\', '/');
                    url = "jdbc:h2:file:" + path + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE"
                            + ";AUTO_SERVER=" + settings.h2AutoServer()
                            // H2 不允许 AUTO_SERVER 与 DB_CLOSE_ON_EXIT=FALSE 同时出现。
                            + (settings.h2AutoServer() ? "" : ";DB_CLOSE_ON_EXIT=FALSE");
                    driverClass = findDriver("org.h2.Driver", "com.xrwarp.libs.h2.Driver");
                    user = "";
                    password = "";
                    shown = "H2 文件 " + file;
                }
            }
            case MYSQL, MARIADB -> {
                String host = safeHost(settings.host());
                String database = safeDatabase(settings.database());
                // 时区已在 XrConfig 做白名单校验（只允许字母/数字/_+/-//:），
                // 这里必须原样拼接：URL 编码会把 Asia/Shanghai 变成 Asia%2FShanghai，
                // 驱动解析失败后会静默按 UTC 处理。
                String timezone = settings.serverTimezone();
                String protocol = dialect == SqlDialect.MYSQL ? "mysql" : "mariadb";
                url = sqlUrl(protocol, host, settings.port(), database,
                        settings.useSsl(), timezone);
                driverClass = dialect == SqlDialect.MYSQL
                        ? findDriver("com.mysql.cj.jdbc.Driver",
                        "com.xrwarp.libs.mysql.cj.jdbc.Driver")
                        : findDriver("org.mariadb.jdbc.Driver",
                        "com.xrwarp.libs.mariadb.jdbc.Driver");
                shown = dialect.displayName() + " " + host + ":" + settings.port()
                        + "/" + database;
            }
            default -> throw new IllegalStateException("未知数据库类型：" + dialect);
        }

        HikariConfig hikari = new HikariConfig();
        hikari.setPoolName("XrWarp-DB");
        hikari.setJdbcUrl(url);
        hikari.setDriverClassName(driverClass);
        if (!user.isEmpty()) hikari.setUsername(user);
        if (!password.isEmpty()) hikari.setPassword(password);
        hikari.setMaximumPoolSize(settings.maxPoolSize());
        hikari.setMinimumIdle(Math.min(settings.minIdle(), settings.maxPoolSize()));
        hikari.setConnectionTimeout(settings.connectionTimeoutMs());
        hikari.setValidationTimeout(Math.min(3_000, settings.connectionTimeoutMs()));
        hikari.setIdleTimeout(600_000);
        hikari.setMaxLifetime(1_800_000);
        hikari.setKeepaliveTime(60_000);
        hikari.setAutoCommit(true);
        hikari.setInitializationFailTimeout(settings.connectionTimeoutMs());

        HikariDataSource dataSource = new HikariDataSource(hikari);
        Database database = new Database(dataSource, dialect, prefix, shown);
        try {
            database.createSchema();
            logger.info("存储后端已连接：" + shown + "，表前缀=" + prefix);
            return database;
        } catch (Throwable t) {
            database.close();
            throw t;
        }
    }

    private void createSchema() throws SQLException {
        String firstJoin = table("first_join");
        String transfers = table("transfers");
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement()) {
            statement.executeUpdate("CREATE TABLE IF NOT EXISTS " + firstJoin + " ("
                    + "player_uuid VARCHAR(36) NOT NULL,"
                    + "record_state VARCHAR(16) NOT NULL,"
                    + "world_name VARCHAR(128) NOT NULL,"
                    + "pos_x DOUBLE NOT NULL,"
                    + "pos_y DOUBLE NOT NULL,"
                    + "pos_z DOUBLE NOT NULL,"
                    + "yaw DOUBLE NOT NULL,"
                    + "pitch DOUBLE NOT NULL,"
                    + "updated_at BIGINT NOT NULL,"
                    + "revision BIGINT NOT NULL DEFAULT 1,"
                    + "PRIMARY KEY (player_uuid)"
                    + ")");
            statement.executeUpdate("CREATE TABLE IF NOT EXISTS " + transfers + " ("
                    + "request_id VARCHAR(36) NOT NULL,"
                    + "player_uuid VARCHAR(36) NOT NULL,"
                    + "player_name VARCHAR(32) NOT NULL,"
                    + "source_server VARCHAR(64) NOT NULL,"
                    + "target_server VARCHAR(64) NOT NULL,"
                    + "transfer_state VARCHAR(16) NOT NULL,"
                    + "detail VARCHAR(255) NOT NULL,"
                    + "created_at BIGINT NOT NULL,"
                    + "updated_at BIGINT NOT NULL,"
                    + "PRIMARY KEY (request_id)"
                    + ")");
            ensureColumn(connection, firstJoin, "revision",
                    "ALTER TABLE " + firstJoin + " ADD COLUMN revision BIGINT NOT NULL DEFAULT 1");
        }
    }

    private void ensureColumn(Connection connection, String table, String column, String ddl)
            throws SQLException {
        java.sql.DatabaseMetaData meta = connection.getMetaData();
        String plain = table;
        try {
            try (java.sql.ResultSet rs = meta.getColumns(null, null, plain, column)) {
                if (rs.next()) return;
            }
            try (java.sql.ResultSet rs = meta.getColumns(null, null, plain.toUpperCase(java.util.Locale.ROOT),
                    column.toUpperCase(java.util.Locale.ROOT))) {
                if (rs.next()) return;
            }
        } catch (SQLException ignored) {
            // 元数据不可用时直接尝试迁移，重复列异常由下方忽略。
        }
        try (Statement alter = connection.createStatement()) {
            alter.executeUpdate(ddl);
        } catch (SQLException e) {
            String state = e.getSQLState();
            String msg = e.getMessage() == null ? "" : e.getMessage().toLowerCase(java.util.Locale.ROOT);
            if ((state != null && state.startsWith("42")) && !msg.contains("exist")
                    && !msg.contains("duplicate")) {
                throw e;
            }
            if (!msg.contains("duplicate") && !msg.contains("exist")
                    && !msg.contains("already")) {
                throw e;
            }
        }
    }

    static String findDriver(String... candidates) {
        for (String candidate : candidates) {
            try {
                Class.forName(candidate);
                return candidate;
            } catch (ClassNotFoundException ignored) {
                // 继续尝试 shade 后的类名
            }
        }
        throw new IllegalStateException("找不到 JDBC 驱动：" + String.join(" / ", candidates));
    }

    public Connection connection() throws SQLException {
        if (!healthy) throw new SQLException("数据库连接池不可用");
        return dataSource.getConnection();
    }

    public String table(String suffix) {
        return tablePrefix + suffix;
    }

    public SqlDialect dialect() {
        return dialect;
    }

    public String description() {
        return description;
    }

    public boolean healthy() {
        return healthy;
    }

    @Override
    public void close() {
        healthy = false;
        try {
            dataSource.close();
        } catch (Throwable t) {
            Logger.getLogger("XrWarp").log(Level.FINE, "关闭数据库连接池失败", t);
        }
    }

    /**
     * 拼 MySQL/MariaDB 连接串。抽成包级静态方法，便于单测验证参数确实按原样拼进去
     * （历史上 serverTimezone 被 URLEncoder 处理过，Asia/Shanghai 会变成 Asia%2FShanghai）。
     */
    static String sqlUrl(String protocol, String host, int port, String database,
                         boolean useSsl, String timezone) {
        return "jdbc:" + protocol + "://" + host + ":" + port + "/" + database
                + "?useSSL=" + useSsl
                + "&allowPublicKeyRetrieval=" + !useSsl
                + "&characterEncoding=UTF-8&serverTimezone=" + timezone
                + "&tcpKeepAlive=true";
    }

    private static String sanitizePrefix(String raw) {
        String value = raw == null ? "xrwarp_" : raw.trim();
        if (value.isEmpty()) value = "xrwarp_";
        value = value.replaceAll("[^A-Za-z0-9_]", "_");
        if (!value.endsWith("_")) value += "_";
        if (value.length() > 24) value = value.substring(0, 24);
        return value;
    }

    private static String safeHost(String raw) {
        String host = raw == null ? "" : raw.trim();
        if (host.isEmpty() || !host.matches("[A-Za-z0-9.:\\-\\[\\]]{1,255}")) {
            throw new IllegalArgumentException("storage.sql.host 非法");
        }
        return host;
    }

    private static String safeDatabase(String raw) {
        String database = raw == null ? "" : raw.trim();
        if (!database.matches("[A-Za-z0-9_]{1,64}")) {
            throw new IllegalArgumentException("storage.sql.database 只允许字母、数字和下划线");
        }
        return database;
    }

    /** SQL 方言只影响 upsert 写法；查询与建表语法三者共用。 */
    public enum SqlDialect {
        H2, MYSQL, MARIADB;

        public static SqlDialect parse(String raw) {
            if (raw == null || raw.isBlank()) return H2;
            try {
                return valueOf(raw.trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("storage.type 只支持 h2/mysql/mariadb：" + raw);
            }
        }

        public String displayName() {
            return switch (this) {
                case H2 -> "H2";
                case MYSQL -> "MySQL";
                case MARIADB -> "MariaDB";
            };
        }

        public String upsertFirstJoin(String table) {
            if (this == H2) {
                return "MERGE INTO " + table + " (player_uuid, record_state, world_name,"
                        + " pos_x, pos_y, pos_z, yaw, pitch, updated_at)"
                        + " KEY (player_uuid) VALUES (?,?,?,?,?,?,?,?,?)";
            }
            return "INSERT INTO " + table + " (player_uuid, record_state, world_name,"
                    + " pos_x, pos_y, pos_z, yaw, pitch, updated_at)"
                    + " VALUES (?,?,?,?,?,?,?,?,?)"
                    + " ON DUPLICATE KEY UPDATE record_state=VALUES(record_state),"
                    + " world_name=VALUES(world_name), pos_x=VALUES(pos_x),"
                    + " pos_y=VALUES(pos_y), pos_z=VALUES(pos_z), yaw=VALUES(yaw),"
                    + " pitch=VALUES(pitch), updated_at=VALUES(updated_at)";
        }

        public String upsertTransfer(String table) {
            if (this == H2) {
                return "MERGE INTO " + table + " (request_id, player_uuid, player_name,"
                        + " source_server, target_server, transfer_state, detail,"
                        + " created_at, updated_at) KEY (request_id) VALUES (?,?,?,?,?,?,?,?,?)";
            }
            return "INSERT INTO " + table + " (request_id, player_uuid, player_name,"
                    + " source_server, target_server, transfer_state, detail,"
                    + " created_at, updated_at) VALUES (?,?,?,?,?,?,?,?,?)"
                    + " ON DUPLICATE KEY UPDATE player_name=VALUES(player_name),"
                    + " source_server=VALUES(source_server),"
                    + " target_server=VALUES(target_server),"
                    + " transfer_state=VALUES(transfer_state), detail=VALUES(detail),"
                    + " updated_at=VALUES(updated_at)";
        }
    }
}
