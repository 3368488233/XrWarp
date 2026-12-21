package com.xrwarp.module;

import com.xrwarp.api.XrWarpPostTeleportEvent;
import com.xrwarp.api.XrWarpPreTeleportEvent;
import com.xrwarp.claim.ClaimRegistry;
import com.xrwarp.config.XrConfig;
import com.xrwarp.model.SearchTicket;
import com.xrwarp.random.PoolSpot;
import com.xrwarp.random.RandomEngine;
import com.xrwarp.random.RegionSpec;
import com.xrwarp.random.SafetyGate;
import com.xrwarp.random.SpotPoolManager;
import com.xrwarp.scheduler.ChunkTicketLease;
import com.xrwarp.scheduler.SchedulerAdapter;
import com.xrwarp.util.Messages;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;

/**
 * 通用随机传送：任意已配置世界/区域，先预检点池，点池不可用或空了就实时搜索。
 *
 * <p>没有固定入口、国家限制、跨服限制。领地过滤与首次进服共用 ClaimRegistry，
 * 规则完全一致：任意 claim / WorldGuard 禁区都拒绝。</p>
 */
public final class RtpModule implements Listener {

    private final XrConfig config;
    private final ClaimRegistry registry;
    private final RandomEngine engine;
    private final SchedulerAdapter scheduler;
    private final SpotPoolManager pools;
    private final TeleportService teleport;
    private final SafetyGate safety;
    private final TeleportCountdownService countdown;
    /** 最终复检前的目的地区块加载上限；超时按失败处理，绝不回到主线程同步加载。 */
    private static final long CHUNK_LOAD_TIMEOUT_SECONDS = 8L;

    public RtpModule(XrConfig config, ClaimRegistry registry, RandomEngine engine,
                     SchedulerAdapter scheduler, SpotPoolManager pools, TeleportService teleport,
                     SafetyGate safety) {
        this(config, registry, engine, scheduler, pools, teleport, safety, null);
    }

    public RtpModule(XrConfig config, ClaimRegistry registry, RandomEngine engine,
                     SchedulerAdapter scheduler, SpotPoolManager pools, TeleportService teleport,
                     SafetyGate safety, TeleportCountdownService countdown) {
        this.config = config;
        this.registry = registry;
        this.engine = engine;
        this.scheduler = scheduler;
        this.pools = pools;
        this.teleport = teleport;
        this.safety = safety;
        this.countdown = countdown;
    }

    /**
     * 执行一次随机传送。
     *
     * @param player    玩家
     * @param worldArg  世界/区域 id；空字符串表示默认世界
     * @return true 表示已进入异步流程（不代表最终传送一定成功）；false 表示被前置校验拒绝
     */
    public boolean rtp(Player player, String worldArg) {
        if (player == null) return false;
        if (!config.rtpEnabled()) {
            notifyErrorKey(player, "rtp.module-disabled", "随机传送模块已关闭");
            return false;
        }
        if (!player.hasPermission("xrwarp.rtp")) {
            notifyErrorKey(player, "rtp.no-permission", "你没有随机传送权限");
            return false;
        }
        if (config.requireProvider() && !registry.hasAvailableProvider()) {
            notifyErrorKey(player, "rtp.no-provider", "服务器未检测到可用的领地插件，随机传送已暂停");
            return false;
        }
        if (countdown != null && countdown.isActive(player)) {
            notifyErrorKey(player, "rtp.busy", "你正在传送中，请稍候");
            return false;
        }
        Target target = resolveTarget(worldArg);
        if (target == null) {
            notifyErrorKey(player, "rtp.unknown-target", "未知的世界或区域：{target}", "target", worldArg);
            return false;
        }
        XrConfig.RtpSettings settings = config.rtp();
        double cost = effectiveCost(target);
        int effectiveCooldown = settings.effectiveCooldown(player::hasPermission);
        TeleportService.CheckResult check = teleport.precheck(player, cost,
                effectiveCooldown);
        if (!check.ok()) {
            notifyErrorBody(player, check.reason());
            return false;
        }

        UUID uuid = player.getUniqueId();
        long reloadEpoch = config.reloadEpoch();
        Object token = pools.enter(uuid);
        if (token == null) {
            notifyErrorKey(player, "rtp.busy", "你正在传送中，请稍候");
            return false;
        }
        AtomicBoolean released = new AtomicBoolean();
        Runnable release = () -> {
            if (released.compareAndSet(false, true)) pools.exit(uuid, token);
        };

        try {
            if (pools.has(target.regionId()) && !pools.isClosed()) {
                deliverPooled(player, target, token, release, reloadEpoch);
            } else {
                deliverLive(player, target, token, release, reloadEpoch);
            }
            return true;
        } catch (Throwable t) {
            release.run();
            notifyErrorKey(player, "rtp.start-failed", "随机传送启动失败，请稍后再试");
            return false;
        }
    }

