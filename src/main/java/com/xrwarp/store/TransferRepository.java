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
        String sql = database.dialect().upsertTransfer(database.table("transfers"));
        try (Connection connection = database.connection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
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
        } catch (SQLException e) {
            logger.log(Level.FINE, "跨服审计写入失败：" + e.getMessage(), e);
        }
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
