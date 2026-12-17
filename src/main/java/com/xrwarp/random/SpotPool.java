package com.xrwarp.random;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 单个区域的预检点池：后台补货，玩家取用时直接出队。
 * 所有方法线程安全；出队与入队都不加全局锁。
 *
 * <p>点池只接受未占用的点：生成阶段已经把 claim/WG 区域过滤掉，
 * 取用时只做一次“领地可能已变化”的最终确认。</p>
 */
public final class SpotPool {

    private final RegionSpec spec;
    private final PoolHost manager;
    private final int maxQueued;
    private final Deque<PoolSpot> spots = new ArrayDeque<>();
    private final ConcurrentLinkedQueue<Waiter> waiters = new ConcurrentLinkedQueue<>();
    private final Set<Long> reservedChunks = ConcurrentHashMap.newKeySet();
    private final AtomicInteger inFlight = new AtomicInteger();
    private final AtomicLong accepted = new AtomicLong();
    private final AtomicLong rejectedTerrain = new AtomicLong();
    private final AtomicLong rejectedBiome = new AtomicLong();
    private final AtomicLong rejectedSpacing = new AtomicLong();
    private final AtomicLong rejectedDuplicate = new AtomicLong();
    private final AtomicLong taken = new AtomicLong();
    private final AtomicLong expired = new AtomicLong();
    private final AtomicLong waitTimeouts = new AtomicLong();
    private final AtomicLong rejectedQueue = new AtomicLong();
    private final AtomicLong rejectedPressure = new AtomicLong();
    private volatile boolean closed;

    public SpotPool(RegionSpec spec, PoolHost manager) {
        this.spec = spec;
        this.manager = manager;
        this.maxQueued = Math.max(4, spec.targetSize() * 3);
    }

    public RegionSpec spec() {
        return spec;
    }

    public int queued() {
        synchronized (spots) {
            return spots.size();
        }
    }

    public int inFlight() {
        return inFlight.get();
    }

    boolean isClosed() {
        return closed;
    }

    /**
     * 由扫描命令/tick 直接提交候选点前调用，保证在途计数与补货路径一致。
     * 达到 max-in-flight 时返回 false，绝不允许管理命令把在途任务无限灌进异步队列。
     */
    boolean beginAttempt() {
        int current;
        do {
            current = inFlight.get();
            if (current >= spec.maxInFlight()) return false;
        } while (!inFlight.compareAndSet(current, current + 1));
        return true;
    }

    /**
     * 补货：队列 + 在途不足目标值时，按批提交候选点。
     * 只会在同一把 SpotPool 锁内调用 tick，避免多个线程同时扩容。
     */
    public synchronized void tick(int ttlSeconds) {
        int queued = queued();
        int target = spec.targetSize();
        if (queued >= target) {
            pruneExpired(ttlSeconds);
            return;
        }
        int capacity = Math.min(target - queued - inFlight.get(),
                spec.maxInFlight() - inFlight.get());
        if (capacity <= 0) {
            pruneExpired(ttlSeconds);
            return;
        }
        int batch = Math.min(spec.batchSize(), capacity);
        for (int i = 0; i < batch; i++) {
            if (!beginAttempt()) break;
            manager.generate(this);
        }
        pruneExpired(ttlSeconds);
    }

    /** 取一个可用落点；没有则返回 null，不阻塞。 */
    public PoolSpot poll() {
        return poll(true);
    }

    /** @param countTaken false 用于 acquire 的二次检查，避免 future 已被其他点完成时重复计数。 */
    private PoolSpot poll(boolean countTaken) {
        if (closed) return null;
        synchronized (spots) {
            int examined = spots.size();
            while (examined-- > 0 && !spots.isEmpty()) {
                PoolSpot spot = spots.pollFirst();
                if (!spot.fresh(manager.spotTtlMillis())) {
                    expired.incrementAndGet();
                    continue;
                }
                if (countTaken) taken.incrementAndGet();
                return spot;
            }
        }
        return null;
    }

    /** 异步等待一个落点；超时返回 null。 */
    public CompletableFuture<PoolSpot> acquire(long timeoutMs) {
        if (closed) return CompletableFuture.completedFuture(null);
        PoolSpot ready = poll();
        if (ready != null) return CompletableFuture.completedFuture(ready);
        CompletableFuture<PoolSpot> future = new CompletableFuture<>();
        Waiter waiter = new Waiter(future);
        // 先入队再启动超时：timeout=1ms 时定时器可能立刻完成 future，
        // 若先启动超时后入队，等待者会永久留在队列里直到下一次 offer/关闭。
        waiters.add(waiter);
        if (closed) {
            if (waiters.remove(waiter)) future.complete(null);
            return future;
        }
        // 用 JDK 定时器而不是 Bukkit 任务：调度器在关服/重载时拒绝任务也不会留下永远不完成的 future。
        future.orTimeout(Math.max(1L, timeoutMs), java.util.concurrent.TimeUnit.MILLISECONDS);
        future.whenComplete((value, error) -> {
            if (waiters.remove(waiter) && error != null) waitTimeouts.incrementAndGet();
        });
        // 入队与检查之间可能刚好有点进池；补一次 poll，避免白等整个超时。
        PoolSpot recheck = poll(false);
        if (recheck != null) {
            if (waiters.remove(waiter) && future.complete(recheck)) {
                taken.incrementAndGet();
            } else {
                offer(recheck);
            }
        }
        return future.exceptionally(error -> null);
    }

