package com.xrwarp.random;

import com.xrwarp.claim.ClaimProvider;
import com.xrwarp.claim.ClaimRegistry;
import com.xrwarp.config.XrConfig;
import com.xrwarp.model.ClaimRef;
import com.xrwarp.util.BlockSpaces;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.HeightMap;
import org.bukkit.Tag;
import org.bukkit.World;
import org.bukkit.WorldBorder;
import org.bukkit.block.Block;

import java.util.Optional;
import java.util.Set;

/**
 * 本地物理安全检查：边界、地表高度、实心地面、禁落方块、头顶空间。
 * 不查 claim / WG 区域；那两步在本地检查通过后由 ClaimRegistry 执行，顺序不能反。
 */
public final class SafetyGate {

    /** 不安全的哨兵值：不能用 -1，因为 1.18+ 世界地面可以低于 0。 */
    public static final int UNSAFE = Integer.MIN_VALUE;

    private final XrConfig config;

    public SafetyGate(XrConfig config) {
        this.config = config;
    }

    /**
     * 带高度范围的本地检查，供区域自定义 min-y / max-y 使用。
     * 世界边界、禁落方块、实心地面、头顶空间与全局规则一致。
     */
    public int checkLocal(World world, int x, int z, int minY, int maxY) {
        if (world == null) return UNSAFE;
        XrConfig.SearchSettings s = config.search();

        // 1. 世界边界留白。边界尺寸/中心在 Folia 启动早期可能是 0 或非有限值：
        //    宁可拒绝候选点，也不能把非法边界当成“无限制”而放行。
        if (!insideBorder(world, x, z, s.borderMargin())) return UNSAFE;

        // 2. 必须使用已经生成完成的区块。异步预检只等到区块对象返回还不够，
        //    若在高度图/结构填充完成前读取，会把山体或建筑内部误判成地面。
        //    这里用 isChunkLoaded 判断“已经在内存里”：它是纯元数据查询，
        //    不会像 getChunkAt 那样在区块被卸载后触发一次主线程同步读盘
        //    （那正是本插件承诺绝不做的事），也不产生 Chunk 对象。
        //    调用方都是先 getChunkAtAsync 再检查，被卸载说明这次候选来晚了，
        //    直接判不安全比在主线程读盘划算。
        int chunkX = x >> 4;
        int chunkZ = z >> 4;
        if (!world.isChunkLoaded(chunkX, chunkZ)) {
            return UNSAFE;
        }

        // 3. 地表高度在配置范围内。WORLD_SURFACE 与旧版 getHighestBlockAt 的默认语义一致：
        //    返回最高非空气方块，包含树叶/水/植物，避免把地面误判到地表以下。
        int groundY = world.getHighestBlockYAt(x, z, HeightMap.WORLD_SURFACE);
        if (groundY < minY || groundY > maxY || groundY < world.getMinHeight()) {
            return UNSAFE;
        }
        // 玩家至少占脚、头两格；headroom=0 时仍必须给身体留出两格，
        // 否则 groundY 恰在世界最高层时会被送到世界外。
        if (!fitsWorldHeight(groundY, s.headroom(), world.getMaxHeight())) {
            return UNSAFE;
        }

        // 4. 脚下方块：禁落方块直接丢弃；要求实心地面。
        //    材质用一次 Block 读取，禁落/树叶判断只看 enum，只有“必须实心地面”
        //    时才走碰撞形状计算（BlockSpaces 内部对空气/树叶短路）。
        Block ground = world.getBlockAt(x, groundY, z);
        Material type = ground.getType();
        Set<Material> forbidden = config.forbiddenBlocks();
        if (forbidden.contains(type)) {
            return UNSAFE;
        }
        // 树叶是“可站立”的实心方块，但把玩家丢到树冠上体验极差，也容易卡在枝叶里。
        // 这里统一拒绝所有原版树叶标签，避免只靠用户逐个枚举 LEAVES 变种。
        if (Tag.LEAVES.isTagged(type)) {
            return UNSAFE;
        }
        if (config.requireSolidGround() && BlockSpaces.isClear(ground, false)) {
            // 净空规则里“可穿过”等于“不是实心地面”，正好是本项要拒绝的情况。
            return UNSAFE;
        }

        // 5. 脚部与头顶空间：即使 headroom=0，也至少要检查脚（+1）和头（+2）两格，
        //    否则会把玩家放进地面正上方的实心方块里。
        int needed = Math.max(2, s.headroom());
        for (int i = 1; i <= needed; i++) {
            if (!BlockSpaces.isClear(world, x, groundY + i, z, false)) {
                return UNSAFE;
            }
        }

        // 6. 5x5 水平净空。3x3 只能挡住贴墙，挡不住“坑底/窄竖井”：
        //    周围两格高的土壁仍会让镜头落地后正对墙面，玩家像掉进坑里。
        //    随机传送优先选择开阔地，5x5 内脚/头空间必须全部可站立。
        //    先用高度图判断邻列是否可能伸进脚/头空间：邻列最高方块不高于本列地面时，
        //    上方必然全是空气，直接跳过；只有高地、树木、建筑才逐格读取。
        for (int dx = -2; dx <= 2; dx++) {
            for (int dz = -2; dz <= 2; dz++) {
                if (dx == 0 && dz == 0) continue;
                int nx = x + dx;
                int nz = z + dz;
                // 5×5 可能跨到相邻区块；相邻区块未加载时 getHighestBlockYAt /
                // getBlockAt 会触发同步读盘。候选点只预加载了中心区块，这里既不
                // 同步补加载，也不把整个候选判死：中心柱已经独立验证，5×5 是
                // 贴墙/坑底的美观保护，跳过未加载的邻列比让点池长期饿死更安全。
                // 邻区块一旦已加载，仍按完整 5×5 规则检查。
                if (!world.isChunkLoaded(nx >> 4, nz >> 4)) {
                    continue;
                }
                int neighborHighest = world.getHighestBlockYAt(nx, nz, HeightMap.WORLD_SURFACE);
                if (neighborHighest <= groundY) continue;
                int neighborTop = Math.min(groundY + needed, neighborHighest);
                for (int y = groundY + 1; y <= neighborTop; y++) {
                    if (!BlockSpaces.isClear(world, nx, y, nz, false)) {
                        return UNSAFE;
                    }
                }
            }
        }
        return groundY;
    }

