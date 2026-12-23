package com.xrwarp.module;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.logging.Logger;

/**
 * 收费 RTP 的持久化经济操作日志（WAL）。
 *
 * <p>每次收费传送都有唯一 operationId，状态按 BEGIN → PAID → SUCCESS/REFUNDED/FAILED
 * 单向推进；扣费前必须先把 BEGIN 刷盘，扣费成功后先把 PAID 刷盘，成功传送或失败退款后
 * 写入终态。日志使用追加写并 {@code force(true)}，进程被强杀后重启可从文件恢复未决记录。</p>
 *
 * <p>所有磁盘写入都在专用单线程执行器完成，调用线程（实体/区域线程）只做内存状态推进与
 * 提交异步任务，不等待文件 IO。终态不可回退；同一 operationId 重复提交不会重复扣费或退款。
 * 内存索引硬上限为 {@value #MAX_TERMINAL_RECORDS} 条终态记录，超过后淘汰最旧终态，
 * 未决记录永不淘汰；TSV 在 IO 线程通过临时文件 + 原子替换压缩，只保留未决与保留窗口内终态。</p>
 */
public final class PaidRtpJournal implements AutoCloseable {

    public enum State {
        BEGIN,
        PAID,
        REFUNDING,
        SUCCESS,
        REFUNDED,
        FAILED;

        public boolean terminal() {
            return this == SUCCESS || this == REFUNDED || this == FAILED;
        }
    }

    public record Operation(String operationId, UUID playerUuid, String playerName,
                            double amount, double balanceBefore,
                            String world, double x, double y, double z,
                            State state, long updatedAt, String credential) {

        /** 兼容旧调用方（无外部经济凭据）。 */
        public Operation(String operationId, UUID playerUuid, String playerName,
                         double amount, double balanceBefore,
                         String world, double x, double y, double z,
                         State state, long updatedAt) {
            this(operationId, playerUuid, playerName, amount, balanceBefore,
                    world, x, y, z, state, updatedAt, "");
        }

        Operation withState(State next, long now) {
            return new Operation(operationId, playerUuid, playerName, amount, balanceBefore,
                    world, x, y, z, next, now, credential);
        }

        Operation withStateAndCredential(State next, long now, String nextCredential) {
            return new Operation(operationId, playerUuid, playerName, amount, balanceBefore,
                    world, x, y, z, next, now, clean(nextCredential));
        }
    }

    /** 内存索引保留的终态记录硬上限；未决记录不占用该配额且永不淘汰。 */
    public static final int MAX_TERMINAL_RECORDS = 4096;
    /** 终态记录保留窗口：超过 7 天的终态在压缩时移除。 */
    public static final long TERMINAL_RETENTION_MILLIS = TimeUnit.DAYS.toMillis(7);
    /** 主动时间调度检查间隔：每 6 小时检查一次终态保留期与上限，不依赖新写入触发。 */
    public static final long MAINTENANCE_INTERVAL_MILLIS = TimeUnit.HOURS.toMillis(6);
    private static final long DEFAULT_RETRY_BASE_MILLIS = TimeUnit.MINUTES.toMillis(5);
    private static final long MAX_RETRY_BACKOFF_MILLIS = MAINTENANCE_INTERVAL_MILLIS;
    private static final int COMPACT_EVERY_TERMINAL_WRITES = MAX_TERMINAL_RECORDS;

    private static final int FIELDS = 12;
    private static final int LEGACY_FIELDS = 11;
    private static final String HEADER =
            "# XrWarp 收费 RTP 经济操作日志：operationId\tplayerUuid\tplayerName\tamount"
                    + "\tbalanceBefore\tworld\tx\ty\tz\tstate\tupdatedAt\tcredential";

