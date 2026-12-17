package com.xrwarp.util;

import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;

/**
 * 方块净空判定的唯一实现。
 *
 * <p>随机落点（{@link com.xrwarp.random.SafetyGate}）和传送动画的相机柱
 * （{@link com.xrwarp.animation.RtpAnimationService}）用的是同一条规则：
 * 空气放行；可穿过放行；树叶是否放行由调用方决定。以前两处各写一遍，
 * 规则容易漂移，这里合并成一个入口。</p>
 *
 * <p>性能：{@code Block#isPassable()} 要算碰撞形状，是这条链上最贵的一步。
 * 空气和树叶的结论只看材质就能得出（空气必可穿过、树叶按调用方策略），
 * 因此先用 enum 级别的 {@link Material#isAir()} 和树叶标签短路，
 * 只有真正需要碰撞体积的方块才调用 isPassable。一次 77 格高的相机柱
 * 扫描在平地上因此可以省掉绝大多数碰撞形状计算。</p>
 */
public final class BlockSpaces {

    private BlockSpaces() {
    }

    /**
     * 纯规则版本，供热路径和单测共用。
     *
     * @param air         是否空气
     * @param leaves      是否原版树叶
     * @param passable    方块自身的碰撞判定（isPassable）；空气/树叶可传任意值
     * @param allowLeaves 树叶是否允许穿过（升空柱允许，降落柱拒绝）
     * @return true 表示该格不阻挡
     */
    public static boolean clear(boolean air, boolean leaves, boolean passable, boolean allowLeaves) {
        if (air) return true;
        // 树叶单独判定：允许模式放行，拒绝模式一律拦下——即使它在 Bukkit 里
        // 是可穿过方块，也不能让玩家落在树冠里。
        if (leaves) return allowLeaves;
        return passable;
    }

    /**
     * 判断某一格是否不阻挡玩家/相机。
     *
     * <p>树叶在 Bukkit 里是可穿过方块，但把玩家丢到树冠上会整屏树叶，
     * 因此降落柱和落点净空默认拒绝树叶；升空柱允许穿过树叶（森林里很常见）。</p>
     */
    public static boolean isClear(World world, int x, int y, int z, boolean allowLeaves) {
        return world != null && isClear(world.getBlockAt(x, y, z), allowLeaves);
    }

    /** 已经拿到 Block 时复用，避免同一格读两次。 */
    public static boolean isClear(Block block, boolean allowLeaves) {
        if (block == null) return false;
        Material type = block.getType();
        if (type.isAir()) return true;
        // 树叶必须先于 isPassable 判定：不允许树叶时，无论 Bukkit 是否把树叶算作
        // 可穿过方块，都必须拦下；否则降落柱会穿过树冠，玩家落在树叶里。
        if (isLeaves(type)) return allowLeaves;
        return block.isPassable();
    }

    /** 所有原版树叶材质名都以 _LEAVES 结尾；纯名称判定不依赖服务端 Tag 注册表。 */
    public static boolean isLeaves(Material type) {
        return type != null && type.name().endsWith("_LEAVES");
    }
}
