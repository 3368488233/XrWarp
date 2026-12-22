package com.xrwarp.random;

import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.WorldBorder;

/**
 * 搜索线程使用的世界只读快照：世界名与世界边界。
 *
 * <p>快照只能在拥有世界状态的线程（主线程 / 实体区域线程）采集；
 * 自建搜索线程与异步线程只读取快照，绝不再访问 World 或 WorldBorder。</p>
 */
public record SearchWorldSnapshot(String worldName, double centerX, double centerZ, double size) {

    public static SearchWorldSnapshot capture(World world) {
        if (world == null) return new SearchWorldSnapshot("", 0.0, 0.0, 0.0);
        String name = world.getName();
        WorldBorder border = world.getWorldBorder();
        if (border == null) return new SearchWorldSnapshot(name, 0.0, 0.0, 0.0);
        Location center = border.getCenter();
        if (center == null) return new SearchWorldSnapshot(name, 0.0, 0.0, 0.0);
        return new SearchWorldSnapshot(name, center.getX(), center.getZ(), border.getSize());
    }

    /** 与 {@link SafetyGate#insideBorder(World, double, double, double)} 相同的失败关闭数值规则。 */
    public boolean insideBorder(double x, double z, double margin) {
        if (!Double.isFinite(x) || !Double.isFinite(z)
                || !Double.isFinite(centerX) || !Double.isFinite(centerZ)
                || !Double.isFinite(size) || !Double.isFinite(margin)
                || size <= 0 || margin < 0) {
            return false;
        }
        double half = size / 2.0 - margin;
        if (half < 0) return false;
        return Math.abs(x - centerX) <= half && Math.abs(z - centerZ) <= half;
    }
}