    private final Path file;
    private final Logger logger;
    private final ScheduledExecutorService writer;
    private final Map<String, Operation> records = new LinkedHashMap<>();
    private final LinkedHashSet<String> terminalOrder = new LinkedHashSet<>();
    private final boolean persistent;
    private final int maxTerminalRecords;
    private final long terminalRetentionMillis;
    private final int compactEveryTerminalWrites;
    private final long maintenanceIntervalMillis;
    private final long retryBaseMillis;
    private final long maxRetryBackoffMillis;
    private int terminalRecords;
    private int terminalWritesSinceCompact;
    private long retryBackoffMillis;
    private boolean retryScheduled;
    private boolean retryPending;
    private volatile boolean available = true;
    /** 测试注入点：在原子替换前触发，用于验证压缩半途失败不会破坏旧文件与未决记录。 */
    private volatile Consumer<Path> compactionHook;

    /** 包级测试入口：注入压缩前钩子（生产代码不调用）。 */
    void setCompactionHook(Consumer<Path> hook) {
        this.compactionHook = hook;
    }

    /** 内存日志：供旧构造函数与单元测试使用，不产生真实文件。 */
    public static PaidRtpJournal inMemory() {
        return new PaidRtpJournal(null, Logger.getLogger("XrWarp"));
    }

    public PaidRtpJournal(Path file, Logger logger) {
        this(file, logger, MAX_TERMINAL_RECORDS, TERMINAL_RETENTION_MILLIS,
                COMPACT_EVERY_TERMINAL_WRITES, MAINTENANCE_INTERVAL_MILLIS,
                DEFAULT_RETRY_BASE_MILLIS);
    }

    PaidRtpJournal(Path file, Logger logger, int maxTerminalRecords,
                   long terminalRetentionMillis, int compactEveryTerminalWrites) {
        this(file, logger, maxTerminalRecords, terminalRetentionMillis,
                compactEveryTerminalWrites, MAINTENANCE_INTERVAL_MILLIS,
                DEFAULT_RETRY_BASE_MILLIS);
    }

    PaidRtpJournal(Path file, Logger logger, int maxTerminalRecords,
                   long terminalRetentionMillis, int compactEveryTerminalWrites,
                   long maintenanceIntervalMillis, long retryBaseMillis) {
        this.file = file;
        this.logger = logger == null ? Logger.getLogger("XrWarp") : logger;
        this.persistent = file != null;
        this.maxTerminalRecords = Math.max(1, maxTerminalRecords);
        this.terminalRetentionMillis = Math.max(0L, terminalRetentionMillis);
        this.compactEveryTerminalWrites = Math.max(1, compactEveryTerminalWrites);
        this.maintenanceIntervalMillis = Math.max(1L, maintenanceIntervalMillis);
        this.retryBaseMillis = Math.max(1L, retryBaseMillis);
        this.maxRetryBackoffMillis = Math.max(this.retryBaseMillis, MAX_RETRY_BACKOFF_MILLIS);
        this.retryBackoffMillis = this.retryBaseMillis;
        if (persistent) {
            load();
            ScheduledThreadPoolExecutor scheduled = new ScheduledThreadPoolExecutor(1, runnable -> {
                Thread thread = new Thread(runnable, "XrWarp-PaidRtp-WAL");
                thread.setDaemon(true);
                return thread;
            });
            // 关闭时取消尚未执行的周期/延迟任务，已提交的写入仍按队列顺序完成。
            scheduled.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
            scheduled.setContinueExistingPeriodicTasksAfterShutdownPolicy(false);
            scheduled.setRemoveOnCancelPolicy(true);
            this.writer = scheduled;
            scheduled.scheduleWithFixedDelay(this::runScheduledMaintenance,
                    this.maintenanceIntervalMillis, this.maintenanceIntervalMillis,
                    TimeUnit.MILLISECONDS);
        } else {
            this.writer = null;
        }
    }

    /** 只允许在启动 IO 线程调用：同步加载 WAL 并启动专用写线程。 */
    public static PaidRtpJournal openOnIo(Path file, Logger logger) {
        return new PaidRtpJournal(file, logger);
    }

