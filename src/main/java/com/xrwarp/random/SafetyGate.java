package com.xrwarp.random;

import com.xrwarp.claim.ClaimProvider;
import com.xrwarp.claim.ClaimRegistry;
import com.xrwarp.config.XrConfig;
import com.xrwarp.model.ClaimRef;
import com.xrwarp.util.BlockSpaces;
import org.bukkit.HeightMap;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.WorldBorder;
import org.bukkit.block.Block;
import com.xrwarp.scheduler.ChunkTicketLease;
import com.xrwarp.scheduler.SchedulerAdapter;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 本地物理安全检查：边界、维度/区域高度、实心地面、落脚/身体方块规则、头顶空间与 5x5 净空。
 * 不查 claim / WG 区域；那两步在本地检查通过后由 ClaimRegistry 执行，顺序不能反。
 *
 * <p>维度策略：主世界和末地使用 WORLD_SURFACE 高度图后向下跳过草/花/雪层等可穿过覆盖物；
 * 下界不能使用高度图（会被基岩顶挡住），改为在有效高度上限与下限之间自上而下寻找
 * “实心、非基岩、非禁落方块且双脚/头部净空”的真实洞穴地面。末地虚空列高度低于下限直接拒绝。</p>
 */
public final class SafetyGate {

    /** 不安全的哨兵值：不能用 -1，因为 1.18+ 世界地面可以低于 0。 */
    public static final int UNSAFE = Integer.MIN_VALUE;

    /** 拒绝原因；用于管理员检查命令和单测，不参与正常传送提示。 */
    public enum FailReason {
        NONE,
        WORLD_NULL,
        BORDER,
        CHUNK_UNLOADED,
        BOUNDS_INVALID,
        HEIGHT_LIMIT,
        SURFACE_OUT_OF_RANGE,
        GROUND_FORBIDDEN,
        GROUND_NOT_SOLID,
        BODY_BLOCKED,
        NEIGHBOR_BLOCKED
    }

    /** 单个坐标的完整检查结果。 */
    public record LocalCheck(int groundY, FailReason reason) {
        public boolean safe() {
            return groundY != UNSAFE;
        }

        private static LocalCheck ok(int groundY) {
            return new LocalCheck(groundY, FailReason.NONE);
        }

        private static LocalCheck fail(FailReason reason) {
            return new LocalCheck(UNSAFE, reason == null ? FailReason.NONE : reason);
        }
    }

    /** 搜索/区域高度与维度高度求交集后的有效范围。 */
    public record Bounds(int minY, int maxY) {
        public boolean valid() {
            return minY <= maxY;
        }
    }

    private static final int MAX_LOOSE_COVER_DESCENT = 8;

    private final XrConfig config;

    public SafetyGate(XrConfig config) {
        this.config = config;
    }

    /**
     * 带高度范围的本地检查，供区域自定义 min-y / max-y 使用。
     * 世界边界、维度高度、禁落方块、实心地面、头顶空间与全局规则一致。
     */
    public int checkLocal(World world, int x, int z, int minY, int maxY) {
        return inspectLocal(world, x, z, minY, maxY).groundY();
    }

    /** 与 {@link #checkLocal} 相同的完整检查，但保留失败原因，供诊断命令与测试使用。 */
    public LocalCheck inspectLocal(World world, int x, int z, int minY, int maxY) {
        LocalCheck base = inspectLocalColumn(world, x, z, minY, maxY);
        if (!base.safe()) return base;
        return checkNeighbors(world, x, z, base.groundY(), Math.max(2, config.search().headroom()));
    }

