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
import java.sql.SQLIntegrityConstraintViolationException;
import java.sql.Statement;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * 首次进服记录的 SQL 存储：H2（默认）、MySQL、MariaDB 共用同一套表结构。
 *
 * <p>多服部署时共享数据库是唯一权威：每次登录读取都按 UUID 查询数据库，不再把
 * 全表常驻内存；只保留有上限与 TTL 的读缓存。PENDING 通过原子 INSERT / CAS
 * 抢占，保证两个服并发首登时只有一个计划生效；任何路径都不会用 PENDING 覆盖 DONE。</p>
 */
public final class FirstJoinStore {

    /** 默认读缓存上限：十万/百万级记录下常驻内存仍有明确上界。 */
    public static final int DEFAULT_CACHE_CAPACITY = 4096;
    public static final long DEFAULT_CACHE_TTL_MILLIS = 300_000L;
    /** 超过该时限未进入 DONE 的 PENDING 允许被其他服原子接管。 */
    public static final long DEFAULT_PENDING_STALE_MILLIS = 300_000L;

    public record LookupResult(boolean ok, FirstJoinRecord record, String error) {
        public static LookupResult found(FirstJoinRecord record) {
            return new LookupResult(true, record, null);
        }

        public static LookupResult missing() {
            return new LookupResult(true, null, null);
        }

        public static LookupResult failed(String error) {
            return new LookupResult(false, null, error);
        }

        public Optional<FirstJoinRecord> optional() {
            return Optional.ofNullable(record);
        }
    }

    private static final class Cached {
        final FirstJoinRecord record;
        final long updatedAt;

        Cached(FirstJoinRecord record, long now) {
            this.record = record;
            this.updatedAt = now;
        }
    }

    private static final class PendingWrite {
        final Object token;
        final boolean doneTarget;
        final CompletableFuture<Boolean> future = new CompletableFuture<>();

        PendingWrite(Object token, boolean doneTarget) {
            this.token = token;
            this.doneTarget = doneTarget;
        }
    }

    private final Database database;
    private final Logger logger;
    private final int cacheCapacity;
    private final long cacheTtlMillis;
    private final long pendingStaleMillis;
    private final Object cacheLock = new Object();
    private final LinkedHashMap<UUID, Cached> cache;
    private final Object writeLock = new Object();
    private final Map<UUID, PendingWrite> pendingWrites = new ConcurrentHashMap<>();
    private final ThreadPoolExecutor writer;
    private volatile boolean loaded;
    private volatile boolean healthy;
    private volatile boolean closing;
    private volatile boolean closed;
    private final AtomicLong cachedCount = new AtomicLong(-1L);
    private long lastWarnAt;

    public FirstJoinStore(Database database, Logger logger) {
        this(database, logger, DEFAULT_CACHE_CAPACITY, DEFAULT_CACHE_TTL_MILLIS,
                DEFAULT_PENDING_STALE_MILLIS);
    }

