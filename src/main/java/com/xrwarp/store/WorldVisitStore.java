package com.xrwarp.store;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * 按世界首次进入记录（UUID + 世界唯一）。共享数据库是唯一权威：
 * PENDING 通过原子 INSERT / 过期 PENDING CAS 抢占，跨服并发只有一个节点能传送；
 * 只有传送并核对实际落点后才写 DONE，失败/退出/关服释放 PENDING 以便下次重试。
 * 所有 JDBC 都在专用单线程 writer 中执行，玩家线程零同步数据库等待。
 */
public final class WorldVisitStore {

    /** 超过该时限仍停在 PENDING 的认领允许被其他节点原子接管。 */
    public static final long DEFAULT_PENDING_STALE_MILLIS = 60_000L;

    public record ClaimOutcome(boolean ok, boolean acquired, String claimId, long revision, String error) {
        public static ClaimOutcome acquired(String claimId, long revision) {
            return new ClaimOutcome(true, true, claimId, revision, null);
        }

        public static ClaimOutcome busy() {
            return new ClaimOutcome(true, false, null, 0L, null);
        }

        public static ClaimOutcome failed(String error) {
            return new ClaimOutcome(false, false, null, 0L, error);
        }
    }

    private final Database database;
    private final Logger logger;
    private final long pendingStaleMillis;
    private final ThreadPoolExecutor writer;
    private volatile boolean loaded;
    private volatile boolean healthy;
    private volatile boolean closing;
    private volatile boolean closed;
    private long lastWarnAt;

    public WorldVisitStore(Database database, Logger logger) {
        this(database, logger, DEFAULT_PENDING_STALE_MILLIS);
    }