    /**
     * Folia 安全入口：5×5 净空检查按列拆分，每一列只在该列所属区块的区域线程执行，
     * 汇总后幂等完成 Future；超时/取消/区块卸载路径都会释放票据并只完成一次。
     * Paper/Spigot 或非 Folia 调度器直接同步返回完整检查结果。
     */
    public CompletableFuture<LocalCheck> inspectLocalAsync(World world, int x, int z, int minY,
                                                           int maxY, SchedulerAdapter scheduler) {
        if (scheduler == null || !scheduler.isFolia()) {
            return CompletableFuture.completedFuture(inspectLocal(world, x, z, minY, maxY));
        }
        CompletableFuture<LocalCheck> result = new CompletableFuture<>();
        if (world == null) {
            result.complete(LocalCheck.fail(FailReason.WORLD_NULL));
            return result;
        }
        AtomicBoolean settled = new AtomicBoolean();
        AtomicBoolean cleaned = new AtomicBoolean();
        List<ChunkTicketLease> leases = new CopyOnWriteArrayList<>();
        Runnable cleanup = () -> {
            if (!cleaned.compareAndSet(false, true)) return;
            for (ChunkTicketLease lease : leases) {
                try {
                    lease.close();
                } catch (RuntimeException | LinkageError suppressedError) {
                    com.xrwarp.util.CatchLog.suppressed("SafetyGate", "可选兼容或清理路径", suppressedError);
                    // 已释放/重复释放均无副作用
                }
            }
            leases.clear();
        };
        // 调用方取消（超时/关服/玩家退出）时同样立即释放所有区块票据，并让迟到任务不再读取方块。
        result.whenComplete((value, error) -> {
            settled.set(true);
            cleanup.run();
        });
        java.util.function.BiConsumer<LocalCheck, Throwable> finish = (value, error) -> {
            if (!settled.compareAndSet(false, true)) return;
            cleanup.run();
            LocalCheck out = value != null ? value
                    : LocalCheck.fail(FailReason.CHUNK_UNLOADED);
            result.complete(out);
        };
        // 保险超时：区域卸载/调度器静默丢弃任务时也必须完成 Future 并释放票据。
        CompletableFuture.delayedExecutor(3, TimeUnit.SECONDS).execute(() ->
                finish.accept(LocalCheck.fail(FailReason.CHUNK_UNLOADED), null));
        int chunkX = x >> 4;
        int chunkZ = z >> 4;
        try {
            ChunkTicketLease centerLease = ChunkTicketLease.acquire(scheduler, world, chunkX, chunkZ);
            leases.add(centerLease);
            scheduler.runAtChunk(world, chunkX, chunkZ, () -> {
                if (settled.get()) return;
                try {
                    LocalCheck base = inspectLocalColumn(world, x, z, minY, maxY);
                    if (!base.safe()) {
                        finish.accept(base, null);
                        return;
                    }
                    int groundY = base.groundY();
                    int needed = Math.max(2, config.search().headroom());
                    Set<Material> bodyForbidden = config.unsafeBodyBlocks();
                    // 按所属区块分组邻列：每一组只在该区块的区域线程读取本区块方块。
                    Map<Long, List<int[]>> groups = new LinkedHashMap<>();
                    for (int dx = -2; dx <= 2; dx++) {
                        for (int dz = -2; dz <= 2; dz++) {
                            if (dx == 0 && dz == 0) continue;
                            int nx = x + dx;
                            int nz = z + dz;
                            int ncx = nx >> 4;
                            int ncz = nz >> 4;
                            long key = (long) ncx << 32 ^ (ncz & 0xffffffffL);
                            groups.computeIfAbsent(key, k -> new ArrayList<>()).add(new int[]{nx, nz});
                        }
                    }
                    AtomicInteger remaining = new AtomicInteger(groups.size());
                    if (groups.isEmpty()) {
                        finish.accept(LocalCheck.ok(groundY), null);
                        return;
                    }
                    for (List<int[]> columns : groups.values()) {
                        int ncx = columns.get(0)[0] >> 4;
                        int ncz = columns.get(0)[1] >> 4;
                        try {
                            if (settled.get()) return;
                            ChunkTicketLease lease = ChunkTicketLease.acquire(scheduler, world, ncx, ncz);
                            leases.add(lease);
                            scheduler.runAtChunk(world, ncx, ncz, () -> {
                                if (settled.get()) return;
                                boolean blocked = false;
                                try {
                                    for (int[] col : columns) {
                                        if (!neighborColumnClear(world, col[0], col[1],
                                                groundY, needed, bodyForbidden)) {
                                            blocked = true;
                                            break;
                                        }
                                    }
                                } catch (Throwable t) {
                                    finish.accept(LocalCheck.fail(FailReason.CHUNK_UNLOADED), t);
                                    return;
                                }
                                if (blocked) {
                                    finish.accept(LocalCheck.fail(FailReason.NEIGHBOR_BLOCKED), null);
                                    return;
                                }
                                if (remaining.decrementAndGet() == 0) {
                                    finish.accept(LocalCheck.ok(groundY), null);
                                }
                            });
                        } catch (Throwable t) {
                            finish.accept(LocalCheck.fail(FailReason.CHUNK_UNLOADED), t);
                            return;
                        }
                    }
                } catch (Throwable t) {
                    finish.accept(LocalCheck.fail(FailReason.CHUNK_UNLOADED), t);
                }
            });
        } catch (Throwable t) {
            finish.accept(LocalCheck.fail(FailReason.CHUNK_UNLOADED), t);
        }
        return result;
    }

