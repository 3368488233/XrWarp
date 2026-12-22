package com.xrwarp.store;

import com.xrwarp.model.TransferRecord;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * 跨服传送审计表。传送走代理插件消息，数据库只负责留痕，所以数据库慢或不可用
 * 不会阻塞玩家传送；记录失败只写控制台。
 */
public final class TransferRepository {

    private final Database database;
    private final Logger logger;
    private final ThreadPoolExecutor writer;
    private volatile boolean closed;

    public TransferRepository(Database database, Logger logger) {
        this.database = database;
        this.logger = logger;
        this.writer = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(2048), task -> {
                    Thread thread = new Thread(task, "XrWarp-Transfer-Writer");
                    thread.setDaemon(true);
                    return thread;
                }, (task, executor) -> logger.fine("跨服审计队列已满，丢弃一条非关键记录"));
    }

    public boolean available() {
        return !closed && database != null && database.healthy();
    }

    public String backend() {
        return database == null ? "未连接" : database.description();
    }

    public void record(TransferRecord record) {
        if (!available() || record == null || record.requestId() == null) return;
        try {
            writer.execute(() -> write(record));
        } catch (RejectedExecutionException e) {
            logger.fine("跨服审计提交失败：" + e.getMessage());
        }
    }

    private void write(TransferRecord record) {
        String table = database.table("transfers");
        try (Connection connection = database.connection()) {
            boolean previousAutoCommit = connection.getAutoCommit();
            // 多语句审计写入必须包在显式事务里：任一步失败整体回滚，不留半条残留记录。
            connection.setAutoCommit(false);
            try {
                if (updateExisting(connection, table, record)) {
                    connection.commit();
                    return;
                }
                if (exists(connection, table, record.requestId())) {
                    backfillPlayerUuid(connection, table, record);
                    connection.commit();
                    return;
                }
                try {
                    insert(connection, table, record);
                } catch (SQLException e) {
                    if (!isIntegrityViolation(e)) throw e;
                    // 两个节点并发写入同一请求：只有请求方持有终态，迟到者在终态前不得降级。
                    if (!updateExisting(connection, table, record)) {
                        backfillPlayerUuid(connection, table, record);
                    }
                }
                connection.commit();
            } catch (SQLException failure) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackFailure) {
                    failure.addSuppressed(rollbackFailure);
                }
                throw failure;
            } finally {
                try {
                    connection.setAutoCommit(previousAutoCommit);
                } catch (SQLException resetFailure) {
                    logger.log(Level.FINE, "跨服审计连接恢复 autoCommit 失败：" + resetFailure.getMessage());
                }
            }
        } catch (SQLException e) {
            logger.log(Level.FINE, "跨服审计写入失败：" + e.getMessage(), e);
        }
    }

    /**
     * 状态只允许前进：REQUESTED -> SENT -> SUCCESS/FAILED/TIMEOUT，终态不可被任何迟到记录覆盖。
     * 跨服审计由请求方与持有方各自的异步写线程提交，顺序可能颠倒，必须靠数据库原子条件更新收敛。
     */
    private boolean updateExisting(Connection connection, String table, TransferRecord record)
            throws SQLException {
        String sql = "UPDATE " + table + " SET player_uuid=CASE WHEN ? <> '' THEN ? ELSE player_uuid END,"
                + " player_name=?, source_server=?, target_server=?, transfer_state=?, detail=?,"
                + " updated_at=? WHERE request_id=? AND transfer_state IN ('REQUESTED','SENT')"
                + " AND (? <> 'REQUESTED' OR transfer_state='REQUESTED')";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            String uuid = record.playerUuid() == null ? "" : record.playerUuid().toString();
            statement.setString(1, uuid);
            statement.setString(2, uuid);
            statement.setString(3, limit(record.playerName(), 32));
            statement.setString(4, limit(record.sourceServer(), 64));
            statement.setString(5, limit(record.targetServer(), 64));
            statement.setString(6, record.state().name());
            statement.setString(7, limit(record.detail(), 255));
            statement.setLong(8, record.updatedAt());
            statement.setString(9, record.requestId());
            statement.setString(10, record.state().name());
            return statement.executeUpdate() > 0;
        }
    }

    private boolean exists(Connection connection, String table, String requestId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT 1 FROM " + table + " WHERE request_id=?")) {
            statement.setString(1, requestId);
            try (java.sql.ResultSet result = statement.executeQuery()) {
                return result.next();
            }
        }
    }

    private void backfillPlayerUuid(Connection connection, String table, TransferRecord record)
            throws SQLException {
        if (record.playerUuid() == null) return;
        try (PreparedStatement statement = connection.prepareStatement(
                "UPDATE " + table + " SET player_uuid=? WHERE request_id=?"
                        + " AND (player_uuid IS NULL OR player_uuid='')")) {
            statement.setString(1, record.playerUuid().toString());
            statement.setString(2, record.requestId());
            statement.executeUpdate();
        }
    }

    private void insert(Connection connection, String table, TransferRecord record) throws SQLException {
        String sql = "INSERT INTO " + table + " (request_id, player_uuid, player_name,"
                + " source_server, target_server, transfer_state, detail, created_at, updated_at)"
                + " VALUES (?,?,?,?,?,?,?,?,?)";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, record.requestId());
            statement.setString(2, record.playerUuid() == null ? "" : record.playerUuid().toString());
            statement.setString(3, limit(record.playerName(), 32));
            statement.setString(4, limit(record.sourceServer(), 64));
            statement.setString(5, limit(record.targetServer(), 64));
            statement.setString(6, record.state().name());
            statement.setString(7, limit(record.detail(), 255));
            statement.setLong(8, record.createdAt());
            statement.setLong(9, record.updatedAt());
            statement.executeUpdate();
        }
    }

    private static boolean isIntegrityViolation(SQLException error) {
        String state = error.getSQLState();
        return state != null && state.startsWith("23");
    }

    public void close() {
        closed = true;
        writer.shutdown();
        try {
            if (!writer.awaitTermination(3, TimeUnit.SECONDS)) writer.shutdownNow();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            writer.shutdownNow();
        }
    }

    private static String limit(String value, int max) {
        if (value == null) return "";
        String text = value.replace('\n', ' ').replace('\r', ' ');
        return text.length() <= max ? text : text.substring(0, max);
    }
}
