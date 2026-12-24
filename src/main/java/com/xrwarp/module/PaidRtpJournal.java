package com.xrwarp.module;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.logging.Logger;

/**
 * 收费 RTP 持久化经济操作日志（WAL）：状态单向推进且追加写 force(true)，所有磁盘 IO 在专用
 * 单线程执行；终态不可回退，内存终态上限 {@value #MAX_TERMINAL_RECORDS}，未决记录永不淘汰，
 * TSV 通过临时文件 + 原子替换压缩；自动终结前核验留痕、人工覆盖审计与曾退款持久标记均落盘。
 * 存储、状态机、健康观测与压缩调度拆分到同包独立类（保持公共 API 与行为不变）。
 */
public final class PaidRtpJournal implements AutoCloseable {
    public enum State {
        BEGIN, PAID, REFUNDING, SUCCESS, REFUNDED, FAILED;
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
                            VerificationEvidence verification, boolean everRefunded) {
        public Operation {
            verification = verification == null ? VerificationEvidence.EMPTY : verification;
        }

        /** 兼容 r18 调用方（无曾退款扩展列，默认未退款）。 */
        public Operation(String operationId, UUID playerUuid, String playerName,
                         double amount, double balanceBefore,
                         String world, double x, double y, double z,
                         State state, long updatedAt, String credential,
                         VerificationEvidence verification) {
            this(operationId, playerUuid, playerName, amount, balanceBefore,
                    world, x, y, z, state, updatedAt, credential, verification, false);
        }

        /** 兼容 r17 及之前调用方（无核验留痕与曾退款标记）。 */
        public Operation(String operationId, UUID playerUuid, String playerName,
                         double amount, double balanceBefore,
                         String world, double x, double y, double z,
                         State state, long updatedAt, String credential) {
            this(operationId, playerUuid, playerName, amount, balanceBefore,
                    world, x, y, z, state, updatedAt, credential, VerificationEvidence.EMPTY, false);
        }

        /** 兼容更早调用方（无外部经济凭据）。 */
        public Operation(String operationId, UUID playerUuid, String playerName,
                         double amount, double balanceBefore,
                         String world, double x, double y, double z,
                         State state, long updatedAt) {
            this(operationId, playerUuid, playerName, amount, balanceBefore,
                    world, x, y, z, state, updatedAt, "", VerificationEvidence.EMPTY, false);
        }
        public String verificationRaw() { return verification.rawValue(); }
        public String verificationProvider() { return verification.provider(); }
        public long verificationAt() { return verification.checkedAt(); }

        Operation withState(State next, long now) {
            return new Operation(operationId, playerUuid, playerName, amount, balanceBefore,
                    world, x, y, z, next, now, credential, verification,
                    everRefunded || next == State.REFUNDED);
        }

        Operation withStateAndCredential(State next, long now, String nextCredential) {
            return new Operation(operationId, playerUuid, playerName, amount, balanceBefore,
                    world, x, y, z, next, now, clean(nextCredential), verification,
                    everRefunded || next == State.REFUNDED);
        }

        Operation withOverride(State next, long now, String nextCredential) {
            return new Operation(operationId, playerUuid, playerName, amount, balanceBefore,
                    world, x, y, z, next, now, clean(nextCredential), verification,
                    everRefunded || state == State.REFUNDED || next == State.REFUNDED);
        }

        Operation withVerificationEvidence(VerificationEvidence evidence) {
            return new Operation(operationId, playerUuid, playerName, amount, balanceBefore,
                    world, x, y, z, state, updatedAt, credential,
                    evidence == null ? VerificationEvidence.EMPTY : evidence, everRefunded);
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
    /** 连续压缩失败达到该阈值时升级为 SEVERE 告警，并在管理命令状态中暴露。 */
    public static final int COMPACTION_SEVERE_FAILURE_THRESHOLD = 3;
    /** 压缩期间未决状态追加落盘回归验证上界（注入 150ms 延迟；生产上界公式见 VERIFICATION.md）。 */
    public static final long COMPACTION_APPEND_TEST_BOUND_MILLIS = 3000L;
    /** 单次 WAL 追加/压缩/刷盘的默认调用方硬超时上界；生产值由配置 write-timeout-seconds 注入。 */
    public static final long DEFAULT_WRITE_TIMEOUT_MILLIS = 5000L;
    private final Path file;
    private final Logger logger;
    private final ScheduledExecutorService writer;
    private final Map<String, Operation> records = new LinkedHashMap<>();
    private final boolean persistent;
    private final PaidRtpJournalTerminalIndex terminalIndex;
    private final PaidRtpJournalHealth health;
    private final PaidRtpJournalCompactionScheduler compactor;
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
                MAX_TERMINAL_RECORDS, MAINTENANCE_INTERVAL_MILLIS,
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
        this.terminalIndex = new PaidRtpJournalTerminalIndex(maxTerminalRecords,
                terminalRetentionMillis);
        this.health = new PaidRtpJournalHealth(writeTimeoutMillis, this.logger);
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
            this.compactor = new PaidRtpJournalCompactionScheduler(true, scheduled,
                    Math.max(1, compactEveryTerminalWrites), maintenanceIntervalMillis,
                    retryBaseMillis, MAX_RETRY_BACKOFF_MILLIS, new PaidRtpJournalCompactionScheduler.Hooks() {
                        @Override public boolean needsCompaction() { return PaidRtpJournal.this.needsCompaction(); }
                        @Override public boolean compactBlocking() { return PaidRtpJournal.this.compactBlocking(); }
                        @Override public void recordCompactionFailure(Throwable failure) {
                            health.recordCompactionFailure(failure);
                        }
                    });
            this.compactor.start();
        } else {
            this.writer = null;
            this.compactor = null;
        }
    }