    /** 启动 IO 线程异步打开 WAL；主线程只接收已加载完成的日志对象。 */
    public static CompletableFuture<PaidRtpJournal> openAsync(
            Path file, Logger logger, ExecutorService ioExecutor) {
        if (ioExecutor == null) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("ioExecutor 不能为空"));
        }
        return CompletableFuture.supplyAsync(() -> openOnIo(file, logger), ioExecutor);
    }

    /** 无执行器参数的异步入口：绝不在调用线程同步读盘。 */
    public static CompletableFuture<PaidRtpJournal> openAsync(Path file, Logger logger) {
        return CompletableFuture.supplyAsync(() -> openOnIo(file, logger));
    }

    public boolean available() {
        return available;
    }

    public Path path() {
        return file;
    }

    /** 当前内存中保留的记录数（未决 + 窗口内终态），供诊断与有界性测试。 */
    public int retainedRecordCount() {
        synchronized (records) {
            return records.size();
        }
    }

    /** 当前内存中保留的终态记录数，不会超过 {@link #MAX_TERMINAL_RECORDS}。 */
    public int retainedTerminalCount() {
        synchronized (records) {
            return terminalRecords;
        }
    }

    /** 提交一条新的 BEGIN；同一 operationId 已存在时按幂等处理，不覆盖旧状态。 */
    public CompletableFuture<Void> begin(Operation operation) {
        if (operation == null || operation.operationId() == null || operation.operationId().isBlank()
                || operation.playerUuid() == null || !Double.isFinite(operation.amount())
                || operation.amount() <= 0) {
            return failed(new IllegalArgumentException("非法收费 RTP 操作记录"));
        }
        Operation normalized = new Operation(operation.operationId(), operation.playerUuid(),
                clean(operation.playerName()), operation.amount(), operation.balanceBefore(),
                clean(operation.world()), operation.x(), operation.y(), operation.z(),
                State.BEGIN, operation.updatedAt() > 0 ? operation.updatedAt()
                : System.currentTimeMillis(), clean(operation.credential()));
        synchronized (records) {
            Operation existing = records.get(normalized.operationId());
            if (existing != null) {
                return CompletableFuture.completedFuture(null);
            }
            records.put(normalized.operationId(), normalized);
            return enqueueAppend(normalized, false);
        }
    }

    public CompletableFuture<Void> markPaid(String operationId) {
        return transition(operationId, State.PAID);
    }

    /** 扣费成功后记录经济提供者返回的交易凭据（交易号或回执摘要）。 */
    public CompletableFuture<Void> markPaid(String operationId, String credential) {
        return transition(operationId, State.PAID, credential);
    }

    public CompletableFuture<Void> markSuccess(String operationId) {
        return transition(operationId, State.SUCCESS);
    }

    public CompletableFuture<Void> markRefunded(String operationId) {
        return transition(operationId, State.REFUNDED);
    }

    /** 退款完成后记录退款凭据；恢复时凭据优先于余额比对。 */
    public CompletableFuture<Void> markRefunded(String operationId, String credential) {
        return transition(operationId, State.REFUNDED, credential);
    }

    /** 退款前先写入 REFUNDING 意图，避免崩溃后重复退款。 */
    public CompletableFuture<Void> markRefunding(String operationId, String refundToken) {
        return transition(operationId, State.REFUNDING, refundToken);
    }

    public CompletableFuture<Void> markFailed(String operationId) {
        return transition(operationId, State.FAILED);
    }

    /** 核验未扣款时记录核验凭据并终结为 FAILED。 */
    public CompletableFuture<Void> markFailed(String operationId, String credential) {
        return transition(operationId, State.FAILED, credential);
    }

    /**
     * 管理员人工核验后终结未决记录：允许从任意非终态写入指定终态，
     * 并强制以 {@code manual:} 前缀保存核验说明作为持久化凭据。
     */
    public CompletableFuture<Void> resolveManually(String operationId, State target, String note) {
        if (target == null || !target.terminal()) {
            return failed(new IllegalArgumentException("人工处理目标必须是终态"));
        }
        if (note == null || note.isBlank()) {
            return failed(new IllegalArgumentException("人工处理必须填写核验说明"));
        }
        String credential = "manual:" + clean(note);
        synchronized (records) {
            Operation current = records.get(operationId);
            if (current == null) {
                return failed(new IllegalStateException("未知收费 RTP 操作：" + operationId));
            }
            if (current.state().terminal()) {
                return failed(new IllegalStateException("记录已是终态：" + current.state()));
            }
            Operation updated = current.withStateAndCredential(target, System.currentTimeMillis(), credential);
            records.put(operationId, updated);
            addTerminalLocked(operationId);
            pruneMemoryLocked();
            logger.info("收费 RTP 记录经人工核验终结：" + operationId + " "
                    + current.state() + " -> " + target + " 说明=" + clean(note));
            return enqueueAppend(updated, true);
        }
    }

    /**
     * 单向前进状态；终态不回退，同一状态重复写入幂等跳过。
     * 内存状态在返回前即更新，磁盘追加按调用顺序串行执行。
     */
    public CompletableFuture<Void> transition(String operationId, State next) {
        return transition(operationId, next, null);
    }

    public CompletableFuture<Void> transition(String operationId, State next, String credential) {
        if (operationId == null || next == null) {
            return failed(new IllegalArgumentException("非法状态变更"));
        }
        synchronized (records) {
            Operation current = records.get(operationId);
            if (current == null) {
                return failed(new IllegalStateException("未知收费 RTP 操作：" + operationId));
            }
            if (current.state() == next && (credential == null || credential.isBlank()
                    || clean(credential).equals(current.credential()))) {
                return CompletableFuture.completedFuture(null);
            }
            if (current.state().terminal() || (current.state() != next && !allowed(current.state(), next))) {
                logger.warning("忽略非法收费 RTP 状态变更：" + operationId + " "
                        + current.state() + " -> " + next);
                return CompletableFuture.completedFuture(null);
            }
            Operation updated = current.state() == next
                    ? current.withStateAndCredential(next, current.updatedAt(), credential)
                    : current.withStateAndCredential(next, System.currentTimeMillis(), credential);
            records.put(operationId, updated);
            if (!current.state().terminal() && next.terminal()) {
                addTerminalLocked(operationId);
                pruneMemoryLocked();
            }
            return enqueueAppend(updated, next.terminal());
        }
    }

    private static boolean allowed(State from, State to) {
        return switch (from) {
            case BEGIN -> to == State.PAID || to == State.FAILED || to == State.REFUNDED;
            case PAID -> to == State.SUCCESS || to == State.REFUNDED || to == State.FAILED
                    || to == State.REFUNDING;
            case REFUNDING -> to == State.REFUNDED || to == State.PAID;
            case SUCCESS, REFUNDED, FAILED -> false;
        };
    }

    private void addTerminalLocked(String operationId) {
        if (terminalOrder.add(operationId)) terminalRecords++;
    }

    private void pruneMemoryLocked() {
        long cutoff = System.currentTimeMillis() - terminalRetentionMillis;
        Iterator<String> iterator = terminalOrder.iterator();
        while (iterator.hasNext()) {
            String id = iterator.next();
            Operation operation = records.get(id);
            if (operation == null) {
                iterator.remove();
                terminalRecords = Math.max(0, terminalRecords - 1);
                continue;
            }
            boolean stale = terminalRetentionMillis >= 0
                    && operation.updatedAt() < cutoff;
            if (terminalRecords <= maxTerminalRecords && !stale) break;
            iterator.remove();
            records.remove(id);
            terminalRecords = Math.max(0, terminalRecords - 1);
        }
    }

    /**
     * 在专用 IO 写线程执行的时间调度压缩：只检查保留期或终态上限是否超限，超限才原子压缩。
     * 失败时保留旧文件并按指数退避安排下一次重试，直到成功或插件关闭。
     */
    private void runScheduledMaintenance() {
        if (!persistent || writer == null || writer.isShutdown()) return;
        try {
            if (!retryPending && !needsCompaction()) {
                resetRetryBackoff();
                return;
            }
            if (compactBlocking()) {
                retryPending = false;
                terminalWritesSinceCompact = 0;
                resetRetryBackoff();
            } else {
                scheduleRetryLocked();
            }
        } catch (Throwable failure) {
            logger.warning("收费 RTP 操作日志定时维护异常，保留旧文件并稍后重试：" + failure.getMessage());
            scheduleRetryLocked();
        }
    }

    private void resetRetryBackoff() {
        retryBackoffMillis = retryBaseMillis;
    }

    private void scheduleRetryLocked() {
        retryPending = true;
        if (!persistent || writer == null || writer.isShutdown() || retryScheduled) return;
        retryScheduled = true;
        long delay = Math.max(retryBaseMillis, retryBackoffMillis);
        retryBackoffMillis = Math.min(maxRetryBackoffMillis,
                Math.max(retryBaseMillis, retryBackoffMillis > Long.MAX_VALUE / 2
                        ? Long.MAX_VALUE : retryBackoffMillis * 2L));
        try {
            writer.schedule(() -> {
                retryScheduled = false;
                runScheduledMaintenance();
            }, delay, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException ignored) {
            retryScheduled = false;
        }
    }

    private boolean needsCompaction() {
        synchronized (records) {
            if (terminalRecords > maxTerminalRecords) return true;
            long cutoff = System.currentTimeMillis() - terminalRetentionMillis;
            for (String id : terminalOrder) {
                Operation operation = records.get(id);
                if (operation != null && operation.state().terminal()
                        && operation.updatedAt() < cutoff) {
                    return true;
                }
            }
            return false;
        }
    }

    private CompletableFuture<Void> enqueueAppend(Operation operation, boolean terminalWrite) {
        if (!persistent || writer == null) {
            return CompletableFuture.completedFuture(null);
        }
        CompletableFuture<Void> future = new CompletableFuture<>();
        try {
            writer.execute(() -> {
                try {
                    appendDurable(operation);
                    if (terminalWrite) {
                        terminalWritesSinceCompact++;
                        if (terminalWritesSinceCompact >= compactEveryTerminalWrites) {
                            if (compactBlocking()) {
                                retryPending = false;
                                terminalWritesSinceCompact = 0;
                                resetRetryBackoff();
                            } else {
                                scheduleRetryLocked();
                            }
                        }
                    }
                    future.complete(null);
                } catch (Throwable t) {
                    logger.warning("收费 RTP 操作日志写入失败：" + operation.operationId()
                            + "：" + t.getMessage());
                    future.completeExceptionally(t);
                }
            });
        } catch (RuntimeException e) {
            future.completeExceptionally(e);
        }
        return future;
    }

    /** 等待已提交的日志写入全部刷盘；不会在实体线程调用，供测试与关服屏障使用。 */
    public CompletableFuture<Void> flush() {
        if (!persistent || writer == null) {
            return CompletableFuture.completedFuture(null);
        }
        CompletableFuture<Void> marker = new CompletableFuture<>();
        try {
            writer.execute(() -> marker.complete(null));
        } catch (RuntimeException e) {
            marker.completeExceptionally(e);
        }
        return marker;
    }

    /**
     * 在专用 IO 写线程执行压缩：写临时文件并原子替换，只保留未决与保留窗口内终态。
     * 压缩与追加按单线程队列严格串行；失败时保留旧文件并输出 WARNING。
     */
    public CompletableFuture<Void> compact() {
        if (!persistent || writer == null) {
            return CompletableFuture.completedFuture(null);
        }
        CompletableFuture<Void> future = new CompletableFuture<>();
        try {
            writer.execute(() -> {
                if (compactBlocking()) {
                    retryPending = false;
                    terminalWritesSinceCompact = 0;
                    resetRetryBackoff();
                    future.complete(null);
                } else {
                    scheduleRetryLocked();
                    future.completeExceptionally(new IOException("收费 RTP 操作日志压缩失败，旧文件已保留"));
                }
            });
        } catch (RuntimeException e) {
            future.completeExceptionally(e);
        }
        return future;
    }

    public List<Operation> operations() {
        synchronized (records) {
            return Collections.unmodifiableList(new ArrayList<>(records.values()));
        }
    }

    public Operation operation(String operationId) {
        synchronized (records) {
            return records.get(operationId);
        }
    }

    public List<Operation> pending() {
        List<Operation> result = new ArrayList<>();
        synchronized (records) {
            for (Operation operation : records.values()) {
                if (!operation.state().terminal()) result.add(operation);
            }
        }
        return result;
    }

    private void load() {
        synchronized (records) {
            records.clear();
            terminalOrder.clear();
            terminalRecords = 0;
        }
        if (file == null || !Files.isRegularFile(file)) return;
        boolean compactNeeded = false;
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank() || line.startsWith("#")) continue;
                Operation operation = parse(line);
                if (operation == null) {
                    logger.warning("收费 RTP 操作日志存在损坏行，已忽略");
                    continue;
                }
                synchronized (records) {
                    Operation previous = records.put(operation.operationId(), operation);
                    if (previous != null && previous.state().terminal()) {
                        if (terminalOrder.remove(operation.operationId())) {
                            terminalRecords = Math.max(0, terminalRecords - 1);
                        }
                    }
                    if (operation.state().terminal()) addTerminalLocked(operation.operationId());
                    else if (previous != null && previous.state().terminal()) {
                        terminalOrder.remove(operation.operationId());
                    }
                }
            }
        } catch (IOException e) {
            available = false;
            logger.severe("收费 RTP 操作日志读取失败，收费传送将拒绝启动：" + e.getMessage());
            return;
        }
        synchronized (records) {
            if (terminalRecords > maxTerminalRecords) compactNeeded = true;
            long cutoff = System.currentTimeMillis() - terminalRetentionMillis;
            for (Operation operation : records.values()) {
                if (operation.state().terminal() && operation.updatedAt() < cutoff) {
                    compactNeeded = true;
                    break;
                }
            }
            pruneMemoryLocked();
        }
        if (compactNeeded && !compactBlocking()) {
            logger.warning("收费 RTP 操作日志启动压缩未完成，保留原文件并继续运行");
        }
    }

    private void appendDurable(Operation operation) throws IOException {
        Path parent = file.getParent();
        if (parent != null) Files.createDirectories(parent);
        byte[] bytes = (encode(operation) + "\n").getBytes(StandardCharsets.UTF_8);
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.CREATE,
                StandardOpenOption.WRITE, StandardOpenOption.APPEND)) {
            if (channel.size() == 0) {
                writeFully(channel, (HEADER + "\n").getBytes(StandardCharsets.UTF_8));
            }
            writeFully(channel, bytes);
            channel.force(true);
        }
    }

    /** 压缩实现必须由 writer 单线程或构造期 IO 线程调用；失败只告警并保留旧文件。 */
    private boolean compactBlocking() {
        if (!persistent || file == null) return true;
        Path temp = null;
        try {
            List<Operation> snapshot;
            synchronized (records) {
                pruneMemoryLocked();
                snapshot = new ArrayList<>(records.values());
            }
            Path parent = file.getParent();
            if (parent != null) Files.createDirectories(parent);
            temp = file.resolveSibling(file.getFileName() + ".tmp-" + System.nanoTime());
            try (FileChannel channel = FileChannel.open(temp, StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE)) {
                writeFully(channel, (HEADER + "\n").getBytes(StandardCharsets.UTF_8));
                ByteBuffer buffer = ByteBuffer.allocate(64 * 1024);
                for (Operation operation : snapshot) {
                    byte[] line = (encode(operation) + "\n").getBytes(StandardCharsets.UTF_8);
                    if (line.length > buffer.capacity()) {
                        writeFully(channel, line);
                        continue;
                    }
                    if (buffer.remaining() < line.length) flushBuffer(channel, buffer);
                    buffer.put(line);
                }
                flushBuffer(channel, buffer);
                channel.force(true);
            }
            Consumer<Path> hook = compactionHook;
            if (hook != null) hook.accept(temp);
            Path moving = temp;
            try {
                Files.move(moving, file, StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(moving, file, StandardCopyOption.REPLACE_EXISTING);
            }
            temp = null;
            return true;
        } catch (Throwable failure) {
            logger.warning("收费 RTP 操作日志压缩失败，保留旧文件并继续追加：" + failure.getMessage());
            if (temp != null) {
                try {
                    Files.deleteIfExists(temp);
                } catch (IOException ignored) {
                    logger.fine("清理压缩临时文件失败：" + temp);
                }
            }
            return false;
        }
    }

    private static void flushBuffer(FileChannel channel, ByteBuffer buffer) throws IOException {
        buffer.flip();
        while (buffer.hasRemaining()) channel.write(buffer);
        buffer.clear();
    }

    private static void writeFully(FileChannel channel, byte[] bytes) throws IOException {
        ByteBuffer buffer = ByteBuffer.wrap(bytes);
        while (buffer.hasRemaining()) channel.write(buffer);
    }

    private static String encode(Operation op) {
        return String.join("\t",
                clean(op.operationId()),
                op.playerUuid().toString(),
                clean(op.playerName()),
                Double.toString(op.amount()),
                Double.toString(op.balanceBefore()),
                clean(op.world()),
                Double.toString(op.x()),
                Double.toString(op.y()),
                Double.toString(op.z()),
                op.state().name(),
                Long.toString(op.updatedAt()),
                clean(op.credential()));
    }

    private static Operation parse(String line) {
        String[] parts = line.split("\t", -1);
        if (parts.length != FIELDS && parts.length != LEGACY_FIELDS) return null;
        try {
            String id = parts[0].trim();
            UUID uuid = UUID.fromString(parts[1].trim());
            String name = parts[2];
            double amount = Double.parseDouble(parts[3]);
            double balanceBefore = Double.parseDouble(parts[4]);
            String world = parts[5];
            double x = Double.parseDouble(parts[6]);
            double y = Double.parseDouble(parts[7]);
            double z = Double.parseDouble(parts[8]);
            State state = State.valueOf(parts[9].trim());
            long updatedAt = Long.parseLong(parts[10].trim());
            String credential = parts.length == FIELDS ? clean(parts[11]) : "";
            if (id.isBlank() || !Double.isFinite(amount) || amount <= 0
                    || !Double.isFinite(balanceBefore) || !Double.isFinite(x)
                    || !Double.isFinite(y) || !Double.isFinite(z) || updatedAt < 0) {
                return null;
            }
            return new Operation(id, uuid, name, amount, balanceBefore, world, x, y, z,
                    state, updatedAt, credential);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static String clean(String value) {
        if (value == null) return "";
        return value.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ');
    }

    private static CompletableFuture<Void> failed(Throwable error) {
        CompletableFuture<Void> future = new CompletableFuture<>();
        future.completeExceptionally(error);
        return future;
    }

    @Override
    public void close() {
        if (writer == null) return;
        writer.shutdown();
        try {
            if (!writer.awaitTermination(10, TimeUnit.SECONDS)) {
                logger.warning("收费 RTP 操作日志关闭等待超时，仍有日志写入未完成");
                writer.shutdownNow();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            writer.shutdownNow();
        }
    }}
