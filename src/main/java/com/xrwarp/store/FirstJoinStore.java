package com.xrwarp.store;

import com.xrwarp.model.FirstJoinRecord;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * 首次进服记录的 SQL 存储：H2（默认）、MySQL、MariaDB 共用同一套表结构。
 *
 * <p>PENDING 必须同步写成功后才允许改写出生位置；DONE 放到单线程队列异步写，
 * 不阻塞进服主线程。若 DONE 异步写失败，数据库里仍是 PENDING；下次登录时
 * {@code hasPlayedBefore=true} 会补写 DONE，绝不会再次随机。</p>
 *
 * <p>多服共享同一张表时，UUID 是主键；哪个服先写入 PENDING，其他服读到后
 * 会把它当作已处理记录，不会重复随机。</p>
 */
public final class FirstJoinStore {

    private final Database database;
    private final Logger logger;
    private final Map<UUID, FirstJoinRecord> records = new ConcurrentHashMap<>();
    /**
     * 同步写/删除与异步 DONE 写共用这把锁，保证数据库状态与内存表线性一致：
     * 排队中的旧 DONE 任务若发现记录已被删除或被更新的写入替换，就直接跳过，
     * 绝不能在管理员清理或新 PENDING 落盘之后把旧记录重新写回数据库。
     */
    private final Object writeLock = new Object();
    private final ThreadPoolExecutor writer;
    private volatile boolean loaded;
    private volatile boolean healthy;
    private volatile boolean closed;