    public WorldVisitStore(Database database, Logger logger, long pendingStaleMillis) {
        this.database = database;
        this.logger = logger;
        this.pendingStaleMillis = Math.max(1_000L, pendingStaleMillis);
        this.writer = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(1024), task -> {
                    Thread thread = new Thread(task, "XrWarp-WorldVisit-Writer");
                    thread.setDaemon(true);
                    return thread;
                });
    }

    /** 校验表可读；数据库/表不可用时返回 false，调用方必须 fail-closed 停用该模块。 */
    public boolean load() {
        loaded = false;
        healthy = false;
        if (database == null || !database.healthy()) {
            warnRateLimited("按世界首次进入存储不可用：数据库未连接");
            return false;
        }
        String sql = "SELECT COUNT(*) FROM " + database.table("world_visits");
        try (Connection connection = database.connection();
             PreparedStatement statement = connection.prepareStatement(sql);
             ResultSet result = statement.executeQuery()) {
            long count = result.next() ? result.getLong(1) : 0L;
            loaded = true;
            healthy = true;
            logger.info("按世界首次进入记录已就绪（按 UUID+世界 查询），后端="
                    + database.description() + "，当前记录=" + count + " 条");
            return true;
        } catch (SQLException e) {
            logger.log(Level.SEVERE, "按世界首次进入记录读取失败，该模块保持停用：" + e.getMessage(), e);
            return false;
        }
    }

    public boolean available() {
        return usable() && !closing;
    }

    private boolean usable() {
        return loaded && healthy && !closed && database != null && database.healthy();
    }

    public String backend() {
        return database == null ? "未连接" : database.description();
    }

    public ClaimOutcome claim(UUID uuid, String world, String claimId, long now) {
        if (!available()) return ClaimOutcome.failed("存储不可用或正在关闭");
        return claimInternal(uuid, world, claimId, now);
    }

    private ClaimOutcome claimInternal(UUID uuid, String world, String claimId, long now) {
        if (!usable()) return ClaimOutcome.failed("存储不可用或正在关闭");
        if (uuid == null || claimId == null || claimId.isBlank()) {
            return ClaimOutcome.failed("参数无效");
        }
        String key = normalizeWorld(world);
        if (key.isEmpty()) return ClaimOutcome.failed("世界名无效");
        String player = uuid.toString();
        String table = database.table("world_visits");
        String insert = "INSERT INTO " + table + " (player_uuid, world_name, visit_state,"
                + " claim_id, pos_x, pos_y, pos_z, updated_at, revision)"
                + " VALUES (?,?,'PENDING',?,0,0,0,?,1)";
        try (Connection connection = database.connection()) {
            // 高频路径：已访问过的玩家只需一次 SELECT，避免“重复键异常 + 再查询 + 无效删除”三次数据库开销。
            ClaimOutcome existing = evaluateExisting(connection, table, player, key, claimId, now);
            if (existing != null) return existing;
            try (PreparedStatement statement = connection.prepareStatement(insert)) {
                statement.setString(1, player);
                statement.setString(2, key);
                statement.setString(3, claimId);
                statement.setLong(4, now);
                statement.executeUpdate();
                return ClaimOutcome.acquired(claimId, 1L);
            } catch (SQLException e) {
                if (!isDuplicateKey(e)) throw e;
            }
            // 并发首次插入冲突后重新读取：胜出节点持有新鲜 PENDING 时返回 busy，过期则 CAS 接管。
            ClaimOutcome raced = evaluateExisting(connection, table, player, key, claimId, now);
            return raced != null ? raced : ClaimOutcome.failed("记录在读取前被移除");
        } catch (SQLException e) {
            warnRateLimited("按世界首次进入抢占记录失败（fail-closed）：" + e.getMessage());
            return ClaimOutcome.failed(e.getMessage());
        }
    }

    private ClaimOutcome evaluateExisting(Connection connection, String table, String player,
                                          String key, String claimId, long now) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT visit_state, claim_id, updated_at, revision FROM " + table
                        + " WHERE player_uuid=? AND world_name=?")) {
            statement.setString(1, player);
            statement.setString(2, key);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) return null;
                String state = result.getString(1);
                String existingClaim = result.getString(2);
                long updatedAt = result.getLong(3);
                long revision = result.getLong(4);
                if ("DONE".equals(state)) return ClaimOutcome.busy();
                if (!"PENDING".equals(state)) return ClaimOutcome.failed("未知状态：" + state);
                if (now - updatedAt < pendingStaleMillis) return ClaimOutcome.busy();
                // 过期 PENDING 原子 CAS：同一旧认领/修订号只有一个节点能接管。
                try (PreparedStatement cas = connection.prepareStatement(
                        "UPDATE " + table + " SET claim_id=?, updated_at=?, revision=revision+1"
                                + " WHERE player_uuid=? AND world_name=? AND visit_state='PENDING'"
                                + " AND claim_id=? AND updated_at=? AND revision=?")) {
                    cas.setString(1, claimId);
                    cas.setLong(2, now);
                    cas.setString(3, player);
                    cas.setString(4, key);
                    cas.setString(5, existingClaim);
                    cas.setLong(6, updatedAt);
                    cas.setLong(7, revision);
                    return cas.executeUpdate() == 1
                            ? ClaimOutcome.acquired(claimId, revision + 1) : ClaimOutcome.busy();
                }
            }
        }
    }

    public boolean complete(UUID uuid, String world, String claimId, double x, double y, double z,
                            long now) {
        if (!available()) return false;
        return completeInternal(uuid, world, claimId, x, y, z, now);
    }

    private boolean completeInternal(UUID uuid, String world, String claimId,
                                     double x, double y, double z, long now) {
        if (!usable() || uuid == null || claimId == null || claimId.isBlank()) return false;
        String key = normalizeWorld(world);
        if (key.isEmpty() || !Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)) {
            return false;
        }
        String sql = "UPDATE " + database.table("world_visits")
                + " SET visit_state='DONE', pos_x=?, pos_y=?, pos_z=?, updated_at=?,"
                + " revision=revision+1 WHERE player_uuid=? AND world_name=?"
                + " AND visit_state='PENDING' AND claim_id=?";
        try (Connection connection = database.connection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setDouble(1, x);
            statement.setDouble(2, y);
            statement.setDouble(3, z);
            statement.setLong(4, now);
            statement.setString(5, uuid.toString());
            statement.setString(6, key);
            statement.setString(7, claimId);
            return statement.executeUpdate() == 1;
        } catch (SQLException e) {
            warnRateLimited("按世界首次进入写入 DONE 失败：" + e.getMessage());
            return false;
        }
    }

    /** 只释放匹配本次 claim_id 的 PENDING，绝不影响其他节点认领或 DONE。 */
    public boolean release(UUID uuid, String world, String claimId) {
        if (!available()) return false;
        return releaseInternal(uuid, world, claimId);
    }

    private boolean releaseInternal(UUID uuid, String world, String claimId) {
        if (!usable() || uuid == null || claimId == null || claimId.isBlank()) return false;
        String key = normalizeWorld(world);
        if (key.isEmpty()) return false;
        String sql = "DELETE FROM " + database.table("world_visits")
                + " WHERE player_uuid=? AND world_name=? AND visit_state='PENDING' AND claim_id=?";
        try (Connection connection = database.connection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, uuid.toString());
            statement.setString(2, key);
            statement.setString(3, claimId);
            return statement.executeUpdate() > 0;
        } catch (SQLException e) {
            warnRateLimited("按世界首次进入释放 PENDING 失败：" + e.getMessage());
            return false;
        }
    }

    /** 全局首登已在某世界完成落点时，直接登记该世界已访问（无需再次传送）。 */
    public boolean markDone(UUID uuid, String world, double x, double y, double z, long now) {
        if (!available()) return false;
        return markDoneInternal(uuid, world, x, y, z, now);
    }

    private boolean markDoneInternal(UUID uuid, String world, double x, double y, double z, long now) {
        if (!usable()) return false;
        String claimId = UUID.randomUUID().toString();
        ClaimOutcome outcome = claimInternal(uuid, world, claimId, now);
        if (!outcome.ok()) return false;
        if (outcome.acquired()) {
            if (completeInternal(uuid, world, claimId, x, y, z, now)) return true;
            releaseInternal(uuid, world, claimId);
            return false;
        }
        return visitedInternal(uuid, world);
    }

    public boolean visited(UUID uuid, String world) {
        if (!available()) return false;
        return visitedInternal(uuid, world);
    }

    private boolean visitedInternal(UUID uuid, String world) {
        if (!usable() || uuid == null) return false;
        String key = normalizeWorld(world);
        if (key.isEmpty()) return false;
        String sql = "SELECT 1 FROM " + database.table("world_visits")
                + " WHERE player_uuid=? AND world_name=? AND visit_state='DONE'";
        try (Connection connection = database.connection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, uuid.toString());
            statement.setString(2, key);
            try (ResultSet result = statement.executeQuery()) {
                return result.next();
            }
        } catch (SQLException e) {
            warnRateLimited("按世界首次进入状态查询失败：" + e.getMessage());
            return false;
        }
    }

    /** 返回记录状态（"DONE"/"PENDING"/空字符串），供测试与管理诊断使用。 */
    public String visitState(UUID uuid, String world) {
        if (!available() || uuid == null) return "";
        String key = normalizeWorld(world);
        if (key.isEmpty()) return "";
        String sql = "SELECT visit_state FROM " + database.table("world_visits")
                + " WHERE player_uuid=? AND world_name=?";
        try (Connection connection = database.connection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, uuid.toString());
            statement.setString(2, key);
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? result.getString(1) : "";
            }
        } catch (SQLException e) {
            warnRateLimited("按世界首次进入状态查询失败：" + e.getMessage());
            return "";
        }
    }

    public int count() {
        if (!available()) return -1;
        String sql = "SELECT COUNT(*) FROM " + database.table("world_visits");
        try (Connection connection = database.connection();
             PreparedStatement statement = connection.prepareStatement(sql);
             ResultSet result = statement.executeQuery()) {
            return result.next() ? result.getInt(1) : 0;
        } catch (SQLException e) {
            warnRateLimited("按世界首次进入计数失败：" + e.getMessage());
            return -1;
        }
    }

    public CompletableFuture<ClaimOutcome> claimAsync(UUID uuid, String world, String claimId, long now) {
        if (!available()) return CompletableFuture.completedFuture(ClaimOutcome.failed("存储不可用或正在关闭"));
        return submit(() -> claimInternal(uuid, world, claimId, now),
                ClaimOutcome.failed("存储不可用或正在关闭"));
    }

    public CompletableFuture<Boolean> completeAsync(UUID uuid, String world, String claimId,
                                                     double x, double y, double z, long now) {
        if (!available()) return CompletableFuture.completedFuture(false);
        return submit(() -> completeInternal(uuid, world, claimId, x, y, z, now), false);
    }

    public CompletableFuture<Boolean> releaseAsync(UUID uuid, String world, String claimId) {
        if (!available()) return CompletableFuture.completedFuture(false);
        return submit(() -> releaseInternal(uuid, world, claimId), false);
    }

    public CompletableFuture<Boolean> markDoneAsync(UUID uuid, String world,
                                                     double x, double y, double z, long now) {
        if (!available()) return CompletableFuture.completedFuture(false);
        return submit(() -> markDoneInternal(uuid, world, x, y, z, now), false);
    }

    public CompletableFuture<Integer> removeAllAsync(UUID uuid) {
        if (uuid == null) return CompletableFuture.completedFuture(0);
        if (!available()) return CompletableFuture.completedFuture(-1);
        return submit(() -> removeAllInternal(uuid), -1);
    }

    /** 同步清除单玩家全部世界记录；返回删除条数，失败返回 -1（供管理 clear IO 线程使用）。 */
    public int removeAll(UUID uuid) {
        if (uuid == null) return 0;
        if (!available()) return -1;
        return removeAllInternal(uuid);
    }

    private int removeAllInternal(UUID uuid) {
        if (!usable() || uuid == null) return -1;
        String sql = "DELETE FROM " + database.table("world_visits") + " WHERE player_uuid=?";
        try (Connection connection = database.connection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, uuid.toString());
            return statement.executeUpdate();
        } catch (SQLException e) {
            warnRateLimited("清除按世界首次进入记录失败：" + e.getMessage());
            return -1;
        }
    }

    private <T> CompletableFuture<T> submit(Supplier<T> task, T failure) {
        CompletableFuture<T> future = new CompletableFuture<>();
        if (closing || closed) {
            future.complete(failure);
            return future;
        }
        try {
            writer.execute(() -> {
                try {
                    future.complete(task.get());
                } catch (Throwable t) {
                    warnRateLimited("按世界首次进入后台任务失败：" + t.getMessage());
                    future.complete(failure);
                }
            });
        } catch (RejectedExecutionException e) {
            future.complete(failure);
        }
        return future;
    }

    /** 排空写线程并关闭；只能在 IO 线程调用，主线程禁止等待。 */
    public void close() {
        closing = true;
        writer.shutdown();
        try {
            if (!writer.awaitTermination(5, TimeUnit.SECONDS)) writer.shutdownNow();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            writer.shutdownNow();
        }
        closed = true;
        healthy = false;
        loaded = false;
    }

    private static String normalizeWorld(String world) {
        return world == null ? "" : world.trim().toLowerCase(Locale.ROOT);
    }

    private static boolean isDuplicateKey(SQLException e) {
        String msg = e.getMessage() == null ? "" : e.getMessage().toLowerCase(Locale.ROOT);
        int code = e.getErrorCode();
        String state = e.getSQLState();
        return code == 23505 || code == 1062 || "23505".equals(state)
                || msg.contains("duplicate") || msg.contains("unique");
    }

    private void warnRateLimited(String message) {
        long now = System.currentTimeMillis();
        if (now - lastWarnAt < 30_000L) return;
        lastWarnAt = now;
        logger.warning(message);
    }
}
