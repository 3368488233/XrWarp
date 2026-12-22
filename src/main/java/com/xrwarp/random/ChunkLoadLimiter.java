package com.xrwarp.random;

import com.xrwarp.config.XrConfig;
import org.bukkit.Bukkit;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * 全服区块加载许可：实时搜索与预检点池共享同一个在途上限。
 *
 * <p>Paper 的 TPS/平均 tick 耗时能反映服务端压力；压力偏高时主动收窄新加载并发，
 * 已发出的加载不受影响。Folia 没有全局 TPS 也会走默认正常档，不影响区域线程语义。
 * 采样最多每 500ms 一次，热路径只做一次原子 CAS。</p>
 */
public final class ChunkLoadLimiter {

    private static final long PRESSURE_CACHE_NANOS = 500_000_000L;

    private final XrConfig config;
    private final AtomicInteger inFlight = new AtomicInteger();
    private volatile long pressureSampledAt;
    private volatile int pressureLevel;
    private volatile int pressureLimit;

    public ChunkLoadLimiter(XrConfig config) {
        this.config = config;
        this.pressureLimit = Math.max(1, config.search().maxGlobalChunkLoads());
    }

    /** 非阻塞获取一个全局加载许可；达到当前压力档上限时立即返回 false。 */
    public boolean tryAcquire() {
        int limit = currentLimit();
        while (true) {
            int current = inFlight.get();
            if (current >= limit) return false;
            if (inFlight.compareAndSet(current, current + 1)) return true;
        }
    }

    /**
     * 最多等待 timeoutMillis 获取许可。只允许专用搜索线程使用；点池异步调度线程
     * 必须调用无等待的 {@link #tryAcquire()}，不能占用 Paper/Folia 的公共异步线程。
     */
    public boolean tryAcquire(long timeoutMillis) {
        long deadline = System.nanoTime() + Math.max(0L, timeoutMillis) * 1_000_000L;
        while (true) {
            if (tryAcquire()) return true;
            if (System.nanoTime() >= deadline) return false;
            try {
                java.util.concurrent.locks.LockSupport.parkNanos(2_000_000L);
            } catch (RuntimeException | LinkageError suppressedError) {
                com.xrwarp.util.CatchLog.suppressed("ChunkLoadLimiter", "可选兼容或清理路径", suppressedError);
                return false;
            }
            if (Thread.currentThread().isInterrupted()) return false;
        }
    }

    public void release() {
        inFlight.updateAndGet(value -> value > 0 ? value - 1 : 0);
    }

    /** 配置重载后清空压力采样缓存，让新阈值尽快生效。 */
    public void invalidatePressure() {
        pressureSampledAt = 0L;
    }

    public int limit() {
        return currentLimit();
    }

    public int inFlight() {
        return inFlight.get();
    }

    public int pressureLevel() {
        refreshPressure();
        return pressureLevel;
    }

    /** 中文压力档位，用于 status/doctor/rtpstats。 */
    public String pressureLabel() {
        return switch (pressureLevel()) {
            case 2 -> "严重";
            case 1 -> "偏高";
            default -> "正常";
        };
    }

    private int currentLimit() {
        refreshPressure();
        return pressureLimit;
    }

    private void refreshPressure() {
        long now = System.nanoTime();
        long last = pressureSampledAt;
        if (last != 0L && now - last < PRESSURE_CACHE_NANOS) return;
        synchronized (this) {
            now = System.nanoTime();
            last = pressureSampledAt;
            if (last != 0L && now - last < PRESSURE_CACHE_NANOS) return;
            XrConfig.SearchSettings s = config.search();
            int base = Math.max(1, s.maxGlobalChunkLoads());
            int level = 0;
            // Folia 没有全局 TPS/MSPT，且从异步线程读取会触发 region 线程亲和异常；直接走正常档。
            if (!isFoliaRuntime()) {
                try {
                    double[] tps = Bukkit.getTPS();
                    double tps1m = tps != null && tps.length > 0 && Double.isFinite(tps[0]) ? tps[0] : 20.0;
                    double mspt = Bukkit.getServer() == null ? 0.0 : Bukkit.getServer().getAverageTickTime();
                    if (!Double.isFinite(mspt) || mspt < 0) mspt = 0.0;
                    double lowTps = s.pressureLowTps();
                    double highMspt = s.pressureHighMspt();
                    if (tps1m < Math.max(1.0, lowTps - 2.0) || mspt > highMspt * 1.25) {
                        level = 2;
                    } else if (tps1m < lowTps || mspt > highMspt) {
                        level = 1;
                    }
                } catch (RuntimeException | LinkageError suppressedError) {
                    com.xrwarp.util.CatchLog.suppressed("ChunkLoadLimiter", "可选兼容或清理路径", suppressedError);
                    // 测试环境或非 Paper 服务端没有 TPS/MSPT 接口时按正常档处理。
                    level = 0;
                }
            }
            pressureLevel = level;
            pressureLimit = switch (level) {
                case 2 -> Math.max(1, base / 4);
                case 1 -> Math.max(1, base / 2);
                default -> base;
            };
            pressureSampledAt = now;
        }
    }

    /** 判断当前是否为 Folia 运行时；静态类缺失与服务器名判断任一命中即可。 */
    private static boolean isFoliaRuntime() {
        try {
            Class.forName("io.papermc.paper.threadedregions.RegionizedServer", false,
                    ChunkLoadLimiter.class.getClassLoader());
            return true;
        } catch (ClassNotFoundException | LinkageError ignored) {
            // 非 Folia 继续用服务器名兜底。
        }
        try {
            String name = Bukkit.getServer() == null ? "" : Bukkit.getServer().getName();
            return name != null && name.toLowerCase(java.util.Locale.ROOT).contains("folia");
        } catch (RuntimeException | LinkageError ignored) {
            return false;
        }
    }
}
