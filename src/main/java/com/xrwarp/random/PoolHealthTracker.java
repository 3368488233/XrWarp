package com.xrwarp.random;

import com.xrwarp.config.XrConfig;
import org.bukkit.plugin.Plugin;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 点池需求与故障退避状态机（纯内存，按区域 id 记录）：
 * <ul>
 *   <li>demand-only 开启时，只有最近有取点/扫描需求的区域才继续补货，空服不再后台加载区块；</li>
 *   <li>系统类失败 OTHER 连续出现时指数退避，并限制退避上限，避免世界未加载/调度拒绝时空转；</li>
 *   <li>压力拒绝 PRESSURE、地形/群系/间距等正常筛选不计入故障退避。</li>
 * </ul>
 */
final class PoolHealthTracker {

    private final XrConfig config;
    private final Plugin plugin;
    private final Map<String, State> states = new ConcurrentHashMap<>();
    private final AtomicLong lastWarnAt = new AtomicLong();

    PoolHealthTracker(XrConfig config, Plugin plugin) {
        this.config = config;
        this.plugin = plugin;
    }

    void reset() {
        states.clear();
    }

    void noteDemand(SpotPool pool) {
        if (pool == null) return;
        state(pool).lastDemandAt.set(System.currentTimeMillis());
    }

    boolean shouldRefill(SpotPool pool) {
        if (pool == null) return false;
        long now = System.currentTimeMillis();
        State state = state(pool);
        XrConfig.PoolSettings settings = config.pool();
        // join 与 first-entry 池不参与 demand-only：首次进入的等待只有几秒，
        // 不能因为服务器空闲超过需求窗口/点库存 TTL 就失去预检库存而退回慢速实时搜索。
        // 故障退避仍对这些池生效，避免世界未加载时周期任务空转。
        String poolId = pool.spec().id();
        if (settings.demandOnly() && !"join".equalsIgnoreCase(poolId)
                && !poolId.toLowerCase(java.util.Locale.ROOT).startsWith("first-entry:")) {
            long last = state.lastDemandAt.get();
            long window = Math.max(1, settings.demandWindowSeconds()) * 1000L;
            if (last <= 0L || now - last > window) return false;
        }
        return now >= state.backoffUntil.get();
    }

    void recordSuccess(SpotPool pool) {
        if (pool == null) return;
        State state = state(pool);
        state.consecutiveOther.set(0);
        state.backoffUntil.set(0L);
    }

    void recordFailure(SpotPool pool, SpotPool.Reason reason) {
        if (pool == null || reason != SpotPool.Reason.OTHER) return;
        State state = state(pool);
        int failures = state.consecutiveOther.incrementAndGet();
        int baseSeconds = config.pool().failureBackoffSeconds();
        if (baseSeconds <= 0) return;
        long shift = Math.min(4, Math.max(0, failures - 1));
        long delayMs = Math.min((long) baseSeconds * 16L * 1000L,
                ((long) baseSeconds * 1000L) << shift);
        state.backoffUntil.set(System.currentTimeMillis() + delayMs);
        if (failures >= 3) {
            long now = System.currentTimeMillis();
            long last = lastWarnAt.get();
            if (now - last >= 30_000L && lastWarnAt.compareAndSet(last, now)) {
                plugin.getLogger().warning("预检点池区域 " + pool.spec().id()
                        + " 连续 " + failures + " 次系统失败，已退避 " + (delayMs / 1000L)
                        + " 秒（检查世界是否已加载/调度器是否拒绝任务）");
            }
        }
    }

    boolean isBackedOff(SpotPool pool) {
        return pool != null && System.currentTimeMillis() < state(pool).backoffUntil.get();
    }

    long backoffRemainingSeconds(SpotPool pool) {
        if (pool == null) return 0L;
        long remain = state(pool).backoffUntil.get() - System.currentTimeMillis();
        return remain <= 0 ? 0L : (remain + 999L) / 1000L;
    }

    long lastDemandAt(String regionId) {
        if (regionId == null) return 0L;
        State state = states.get(regionId);
        return state == null ? 0L : state.lastDemandAt.get();
    }

    private State state(SpotPool pool) {
        return states.computeIfAbsent(pool.spec().id(), key -> new State());
    }

    private static final class State {
        private final AtomicLong lastDemandAt = new AtomicLong();
        private final AtomicLong backoffUntil = new AtomicLong();
        private final java.util.concurrent.atomic.AtomicInteger consecutiveOther =
                new java.util.concurrent.atomic.AtomicInteger();
    }
}
