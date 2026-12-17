package com.xrwarp.random;

import java.util.Arrays;
import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.atomic.LongAdder;

/**
 * 随机搜索的轻量运行统计：只做计数和最近 512 次耗时分位数，不保存坐标、玩家名或异常栈。
 * 热路径使用 LongAdder，管理员查询时才做排序与快照，开销可以忽略。
 */
public final class SearchDiagnostics {

    /** 候选检查结果/搜索结束原因。 */
    public enum Reason {
        FOUND, TERRAIN, BIOME, CLAIM, BORDER, LEDGER, BACKPRESSURE, TIMEOUT, CANCELLED, NO_SAFE, OTHER
    }

    /** 一次搜索的最终结果。 */
    public enum SearchResult { SUCCESS, NO_SAFE, TIMEOUT, CANCELLED, ERROR }

    private static final int LATENCY_CAPACITY = 512;

    private final LongAdder started = new LongAdder();
    private final LongAdder succeeded = new LongAdder();
    private final LongAdder noSafe = new LongAdder();
    private final LongAdder timedOut = new LongAdder();
    private final LongAdder cancelled = new LongAdder();
    private final LongAdder errors = new LongAdder();
    private final LongAdder chunkLoads = new LongAdder();
    private final LongAdder columnsChecked = new LongAdder();
    private final LongAdder backpressureSkips = new LongAdder();
    private final EnumMap<Reason, LongAdder> candidateReasons = new EnumMap<>(Reason.class);
    private final long[] latencies = new long[LATENCY_CAPACITY];
    private int latencyCount;
    private int latencyNext;

    public SearchDiagnostics() {
        for (Reason reason : Reason.values()) candidateReasons.put(reason, new LongAdder());
    }

    public void searchStarted() {
        started.increment();
    }

    public void searchCompleted(SearchResult result, long elapsedNanos) {
        SearchResult effective = result == null ? SearchResult.ERROR : result;
        switch (effective) {
            case SUCCESS -> succeeded.increment();
            case NO_SAFE -> noSafe.increment();
            case TIMEOUT -> timedOut.increment();
            case CANCELLED -> cancelled.increment();
            default -> errors.increment();
        }
        long millis = Math.max(0L, elapsedNanos / 1_000_000L);
        synchronized (latencies) {
            latencies[latencyNext] = millis;
            latencyNext = (latencyNext + 1) % LATENCY_CAPACITY;
            if (latencyCount < LATENCY_CAPACITY) latencyCount++;
        }
    }

    public void candidate(Reason reason) {
        if (reason == null) reason = Reason.OTHER;
        candidateReasons.get(reason).increment();
    }

    public void columnsChecked(int count) {
        if (count > 0) columnsChecked.add(count);
    }

    public void chunkLoad() {
        chunkLoads.increment();
    }

    public void backpressureSkip() {
        backpressureSkips.increment();
    }

    /** 供管理命令读取的不可变快照。 */
    public Snapshot snapshot() {
        long[] samples;
        int count;
        synchronized (latencies) {
            count = latencyCount;
            samples = Arrays.copyOf(latencies, count);
        }
        Arrays.sort(samples);
        Map<Reason, Long> reasons = new EnumMap<>(Reason.class);
        for (Map.Entry<Reason, LongAdder> entry : candidateReasons.entrySet()) {
            reasons.put(entry.getKey(), entry.getValue().sum());
        }
        return new Snapshot(started.sum(), succeeded.sum(), noSafe.sum(), timedOut.sum(),
                cancelled.sum(), errors.sum(), chunkLoads.sum(), columnsChecked.sum(),
                backpressureSkips.sum(), count, percentile(samples, 0.50), percentile(samples, 0.95),
                reasons);
    }

    /** 最近样本的最近秩百分位；没有样本返回 0，不让空统计干扰展示。 */
    static long percentile(long[] sorted, double fraction) {
        if (sorted == null || sorted.length == 0) return 0L;
        double f = Math.max(0.0, Math.min(1.0, fraction));
        int rank = (int) Math.ceil(f * sorted.length);
        int index = Math.max(0, Math.min(sorted.length - 1, rank - 1));
        return sorted[index];
    }

    public record Snapshot(long started, long succeeded, long noSafe, long timedOut,
                           long cancelled, long errors, long chunkLoads, long columnsChecked,
                           long backpressureSkips, int latencySamples, long p50Millis,
                           long p95Millis, Map<Reason, Long> candidateReasons) {
        public long reason(Reason reason) {
            if (reason == null || candidateReasons == null) return 0L;
            return candidateReasons.getOrDefault(reason, 0L);
        }
    }
}