    /** 单列自身完整检查（不含 5×5 邻列）：调用方必须在该列所属区块线程执行。 */
    private LocalCheck inspectLocalColumn(World world, int x, int z, int minY, int maxY) {
        if (world == null) return LocalCheck.fail(FailReason.WORLD_NULL);
        XrConfig.SearchSettings s = config.search();

        // 1. 世界边界留白。边界尺寸/中心在 Folia 启动早期可能是 0 或非有限值：
        //    宁可拒绝候选点，也不能把非法边界当成“无限制”而放行。
        if (!insideBorder(world, x, z, s.borderMargin())) return LocalCheck.fail(FailReason.BORDER);

        // 2. 必须使用已经生成完成的区块。异步预检只等到区块对象返回还不够，
        //    若在高度图/结构填充完成前读取，会把山体或建筑内部误判成地面。
        //    isChunkLoaded 是纯元数据查询，不会在区块卸载后触发主线程同步读盘。
        int chunkX = x >> 4;
        int chunkZ = z >> 4;
        if (!world.isChunkLoaded(chunkX, chunkZ)) {
            return LocalCheck.fail(FailReason.CHUNK_UNLOADED);
        }

        World.Environment env = environmentOf(world);
        Bounds effective = effectiveBounds(env, minY, maxY);
        int worldMin = world.getMinHeight();
        int worldMax = world.getMaxHeight();
        if (worldMax <= worldMin) return LocalCheck.fail(FailReason.BOUNDS_INVALID);
        int low = Math.max(effective.minY(), worldMin);
        int high = Math.min(effective.maxY(), worldMax - 1);
        if (low > high) return LocalCheck.fail(FailReason.BOUNDS_INVALID);

        if (env == World.Environment.NETHER) {
            return scanNether(world, x, z, env, low, high, s);
        }
        return scanSurface(world, x, z, env, low, high, s);
    }

    /** 计算当前环境实际生效的高度范围；区域 min-y/max-y 永远不能突破维度安全边界。 */
    public Bounds effectiveBounds(World.Environment env, int minY, int maxY) {
        int lo = minY;
        int hi = maxY;
        XrConfig.EnvironmentBounds envBounds = config.environmentBounds();
        if (env == World.Environment.NETHER && envBounds != null) {
            lo = Math.max(lo, envBounds.netherMinY());
            hi = Math.min(hi, envBounds.netherMaxY());
        } else if (env == World.Environment.THE_END && envBounds != null) {
            lo = Math.max(lo, envBounds.endMinY());
            hi = Math.min(hi, envBounds.endMaxY());
        }
        return new Bounds(lo, hi);
    }

    private static World.Environment environmentOf(World world) {
        try {
            World.Environment env = world.getEnvironment();
            return env == null ? World.Environment.NORMAL : env;
        } catch (RuntimeException | LinkageError suppressedError) {
            com.xrwarp.util.CatchLog.suppressed("SafetyGate", "可选兼容或清理路径", suppressedError);
            return World.Environment.NORMAL;
        }
    }

