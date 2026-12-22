package com.xrwarp.animation;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * 动画中断恢复表：纯文件实现，不依赖 Bukkit，方便单测。
 *
 * <p>动画会临时改游戏模式、飞行、物理和无敌，这些状态会被服务端写进 playerdata。
 * 如果服务端在动画中途被强杀（kill -9、断电、OOM），玩家下次上线就可能是旁观者
 * 或者悬在半空。这里在动画开始前把“谁、什么模式、从哪出发”落盘，动画正常结算后删掉；
 * 下次上线若还看到记录，说明上次是异常中断，由恢复逻辑负责还原。</p>
 *
 * <p>文件很小（每个在途动画一行），每次变更都原子重写：先写临时文件再整体替换，
 * 避免写到一半被强杀留下半行。</p>
 */
public final class AnimationRecoveryStore {

    /** 一行记录：玩家、原游戏模式、出发点、时间戳。 */
    public record Entry(UUID player, String gameMode, String world,
                        double x, double y, double z, float yaw, float pitch, long updatedAt) {
    }

    private static final String HEADER =
            "# XrWarp 动画中断恢复：uuid\t游戏模式\t世界\tX\tY\tZ\tYaw\tPitch\t时间戳(ms)";
    private static final int FIELD_COUNT = 9;

    private final Path file;
    private final Map<UUID, Entry> entries = new LinkedHashMap<>();
    private volatile boolean available = true;

    public AnimationRecoveryStore(Path file) {
        this.file = file;
    }

    public boolean available() {
        return available;
    }

    void markUnavailable() {
        available = false;
    }

    /**
     * 读取历史记录。文件不存在按空表处理。
     *
     * @return false 表示读盘失败，调用方应放弃本次中断保护而不是带着半张表继续
     */
    public synchronized boolean load() {
        entries.clear();
        if (file == null || !Files.isRegularFile(file)) return true;
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank() || line.startsWith("#")) continue;
                Entry entry = parse(line);
                if (entry != null) entries.put(entry.player(), entry);
            }
            return true;
        } catch (IOException e) {
            entries.clear();
            available = false;
            return false;
        }
    }

    /** 登记一条记录并立即落盘；写失败返回 false，调用方应放弃动画改用直传。 */
    public synchronized boolean put(Entry entry) {
        if (entry == null || entry.player() == null) return false;
        Entry previous = entries.put(entry.player(), entry);
        if (!flush()) {
            // 落盘失败就回滚内存，避免“内存里以为记下了、重启后却什么都没有”。
            if (previous == null) {
                entries.remove(entry.player());
            } else {
                entries.put(entry.player(), previous);
            }
            return false;
        }
        return true;
    }

    /** 动画正常结束后删除记录；没有记录也算成功。 */
    public synchronized void remove(UUID player) {
        if (player == null) return;
        if (entries.remove(player) != null) flush();
    }

    /** 仅在内存登记/替换记录，不触碰磁盘；调用方负责在专用 IO 线程调用 {@link #flush()}。 */
    public synchronized Entry stagePut(Entry entry) {
        if (entry == null || entry.player() == null) return null;
        return entries.put(entry.player(), entry);
    }

    /** 仅从内存移除记录并返回旧值，不触碰磁盘。 */
    public synchronized Entry stageRemove(UUID player) {
        if (player == null) return null;
        return entries.remove(player);
    }

    /** 回滚某个 UUID 的内存记录到先前值（磁盘写失败时使用）。 */
    public synchronized void rollback(UUID player, Entry previous) {
        if (player == null) return;
        if (previous == null) entries.remove(player);
        else entries.put(player, previous);
    }

    /** 将当前内存快照原子写入磁盘；只允许在专用 IO 线程调用。 */
    public synchronized boolean flushSnapshot() {
        return flush();
    }

    public synchronized Optional<Entry> get(UUID player) {
        if (player == null) return Optional.empty();
        return Optional.ofNullable(entries.get(player));
    }

    public synchronized int size() {
        return entries.size();
    }

    private boolean flush() {
        try {
            Path parent = file.getParent();
            if (parent != null) Files.createDirectories(parent);
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            try (BufferedWriter writer = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8)) {
                writer.write(HEADER);
                writer.newLine();
                for (Entry entry : entries.values()) {
                    writer.write(entry.player().toString());
                    writer.write('\t');
                    writer.write(entry.gameMode());
                    writer.write('\t');
                    writer.write(entry.world());
                    writer.write('\t');
                    writer.write(Double.toString(entry.x()));
                    writer.write('\t');
                    writer.write(Double.toString(entry.y()));
                    writer.write('\t');
                    writer.write(Double.toString(entry.z()));
                    writer.write('\t');
                    writer.write(Float.toString(entry.yaw()));
                    writer.write('\t');
                    writer.write(Float.toString(entry.pitch()));
                    writer.write('\t');
                    writer.write(Long.toString(entry.updatedAt()));
                    writer.newLine();
                }
            }
            try {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException | UnsupportedOperationException e) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private static Entry parse(String line) {
        String[] parts = line.split("\t", -1);
        if (parts.length != FIELD_COUNT) return null;
        try {
            UUID player = UUID.fromString(parts[0].trim());
            String mode = parts[1].trim();
            String world = parts[2].trim();
            double x = Double.parseDouble(parts[3]);
            double y = Double.parseDouble(parts[4]);
            double z = Double.parseDouble(parts[5]);
            float yaw = Float.parseFloat(parts[6]);
            float pitch = Float.parseFloat(parts[7]);
            long updatedAt = Long.parseLong(parts[8]);
            // 手改/损坏文件里的 NaN、Infinity、超长世界名和零时间戳不能进入恢复流程：
            // teleport(NaN) 会持续抛异常，导致下次登录反复失败。单行坏数据只跳过该行。
            if (mode.isEmpty() || world.isEmpty() || world.length() > 128
                    || !Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)
                    || !Float.isFinite(yaw) || !Float.isFinite(pitch) || updatedAt <= 0L) {
                return null;
            }
            return new Entry(player, mode, world, x, y, z, yaw, pitch, updatedAt);
        } catch (IllegalArgumentException e) {
            // 单行损坏只跳过该行，不能因为一行坏数据丢掉整张恢复表。
            return null;
        }
    }
}