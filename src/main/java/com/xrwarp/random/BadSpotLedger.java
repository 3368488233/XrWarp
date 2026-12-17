package com.xrwarp.random;

import org.bukkit.plugin.Plugin;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 坏点记忆：把“没有地面、全是水/岩浆、越界”的区块记下来，按 TTL 过期。
 * 记忆跨重启保留（落盘 TSV），避免每次开服都重新踩一遍同样的坑。
 * 只记物理地形失败，不记领地失败——领地是会变的，地形短期不会。
 */
public final class BadSpotLedger {

    private static final int MAX_ENTRIES = 20_000;

    private final Plugin plugin;
    private final Path file;
    private final Map<String, Long> entries = new ConcurrentHashMap<>();
    /** 未达到拉黑阈值的连续物理失败计数；只在内存中保留，重启归零，避免把偶发失败永久化。 */
    private final Map<String, FailureCounter> failureCounts = new ConcurrentHashMap<>();
    private final AtomicBoolean dirty = new AtomicBoolean(false);
    private final AtomicLong version = new AtomicLong();
    private final AtomicLong lastSave = new AtomicLong(System.currentTimeMillis());
    private final ExecutorService writer = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "XrWarp-Ledger-IO");
        thread.setDaemon(true);
        return thread;
    });
    private volatile long lastCleanupAt;

    public BadSpotLedger(Plugin plugin) {
        this.plugin = plugin;
        this.file = plugin.getDataFolder().toPath().resolve("badspots.tsv");
    }

    /**
     * 从磁盘读取上次留下的坏点；文件不存在按空表处理，不阻断启动。
     *
     * @return true 表示文件不存在或完整读完，可以安全覆盖；false 表示读失败，调用方不得写回空表
     */
    public boolean load() {
        // 重新载入前清掉旧表：文件被替换/缩短时不能把上一轮的内存记录带进来。
        entries.clear();
        failureCounts.clear();
        if (!Files.isRegularFile(file)) return true;
        long now = System.currentTimeMillis();
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank() || line.startsWith("#")) continue;
                String[] parts = line.split("\t");
                if (parts.length != 4) continue;
                try {
                    long expire = Long.parseLong(parts[3]);
                    if (expire <= now) continue;
                    if (entries.size() >= MAX_ENTRIES) break;
                    entries.put(key(parts[0], Integer.parseInt(parts[1]), Integer.parseInt(parts[2])), expire);
                } catch (NumberFormatException ignored) {
                    // 单行损坏只跳过该行
                }
            }
        } catch (IOException e) {
            plugin.getLogger().warning("坏点记忆读取失败：" + e.getMessage());
            return false;
        }
        plugin.getLogger().info("坏点记忆已载入 " + entries.size() + " 条");
        return true;
    }

    /** 该区块是否在有效期内被标记为坏点。 */
    public boolean isBad(String world, int blockX, int blockZ) {
        String key = key(world, blockX >> 4, blockZ >> 4);
        Long expire = entries.get(key);
        if (expire == null) return false;
        if (expire <= System.currentTimeMillis()) {
            // 只删除读到的那个旧值；并发 markBad 刚写入的新值不能被误删。
            if (entries.remove(key, expire)) dirty.set(true);
            return false;
        }
        return true;
    }

    /** 标记一个区块为坏点。ttlSeconds<=0 表示不记。 */
    public void markBad(String world, int blockX, int blockZ, long ttlSeconds) {
        if (ttlSeconds <= 0) return;
        if (entries.size() >= MAX_ENTRIES) {
            // 这里可能运行在区块线程：不在热路径同步遍历两万条，交给池管理器的定时清理。
            return;
        }
        version.incrementAndGet();
        entries.put(key(world, blockX >> 4, blockZ >> 4),
                System.currentTimeMillis() + ttlSeconds * 1000L);
        dirty.set(true);
    }

    /**
     * 记录一次物理地形失败：同一区块连续失败达到 threshold 次才拉黑，
     * 成功一次就清零。单列失败（小水坑/窄缝）不再直接封死整个区块。
     */
    public void recordFailure(String world, int blockX, int blockZ, long ttlSeconds, int threshold) {
        if (ttlSeconds <= 0) return;
        String chunkKey = key(world, blockX >> 4, blockZ >> 4);
        long now = System.currentTimeMillis();
        long expireAt = now + ttlSeconds * 1000L;
        int need = Math.max(1, threshold);
        int[] reached = {0};
        failureCounts.compute(chunkKey, (key, old) -> {
            int count = (old == null || old.expireAt() <= now) ? 1 : old.count() + 1;
            if (count >= need) {
                reached[0] = 1;
                return null;
            }
            return new FailureCounter(count, expireAt);
        });
        if (reached[0] == 1) markBad(world, blockX, blockZ, ttlSeconds);
    }

    /** 记录一次物理检查通过：清掉该区块的失败计数与拉黑标记，让地形修复后的区块重新可用。 */
    public void recordSuccess(String world, int blockX, int blockZ) {
        String chunkKey = key(world, blockX >> 4, blockZ >> 4);
        failureCounts.remove(chunkKey);
        if (entries.remove(chunkKey) != null) {
            version.incrementAndGet();
            dirty.set(true);
        }
    }

    /** 供测试/诊断查看某区块当前累计的未达阈值失败次数。 */
    public int pendingFailures(String world, int blockX, int blockZ) {
        String chunkKey = key(world, blockX >> 4, blockZ >> 4);
        FailureCounter counter = failureCounts.get(chunkKey);
        if (counter == null) return 0;
        if (counter.expireAt() <= System.currentTimeMillis()) {
            failureCounts.remove(chunkKey, counter);
            return 0;
        }
        return counter.count();
    }

    /** 清理过期项；由池管理器定时调用。 */
    public void cleanup() {
        lastCleanupAt = System.currentTimeMillis();
        long now = System.currentTimeMillis();
        boolean removed = false;
        // ConcurrentHashMap 的迭代器删除语义在各 JDK 实现间不完全一致，用 remove(key,value) 更稳。
        for (Map.Entry<String, Long> entry : entries.entrySet()) {
            if (entry.getValue() <= now) {
                if (entries.remove(entry.getKey(), entry.getValue())) removed = true;
            }
        }
        if (failureCounts.size() > MAX_ENTRIES) {
            failureCounts.entrySet().removeIf(entry -> entry.getValue().expireAt() <= now);
            if (failureCounts.size() > MAX_ENTRIES) failureCounts.clear();
        }
        if (removed) {
            version.incrementAndGet();
            dirty.set(true);
        }
    }

    /** 低频清理：池管理器每个补货周期调用，但真正遍历最多每 30 秒一次。 */
    public void cleanupIfDue(long intervalMs) {
        long now = System.currentTimeMillis();
        if (now - lastCleanupAt < Math.max(1000L, intervalMs)) return;
        cleanup();
    }

    public int size() {
        return entries.size();
    }

    /** 有变更且距上次落盘超过 intervalMs 时写盘。 */
    public void saveIfDirty(long intervalMs) {
        if (!dirty.get() || System.currentTimeMillis() - lastSave.get() < intervalMs) return;
        save();
    }

    /** 异步写盘：文件 I/O 在专用后台线程执行，调用方（命令/关服线程）立即返回。 */
    public void saveAsync() {
        try {
            writer.execute(this::save);
        } catch (RejectedExecutionException ignored) {
            // 已关闭：最后一次同步收尾由 closeAsync 提交前的任务完成。
        }
    }

    /** 关服收尾：提交最后一次落盘后关闭后台写线程，不等待、不阻塞主线程。 */
    public void closeAsync() {
        try {
            writer.execute(this::save);
        } catch (RejectedExecutionException ignored) {
            // 重复关闭。
        }
        writer.shutdown();
    }

    /** 账本从未成功载入时只关闭写线程，绝不把空表写回覆盖磁盘旧文件。 */
    public void shutdownWriterOnly() {
        writer.shutdown();
    }

    /** 原子写盘：先写临时文件再替换，避免关服瞬间写坏。 */
    public synchronized void save() {
        long snapshot = version.get();
        Path parent = file.getParent();
        try {
            if (parent != null) Files.createDirectories(parent);
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            try (BufferedWriter writer = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8)) {
                writer.write("# XrWarp 坏点记忆：世界\t区块X\t区块Z\t过期时间戳(ms)\n");
                for (Map.Entry<String, Long> entry : entries.entrySet()) {
                    String key = entry.getKey();
                    int last = key.lastIndexOf('|');
                    int prev = last > 0 ? key.lastIndexOf('|', last - 1) : -1;
                    if (prev < 0) continue;
                    writer.write(key.substring(0, prev) + "\t" + key.substring(prev + 1, last)
                            + "\t" + key.substring(last + 1) + "\t" + entry.getValue() + "\n");
                }
            }
            try {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException | UnsupportedOperationException e) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
            lastSave.set(System.currentTimeMillis());
            if (version.get() == snapshot) dirty.set(false);
        } catch (IOException e) {
            dirty.set(true);
            plugin.getLogger().warning("坏点记忆写盘失败：" + e.getMessage());
        }
    }

    private static String key(String world, int chunkX, int chunkZ) {
        return world + "|" + chunkX + "|" + chunkZ;
    }

    private record FailureCounter(int count, long expireAt) {
    }
}