    /** 主世界/末地：高度图定位地表，再向下穿过草、花、雪层等可穿过的覆盖物。 */
    private LocalCheck scanSurface(World world, int x, int z, World.Environment env,
                                   int low, int high, XrConfig.SearchSettings s) {
        int surface;
        try {
            surface = world.getHighestBlockYAt(x, z, HeightMap.WORLD_SURFACE);
        } catch (Throwable t) {
            return LocalCheck.fail(FailReason.SURFACE_OUT_OF_RANGE);
        }
        if (surface < low || surface > high || surface < world.getMinHeight()) {
            return LocalCheck.fail(FailReason.SURFACE_OUT_OF_RANGE);
        }
        Set<Material> groundForbidden = config.forbiddenBlocks();
        int y = surface;
        for (int step = 0; step <= MAX_LOOSE_COVER_DESCENT && y >= low; step++, y--) {
            Block block = world.getBlockAt(x, y, z);
            Material type = block == null ? null : block.getType();
            if (type == null) return LocalCheck.fail(FailReason.GROUND_NOT_SOLID);
            if (type.isAir()) continue;
            if (groundBlocked(env, type, groundForbidden)) return LocalCheck.fail(FailReason.GROUND_FORBIDDEN);
            if (type == Material.SNOW) continue; // 一层薄雪不是地面，继续向下找支撑方块
            // 栅栏/墙/栅栏门有两格高碰撞箱，即使材质 isSolid 也不能作为可站立地面。
            if (isTallCollision(type)) return LocalCheck.fail(FailReason.GROUND_FORBIDDEN);
            if (isUsableGround(block, type)) {
                return validateBase(world, x, y, z, env, s);
            }
            if (isTallCollision(type) || !BlockSpaces.isClear(block, false)) {
                return LocalCheck.fail(FailReason.GROUND_NOT_SOLID);
            }
            // 草丛、花、地毯等可穿过覆盖物：继续向下找真正的实心地面。
        }
        return LocalCheck.fail(FailReason.GROUND_NOT_SOLID);
    }

    /** 下界：不使用会被基岩顶欺骗的高度图，在有效范围内自上而下找真实地面。 */
    private LocalCheck scanNether(World world, int x, int z, World.Environment env,
                                  int low, int high, XrConfig.SearchSettings s) {
        Set<Material> groundForbidden = config.forbiddenBlocks();
        for (int y = high; y >= low; y--) {
            Block block = world.getBlockAt(x, y, z);
            Material type = block == null ? null : block.getType();
            if (type == null || type.isAir()) continue;
            if (groundBlocked(env, type, groundForbidden) || isTallCollision(type)) continue;
            if (!isUsableGround(block, type)) continue;
            LocalCheck candidate = validateBase(world, x, y, z, env, s);
            if (candidate.safe()) return candidate;
            // 这块可能只是洞顶或实心岩层：继续向下找下一层可站立表面，而不是直接放弃整列。
        }
        return LocalCheck.fail(FailReason.GROUND_NOT_SOLID);
    }

    /** 判断某方块能否作为落脚地面。 */
    private boolean isUsableGround(Block block, Material type) {
        if (type == null || type.isAir()) return false;
        if (config.requireSolidGround()) {
            return type.isSolid() && !BlockSpaces.isClear(block, false);
        }
        return !BlockSpaces.isClear(block, false);
    }

    private static boolean groundBlocked(World.Environment env, Material type, Set<Material> groundForbidden) {
        if (groundForbidden != null && groundForbidden.contains(type)) return true;
        if (BlockSpaces.isLeaves(type)) return true;
        // 下界基岩顶和末地基岩柱顶都不能作为落点；即使用户删掉了黑名单项也强制拒绝。
        return (env == World.Environment.NETHER || env == World.Environment.THE_END)
                && type == Material.BEDROCK;
    }

    /** 栅栏、墙、栅栏门有两格高的碰撞箱，不能作为地面或身体格。纯名称判定，不依赖服务端 Tag 注册。 */
    private static boolean isTallCollision(Material type) {
        if (type == null) return false;
        String name = type.name();
        return name.endsWith("_FENCE") || name.endsWith("_FENCE_GATE") || name.endsWith("_WALL");
    }

