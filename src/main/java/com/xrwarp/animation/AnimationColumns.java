package com.xrwarp.animation;

import com.xrwarp.util.BlockSpaces;
import org.bukkit.World;

/**
 * 动画竖直净空柱检查。
 *
 * <p>热路径细节：每格先用 {@code BlockSpaces.isClear} 读材质，空气（绝大多数格子）
 * 直接放行，避免为每一格创建完整方块状态对象。</p>
 */
final class AnimationColumns {

    private AnimationColumns() {
    }

    /**
     * 升空柱允许穿过树叶：森林/树下是常见起点，树叶不阻挡旁观者或关闭物理的玩家；
     * 树干、石头等仍会拒绝动画，避免镜头穿进实体方块。
     */
    static boolean hasAscentColumn(World world, double x, double z, double fromY, double toY) {
        return columnClear(world, x, z, fromY, toY, true);
    }

    /** 目的地预加载完成后的严格空气柱（不允许树叶）。 */
    static boolean hasAirColumn(World world, double x, double z, double fromY, double toY) {
        return columnClear(world, x, z, fromY, toY, false);
    }

    /** 落点净空：允许树叶，拒绝树干和实体方块；用于森林/蘑菇岛落点。 */
    static boolean hasLandingColumn(World world, double x, double z, double fromY, double toY) {
        return columnClear(world, x, z, fromY, toY, true);
    }

    private static boolean columnClear(World world, double x, double z,
                                       double fromY, double toY, boolean allowLeaves) {
        if (world == null || !Double.isFinite(x) || !Double.isFinite(z)
                || !Double.isFinite(fromY) || !Double.isFinite(toY)) {
            return false;
        }
        int min = (int) Math.floor(Math.min(fromY, toY));
        int max = (int) Math.ceil(Math.max(fromY, toY)) + 2;
        if (min < world.getMinHeight() || max >= world.getMaxHeight()) return false;
        int blockX = (int) Math.floor(x);
        int blockZ = (int) Math.floor(z);
        for (int y = min; y <= max; y++) {
            if (!BlockSpaces.isClear(world, blockX, y, blockZ, allowLeaves)) return false;
        }
        return true;
    }
}
