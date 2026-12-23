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
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.logging.Logger;
/**
 * 收费 RTP 持久化经济操作日志（WAL）：状态单向推进且追加写 force(true)，所有磁盘 IO 在专用
 * 单线程执行；终态不可回退，内存终态上限 {@value #MAX_TERMINAL_RECORDS}，未决记录永不淘汰，
 * TSV 通过临时文件 + 原子替换压缩；自动终结前核验留痕与管理员人工覆盖审计均持久化。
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
    /** 自动核验留痕：原始返回值、调用时间与提供者标识，写入 WAL 供人工覆盖时核验。 */
    public record VerificationEvidence(String rawValue, String provider, long checkedAt) {
        public static final VerificationEvidence EMPTY = new VerificationEvidence("", "", 0L);
        public VerificationEvidence {
            rawValue = clean(rawValue);
            provider = clean(provider);
            if (checkedAt < 0L) checkedAt = 0L;
        }
        public boolean present() {
            return checkedAt > 0L || !rawValue.isBlank() || !provider.isBlank();
        }
    }
    public record Operation(String operationId, UUID playerUuid, String playerName,
                            double amount, double balanceBefore,
                            String world, double x, double y, double z,
                            State state, long updatedAt, String credential,
                            VerificationEvidence verification) {
        public Operation {
            verification = verification == null ? VerificationEvidence.EMPTY : verification;
        }
        /** 兼容 r17 及之前调用方（无核验留痕）。 */
        public Operation(String operationId, UUID playerUuid, String playerName,
                         double amount, double balanceBefore,
                         String world, double x, double y, double z,
                         State state, long updatedAt, String credential) {
            this(operationId, playerUuid, playerName, amount, balanceBefore,
                    world, x, y, z, state, updatedAt, credential, VerificationEvidence.EMPTY);
        }
        /** 兼容更早调用方（无外部经济凭据与核验留痕）。 */
        public Operation(String operationId, UUID playerUuid, String playerName,
                         double amount, double balanceBefore,
                         String world, double x, double y, double z,
                         State state, long updatedAt) {
            this(operationId, playerUuid, playerName, amount, balanceBefore,
                    world, x, y, z, state, updatedAt, "", VerificationEvidence.EMPTY);
        }
        public String verificationRaw() { return verification.rawValue(); }
        public String verificationProvider() { return verification.provider(); }
        public long verificationAt() { return verification.checkedAt(); }
        Operation withState(State next, long now) {
            return new Operation(operationId, playerUuid, playerName, amount, balanceBefore,
                    world, x, y, z, next, now, credential, verification);
        }
        Operation withStateAndCredential(State next, long now, String nextCredential) {
            return new Operation(operationId, playerUuid, playerName, amount, balanceBefore,
                    world, x, y, z, next, now, clean(nextCredential), verification);
        }
        Operation withVerificationEvidence(VerificationEvidence evidence) {
            return new Operation(operationId, playerUuid, playerName, amount, balanceBefore,
                    world, x, y, z, state, updatedAt, credential,
                    evidence == null ? VerificationEvidence.EMPTY : evidence);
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
    /** 连续压缩失败达到该阈值时升级为 SEVERE 告警，并在管理命令状态中暴露。 */
    public static final int COMPACTION_SEVERE_FAILURE_THRESHOLD = 3;
    /** 压缩期间未决状态追加落盘回归验证上界（注入 150ms 延迟；生产上界公式见 VERIFICATION.md P3-2）。 */
    public static final long COMPACTION_APPEND_TEST_BOUND_MILLIS = 3000L;
    /** 单次 WAL 追加/压缩/刷盘的调用方可见硬超时上界，超时立即 fail-closed 暂停收费传送。 */
    public static final long DEFAULT_WRITE_TIMEOUT_MILLIS = 5000L;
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
    private final long writeTimeoutMillis;
    private final AtomicLong writeTimeouts = new AtomicLong();
    private int terminalRecords;
    private int terminalWritesSinceCompact;
    private long retryBackoffMillis;
    private boolean retryScheduled;
    private boolean retryPending;
    private volatile boolean available = true;
    private volatile long lastWriteTimeoutAt;
    private final CompactionMonitor compactionMonitor = new CompactionMonitor();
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
                DEFAULT_RETRY_BASE_MILLIS, DEFAULT_WRITE_TIMEOUT_MILLIS);
    }
    PaidRtpJournal(Path file, Logger logger, int maxTerminalRecords,
                   long terminalRetentionMillis, int compactEveryTerminalWrites) {
        this(file, logger, maxTerminalRecords, terminalRetentionMillis,
                compactEveryTerminalWrites, MAINTENANCE_INTERVAL_MILLIS,
                DEFAULT_RETRY_BASE_MILLIS, DEFAULT_WRITE_TIMEOUT_MILLIS);
    }
    PaidRtpJournal(Path file, Logger logger, int maxTerminalRecords,
                   long terminalRetentionMillis, int compactEveryTerminalWrites,
                   long maintenanceIntervalMillis, long retryBaseMillis) {
        this(file, logger, maxTerminalRecords, terminalRetentionMillis,
                compactEveryTerminalWrites, maintenanceIntervalMillis,
                retryBaseMillis, DEFAULT_WRITE_TIMEOUT_MILLIS);
    }
    PaidRtpJournal(Path file, Logger logger, int maxTerminalRecords,
                   long terminalRetentionMillis, int compactEveryTerminalWrites,
                   long maintenanceIntervalMillis, long retryBaseMillis,
                   long writeTimeoutMillis) {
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
        this.writeTimeoutMillis = Math.max(1L, writeTimeoutMillis);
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
        if (writeUnavailable()) return rejectedUnavailable();
        if (operation == null || operation.operationId() == null || operation.operationId().isBlank()
                || operation.playerUuid() == null || !Double.isFinite(operation.amount())
                || operation.amount() <= 0) {
            return failed(new IllegalArgumentException("非法收费 RTP 操作记录"));
        }
        Operation normalized = new Operation(operation.operationId(), operation.playerUuid(),
                clean(operation.playerName()), operation.amount(), operation.balanceBefore(),
                clean(operation.world()), operation.x(), operation.y(), operation.z(),
                State.BEGIN, operation.updatedAt() > 0 ? operation.updatedAt()
                : System.currentTimeMillis(), clean(operation.credential()),
                operation.verification() == null ? VerificationEvidence.EMPTY : operation.verification());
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
        if (writeUnavailable()) return rejectedUnavailable();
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
    /** 自动终结前持久化核验留痕（原始返回值/调用时间/提供者）；仅未决可用，留痕刷盘后才允许终结。 */
    public CompletableFuture<Void> recordVerificationEvidence(String operationId, String rawValue,
                                                              String provider, long checkedAt) {
        if (writeUnavailable()) return rejectedUnavailable();
        if (operationId == null || operationId.isBlank()) {
            return failed(new IllegalArgumentException("operationId 不能为空"));
        }
        VerificationEvidence evidence = new VerificationEvidence(rawValue, provider,
                checkedAt > 0L ? checkedAt : System.currentTimeMillis());
        synchronized (records) {
            Operation current = records.get(operationId);
            if (current == null) {
                return failed(new IllegalStateException("未知收费 RTP 操作：" + operationId));
            }
            if (current.state().terminal()) {
                return failed(new IllegalStateException("记录已是终态，无法追加核验凭据：" + current.state()));
            }
            if (current.verification().equals(evidence)) return CompletableFuture.completedFuture(null);
            Operation updated = current.withVerificationEvidence(evidence);
            records.put(operationId, updated);
            return enqueueAppend(updated, false);
        }
    }
    /** 受控覆盖终态并写审计（操作者/时间/原状态/新状态/说明）；已 REFUNDED 禁止再次退款。 */
    public CompletableFuture<Operation> overrideTerminal(String operationId, State target,
                                                          String note, String operator) {
        if (writeUnavailable()) return failedFuture(unavailableError());
        if (operationId == null || operationId.isBlank()) {
            return failedFuture(new IllegalArgumentException("operationId 不能为空"));
        }
        if (target == null || !target.terminal()) {
            return failedFuture(new IllegalArgumentException("人工覆盖目标必须是终态"));
        }
        if (note == null || note.isBlank() || note.length() > 200) {
            return failedFuture(new IllegalArgumentException("人工覆盖说明长度必须在 1~200 字符之间"));
        }
        String cleanNote = clean(note);
        String cleanOperator = clean(operator);
        if (cleanOperator.isBlank()) cleanOperator = "unknown";
        synchronized (records) {
            Operation current = records.get(operationId);
            if (current == null) return failedFuture(new IllegalStateException(
                    "未知收费 RTP 操作：" + operationId));
            if (!current.state().terminal()) return failedFuture(new IllegalStateException(
                    "只能覆盖终态记录（未决记录请使用 journal resolve）：" + current.state()));
            State oldState = current.state();
            if (oldState == State.REFUNDED && target == State.REFUNDED) {
                return failedFuture(new IllegalStateException("已 REFUNDED 的记录不得再次退款/再次标记 REFUNDED"));
            }
            long now = System.currentTimeMillis();
            String auditCredential = "override:" + cleanOperator + ":" + now + ":"
                    + oldState + "->" + target + ":" + cleanNote;
            Operation updated = current.withStateAndCredential(target, now, auditCredential);
            records.put(operationId, updated);
            addTerminalLocked(operationId);
            pruneMemoryLocked();
            logger.info("收费 RTP 记录人工覆盖审计：操作者=" + cleanOperator
                    + " 时间=" + now + " 操作=" + operationId
                    + " 原状态=" + oldState + " 新状态=" + target
                    + " 说明=" + cleanNote);
            return enqueueAppend(updated, true).thenApply(ignored -> updated);
        }
    }
    /** 单向前进状态；终态不回退，同一状态幂等跳过；内存先更新，磁盘追加按序串行。 */
    public CompletableFuture<Void> transition(String operationId, State next) {
        return transition(operationId, next, null);
    }
    public CompletableFuture<Void> transition(String operationId, State next, String credential) {
        if (writeUnavailable()) return rejectedUnavailable();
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
            recordCompactionFailure(failure);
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
        if (writeUnavailable()) return rejectedUnavailable();
        CompletableFuture<Void> future = new CompletableFuture<>();
        try {
            writer.execute(() -> {
                try {
                    appendDurable(operation);
                    if (!future.complete(null)) return;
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
                } catch (Throwable t) {
                    logger.warning("收费 RTP 操作日志写入失败：" + operation.operationId()
                            + "：" + t.getMessage());
                    if (!future.completeExceptionally(t)) {
                        logger.fine("收费 RTP 操作日志写入在超时后完成失败清理：" + operation.operationId());
                    }
                }
            });
        } catch (RuntimeException e) {
            future.completeExceptionally(e);
        }
        return bounded(future, "追加");
    }
    /** 等待已提交的日志写入全部刷盘；不会在实体线程调用，供测试与关服屏障使用。 */
    public CompletableFuture<Void> flush() {
        if (!persistent || writer == null) {
            return CompletableFuture.completedFuture(null);
        }
        if (writeUnavailable()) return rejectedUnavailable();
        CompletableFuture<Void> marker = new CompletableFuture<>();
        try {
            writer.execute(() -> marker.complete(null));
        } catch (RuntimeException e) {
            marker.completeExceptionally(e);
        }
        return bounded(marker, "刷盘");
    }
    /** 在 IO 写线程原子压缩：只保留未决与窗口内终态；与追加严格串行，失败保留旧文件。 */
    public CompletableFuture<Void> compact() {
        if (!persistent || writer == null) {
            return CompletableFuture.completedFuture(null);
        }
        if (writeUnavailable()) return rejectedUnavailable();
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
        return bounded(future, "压缩");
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
                Operation operation = PaidRtpJournalCodec.parse(line);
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
        byte[] bytes = (PaidRtpJournalCodec.encode(operation) + "\n").getBytes(StandardCharsets.UTF_8);
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.CREATE,
                StandardOpenOption.WRITE, StandardOpenOption.APPEND)) {
            if (channel.size() == 0) {
                writeFully(channel, (PaidRtpJournalCodec.HEADER + "\n").getBytes(StandardCharsets.UTF_8));
            }
            writeFully(channel, bytes);
            channel.force(true);
        }
    }
    /** 压缩实现必须由 writer 单线程或构造期 IO 线程调用；失败只告警并保留旧文件。 */
    private boolean compactBlocking() {
        if (!persistent || file == null) return true;
        long startedNanos = System.nanoTime();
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
                writeFully(channel, (PaidRtpJournalCodec.HEADER + "\n").getBytes(StandardCharsets.UTF_8));
                ByteBuffer buffer = ByteBuffer.allocate(64 * 1024);
                for (Operation operation : snapshot) {
                    byte[] line = (PaidRtpJournalCodec.encode(operation) + "\n").getBytes(StandardCharsets.UTF_8);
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
            recordCompactionSuccess(startedNanos);
            return true;
        } catch (Throwable failure) {
            recordCompactionFailure(failure);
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
    private boolean writeUnavailable() {
        return persistent && !available;
    }
    private IOException unavailableError() {
        return new IOException("收费 RTP 操作日志不可用（写入超时或初始化读取失败），已 fail-closed 暂停收费操作");
    }
    private CompletableFuture<Void> rejectedUnavailable() {
        return failed(unavailableError());
    }
    /** 对调用方 future 施加硬超时；超时立即 fail-closed，后续写入不再进入磁盘队列。 */
    private CompletableFuture<Void> bounded(CompletableFuture<Void> future, String operation) {
        if (!persistent || writer == null) return future;
        return future.orTimeout(writeTimeoutMillis, TimeUnit.MILLISECONDS)
                .whenComplete((ignored, error) -> {
                    if (error instanceof TimeoutException) onWriteTimeout(operation);
                });
    }
    private void onWriteTimeout(String operation) {
        long count = writeTimeouts.incrementAndGet();
        lastWriteTimeoutAt = System.currentTimeMillis();
        if (available) {
            available = false;
            logger.severe("收费 RTP 操作日志" + operation + "超时（硬上界 "
                    + writeTimeoutMillis + "ms），已立即 fail-closed 暂停收费传送与所有后续写入；"
                    + "请检查磁盘/文件系统并重启。超时次数=" + count);
        } else {
            logger.warning("收费 RTP 操作日志" + operation + "在已 fail-closed 状态下超时，次数=" + count);
        }
    }
    /** 已观测到的 WAL 操作超时次数，供管理命令与测试观测。 */
    public long writeTimeoutCount() { return writeTimeouts.get(); }
    /** 最近一次 WAL 操作超时时间（毫秒时间戳，0 表示无）。 */
    public long lastWriteTimeoutAt() { return lastWriteTimeoutAt; }
    private void recordCompactionFailure(Throwable failure) {
        compactionMonitor.recordFailure(failure, logger);
    }
    private void recordCompactionSuccess(long startedNanos) {
        compactionMonitor.recordSuccess(startedNanos);
    }
    /** 压缩健康快照：供管理命令与测试观测失败计数、最近失败时间与升级状态。 */
    public record CompactionHealth(int consecutiveFailures, int totalFailures, long lastFailureAt,
                                   long lastSuccessAt, long lastDurationMillis,
                                   String lastFailureMessage, boolean escalated) {}
    public CompactionHealth compactionHealth() { return compactionMonitor.health(); }
    /** 管理命令展示用的一行压缩健康状态。 */
    public String compactionStatusLine() {
        return compactionMonitor.statusLine() + "，写入超时=" + writeTimeoutCount()
                + "，最近写入超时时间=" + (lastWriteTimeoutAt > 0L ? lastWriteTimeoutAt : "无")
                + "，写入超时可接受上界=" + writeTimeoutMillis + "ms";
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
    private static String clean(String value) {
        return PaidRtpJournalCodec.clean(value);
    }
    private static CompletableFuture<Void> failed(Throwable error) {
        CompletableFuture<Void> future = new CompletableFuture<>();
        future.completeExceptionally(error);
        return future;
    }
    private static <T> CompletableFuture<T> failedFuture(Throwable error) {
        CompletableFuture<T> future = new CompletableFuture<>();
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