    /** 校验一个候选地面自身：高度、身体/头部两格（5x5 邻列由独立归属线程步骤检查）。 */
    private LocalCheck validateBase(World world, int x, int groundY, int z,
                                    World.Environment env, XrConfig.SearchSettings s) {
        // 玩家至少占脚、头两格；headroom=0 时仍必须给身体留出两格，
        // 否则 groundY 恰在世界最高层时会被送到世界外。
        if (!fitsWorldHeight(groundY, s.headroom(), world.getMaxHeight())) {
            return LocalCheck.fail(FailReason.HEIGHT_LIMIT);
        }
        int needed = Math.max(2, s.headroom());
        Set<Material> bodyForbidden = config.unsafeBodyBlocks();
        for (int i = 1; i <= needed; i++) {
            if (!bodyCellClear(world.getBlockAt(x, groundY + i, z), bodyForbidden)) {
                return LocalCheck.fail(FailReason.BODY_BLOCKED);
            }
        }

        return LocalCheck.ok(groundY);
    }

    /** 非 Folia 同步路径的 5x5 邻列净空检查。 */
    private LocalCheck checkNeighbors(World world, int x, int z, int groundY, int needed) {
        Set<Material> bodyForbidden = config.unsafeBodyBlocks();
        for (int dx = -2; dx <= 2; dx++) {
            for (int dz = -2; dz <= 2; dz++) {
                if (dx == 0 && dz == 0) continue;
                if (!neighborColumnClear(world, x + dx, z + dz, groundY, needed, bodyForbidden)) {
                    return LocalCheck.fail(FailReason.NEIGHBOR_BLOCKED);
                }
            }
        }
        return LocalCheck.ok(groundY);
    }

    /** 只检查单个邻列在 groundY+1..groundY+needed 的净空；必须在邻列所属区块线程调用。 */
    private boolean neighborColumnClear(World world, int nx, int nz, int groundY, int needed,
                                        Set<Material> bodyForbidden) {
        if (!world.isChunkLoaded(nx >> 4, nz >> 4)) return true;
        int neighborHighest = world.getHighestBlockYAt(nx, nz, HeightMap.WORLD_SURFACE);
        if (neighborHighest <= groundY) return true;
        int neighborTop = Math.min(groundY + needed, neighborHighest);
        for (int y = groundY + 1; y <= neighborTop; y++) {
            if (!bodyCellClear(world.getBlockAt(nx, y, nz), bodyForbidden)) {
                return false;
            }
        }
        return true;
    }

    /** 脚/头/邻列格：不在身体黑名单、不是树叶或高碰撞方块，并且碰撞空间可通过。 */
    private static boolean bodyCellClear(Block block, Set<Material> bodyForbidden) {
        if (block == null) return false;
        Material type = block.getType();
        if (type == null) return false;
        if (bodyForbidden != null && bodyForbidden.contains(type)) return false;
        if (type == Material.SNOW) return true; // 薄雪层与草丛一样属于可穿过的地表覆盖物
        if (isTallCollision(type)) return false;
        return BlockSpaces.isClear(block, false);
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

    /** 管理员诊断用中文说明，不暴露内部异常。 */
    public static String reasonText(FailReason reason) {
        if (reason == null) return "未知原因";
        return switch (reason) {
            case NONE -> "通过";
            case WORLD_NULL -> "世界未加载";
            case BORDER -> "超出世界边界或边界配置非法";
            case CHUNK_UNLOADED -> "区块未加载";
            case BOUNDS_INVALID -> "有效高度范围为空（维度/区域/世界高度冲突）";
            case HEIGHT_LIMIT -> "地面高度上方空间不足，超出世界最高层";
            case SURFACE_OUT_OF_RANGE -> "地表高度不在有效范围内";
            case GROUND_FORBIDDEN -> "落脚方块在禁落名单/树叶/基岩顶";
            case GROUND_NOT_SOLID -> "没有实心可站立地面";
            case BODY_BLOCKED -> "脚部或头部被方块/危险物阻挡";
            case NEIGHBOR_BLOCKED -> "5x5 邻域净空不足";
        };
    }
}