    /** 生成成功：优先给等待者，否则入队；返回 false 表示关闭或队列已满。 */
    boolean offer(PoolSpot spot) {
        if (spot == null || closed) return false;
        int rounds = waiters.size();
        for (int i = 0; i < rounds; i++) {
            Waiter waiter = waiters.poll();
            if (waiter == null) break;
            if (waiter.future().isDone()) continue;
            if (waiter.future().complete(spot)) {
                taken.incrementAndGet();
                accepted.incrementAndGet();
                return true;
            }
        }
        synchronized (spots) {
            if (closed) return false;
            if (spots.size() >= maxQueued) {
                rejectedQueue.incrementAndGet();
                return false;
            }
            spots.addLast(spot);
        }
        accepted.incrementAndGet();
        return true;
    }

    /** 生成失败计数，不写日志，避免刷屏。 */
    void fail(Reason reason) {
        switch (reason) {
            case TERRAIN -> rejectedTerrain.incrementAndGet();
            case BIOME -> rejectedBiome.incrementAndGet();
            case SPACING -> rejectedSpacing.incrementAndGet();
            case DUPLICATE -> rejectedDuplicate.incrementAndGet();
            case PRESSURE -> rejectedPressure.incrementAndGet();
            default -> {
            }
        }
    }

    void finishAttempt() {
        // 调度器拒绝/异常路径可能重复回调；计数不允许为负，避免容量判断失真。
        inFlight.updateAndGet(value -> value > 0 ? value - 1 : 0);
    }

    /** 关闭时唤醒所有等待者，避免 future 永远不完成。 */
    void shutdown() {
        closed = true;
        Waiter waiter;
        while ((waiter = waiters.poll()) != null) {
            waiter.future().complete(null);
        }
        synchronized (spots) {
            spots.clear();
        }
    }

    boolean reserve(long chunkKey) {
        return reservedChunks.add(chunkKey);
    }

    void release(long chunkKey) {
        reservedChunks.remove(chunkKey);
    }

    /**
     * 丢弃队列中与刚发出的落点太近的候选点，保证“连续落点最小间距”在交付时也成立，
     * 而不是只在后台预检时检查一次。
     */
    void removeNear(double x, double z, int minBlocks) {
        if (minBlocks <= 0) return;
        double min2 = (double) minBlocks * minBlocks;
        int removed = 0;
        synchronized (spots) {
            java.util.Iterator<PoolSpot> it = spots.iterator();
            while (it.hasNext()) {
                PoolSpot spot = it.next();
                double dx = spot.x() - x;
                double dz = spot.z() - z;
                if (dx * dx + dz * dz < min2) {
                    it.remove();
                    removed++;
                }
            }
        }
        if (removed > 0) rejectedSpacing.addAndGet(removed);
    }

    private void pruneExpired(int ttlSeconds) {
        long ttl = ttlSeconds * 1000L;
        long now = System.currentTimeMillis();
        int removed = 0;
        synchronized (spots) {
            java.util.Iterator<PoolSpot> it = spots.iterator();
            while (it.hasNext()) {
                PoolSpot spot = it.next();
                if (now - spot.bornAt() > ttl) {
                    it.remove();
                    removed++;
                }
            }
        }
        if (removed > 0) expired.addAndGet(removed);
    }

    public String statLine() {
        return "区域 " + spec.id() + "（" + spec.world() + " / " + spec.shape() + "-" + spec.spread() + "）"
                + " 队列=" + queued() + "（目标 " + spec.targetSize() + "，上限 " + maxQueued + "）"
                + " 在途=" + inFlight()
                + " 已取=" + taken.get()
                + " 入库=" + accepted.get()
                + " 地形失败=" + rejectedTerrain.get()
                + " 群系失败=" + rejectedBiome.get()
                + " 间距失败=" + rejectedSpacing.get()
                + " 重复=" + rejectedDuplicate.get()
                + " 背压=" + rejectedPressure.get()
                + " 过期=" + expired.get()
                + " 队列丢弃=" + rejectedQueue.get()
                + " 等待超时=" + waitTimeouts.get();
    }

    /** 等待者。 */
    private record Waiter(CompletableFuture<PoolSpot> future) {
    }

    /** 失败原因：只用于计数，不携带异常栈。 */
    public enum Reason { TERRAIN, BIOME, SPACING, DUPLICATE, PRESSURE, OTHER }
}