    /**
     * 世界高度是否给玩家的脚和头留出空间。
     * maxHeight 是开区间上界（例如 320 时合法方块最高 y=319）；
     * 即使 headroom=0，玩家也至少需要 groundY+1 的脚部和 groundY+2 的头部空间。
     */
    static boolean fitsWorldHeight(int groundY, int headroom, int maxHeight) {
        return groundY + Math.max(2, headroom) < maxHeight;
    }

    /**
     * 目标“脚部 Y”是否能在世界内放下两格高的玩家。
     * 与 {@link #fitsWorldHeight(int, int, int)} 使用同一套边界：脚 y、头 y+1 都必须在世界高度内。
     */
    public static boolean fitsWorldFeet(double feetY, int minHeight, int maxHeight) {
        return Double.isFinite(feetY)
                && feetY >= minHeight
                && feetY + 2.0 <= maxHeight;
    }

    /**
     * 复检得到地面高度后玩家的脚部 Y。
     * {@link #checkLocal} 已保证该高度脚/头都有空间，因此预检之后地形高度发生漂移时，
     * 直接按新地面站立即可，不需要丢弃这个落点。
     */
    public static double standingY(int groundY) {
        return groundY + 1.0;
    }

    /** 世界对象版本；世界未加载时按不安全处理。 */
    public static boolean fitsWorldFeet(World world, double feetY) {
        return world != null && fitsWorldFeet(feetY, world.getMinHeight(), world.getMaxHeight());
    }

    /**
     * 目标 X/Z 是否位于世界边界内，并预留 margin 格。
     *
     * <p>边界尺寸为 0、NaN、Infinity，或中心坐标非有限值时一律失败关闭。
     * Folia 启动早期的瞬时 0 也不能被当成“无边界”；否则所有点都会通过边界检查。
     * border 为 null 同样按不安全处理，因为无法确认实际范围。</p>
     */
    public static boolean insideBorder(World world, double x, double z, double margin) {
        if (world == null || !Double.isFinite(x) || !Double.isFinite(z)
                || !Double.isFinite(margin) || margin < 0) {
            return false;
        }
        WorldBorder border = world.getWorldBorder();
        if (border == null) return false;
        Location center = border.getCenter();
        if (center == null) return false;
        return insideBorder(x, z, center.getX(), center.getZ(), border.getSize(), margin);
    }

    /** 纯数值版本，便于单测覆盖 NaN/Infinity/零边界，不依赖 Bukkit World。 */
    static boolean insideBorder(double x, double z, double centerX, double centerZ,
                                double size, double margin) {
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

    /** WorldGuard 区域过滤：blocked 必拒；block-all 模式下非白名单区域必拒。 */
    public boolean wgAllows(ClaimRegistry registry, Location loc) {
        try {
            Optional<ClaimProvider> wg = registry.byId("worldguard");
            if (wg.isEmpty()) return true;
            Optional<ClaimRef> ref = wg.get().claimAt(loc);
            if (ref.isEmpty()) return true;
            return wgAllowsChecked(ref.get());
        } catch (Throwable t) {
            // 区域查询异常时失败关闭：宁可拒绝落点，也不把玩家送进未知区域。
            return false;
        }
    }

    private boolean wgAllowsChecked(ClaimRef ref) {
        XrConfig.WgSettings w = config.worldGuard();
        if (w == null) return true;
        return wgRegionAllowed(w.mode(), ref.claimId(), w.allowRegions(), w.blockedRegions());
    }

    /**
     * 纯规则版 WorldGuard 判定，便于单测。
     *
     * <p>allow-all：默认放行，但 blocked-regions 仍必拒；
     * block-all：blocked 必拒，且除 allow-regions 白名单外全部拒绝。
     * 其它/空模式按“只拒 blocked”的兼容语义处理。</p>
     */
    static boolean wgRegionAllowed(String mode, String rawIds,
                                   Set<String> allowRegions, Set<String> blockedRegions) {
        if (rawIds == null || rawIds.isBlank()) return true;
        Set<String> blocked = blockedRegions == null ? Set.of() : blockedRegions;
        Set<String> allow = allowRegions == null ? Set.of() : allowRegions;
        boolean blockAll = mode != null && mode.equalsIgnoreCase("block-all");
        for (String raw : rawIds.split(",")) {
            String regionId = raw == null ? "" : raw.trim();
            if (regionId.isEmpty()) continue;
            if (blocked.contains(regionId)) return false;
            if (blockAll && !allow.contains(regionId)) return false;
        }
        return true;
    }
}