    private void deliverPooled(Player player, Target target, Object token, Runnable release,
                               long reloadEpoch) {
        CompletableFuture<PoolSpot> future;
        try {
            future = pools.acquire(target.regionId());
        } catch (Throwable t) {
            deliverLive(player, target, token, release, reloadEpoch);
            return;
        }
        future.whenComplete((spot, error) -> {
            if (spot == null) {
                deliverLive(player, target, token, release, reloadEpoch);
                return;
            }
            if (!player.isOnline()) {
                // 玩家在等待点池时退出：不再发起领地查询，直接归还点池占位。
                release.run();
                return;
            }
            pools.confirm(spot).whenComplete((safe, confirmError) -> {
                if (!Boolean.TRUE.equals(safe)) {
                    // 预检后领地可能变化；这个点丢弃，退回实时搜索重新查，不二次使用。
                    deliverLive(player, target, token, release, reloadEpoch);
                    return;
                }
                try {
                    scheduler.runAtEntity(player, () -> {
                        if (!player.isOnline() || !pools.owns(player.getUniqueId(), token)) {
                            release.run();
                            return;
                        }
                        try {
                            deliver(player, target, spot, token, release, reloadEpoch);
                        } catch (Throwable t) {
                            release.run();
                            notifyErrorKey(player, "rtp.start-failed", "随机传送启动失败，请稍后再试");
                        }
                    });
                } catch (Throwable t) {
                    // 玩家退出/服务端关闭时调度器可能拒绝任务；必须释放点池占位。
                    release.run();
                }
            });
        });
    }

    private void deliverLive(Player player, Target target, Object token, Runnable release,
                             long reloadEpoch) {
        if (!player.isOnline() || !pools.owns(player.getUniqueId(), token)) {
            release.run();
            return;
        }
        // 点池没有可用点时只能实时搜索；空旷地形可能要几十秒才有结果。
        // 这里先给一条反馈，避免玩家以为命令没生效而反复输入。
        notifyKey(player, "rtp.searching", "&e正在寻找安全落点…");
        CompletableFuture<SearchTicket.LocationHolder> future;
        try {
            future = engine.searchRegion(player, target.region());
        } catch (Throwable t) {
            release.run();
            notifyErrorKey(player, "rtp.start-failed", "随机传送启动失败，请稍后再试");
            return;
        }
        future.whenComplete((holder, error) -> {
            if (holder == null) {
                release.run();
                // 搜索失败/超时只发一次，不暴露内部异常；完成线程可能是异步线程，
                // 统一回到实体线程发送，Folia 下也不能跨区域直接写玩家状态。
                notifyErrorKey(player, "rtp.not-found", "未找到安全落点，请稍后再试");
                return;
            }
            if (!player.isOnline() || !pools.owns(player.getUniqueId(), token)) {
                release.run();
                return;
            }
            try {
                scheduler.runAtEntity(player, () -> {
                    if (!player.isOnline() || !pools.owns(player.getUniqueId(), token)) {
                        release.run();
                        return;
                    }
                    // 搜索已结束，先把“正在寻找”替换掉；否则整段升空/下降期间
                    // 聊天栏还挂着“请稍候”，玩家会以为传送卡住了。
                    notifyOkKey(player, "rtp.found", "已找到安全落点，正在传送…");
                    World world = Bukkit.getWorld(holder.world);
                    if (world == null) {
                        release.run();
                        notifyErrorKey(player, "rtp.world-not-loaded", "目标世界未加载：{world}", "world", holder.world);
                        return;
                    }
                    PoolSpot spot = new PoolSpot(holder.world, holder.x, holder.y, holder.z,
                            holder.yaw, holder.pitch, System.currentTimeMillis());
                    try {
                        deliver(player, target, spot, token, release, reloadEpoch);
                    } catch (Throwable t) {
                        release.run();
                        notifyErrorKey(player, "rtp.start-failed", "随机传送启动失败，请稍后再试");
                    }
                });
            } catch (Throwable t) {
                // 玩家退出/服务端关闭时调度器可能拒绝任务；必须释放点池占位。
                release.run();
            }
        });
    }