    public FirstJoinStore(Database database, Logger logger) {
        this.database = database;
        this.logger = logger;
        this.writer = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(1024), task -> {
                    Thread thread = new Thread(task, "XrWarp-FirstJoin-Writer");
                    thread.setDaemon(true);
                    return thread;
                }, (task, executor) -> logger.warning("首次进服 DONE 写入队列已满，记录会在下次登录时补写"));
    }

    /**
     * 读取全部记录。数据库不可用/表不存在返回 false，调用方必须停用首次进服，
     * 不能继续用空表覆盖旧数据。
     */
    public boolean load() {
        records.clear();
        loaded = false;
        healthy = false;
        if (database == null || !database.healthy()) {
            logger.severe("首次进服存储不可用：数据库未连接");
            return false;
        }
        String sql = "SELECT player_uuid, record_state, world_name, pos_x, pos_y, pos_z,"
                + " yaw, pitch, updated_at FROM " + database.table("first_join");
        long invalid = 0;
        try (Connection connection = database.connection();
             PreparedStatement statement = connection.prepareStatement(sql);
             ResultSet result = statement.executeQuery()) {
            while (result.next()) {
                FirstJoinRecord record = read(result);
                if (record == null) {
                    invalid++;
                    continue;
                }
                records.put(record.uuid(), record);
            }
            loaded = true;
            healthy = true;
            if (invalid > 0) logger.warning("首次进服记录有 " + invalid + " 行无效，已跳过");
            logger.info("首次进服记录已载入 " + records.size() + " 条，后端="
                    + database.description());
            return true;
        } catch (SQLException e) {
            logger.log(Level.SEVERE, "首次进服记录读取失败，首次进服将停用："
                    + e.getMessage(), e);
            return false;
        }
    }

    public boolean available() {
        return loaded && healthy && !closed;
    }

    public Optional<FirstJoinRecord> get(UUID uuid) {
        return uuid == null ? Optional.empty() : Optional.ofNullable(records.get(uuid));
    }

    public int count() {
        return records.size();
    }

    public String backend() {
        return database == null ? "未连接" : database.description();
    }

    /**
     * PENDING 同步写。失败时内存表也保持不变，调用方可以安全放弃本次出生位置改写。
     */
    public boolean put(FirstJoinRecord record) {
        if (!available() || record == null || !record.valid()) return false;
        try {
            synchronized (writeLock) {
                if (!available()) return false;
                write(record);
                records.put(record.uuid(), record);
                return true;
            }
        } catch (SQLException e) {
            logger.log(Level.SEVERE, "首次进服记录写入失败：" + e.getMessage(), e);
            return false;
        }
    }

    /** DONE 异步写；内存立即更新，下一次同会话读取不会看到旧状态。 */
    public void putAsync(FirstJoinRecord record) {
        if (record == null || !record.valid() || !available()) return;
        records.put(record.uuid(), record);
        try {
            writer.execute(() -> {
                try {
                    synchronized (writeLock) {
                        // 同一 UUID 已被 remove() 删除或被更新的记录覆盖时，旧任务不得写回。
                        if (records.get(record.uuid()) != record) return;
                        write(record);
                    }
                } catch (SQLException e) {
                    logger.log(Level.WARNING, "首次进服 DONE 记录异步写入失败："
                            + e.getMessage(), e);
                }
            });
        } catch (RejectedExecutionException e) {
            logger.warning("首次进服 DONE 记录提交失败：" + e.getMessage());
        }
    }

    /** 旧库迁移的导入结果；区分“已存在跳过”和“写入失败”才能决定是否改名旧文件。 */
    public enum ImportResult { IMPORTED, EXISTS, FAILED }

    /**
     * 旧 2.1 H2 / 旧 TSV 迁移专用：仅当 UUID 不存在时写入，绝不覆盖新版已有 PENDING/DONE。
     * 与同步写、异步 DONE 写共用 writeLock，保证迁移与运行期写入线性一致。
     */
    public ImportResult importIfAbsent(FirstJoinRecord record) {
        if (record == null || !record.valid()) return ImportResult.FAILED;
        if (!available()) return ImportResult.FAILED;
        try {
            synchronized (writeLock) {
                if (!available()) return ImportResult.FAILED;
                if (records.containsKey(record.uuid())) return ImportResult.EXISTS;
                write(record);
                records.put(record.uuid(), record);
                return ImportResult.IMPORTED;
            }
        } catch (SQLException e) {
            logger.log(Level.SEVERE, "旧库迁移写入失败：" + e.getMessage(), e);
            return ImportResult.FAILED;
        }
    }

    /** 管理员清除某个玩家的首次进服记录；与排队中的异步 DONE 写互斥，避免删除后被旧任务复活。 */
    public boolean remove(UUID uuid) {
        if (!available() || uuid == null) return false;
        String sql = "DELETE FROM " + database.table("first_join") + " WHERE player_uuid=?";
        try {
            synchronized (writeLock) {
                if (!available()) return false;
                try (Connection connection = database.connection();
                     PreparedStatement statement = connection.prepareStatement(sql)) {
                    statement.setString(1, uuid.toString());
                    statement.executeUpdate();
                    records.remove(uuid);
                    return true;
                }
            }
        } catch (SQLException e) {
            logger.log(Level.SEVERE, "首次进服记录清除失败：" + e.getMessage(), e);
            return false;
        }
    }

    /**
     * 从 2.0 的 first-join.tsv 迁移到 SQL。只补 SQL 里不存在的 UUID，避免覆盖
     * 新版本已经写入的 PENDING/DONE；迁移成功后把旧文件改名为 .migrated 保留备份。
     * 数据库不可用时不动旧文件，下次启动还会再试。
     */
    public int migrateLegacy(Path legacy) {
        if (legacy == null || !Files.isRegularFile(legacy) || !available()) return 0;
        int imported = 0;
        int invalid = 0;
        int failed = 0;
        try {
            List<String> lines = Files.readAllLines(legacy, StandardCharsets.UTF_8);
            for (String line : lines) {
                if (line == null || line.isBlank() || line.startsWith("#")) continue;
                String[] fields = line.split("\t", -1);
                if (fields.length < 9) {
                    invalid++;
                    continue;
                }
                try {
                    UUID uuid = UUID.fromString(fields[0].trim());
                    FirstJoinRecord.State state = FirstJoinRecord.State.valueOf(
                            fields[1].trim().toUpperCase(java.util.Locale.ROOT));
                    String world = fields[2].trim();
                    double x = Double.parseDouble(fields[3].trim());
                    double y = Double.parseDouble(fields[4].trim());
                    double z = Double.parseDouble(fields[5].trim());
                    float yaw = Float.parseFloat(fields[6].trim());
                    float pitch = Float.parseFloat(fields[7].trim());
                    long updatedAt = Long.parseLong(fields[8].trim());
                    FirstJoinRecord record = new FirstJoinRecord(uuid, world, x, y, z,
                            yaw, pitch, state, updatedAt);
                    if (!record.valid()) {
                        invalid++;
                        continue;
                    }
                    if (records.containsKey(uuid)) continue;
                    if (put(record)) imported++;
                    else failed++;
                } catch (RuntimeException e) {
                    invalid++;
                }
            }
            if (invalid > 0) logger.warning("旧 first-join.tsv 有 " + invalid
                    + " 行无效，已跳过");
            if (failed > 0) {
                logger.warning("旧 first-join.tsv 有 " + failed
                        + " 行写入失败，保留原文件，下次启动会重试");
            }
            if (failed == 0) {
                Path migrated = legacy.resolveSibling(legacy.getFileName() + ".migrated");
                try {
                    Files.move(legacy, migrated, StandardCopyOption.REPLACE_EXISTING);
                } catch (IOException e) {
                    logger.warning("旧 first-join.tsv 迁移后改名失败，下次启动会重复检查："
                            + e.getMessage());
                }
            }
            if (imported > 0) logger.info("已从旧 first-join.tsv 迁移 " + imported + " 条记录");
            return imported;
        } catch (IOException e) {
            logger.warning("旧 first-join.tsv 读取失败，保留原文件：" + e.getMessage());
            return 0;
        }
    }

    /** 关服时等待 DONE 写完；数据库连接池由插件在更晚阶段关闭。 */
    public void close() {
        closed = true;
        writer.shutdown();
        try {
            if (!writer.awaitTermination(5, TimeUnit.SECONDS)) writer.shutdownNow();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            writer.shutdownNow();
        }
    }

    private void write(FirstJoinRecord record) throws SQLException {
        String sql = database.dialect().upsertFirstJoin(database.table("first_join"));
        try (Connection connection = database.connection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, record.uuid().toString());
            statement.setString(2, record.state().name());
            statement.setString(3, record.world());
            statement.setDouble(4, record.x());
            statement.setDouble(5, record.y());
            statement.setDouble(6, record.z());
            statement.setDouble(7, record.yaw());
            statement.setDouble(8, record.pitch());
            statement.setLong(9, record.updatedAt());
            statement.executeUpdate();
        }
    }

    private static FirstJoinRecord read(ResultSet result) throws SQLException {
        try {
            UUID uuid = UUID.fromString(result.getString(1));
            FirstJoinRecord.State state = FirstJoinRecord.State.valueOf(result.getString(2));
            String world = result.getString(3);
            double x = result.getDouble(4);
            double y = result.getDouble(5);
            double z = result.getDouble(6);
            float yaw = (float) result.getDouble(7);
            float pitch = (float) result.getDouble(8);
            long updatedAt = result.getLong(9);
            FirstJoinRecord record = new FirstJoinRecord(uuid, world, x, y, z, yaw, pitch,
                    state, updatedAt);
            return record.valid() ? record : null;
        } catch (RuntimeException e) {
            return null;
        }
    }
}