    /** 只允许在启动 IO 线程调用：同步加载 WAL 并启动专用写线程。 */
    public static PaidRtpJournal openOnIo(Path file, Logger logger) {
        return new PaidRtpJournal(file, logger);
    }

    /** 启动 IO 线程入口：使用配置解析后的写超时硬上界（毫秒）同步加载 WAL。 */
    public static PaidRtpJournal openOnIo(Path file, Logger logger, long writeTimeoutMillis) {
        return new PaidRtpJournal(file, logger, MAX_TERMINAL_RECORDS, TERMINAL_RETENTION_MILLIS,
                MAX_TERMINAL_RECORDS, MAINTENANCE_INTERVAL_MILLIS, DEFAULT_RETRY_BASE_MILLIS,
                writeTimeoutMillis);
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
    public boolean available() { return health.available(); }
    public Path path() { return file; }

    /** 当前内存中保留的记录数（未决 + 窗口内终态），供诊断与有界性测试。 */
    public int retainedRecordCount() {
        synchronized (records) { return records.size(); }
    }

    /** 当前内存中保留的终态记录数，不会超过 {@link #MAX_TERMINAL_RECORDS}。 */
    public int retainedTerminalCount() {
        synchronized (records) { return terminalIndex.count(); }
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
                operation.verification() == null ? VerificationEvidence.EMPTY : operation.verification(),
                operation.everRefunded());
        synchronized (records) {
            if (records.containsKey(normalized.operationId())) {
                return CompletableFuture.completedFuture(null);
            }
            records.put(normalized.operationId(), normalized);
            return enqueueAppend(normalized, false);
        }
    }
    public CompletableFuture<Void> markPaid(String operationId) { return transition(operationId, State.PAID); }
    /** 扣费成功后记录经济提供者返回的交易凭据（交易号或回执摘要）。 */
    public CompletableFuture<Void> markPaid(String operationId, String credential) {
        return transition(operationId, State.PAID, credential);
    }
    public CompletableFuture<Void> markSuccess(String operationId) { return transition(operationId, State.SUCCESS); }
    public CompletableFuture<Void> markRefunded(String operationId) { return transition(operationId, State.REFUNDED); }
    /** 退款完成后记录退款凭据；恢复时凭据优先于余额比对。 */
    public CompletableFuture<Void> markRefunded(String operationId, String credential) {
        return transition(operationId, State.REFUNDED, credential);
    }
    /** 退款前先写入 REFUNDING 意图，避免崩溃后重复退款。 */
    public CompletableFuture<Void> markRefunding(String operationId, String refundToken) {
        return transition(operationId, State.REFUNDING, refundToken);
    }
    public CompletableFuture<Void> markFailed(String operationId) { return transition(operationId, State.FAILED); }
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
            if (current == null) return failed(new IllegalStateException("未知收费 RTP 操作：" + operationId));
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