    private void deliver(Player player, Target target, PoolSpot spot, Object token,
                         Runnable release, long reloadEpoch) {
        if (!pools.owns(player.getUniqueId(), token)) {
            release.run();
            return;
        }
        String rejection = rejectFinal(player, reloadEpoch);
        if (rejection != null) {
            release.run();
            if (!rejection.isEmpty()) notifyErrorBody(player, rejection);
            return;
        }
        World world = Bukkit.getWorld(spot.world());
        if (world == null) {
            release.run();
            notifyErrorKey(player, "rtp.world-not-loaded", "目标世界未加载：{world}", "world", spot.world());
            return;
        }
        if (!SafetyGate.fitsWorldFeet(world, spot.y())
                || !SafetyGate.insideBorder(world, spot.x(), spot.z(), 0)) {
            release.run();
            notifyErrorKey(player, "rtp.out-of-range", "落点超出世界范围或边界");
            return;
        }
        int blockX = (int) Math.floor(spot.x());
        int blockZ = (int) Math.floor(spot.z());
        int chunkX = blockX >> 4;
        int chunkZ = blockZ >> 4;
        // 区块已经在内存里（近处 RTP 的常见情况）：直接回区块线程复检，
        // 省掉一次异步加载 Future 和一次跨线程回调。
        if (world.isChunkLoaded(chunkX, chunkZ)) {
            Runnable done = withChunkTicket(release, world, chunkX, chunkZ);
            try {
                scheduler.runAtChunk(world, chunkX, chunkZ,
                        () -> verifyThenTeleport(player, target, spot, token, world, blockX, blockZ, done, reloadEpoch));
            } catch (Throwable t) {
                done.run();
                notifyErrorKey(player, "rtp.start-failed", "随机传送启动失败，请稍后再试");
            }
            return;
        }
        // 目的地区块可能早已被卸载。最终复检必须先异步加载区块，再回区块线程读方块：
        // 直接在实体线程调用 getChunkAt 会触发同步区块 I/O，把主线程卡住。
        CompletableFuture<Chunk> chunkFuture;
        try {
            chunkFuture = world.getChunkAtAsync(chunkX, chunkZ, true);
        } catch (Throwable t) {
            // Spigot 没有 Paper 的异步区块 API：回退到区块/主线程同步加载，
            // 行为与旧版本一致，至少保证功能可用。
            try {
                scheduler.runAtChunk(world, chunkX, chunkZ,
                        () -> verifyThenTeleport(player, target, spot, token, world, blockX, blockZ, release, reloadEpoch));
            } catch (Throwable inner) {
                release.run();
                notifyErrorKey(player, "rtp.start-failed", "随机传送启动失败，请稍后再试");
            }
            return;
        }
        chunkFuture.orTimeout(CHUNK_LOAD_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .whenComplete((chunk, chunkError) -> {
                    if (chunkError != null || chunk == null) {
                        release.run();
                        notifyErrorKey(player, "rtp.chunk-load-failed", "落点区块加载失败，请稍后再试");
                        return;
                    }
                    if (!player.isOnline()) {
                        release.run();
                        return;
                    }
                    // Folia 下等待区域线程期间区块可能被卸载，用票据撑到复检/传送完成回调。
                    Runnable done = withChunkTicket(release, world, chunkX, chunkZ);
                    try {
                        scheduler.runAtChunk(world, chunkX, chunkZ,
                                () -> verifyThenTeleport(player, target, spot, token, world, blockX, blockZ, done, reloadEpoch));
                    } catch (Throwable t) {
                        done.run();
                        notifyErrorKey(player, "rtp.start-failed", "随机传送启动失败，请稍后再试");
                    }
                });
    }

    /** 区块线程入口：发起按区块归属的最终地形复检，通过后再回实体线程发起传送。 */
    private void verifyThenTeleport(Player player, Target target, PoolSpot spot, Object token,
                                    World world, int blockX, int blockZ, Runnable release,
                                    long reloadEpoch) {
        if (!player.isOnline() || !pools.owns(player.getUniqueId(), token)) {
            release.run();
            return;
        }
        // 点池里的点是“生成时安全”，地形可能已经被玩家改变；交付前做最后一次复检，
        // 防止把玩家送进新搭的墙、被挖空的坑或长出来的树里。
        // Folia 下 5x5 邻列按所属区块分别调度，绝不在当前区块线程跨区块读方块。
        safety.inspectLocalAsync(world, blockX, blockZ,
                target.region().minY(), target.region().maxY(), scheduler)
                .whenComplete((check, error) -> {
            if (error != null || check == null || !check.safe()) {
                release.run();
                notifyErrorKey(player, "rtp.terrain-changed", "落点地形已经变化，请重新随机传送");
                return;
            }
            continueVerifyThenTeleport(player, target, spot, token, world, check.groundY(),
                    release, reloadEpoch);
        });
    }

    private void continueVerifyThenTeleport(Player player, Target target, PoolSpot spot,
                                            Object token, World world, int currentGround,
                                            Runnable release, long reloadEpoch) {
        // 复检返回的地面高度已通过“实心地面 + 脚/头空间 + 5x5 净空”全套检查，
        // 直接按新地面站立就是安全的。旧实现要求与预检高度完全相等，草/雪/树叶长一格
        // 或玩家随手放一块方块就会让整次传送失败；高度漂移不等于落点不安全。
        double feetY = SafetyGate.standingY(currentGround);
        try {
            scheduler.runAtEntity(player, () -> {
                if (!player.isOnline() || !pools.owns(player.getUniqueId(), token)) {
                    release.run();
                    return;
                }
                // 最终扣费/传送前在玩家实体线程重新执行完整准入检查；搜索期间撤销权限、
                // 关闭模块、切换 provider 要求、进入战斗或配置重载都必须取消且不得扣费。
                String rejection = finalAdmission(player, target, reloadEpoch);
                if (rejection != null) {
                    release.run();
                    if (!rejection.isEmpty()) notifyErrorBody(player, rejection);
                    return;
                }
                int delaySeconds = config.teleportDelaySeconds(target.regionId(), world.getName());
                if (delaySeconds > 0 && countdown != null) {
                    boolean started;
                    try {
                        started = countdown.start(player, delaySeconds, "countdown.rtp",
                                "&e随机传送将在 &c{seconds} &e秒后开始，请保持不动…",
                                Map.of("world", world.getName(), "target", target.displayName()),
                                // 等待期间地形/世界/权限/余额都可能变化：倒计时结束只触发
                                // 重新准入与区块线程完整地形复检，绝不沿用倒计时前算好的坐标。
                                () -> recheckDelayedLandingThenFinish(player, target, spot, token,
                                        release, reloadEpoch),
                                release);
                    } catch (Throwable t) {
                        started = false;
                    }
                    if (!started) {
                        release.run();
                        notifyErrorKey(player, "rtp.start-failed", "随机传送启动失败，请稍后再试");
                    }
                    return;
                }
                Location location = new Location(world, spot.x(), feetY, spot.z(),
                        spot.yaw(), spot.pitch());
                finishRtpTeleport(player, target, spot, location, token, release, reloadEpoch);
            });
        } catch (Throwable t) {
            release.run();
        }
    }

    /**
     * P1-01：每世界倒计时结束后的强制门禁。
     *
     * <p>倒计时可能等待最长 3600 秒，期间目标脚/头/5x5 净空、支撑地面、液体/危险方块
     * 或世界加载状态都可能变化。此处先在实体线程复核重载代次/权限/经济等准入，再回到
     * 目标区块所属线程重新执行与立即传送完全相同的 {@link SafetyGate#inspectLocalAsync}
     * （中心列、脚/头净空、5x5 邻列、液体/危险方块、高度边界与边界留白），最后才回实体
     * 线程按最新 groundY 重建 Location 并进入扣费/传送。任何一步失败都必须释放点池令牌
     * 与区块票据且不扣费、不传送；Folia 下所有方块读取都经区块调度，不跨区域访问。</p>
     */
    private void recheckDelayedLandingThenFinish(Player player, Target target, PoolSpot spot,
                                                 Object token, Runnable release, long reloadEpoch) {
        if (player == null || !player.isOnline() || !pools.owns(player.getUniqueId(), token)) {
            release.run();
            return;
        }
        String rejection = finalAdmission(player, target, reloadEpoch);
        if (rejection != null) {
            release.run();
            if (!rejection.isEmpty()) notifyErrorBody(player, rejection);
            return;
        }
        World world = Bukkit.getWorld(spot.world());
        if (world == null) {
            release.run();
            notifyErrorKey(player, "rtp.world-not-loaded", "目标世界未加载：{world}",
                    "world", spot.world());
            return;
        }
        int blockX = (int) Math.floor(spot.x());
        int blockZ = (int) Math.floor(spot.z());
        int chunkX = blockX >> 4;
        int chunkZ = blockZ >> 4;
        if (world.isChunkLoaded(chunkX, chunkZ)) {
            scheduleDelayedLandingCheck(player, target, spot, token, world,
                    blockX, blockZ, release, reloadEpoch);
            return;
        }
        CompletableFuture<Chunk> chunkFuture;
        try {
            chunkFuture = world.getChunkAtAsync(chunkX, chunkZ, true);
        } catch (Throwable t) {
            // Spigot/旧端没有异步加载：仍按区块线程调度，SafetyGate 的 isChunkLoaded
            // 检查会 fail-closed 拒绝，不会在主线程同步读方块。
            scheduleDelayedLandingCheck(player, target, spot, token, world,
                    blockX, blockZ, release, reloadEpoch);
            return;
        }
        chunkFuture.orTimeout(CHUNK_LOAD_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .whenComplete((chunk, chunkError) -> {
                    if (chunkError != null || chunk == null) {
                        release.run();
                        notifyErrorKey(player, "rtp.chunk-load-failed",
                                "落点区块加载失败，请稍后再试");
                        return;
                    }
                    if (!player.isOnline() || !pools.owns(player.getUniqueId(), token)) {
                        release.run();
                        return;
                    }
                    scheduleDelayedLandingCheck(player, target, spot, token, world,
                            blockX, blockZ, release, reloadEpoch);
                });
    }

    private void scheduleDelayedLandingCheck(Player player, Target target, PoolSpot spot,
                                             Object token, World world, int blockX, int blockZ,
                                             Runnable release, long reloadEpoch) {
        try {
            scheduler.runAtChunk(world, blockX >> 4, blockZ >> 4, () -> {
                if (!player.isOnline() || !pools.owns(player.getUniqueId(), token)) {
                    release.run();
                    return;
                }
                CompletableFuture<SafetyGate.LocalCheck> future;
                try {
                    future = safety.inspectLocalAsync(world, blockX, blockZ,
                            target.region().minY(), target.region().maxY(), scheduler);
                } catch (Throwable t) {
                    release.run();
                    notifyErrorKey(player, "rtp.terrain-changed",
                            "落点地形已经变化，请重新随机传送");
                    return;
                }
                future.whenComplete((check, error) -> {
                    if (error != null || check == null || !check.safe()) {
                        release.run();
                        notifyErrorKey(player, "rtp.terrain-changed",
                                "落点地形已经变化，请重新随机传送");
                        return;
                    }
                    int groundY = check.groundY();
                    try {
                        scheduler.runAtEntity(player, () -> {
                            if (!player.isOnline() || !pools.owns(player.getUniqueId(), token)) {
                                release.run();
                                return;
                            }
                            World currentWorld = Bukkit.getWorld(spot.world());
                            if (currentWorld == null) {
                                release.run();
                                notifyErrorKey(player, "rtp.world-not-loaded",
                                        "目标世界未加载：{world}", "world", spot.world());
                                return;
                            }
                            double feetY = SafetyGate.standingY(groundY);
                            if (!SafetyGate.fitsWorldFeet(currentWorld, feetY)) {
                                release.run();
                                notifyErrorKey(player, "rtp.out-of-range",
                                        "落点超出世界范围或边界");
                                return;
                            }
                            Location fresh = new Location(currentWorld, spot.x(), feetY, spot.z(),
                                    spot.yaw(), spot.pitch());
                            finishRtpTeleport(player, target, spot, fresh, token,
                                    release, reloadEpoch);
                        });
                    } catch (Throwable t) {
                        release.run();
                    }
                });
            });
        } catch (Throwable t) {
            release.run();
            notifyErrorKey(player, "rtp.start-failed", "随机传送启动失败，请稍后再试");
        }
    }

    /** 倒计时结束或无需等待时的真正传送阶段：再次准入、触发事件、扣费并传送。 */
    private void finishRtpTeleport(Player player, Target target, PoolSpot spot, Location location,
                                   Object token, Runnable release, long reloadEpoch) {
        if (!player.isOnline() || !pools.owns(player.getUniqueId(), token)) {
            release.run();
            return;
        }
        String rejection = finalAdmission(player, target, reloadEpoch);
        if (rejection != null) {
            release.run();
            if (!rejection.isEmpty()) notifyErrorBody(player, rejection);
            return;
        }
        XrWarpPreTeleportEvent preEvent = new XrWarpPreTeleportEvent(
                player, location, target.regionId(), target.displayName());
        try {
            Bukkit.getPluginManager().callEvent(preEvent);
        } catch (Throwable t) {
            Bukkit.getLogger().log(Level.WARNING, "XrWarp 传送前事件监听器执行异常", t);
        }
        if (preEvent.isCancelled()) {
            release.run();
            if (player.isOnline()) notifyErrorKey(player, "rtp.cancelled", "随机传送已取消");
            return;
        }
        boolean animationAllowed = !config.animationDisabledForWorld(
                target.regionId(), target.region().world());
        final double cost = effectiveCost(target);
        try {
            teleport.teleport(player, location, cost, finalCooldown(player),
                    animationAllowed, () -> {
                        // 只有真正传送成功才记入间距窗口；扣费失败/传送被拒不能污染后续落点。
                        pools.noteHanded(spot);
                        release.run();
                        try {
                            Bukkit.getPluginManager().callEvent(new XrWarpPostTeleportEvent(
                                    player, location, target.regionId(), target.displayName()));
                        } catch (Throwable t) {
                            Bukkit.getLogger().log(Level.WARNING, "XrWarp 传送后事件监听器执行异常", t);
                        }
                        if (player.isOnline()) {
                            notifyOkKey(player, "rtp.success",
                                    "已随机传送到 {target}（{x}, {z}）",
                                    "target", target.displayName(),
                                    "x", Math.round(spot.x()), "z", Math.round(spot.z()));
                        }
                    }, () -> {
                        release.run();
                        if (player.isOnline()) {
                            // 免费服不该看到“费用已退回”；收费服必须明确告知已退款，避免玩家以为钱白扣。
                            if (cost > 0) {
                                notifyErrorKey(player, "rtp.failed-refunded",
                                        "随机传送失败，费用已退回");
                            } else {
                                notifyErrorKey(player, "rtp.failed", "随机传送失败，请稍后再试");
                            }
                        }
                    });
        } catch (Throwable t) {
            // teleport() 在极端情况下（经济/调度器实现异常）可能直接抛出；
            // 这里必须自行归还点池令牌，否则该玩家会一直卡在“正在传送”。
            release.run();
            notifyErrorKey(player, "rtp.start-failed", "随机传送启动失败，请稍后再试");
        }
    }

    /** 交付前快速复核（实体线程）：重载代数、模块开关、权限与 provider 要求。 */
    private String rejectFinal(Player player, long reloadEpoch) {
        if (!player.isOnline()) return "";
        if (config.reloadEpoch() != reloadEpoch) {
            return Messages.body("rtp.reloaded", "配置已重载，请重新发起随机传送");
        }
        if (!config.rtpEnabled()) return Messages.body("rtp.module-disabled", "随机传送模块已关闭");
        if (!player.hasPermission("xrwarp.rtp")) return Messages.body("rtp.no-permission", "你没有随机传送权限");
        if (config.requireProvider() && !registry.hasAvailableProvider()) {
            return Messages.body("rtp.no-provider", "服务器未检测到可用的领地插件，随机传送已暂停");
        }
        return null;
    }

    /** 最终准入全量复核：权限/模块/provider/重载 + 冷却/费用余额/战斗/坐骑/死亡。 */
    private String finalAdmission(Player player, Target target, long reloadEpoch) {
        String base = rejectFinal(player, reloadEpoch);
        if (base != null) return base;
        RegionSpec current = target == null ? null
                : findRegion(config.rtpRegions(), target.regionId());
        if (current == null || !current.world().equals(target.region().world())) {
            return Messages.body("rtp.target-unavailable", "目标区域已不可用，请重新发起随机传送");
        }
        int cooldown = finalCooldown(player);
        TeleportService.CheckResult check = teleport.precheck(player, effectiveCost(target), cooldown);
        if (!check.ok()) return check.reason();
        return null;
    }

    /** 当前世界/区域的单次 RTP 价格；worlds.yml 的 rtp-cost 优先，缺省继承全局 rtp.cost。 */
    private double effectiveCost(Target target) {
        if (target == null) return config.rtp().cost();
        return config.rtpCost(target.regionId(), target.region().world());
    }

    private int finalCooldown(Player player) {
        return config.rtp().effectiveCooldown(player::hasPermission);
    }

    /** 给点池令牌的释放动作绑定临时区块票据；重复调用只释放一次，避免误关别的尝试的票据。 */
    private Runnable withChunkTicket(Runnable release, World world, int chunkX, int chunkZ) {
        ChunkTicketLease lease = ChunkTicketLease.acquire(scheduler, world, chunkX, chunkZ);
        AtomicBoolean once = new AtomicBoolean();
        return () -> {
            if (!once.compareAndSet(false, true)) return;
            try {
                release.run();
            } finally {
                lease.close();
            }
        };
    }

    /** 提示统一回到实体线程并通过消息中心按配置位置（聊天栏/动作栏/标题）发送。 */
    private void notifyRendered(Player player, String rendered) {
        if (player == null || rendered == null) return;
        try {
            scheduler.runAtEntity(player, () -> Messages.notify(player, rendered));
        } catch (org.bukkit.plugin.IllegalPluginAccessException expectedOnDisable) {
            // 服务端关闭中调度器会拒绝任务，提示丢失不影响资源释放，也不应刷异常栈。
        } catch (RuntimeException | LinkageError suppressedError) { com.xrwarp.util.CatchLog.suppressed("RtpModule", "可选兼容或清理路径", suppressedError);
        }
    }

    private void notifyKey(Player player, String key, String fallback, Object... placeholders) {
        notifyRendered(player, Messages.msgKey(key, fallback, placeholders));
    }

    private void notifyErrorKey(Player player, String key, String fallback, Object... placeholders) {
        notifyRendered(player, Messages.errorKey(key, fallback, placeholders));
    }

    private void notifyOkKey(Player player, String key, String fallback, Object... placeholders) {
        notifyRendered(player, Messages.okKey(key, fallback, placeholders));
    }

    private void notifyErrorBody(Player player, String body) {
        notifyRendered(player, Messages.error(body));
    }

    /** 把命令参数解析成区域；RTP 永远不能解析到保留的 join 区域。 */
    private Target resolveTarget(String raw) {
        String name = raw == null ? "" : raw.trim();
        Map<String, RegionSpec> regions = config.rtpRegions();
        if (name.isEmpty()) {
            String defaultWorld = config.rtp().defaultWorld();
            if (!defaultWorld.isBlank()) name = defaultWorld;
            if (name.isBlank() || findRegion(regions, name) == null) {
                for (Map.Entry<String, XrConfig.RtpWorld> entry : config.rtp().worlds().entrySet()) {
                    if (entry.getValue().enabled() && regions.containsKey(entry.getKey())) {
                        name = entry.getKey();
                        break;
                    }
                }
            }
            if (name.isBlank() && !regions.isEmpty()) {
                name = regions.keySet().iterator().next();
            }
        }
        if (name.isBlank() || "join".equalsIgnoreCase(name)) return null;
        RegionSpec byId = findRegion(regions, name);
        if (byId != null) return targetOf(byId);

        // 允许直接传世界名：先找 rtp.worlds 的显示世界，再找区域配置里的 world。
        for (Map.Entry<String, XrConfig.RtpWorld> entry : config.rtp().worlds().entrySet()) {
            if (entry.getValue().enabled() && entry.getValue().worldName().equalsIgnoreCase(name)) {
                RegionSpec spec = findRegion(regions, entry.getKey());
                if (spec != null) return targetOf(spec);
            }
        }
        for (RegionSpec spec : regions.values()) {
            if (spec.world().equalsIgnoreCase(name)) return targetOf(spec);
        }
        return null;
    }

    private Target targetOf(RegionSpec spec) {
        return new Target(spec.id(), spec, spec.world());
    }

    /** 区域 id 大小写不敏感；显式 rtp.regions 的 key 保留原样，但命令参数不区分大小写。 */
    private static RegionSpec findRegion(Map<String, RegionSpec> regions, String name) {
        if (regions == null || name == null) return null;
        RegionSpec direct = regions.get(name);
        if (direct != null) return direct;
        for (Map.Entry<String, RegionSpec> entry : regions.entrySet()) {
            if (entry.getKey().equalsIgnoreCase(name)) return entry.getValue();
        }
        return null;
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        if (event.getPlayer() != null) {
            UUID uuid = event.getPlayer().getUniqueId();
            engine.cancel(uuid);
            pools.releasePlayer(uuid);
        }
    }

    /** 命令补全使用；只返回 RTP 可用区域，不暴露保留的 join 池。 */
    public List<String> regionIds() {
        List<String> out = new ArrayList<>();
        for (String id : config.rtpRegions().keySet()) {
            if (!"join".equalsIgnoreCase(id)) out.add(id);
        }
        return out;
    }

    private record Target(String regionId, RegionSpec region, String displayName) {
        private Target {
            if (regionId == null || regionId.isBlank() || region == null || displayName == null) {
                throw new IllegalArgumentException("RTP 目标不完整");
            }
        }
    }
}