    public FirstJoinStore(Database database, Logger logger, int cacheCapacity, long cacheTtlMillis,
                          long pendingStaleMillis) {
        this.database = database;
        this.logger = logger;
        this.cacheCapacity = Math.max(16, cacheCapacity);
        this.cacheTtlMillis = Math.max(1_000L, cacheTtlMillis);
        this.pendingStaleMillis = Math.max(1_000L, pendingStaleMillis);
        this.cache = new LinkedHashMap<>(64, 0.75f, true);
        this.writer = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(1024), task -> {
                    Thread thread = new Thread(task, "XrWarp-FirstJoin-Writer");
                    thread.setDaemon(true);
                    return thread;
                }, (task, executor) -> logger.warning("首次进服 DONE 写入队列已满，记录会在下次登录时补写"));
    }

    /**
     * 校验表结构并读取记录总数，不把全表载入内存。数据库不可用/表不存在返回 false，
     * 调用方必须停用首次进服，不能继续用空表覆盖旧数据。
     */
    public boolean load() {
        synchronized (cacheLock) {
            cache.clear();
        }
        loaded = false;
        healthy = false;
        if (database == null || !database.healthy()) {
            warnRateLimited("首次进服存储不可用：数据库未连接");
            return false;
        }
        String sql = "SELECT COUNT(*) FROM " + database.table("first_join");
        try (Connection connection = database.connection();
             PreparedStatement statement = connection.prepareStatement(sql);
             ResultSet result = statement.executeQuery()) {
            long count = result.next() ? result.getLong(1) : 0L;
            cachedCount.set(count);
            loaded = true;
            healthy = true;
            logger.info("首次进服记录按 UUID 查询（不预载全表），后端="
                    + database.description() + "，当前记录=" + count + " 条，读缓存上限="
                    + cacheCapacity + " TTL=" + cacheTtlMillis + "ms");
            return true;
        } catch (SQLException e) {
            logger.log(Level.SEVERE, "首次进服记录读取失败，首次进服将停用："
                    + e.getMessage(), e);
            return false;
        }
    }

    public boolean available() {
        return loaded && healthy && !closing && !closed;
    }

    /**
     * 权威读取：先等待本服同 UUID 排队中的 DONE 落库，再按 UUID 查询共享数据库。
     * 读取失败时返回 ok=false，调用方必须 fail-closed，不得退化为重新随机。
     */
    public LookupResult lookup(UUID uuid) {
        if (uuid == null) return LookupResult.missing();
        if (!available()) return LookupResult.failed("存储不可用或正在关闭");
        PendingWrite pending = pendingWrites.get(uuid);
        if (pending != null) {
            try {
                pending.future.get(2, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return LookupResult.failed("等待本服写入被中断");
            } catch (Exception ignored) {
                // 超时/失败继续查库，由数据库中的真实状态决定。
            }
        }
        String sql = "SELECT player_uuid, record_state, world_name, pos_x, pos_y, pos_z,"
                + " yaw, pitch, updated_at FROM " + database.table("first_join")
                + " WHERE player_uuid=?";
        try (Connection connection = database.connection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, uuid.toString());
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) {
                    invalidateCache(uuid);
                    return LookupResult.missing();
                }
                FirstJoinRecord record = read(result);
                if (record == null) {
                    invalidateCache(uuid);
                    return LookupResult.missing();
                }
                putCache(record);
                return LookupResult.found(record);
            }
        } catch (SQLException e) {
            warnRateLimited("首次进服记录读取失败（fail-closed）：" + e.getMessage());
            return LookupResult.failed(e.getMessage());
        }
    }

    public Optional<FirstJoinRecord> get(UUID uuid) {
        return lookup(uuid).optional();
    }

    public int count() {
        if (database == null || !database.healthy()) return -1;
        String sql = "SELECT COUNT(*) FROM " + database.table("first_join");
        try (Connection connection = database.connection();
             PreparedStatement statement = connection.prepareStatement(sql);
             ResultSet result = statement.executeQuery()) {
            return result.next() ? result.getInt(1) : 0;
        } catch (SQLException e) {
            warnRateLimited("首次进服记录计数失败：" + e.getMessage());
            return -1;
        }
    }

    public String backend() {
        return database == null ? "未连接" : database.description();
    }

    /** 最近一次已知记录数（不发起 JDBC），供主线程状态展示；权威判断始终查库。 */
    public long cachedCount() {
        return cachedCount.get();
    }

    public int cacheSize() {
        synchronized (cacheLock) {
            purgeCacheLocked(System.currentTimeMillis());
            return cache.size();
        }
    }

    public int cacheCapacity() {
        return cacheCapacity;
    }

    public int pendingWriteCount() {
        return pendingWrites.size();
    }

    /**
     * 通用写入（管理/迁移/测试 API）。允许 PENDING→DONE 与同状态更新，
     * 但绝不允许 PENDING 覆盖已有 DONE；并发首登应使用 {@link #claimPending(FirstJoinRecord)}。
     */
    public boolean put(FirstJoinRecord record) {
        if (!available() || record == null || !record.valid()) return false;
        try {
            synchronized (writeLock) {
                if (!available()) return false;
                PendingWrite queued = pendingWrites.get(record.uuid());
                if (queued != null && queued.doneTarget
                        && record.state() == FirstJoinRecord.State.PENDING) {
                    return false;
                }
                cancelPendingWriteLocked(record.uuid());
                if (!writeUpsertLocked(record)) return false;
                putCache(record);
                return true;
            }
        } catch (SQLException e) {
            logger.log(Level.SEVERE, "首次进服记录写入失败：" + e.getMessage(), e);
            return false;
        }
    }

    /**
     * 并发首登抢占：原子 INSERT；只有不存在记录或已有 PENDING 已过期时才成功。
     * 已有 DONE 或另一个服写入的新鲜 PENDING 一律返回 false，绝不覆盖。
     */
    public boolean claimPending(FirstJoinRecord record) {
        if (!available() || record == null || !record.valid()
                || record.state() != FirstJoinRecord.State.PENDING) return false;
        try {
            synchronized (writeLock) {
                if (!available()) return false;
                cancelPendingWriteLocked(record.uuid());
                if (insertRow(record)) {
                    cachedCount.updateAndGet(v -> v < 0 ? v : v + 1);
                    putCache(record);
                    return true;
                }
                Existing existing = selectExistingLocked(record.uuid());
                if (existing == null) return false;
                if (existing.record.state() == FirstJoinRecord.State.DONE) return false;
                long now = System.currentTimeMillis();
                boolean stale = now - existing.record.updatedAt() >= pendingStaleMillis;
                if (!stale) return false;
                int updated = updateConditionalLocked(record, existing.revision, true);
                if (updated == 1) {
                    putCache(record);
                    return true;
                }
                return false;
            }
        } catch (SQLException e) {
            logger.log(Level.SEVERE, "首次进服 PENDING 抢占失败：" + e.getMessage(), e);
            return false;
        }
    }

    /** DONE 异步写；通过单线程写队列串行化，并在落库后完成 future。 */
    public void putAsync(FirstJoinRecord record) {
        putAsyncFuture(record);
    }

    public CompletableFuture<Boolean> putAsyncFuture(FirstJoinRecord record) {
        if (record == null || !record.valid() || !available()) {
            return CompletableFuture.completedFuture(false);
        }
        Object token = new Object();
        PendingWrite pending = new PendingWrite(token, record.state() == FirstJoinRecord.State.DONE);
        synchronized (writeLock) {
            if (!available()) return CompletableFuture.completedFuture(false);
            PendingWrite previous = pendingWrites.put(record.uuid(), pending);
            if (previous != null) previous.future.complete(false);
        }
        try {
            writer.execute(() -> {
                boolean ok = false;
                try {
                    synchronized (writeLock) {
                        PendingWrite current = pendingWrites.get(record.uuid());
                        if (current != pending || !current.token.equals(token)) {
                            return;
                        }
                        pendingWrites.remove(record.uuid(), pending);
                        ok = updateDoneLocked(record);
                        if (ok) putCache(record);
                    }
                } catch (SQLException e) {
                    logger.log(Level.WARNING, "首次进服 DONE 记录异步写入失败："
                            + e.getMessage(), e);
                } finally {
                    pending.future.complete(ok);
                }
            });
        } catch (RejectedExecutionException e) {
            pendingWrites.remove(record.uuid(), pending);
            pending.future.complete(false);
            logger.warning("首次进服 DONE 记录提交失败：" + e.getMessage());
        }
        return pending.future;
    }

    /** 等待本服所有已提交的 DONE 写入完成（异步线程/测试使用，禁止主线程调用）。 */
    public void flushWrites(long timeoutMillis) {
        long deadline = System.currentTimeMillis() + Math.max(1L, timeoutMillis);
        for (PendingWrite pending : List.copyOf(pendingWrites.values())) {
            long left = deadline - System.currentTimeMillis();
            if (left <= 0) return;
            try {
                pending.future.get(left, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (Exception ignored) {
                return;
            }
        }
    }

    /** 旧库迁移的导入结果；区分“已存在跳过”和“写入失败”才能决定是否改名旧文件。 */
    public enum ImportResult { IMPORTED, EXISTS, FAILED }

    /** 旧 2.1 H2 / 旧 TSV 迁移专用：仅当 UUID 不存在时插入，绝不覆盖已有记录。 */
    public ImportResult importIfAbsent(FirstJoinRecord record) {
        if (record == null || !record.valid() || !available()) return ImportResult.FAILED;
        try {
            synchronized (writeLock) {
                if (!available()) return ImportResult.FAILED;
                cancelPendingWriteLocked(record.uuid());
                if (insertRow(record)) {
                    cachedCount.updateAndGet(v -> v < 0 ? v : v + 1);
                    putCache(record);
                    return ImportResult.IMPORTED;
                }
                Existing existing = selectExistingLocked(record.uuid());
                return existing != null ? ImportResult.EXISTS : ImportResult.FAILED;
            }
        } catch (SQLException e) {
            logger.log(Level.SEVERE, "旧库迁移写入失败：" + e.getMessage(), e);
            return ImportResult.FAILED;
        }
    }

    /** 管理员清除某个玩家的首次进服记录；与排队中的异步 DONE 写互斥。 */
    public boolean remove(UUID uuid) {
        if (!available() || uuid == null) return false;
        String sql = "DELETE FROM " + database.table("first_join") + " WHERE player_uuid=?";
        try {
            synchronized (writeLock) {
                if (!available()) return false;
                cancelPendingWriteLocked(uuid);
                try (Connection connection = database.connection();
                     PreparedStatement statement = connection.prepareStatement(sql)) {
                    statement.setString(1, uuid.toString());
                    int deleted = statement.executeUpdate();
                    if (deleted > 0) cachedCount.updateAndGet(v -> v <= 0 ? 0 : v - 1);
                    invalidateCache(uuid);
                    return true;
                }
            }
        } catch (SQLException e) {
            logger.log(Level.SEVERE, "首次进服记录清除失败：" + e.getMessage(), e);
            return false;
        }
    }

    /** 在专用写线程异步删除，避免管理命令线程执行 JDBC。 */
    public CompletableFuture<Boolean> removeAsync(UUID uuid) {
        if (uuid == null || !available()) return CompletableFuture.completedFuture(false);
        CompletableFuture<Boolean> result = new CompletableFuture<>();
        try {
            writer.execute(() -> {
                try {
                    result.complete(remove(uuid));
                } catch (RuntimeException e) {
                    result.complete(false);
                }
            });
        } catch (RejectedExecutionException e) {
            result.complete(false);
        }
        return result;
    }

    /** 在专用写线程异步迁移旧 TSV。 */
    public CompletableFuture<Integer> migrateLegacyAsync(Path legacy) {
        CompletableFuture<Integer> result = new CompletableFuture<>();
        if (!available()) {
            result.complete(0);
            return result;
        }
        try {
            writer.execute(() -> {
                try {
                    result.complete(migrateLegacy(legacy));
                } finally {
                    if (!result.isDone()) result.complete(0);
                }
            });
        } catch (RejectedExecutionException e) {
            result.complete(0);
        }
        return result;
    }

    /**
     * 从 2.0 的 first-join.tsv 迁移到 SQL。只补 SQL 里不存在的 UUID；迁移成功后把旧文件
     * 改名为 .migrated 保留备份。数据库不可用时不动旧文件，下次启动还会再试。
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
                    ImportResult result = importIfAbsent(record);
                    if (result == ImportResult.IMPORTED) imported++;
                    else if (result == ImportResult.FAILED) failed++;
                } catch (RuntimeException e) {
                    invalid++;
                }
            }
            if (invalid > 0) logger.warning("旧 first-join.tsv 有 " + invalid + " 行无效，已跳过");
            if (failed > 0) {
                logger.warning("旧 first-join.tsv 有 " + failed + " 行写入失败，保留原文件，下次启动会重试");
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
        closing = true;
        writer.shutdown();
        try {
            if (!writer.awaitTermination(5, TimeUnit.SECONDS)) writer.shutdownNow();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            writer.shutdownNow();
        }
        failPendingWrites();
        closed = true;
    }

    /** 非阻塞关服交接：后台线程等待写入队列收尾，调用线程立即返回。 */
    public void closeAsync() {
        closing = true;
        writer.shutdown();
        Thread cleanup = new Thread(() -> {
            try {
                if (!writer.awaitTermination(5, TimeUnit.SECONDS)) writer.shutdownNow();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                writer.shutdownNow();
            } finally {
                failPendingWrites();
                closed = true;
            }
        }, "XrWarp-FirstJoin-Close");
        cleanup.setDaemon(true);
        cleanup.start();
    }

    private void failPendingWrites() {
        for (PendingWrite pending : pendingWrites.values()) {
            pending.future.complete(false);
        }
        pendingWrites.clear();
    }

    private void cancelPendingWriteLocked(UUID uuid) {
        PendingWrite pending = pendingWrites.remove(uuid);
        if (pending != null) pending.future.complete(false);
    }

    private boolean insertRow(FirstJoinRecord record) throws SQLException {
        String sql = "INSERT INTO " + database.table("first_join")
                + " (player_uuid, record_state, world_name, pos_x, pos_y, pos_z, yaw, pitch, updated_at, revision)"
                + " VALUES (?,?,?,?,?,?,?,?,?,1)";
        try (Connection connection = database.connection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            bindRecord(statement, record);
            try {
                statement.executeUpdate();
                return true;
            } catch (SQLException e) {
                if (isDuplicateKey(e)) return false;
                throw e;
            }
        }
    }

    private boolean writeUpsertLocked(FirstJoinRecord record) throws SQLException {
        Existing existing = selectExistingLocked(record.uuid());
        if (existing == null) {
            return insertRow(record);
        }
        if (existing.record.state() == FirstJoinRecord.State.DONE
                && record.state() == FirstJoinRecord.State.PENDING) {
            return false;
        }
        int updated = updateConditionalLocked(record, existing.revision, false);
        if (updated == 1) return true;
        // CAS 失败（并发修改）重试一次：仍不允许 PENDING 覆盖 DONE。
        Existing retry = selectExistingLocked(record.uuid());
        if (retry == null) return insertRow(record);
        if (retry.record.state() == FirstJoinRecord.State.DONE
                && record.state() == FirstJoinRecord.State.PENDING) {
            return false;
        }
        return updateConditionalLocked(record, retry.revision, false) == 1;
    }

    private int updateConditionalLocked(FirstJoinRecord record, long revision, boolean keepPending)
            throws SQLException {
        String sql = "UPDATE " + database.table("first_join")
                + " SET record_state=?, world_name=?, pos_x=?, pos_y=?, pos_z=?, yaw=?, pitch=?,"
                + " updated_at=?, revision=? WHERE player_uuid=? AND revision=?"
                + (keepPending ? " AND record_state='PENDING'" : "");
        try (Connection connection = database.connection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, record.state().name());
            statement.setString(2, record.world());
            statement.setDouble(3, record.x());
            statement.setDouble(4, record.y());
            statement.setDouble(5, record.z());
            statement.setDouble(6, record.yaw());
            statement.setDouble(7, record.pitch());
            statement.setLong(8, record.updatedAt());
            statement.setLong(9, revision + 1);
            statement.setString(10, record.uuid().toString());
            statement.setLong(11, revision);
            return statement.executeUpdate();
        }
    }

    /** DONE 写入只更新已存在记录，绝不凭空创建一条 DONE，也不覆盖已删除记录。 */
    private boolean updateDoneLocked(FirstJoinRecord record) throws SQLException {
        String sql = "UPDATE " + database.table("first_join")
                + " SET record_state='DONE', world_name=?, pos_x=?, pos_y=?, pos_z=?, yaw=?,"
                + " pitch=?, updated_at=?, revision=revision+1"
                + " WHERE player_uuid=?";
        try (Connection connection = database.connection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, record.world());
            statement.setDouble(2, record.x());
            statement.setDouble(3, record.y());
            statement.setDouble(4, record.z());
            statement.setDouble(5, record.yaw());
            statement.setDouble(6, record.pitch());
            statement.setLong(7, record.updatedAt());
            statement.setString(8, record.uuid().toString());
            return statement.executeUpdate() == 1;
        }
    }

    private Existing selectExistingLocked(UUID uuid) throws SQLException {
        String sql = "SELECT player_uuid, record_state, world_name, pos_x, pos_y, pos_z,"
                + " yaw, pitch, updated_at, revision FROM " + database.table("first_join")
                + " WHERE player_uuid=?";
        try (Connection connection = database.connection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, uuid.toString());
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) return null;
                FirstJoinRecord record = read(result);
                if (record == null) return null;
                long revision = result.getLong(10);
                return new Existing(record, revision);
            }
        }
    }

    private static void bindRecord(PreparedStatement statement, FirstJoinRecord record)
            throws SQLException {
        statement.setString(1, record.uuid().toString());
        statement.setString(2, record.state().name());
        statement.setString(3, record.world());
        statement.setDouble(4, record.x());
        statement.setDouble(5, record.y());
        statement.setDouble(6, record.z());
        statement.setDouble(7, record.yaw());
        statement.setDouble(8, record.pitch());
        statement.setLong(9, record.updatedAt());
    }

    private static boolean isDuplicateKey(SQLException e) {
        if (e instanceof SQLIntegrityConstraintViolationException) return true;
        String state = e.getSQLState();
        return state != null && state.startsWith("23");
    }

    private void putCache(FirstJoinRecord record) {
        long now = System.currentTimeMillis();
        synchronized (cacheLock) {
            purgeCacheLocked(now);
            cache.put(record.uuid(), new Cached(record, now));
            Iterator<Map.Entry<UUID, Cached>> iterator = cache.entrySet().iterator();
            while (cache.size() > cacheCapacity && iterator.hasNext()) {
                iterator.next();
                iterator.remove();
            }
        }
    }

    private void invalidateCache(UUID uuid) {
        synchronized (cacheLock) {
            cache.remove(uuid);
        }
    }

    private void purgeCacheLocked(long now) {
        cache.entrySet().removeIf(entry -> now - entry.getValue().updatedAt > cacheTtlMillis);
    }

    private void warnRateLimited(String message) {
        long now = System.currentTimeMillis();
        if (now - lastWarnAt < 10_000L) return;
        lastWarnAt = now;
        logger.warning(message);
    }

    private record Existing(FirstJoinRecord record, long revision) {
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