    /** 自动终结前持久化核验留痕（原始返回值/调用时间/提供者）；留痕刷盘后才允许终结。 */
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
            if (current == null) return failed(new IllegalStateException("未知收费 RTP 操作：" + operationId));
            if (current.state().terminal()) {
                return failed(new IllegalStateException("记录已是终态，无法追加核验凭据：" + current.state()));
            }
            if (current.verification().equals(evidence)) return CompletableFuture.completedFuture(null);
            Operation updated = current.withVerificationEvidence(evidence);
            records.put(operationId, updated);
            return enqueueAppend(updated, false);
        }
    }

    /**
     * 受控覆盖终态并写审计（操作者/时间/原状态/新状态/说明）；只修改记录与审计，
     * 不调用任何经济 API、不执行扣费或退款。曾进入 REFUNDED 的记录永远禁止再次覆盖为 REFUNDED。
     */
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
            if (PaidRtpJournalStateMachine.duplicateRefund(current, target)) {
                long now = System.currentTimeMillis();
                String reason = "记录曾进入 REFUNDED，不得再次退款/再次标记 REFUNDED";
                logger.warning("收费 RTP 记录人工覆盖拒绝审计：操作者=" + cleanOperator
                        + " 时间=" + now + " 操作=" + operationId
                        + " 原状态=" + oldState + " 目标状态=" + target
                        + " 说明=" + cleanNote + " 原因=" + reason);
                return failedFuture(new IllegalStateException(reason));
            }
            long now = System.currentTimeMillis();
            String auditCredential = "override:" + cleanOperator + ":" + now + ":"
                    + oldState + "->" + target + ":" + cleanNote;
            Operation updated = current.withOverride(target, now, auditCredential);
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
            if (current == null) return failed(new IllegalStateException("未知收费 RTP 操作：" + operationId));
            if (current.state() == next && (credential == null || credential.isBlank()
                    || clean(credential).equals(current.credential()))) {
                return CompletableFuture.completedFuture(null);
            }
            if (current.state().terminal() || (current.state() != next
                    && !PaidRtpJournalStateMachine.allowed(current.state(), next))) {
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
    private void addTerminalLocked(String operationId) {
        terminalIndex.add(operationId);
    }
    private void pruneMemoryLocked() {
        terminalIndex.prune(records, System.currentTimeMillis());
    }
    private boolean needsCompaction() {
        synchronized (records) {
            return terminalIndex.needsCompaction(records, System.currentTimeMillis());
        }
    }

    private CompletableFuture<Void> enqueueAppend(Operation operation, boolean terminalWrite) {
        if (!persistent || writer == null) return CompletableFuture.completedFuture(null);
        if (writeUnavailable()) return rejectedUnavailable();
        CompletableFuture<Void> future = new CompletableFuture<>();
        try {
            writer.execute(() -> {
                try {
                    PaidRtpJournalStorage.append(file, operation);
                    if (!future.complete(null)) return;
                    if (terminalWrite && compactor != null) compactor.onTerminalAppendCommitted();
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
        if (!persistent || writer == null) return CompletableFuture.completedFuture(null);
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
        if (!persistent || writer == null) return CompletableFuture.completedFuture(null);
        if (writeUnavailable()) return rejectedUnavailable();
        CompletableFuture<Void> future = new CompletableFuture<>();
        try {
            writer.execute(() -> {
                if (compactor != null && compactor.compactNow()) {
                    future.complete(null);
                } else {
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
        synchronized (records) { return records.get(operationId); }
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

    /**
     * 管理员在磁盘恢复后人工解除 fail-closed（仅限持久化 WAL）：
     * 置 available=true 并写审计日志；不清空、不丢改任何未决记录，不提供自动重试。
     */
    public boolean resumeAfterFailure(String operator) {
        if (!persistent) return false;
        int pendingCount;
        synchronized (records) { pendingCount = pending().size(); }
        return health.resume(operator, pendingCount);
    }

    private void load() {
        synchronized (records) {
            records.clear();
            terminalIndex.clear();
        }
        List<Operation> loaded;
        try {
            loaded = PaidRtpJournalStorage.read(file, logger);
        } catch (IOException e) {
            health.markLoadFailed();
            logger.severe("收费 RTP 操作日志读取失败，收费传送将拒绝启动：" + e.getMessage());
            return;
        }
        for (Operation operation : loaded) {
            synchronized (records) {
                Operation previous = records.put(operation.operationId(), operation);
                if (previous != null && previous.state().terminal()) {
                    terminalIndex.remove(operation.operationId());
                }
                if (operation.state().terminal()) {
                    terminalIndex.add(operation.operationId());
                }
            }
        }
        boolean compactNeeded = false;
        synchronized (records) {
            long now = System.currentTimeMillis();
            compactNeeded = terminalIndex.needsCompaction(records, now);
            terminalIndex.prune(records, now);
        }
        if (compactNeeded && !compactBlocking()) {
            logger.warning("收费 RTP 操作日志启动压缩未完成，保留原文件并继续运行");
        }
    }

    /** 压缩实现必须由 writer 单线程或构造期 IO 线程调用；失败只告警并保留旧文件。 */
    private boolean compactBlocking() {
        if (!persistent || file == null) return true;
        long startedNanos = System.nanoTime();
        try {
            List<Operation> snapshot;
            synchronized (records) {
                pruneMemoryLocked();
                snapshot = new ArrayList<>(records.values());
            }
            PaidRtpJournalStorage.compact(file, snapshot, compactionHook, logger);
            health.recordCompactionSuccess(startedNanos);
            return true;
        } catch (Throwable failure) {
            health.recordCompactionFailure(failure);
            return false;
        }
    }

    private boolean writeUnavailable() {
        return health.writeUnavailable(persistent);
    }

    private IOException unavailableError() {
        return new IOException("收费 RTP 操作日志不可用（写入超时或初始化读取失败），已 fail-closed "
                + "暂停收费操作；请检查磁盘后执行 /xrwarpadmin journal resume");
    }

    private CompletableFuture<Void> rejectedUnavailable() {
        return failed(unavailableError());
    }

    /** 对调用方 future 施加硬超时；超时立即 fail-closed，后续写入不再进入磁盘队列。 */
    private CompletableFuture<Void> bounded(CompletableFuture<Void> future, String operation) {
        if (!persistent || writer == null) return future;
        return future.orTimeout(health.writeTimeoutMillis(), TimeUnit.MILLISECONDS)
                .whenComplete((ignored, error) -> {
                    if (error instanceof TimeoutException) health.onWriteTimeout(operation);
                });
    }

    /** 已观测到的 WAL 操作超时次数，供管理命令与测试观测。 */
    public long writeTimeoutCount() { return health.writeTimeoutCount(); }
    /** 最近一次 WAL 操作超时时间（毫秒时间戳，0 表示无）。 */
    public long lastWriteTimeoutAt() { return health.lastWriteTimeoutAt(); }

    /** 压缩健康快照：供管理命令与测试观测失败计数、最近失败时间与升级状态。 */
    public record CompactionHealth(int consecutiveFailures, int totalFailures, long lastFailureAt,
                                   long lastSuccessAt, long lastDurationMillis,
                                   String lastFailureMessage, boolean escalated) {}

    public CompactionHealth compactionHealth() { return health.compactionHealth(); }

    /** 管理命令展示用的一行压缩/超时/人工恢复健康状态。 */
    public String compactionStatusLine() { return health.compactionStatusLine(); }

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
    }
}
