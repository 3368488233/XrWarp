package com.xrwarp.animation;

import com.xrwarp.animation.camera.CameraPlanner;
import com.xrwarp.animation.camera.CameraRigs;
import com.xrwarp.animation.camera.ClientChunkCacheWarmup;
import com.xrwarp.animation.camera.NmsVersionAdapter;
import com.xrwarp.config.XrConfig;
import com.xrwarp.config.XrConfig.RtpAnimationSettings;
import com.xrwarp.scheduler.SchedulerAdapter;
import com.xrwarp.util.Messages;
import org.bukkit.Chunk;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.util.Vector;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerGameModeChangeEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.plugin.Plugin;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * RTP / 跨服到达动画服务。
 *
 * <p>负责动画状态机（预加载 → 升空 → 顶点等待客户端 → 垂直下降）与 Bukkit 事件兼容层。
 * 原本集中在本类的四块职责已拆成独立协作类，公开 API 与行为保持不变：
 * <ul>
 *   <li>{@link AnimationPolicyEvaluator}：策略对象构造与启动前合法性判定；</li>
 *   <li>{@link AnimationCameraController}：包相机/实体相机/玩家视角的创建、移动、清理；</li>
 *   <li>{@link AnimationWatchdog}：活跃注册表、watchdog tick 预算、取消/关服与结算收口；</li>
 *   <li>{@link AnimationStateRecovery}：中断恢复记录、玩家原始状态还原与落点补传；</li>
 * </ul>
 * 单次动画的运行时数据在 {@link AnimationSession}，避免再次膨胀成上帝类。</p>
 *
 * <p>流程约束：动画开始前先异步加载目的地区块，绝不主线程同步取区块；全程用缓动曲线
 * 逐 tick 传送移动玩家或相机；任何外部传送、退出、关服或异常都会先清理相机和状态，
 * 绝不把玩家留在旁观者模式。</p>
 */
public final class RtpAnimationService implements Listener {

    /** 只允许一个玩家同时存在一个动画，避免重复 RTP 把相机状态叠在一起。 */
    static final String BYPASS_PERMISSION = "xrwarp.rtp.animation.bypass";
    /** 第三方插件传送动画的跳过权限；与 RTP 的分开，避免给一个人关动画要改两处。 */
    static final String INTEGRATION_BYPASS_PERMISSION = "xrwarp.animation.bypass";
    /** 起飞下压必须在升空前多少比例内完成；余下时间保持稳定俯视地面。 */
    private static final double TAKEOFF_LOOK_WINDOW = 0.72;
    /** 下降段最终俯仰角：保持向下看落点，落地前 28% 再平滑回正。 */
    private static final float DESCENT_PITCH = 60.0f;
    /** 下降段最后多少比例用于从俯视落点拉平到目标俯仰角。 */
    private static final double DESCENT_LEVEL_START = 0.72;
    /** 目的地预加载期间每 tick 最多发给客户端的区块包数，避免起飞同一 tick 一次性砸包掉帧。 */
    private static final int WARMUP_CHUNKS_PER_TICK = 8;
    private final Plugin plugin;
    private final SchedulerAdapter scheduler;
    private final Logger logger;
    private final AnimationPolicyEvaluator policyEvaluator;
    private final AnimationCameraController cameraController;
    private final AnimationStateRecovery stateRecovery;
    private final AnimationWatchdog watchdog;

    public RtpAnimationService(Plugin plugin, XrConfig config, SchedulerAdapter scheduler,
                               AnimationRecovery recovery) {
        this.plugin = plugin;
        this.scheduler = scheduler;
        this.logger = plugin.getLogger();
        this.policyEvaluator = new AnimationPolicyEvaluator(config, scheduler, logger);
        this.stateRecovery = new AnimationStateRecovery(recovery, logger);
        this.cameraController = new AnimationCameraController(plugin, logger, stateRecovery);
        this.watchdog = new AnimationWatchdog(config, scheduler, cameraController, stateRecovery,
                this::releaseChunkWarmup, this::unpinPreloadChunks, logger);
        if (CameraRigs.available(plugin)) {
            logger.info("PacketEvents 包相机已启用：" + CameraRigs.status(plugin)
                    + "；AUTO/PACKET 模式会优先使用客户端假相机。");
        }
        NmsVersionAdapter.Probe probe = NmsVersionAdapter.probe(plugin);
        if (!probe.available()) logger.warning("NMS 能力探测失败，动画关闭并回退普通传送：" + probe.reason());
    }

    /**
     * 动画策略：RTP 与第三方插件传送的差异都在这里，引擎主体不区分调用方。
     *
     * @param requireEnabled 是否受 {@code rtp.animation.enabled} 总开关约束（RTP 是，第三方不是）
     * @param sameWorldOnly  是否只允许同世界完整动画
     * @param arrivalOnly    只播“到达后下降”：玩家直接出现在目的地上空，跳过升空段
     * @param bypassPermission 跳过动画的权限节点
     */
    public record Policy(boolean requireEnabled, boolean sameWorldOnly, boolean arrivalOnly,
                         String bypassPermission) {
    }

    /** RTP 自己的策略：跟随 rtp.animation 总开关、同世界、完整动画。 */
    private Policy rtpPolicy() {
        return policyEvaluator.rtpPolicy();
    }

    /**
     * 第三方插件（CMI/MV）的策略：由 integrations 段单独开关，视觉参数共用 rtp.animation。
     *
     * @param arrivalOnly true 表示跨世界只播到达下降；false 表示同世界完整动画
     */
    public Policy integrationPolicy(boolean arrivalOnly) {
        return policyEvaluator.integrationPolicy(arrivalOnly);
    }

    /**
     * 尝试启动动画。返回 false 表示没有接管，调用方应直接传送；
     * 返回 true 表示动画已启动，最终只能通过 callback 的 completed/fallback/failed 结算。
     */
    public boolean play(Player player, Location destination, Callback callback) {
        return play(player, destination, callback, rtpPolicy());
    }

    public boolean play(Player player, Location destination, Callback callback, Policy policy) {
        if (callback == null) return false;
        if (!NmsVersionAdapter.probe(plugin).available()) return false;
        AnimationPolicyEvaluator.Decision decision = policyEvaluator.evaluate(
                player, destination, policy, watchdog.shuttingDown());
        if (decision == null) return false;

        AnimationSession animation = new AnimationSession(player, destination.clone(),
                decision.anchor(), decision.settings(), callback, decision.eyeHeight(),
                decision.sameWorld(), decision.destinationLoaded(), decision.arrivalOnly());
        if (!watchdog.register(animation)) return false;
        try {
            // 超远距离时目标区块通常已被服务端卸载。先在后台把它加载好，再进入
            // 旁观者/相机状态；否则顶点传送会因为目标区块未就绪而失败，动画只能
            // 回退成“直接落地”，玩家就看不到下降。Paper 的异步接口可用时才走这里，
            // Folia 不跨区域预加载，保留玩家视角 + 顶点有限等待方案。
            // 点池只保证“中心区块”在内存里，周围预加载邻区块往往还没生成。
            // 如果只等中心就升空，客户端到达落点上方后要现生成 24 个邻区块，
            // 表现就是整段天空冻结、最后突然出现地形。这里把预加载半径内全部区块预生成完
            // 再起飞；玩家在起点地面等待，看到的是聊天提示，不是天空卡死。
            int radius = Math.max(0, decision.settings().preloadChunkRadius());
            boolean areaLoaded = decision.destinationLoaded() && isAreaLoaded(
                    decision.destinationWorld(), destination.getBlockX() >> 4,
                    destination.getBlockZ() >> 4, radius);
            if (!scheduler.isFolia() && decision.sameWorld()
                    && (!decision.destinationLoaded() || !areaLoaded)) {
                if (!beginPreload(animation)) {
                    watchdog.failStart(animation);
                    return false;
                }
                return true;
            }
            if (!start(animation)) {
                watchdog.failStart(animation);
                return false;
            }
            return true;
        } catch (Throwable t) {
            watchdog.failStart(animation);
            logger.log(Level.WARNING, "RTP 传送动画启动失败，已回退普通传送：" + player.getName(), t);
            return false;
        }
    }

    /**
     * 单次动画的理论最坏 tick 数，供 TeleportService 设置 watchdog。
     *
     * <p>不能只用 {@code totalTicks()}：超远距离还要叠加目的地区块异步预加载（最多 400 tick）
     * 和顶点客户端区块就绪门（最多 260 tick）。只按动画时长设 watchdog，会在等待客户端
     * 加载时被误判为卡死并强制取消。</p>
     */
    public int maximumTicks() {
        return watchdog.maximumTicks();
    }

    /** PacketEvents 包相机是否可用；状态命令和文档用它显示真实环境。 */
    public boolean packetCameraAvailable() {
        // 不缓存构造时的结果：PacketEvents 可能在 XrWarp 之后加载/重载，
        // 软依赖必须每次按当前插件状态判断，否则 AUTO 会永远退回真实相机。
        return CameraRigs.available(plugin);
    }

    /** 供 /xrwarpadmin status 显示；未安装时是“未安装”。 */
    public String cameraStatus() {
        return CameraRigs.status(plugin);
    }

    /** 该玩家是否正在播放动画；第三方传送拦截用它避免叠加两段动画。 */
    public boolean isAnimating(UUID uuid) {
        return watchdog.isAnimating(uuid);
    }

    /** 按 UUID 取消；watchdog 没有 Player 引用时使用，避免主线程外查玩家。 */
    public void cancel(UUID uuid) {
        watchdog.cancel(uuid);
    }

    /** 插件关闭时把所有进行中的动画直接完成到目的地并恢复状态。 */
    public void shutdown() {
        watchdog.shutdown();
    }
    private boolean start(AnimationSession animation) {
        Player player = animation.player;
        if (animation.finished || animation.recoveryPending || animation.started) return false;
        // 预加载完成后只复核落点脚/头附近净空。树叶允许穿过，树干/石头拒绝；
        // 森林、蘑菇岛等落点上方的树冠不应该让整次动画退回瞬移。
        if (animation.destinationLoaded && !AnimationColumns.hasLandingColumn(
                animation.destination.getWorld(), animation.destination.getX(),
                animation.destination.getZ(), animation.destination.getY(),
                animation.destination.getY() + 4.0)) {
            return false;
        }
        if (player.isInsideVehicle()) {
            player.leaveVehicle();
            if (player.isInsideVehicle()) return false;
        }
        if (player.isSleeping()) {
            try {
                player.wakeup(false);
            } catch (RuntimeException | LinkageError suppressedError) {
                com.xrwarp.util.CatchLog.suppressed("RtpAnimationService", "可选兼容或清理路径", suppressedError);
                // 唤醒失败不阻断动画；玩家仍在原位置，后续安全检查会兜底。
            }
        }
        if (player.isGliding()) {
            try {
                player.setGliding(false);
            } catch (RuntimeException | LinkageError suppressedError) {
                com.xrwarp.util.CatchLog.suppressed("RtpAnimationService", "可选兼容或清理路径", suppressedError);
                // 部分版本对非滑翔状态调用会抛异常，忽略即可。
            }
        }

        double cameraDistance = animation.sameWorld
                ? Math.sqrt(animation.anchor.distanceSquared(animation.destination))
                : Double.MAX_VALUE;
        CameraPlanner.Choice cameraChoice = CameraPlanner.choose(
                animation.settings.cameraMode(), packetCameraAvailable(), animation.sameWorld,
                animation.arrivalOnly, animation.destinationLoaded, cameraDistance);
        if (cameraChoice == CameraPlanner.Choice.UNAVAILABLE) return false;
        // AUTO 在目的地区块未加载时改用玩家视角；ENTITY 模式未预加载则直传，避免黑屏。
        if (!animation.destinationLoaded
                && animation.settings.cameraMode() == RtpAnimationSettings.CameraMode.ENTITY) {
            return false;
        }
        // 中断恢复记录异步落盘：先不改任何玩家状态；落盘成功回调后回到玩家实体线程再启动。
        animation.recoveryPending = true;
        boolean accepted = stateRecovery.beginAsync(animation, persisted ->
                scheduleRecoveryReady(animation, cameraChoice, persisted));
        if (!accepted) {
            animation.recoveryPending = false;
            return false;
        }
        return true;
    }

    private void scheduleRecoveryReady(AnimationSession animation,
                                       CameraPlanner.Choice cameraChoice, boolean persisted) {
        animation.recoveryPending = false;
        Runnable continuation = () -> {
            if (animation.finished || !watchdog.owns(animation)) return;
            if (!persisted || !animation.player.isOnline()) {
                watchdog.abort(animation, AnimationAbortMode.FALLBACK);
                return;
            }
            try {
                if (!continueStart(animation, cameraChoice)) {
                    watchdog.abort(animation, AnimationAbortMode.FALLBACK);
                }
            } catch (Throwable t) {
                logger.log(Level.WARNING, "RTP 传送动画启动失败，已回退普通传送："
                        + animation.player.getName(), t);
                watchdog.abort(animation, AnimationAbortMode.FALLBACK);
            }
        };
        try {
            scheduler.runAtEntity(animation.player, continuation);
        } catch (Throwable t) {
            watchdog.abort(animation, AnimationAbortMode.FALLBACK);
        }
    }

    /** 中断恢复记录落盘成功后，在玩家实体/全局线程继续修改状态并启动动画。 */
    private boolean continueStart(AnimationSession animation, CameraPlanner.Choice cameraChoice) {
        Player player = animation.player;
        // 从这里开始才会真正写入玩家状态；此前启动失败只清理恢复记录，不能重置
        // 玩家的速度、下落距离和朝向，否则一次被拒绝的动画也会产生可感知的副作用。
        animation.stateDirty = true;
        boolean wantEntity = cameraChoice == CameraPlanner.Choice.ENTITY;
        if (wantEntity) {
            animation.setGameModeInternal(GameMode.SPECTATOR);
            if (player.getGameMode() != GameMode.SPECTATOR) return false;
        } else {
            player.setAllowFlight(true);
            try {
                player.setFlying(true);
            } catch (RuntimeException | LinkageError suppressedError) {
                com.xrwarp.util.CatchLog.suppressed("RtpAnimationService", "可选兼容或清理路径", suppressedError);
                // 部分服务端在非创造模式设置飞行会抛异常；传送仍然可用。
            }
        }
        player.setWalkSpeed(0.0f);
        player.setFlySpeed(0.0f);
        player.setVelocity(new Vector(0, 0, 0));
        player.setFallDistance(0.0f);
        try {
            // 动画期间关闭玩家物理，避免服务端把逐 tick 传送当成自由落体/移动。
            player.setNoPhysics(true);
            player.setGravity(false);
            // 动画期间玩家可能在半空、旁观或关闭物理，仍可能被怪物/爆炸伤害；
            // 一旦死亡会中断动画并进入重生流程。统一设为无敌，结束时恢复原状态。
            player.setInvulnerable(true);
        } catch (RuntimeException | LinkageError suppressedError) {
            com.xrwarp.util.CatchLog.suppressed("RtpAnimationService", "可选兼容或清理路径", suppressedError);
            // 低版本没有该 API 时仍能播放动画，只是可能产生移动警告。
        }

        // 到达型动画（第三方插件跨世界传送）：不做升空、不做相机，直接从目的地上空下降。
        // 玩家此时还在源世界，enterApexDirect 会把他送到目的地上空；跨世界客户端必先进加载画面，
        // 所以只保留到达后的下降，随后的 TOP_HOLD 会等区块和客户端收包就绪。
        if (animation.arrivalOnly) {
            animation.entityMode = false;
            enterApexDirect(animation);
            animation.started = true;
            animation.preparing = false;
            if (animation.settings.sound()) cameraController.playSound(animation, true);
            watchdog.scheduleNext(animation, this::step);
            return true;
        }

        if (cameraChoice == CameraPlanner.Choice.PACKET) cameraController.startPacketCamera(animation);
        if (wantEntity && !cameraController.startEntityCamera(animation)) return false;

        // 玩家视角动画没有旁观者相机，客户端仍会渲染第一人称手和 HUD。
        // 装了 PacketEvents 时只伪发客户端旁观模式做“干净画面”，不改服务端游戏模式；
        // 没装或发包失败就保持原样，不影响动画。
        cameraController.attachHudMaskIfNeeded(animation);

        // 万格同世界动画：升空阶段把落点已预加载的周边区块提前送进客户端
        // 临时放大的区块缓存，顶点直切过去时落点地形已经在内存里，不再先看到
        // 一片空白再慢慢长出来；动画结算/中断时再恢复原缓存半径。
        if (animation.sameWorld && animation.chunkWarmup == null) {
            animation.chunkWarmup = ClientChunkCacheWarmup.start(
                    player, animation.destination, animation.settings.preloadChunkRadius());
        }

        animation.phase = AnimationPhase.ASCENT;
        animation.phaseTick = 0;
        animation.started = true;
        animation.preparing = false;
        if (animation.settings.sound()) cameraController.playSound(animation, true);
        watchdog.scheduleNext(animation, this::step);
        return true;
    }

    /**
     * 后台加载目的地区块，加载完成后再真正启动动画。
     *
     * <p>这是超远距离 RTP 的关键：目标点可能距玩家 1 万格，区块在点池校验后已经被
     * 服务端卸载。若直接在顶点把玩家传送到目标上空，服务端会因为区块未就绪而拒绝
     * 那次传送，动画只能回退直传，玩家看到的就是“升空后瞬间落地”。先异步加载区块，
     * 再做顶点传送，既保留下降镜头，也不在主线程做同步区块 I/O。</p>
     *
     * <p>超时/加载失败会安全回退到普通传送；不会把玩家留在旁观者状态。</p>
     */
    private boolean beginPreload(AnimationSession animation) {
        World world = animation.destination.getWorld();
        if (world == null) return false;
        animation.preparing = true;
        int centerX = animation.destination.getBlockX() >> 4;
        int centerZ = animation.destination.getBlockZ() >> 4;
        int radius = Math.max(0, animation.settings.preloadChunkRadius());
        // 在等待异步预加载的几秒里，逐 tick 把已经加载好的落点区块少量发给客户端；
        // 不要等 preload 完成、起飞同一 tick 再一次发完 289 个包，否则客户端解码和
        // 光照更新会正好压在起飞首帧上，造成肉眼可见的起飞掉帧。
        if (animation.sameWorld) {
            animation.chunkWarmup = ClientChunkCacheWarmup.prepare(
                    animation.player, animation.destination, radius);
            if (animation.chunkWarmup != null) startWarmupTimer(animation);
        }
        List<CompletableFuture<Chunk>> futures = new ArrayList<>();
        try {
            for (int dx = -radius; dx <= radius; dx++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    final int chunkX = centerX + dx;
                    final int chunkZ = centerZ + dz;
                    CompletableFuture<Chunk> future = world.getChunkAtAsync(chunkX, chunkZ, true);
                    futures.add(future);
                    // 区块生成完立即在主线程挂插件区块票据：异步 getChunkAtAsync
                    // 完成后并不会一直持有区块，预加载半径内还没全部生成完，先完成的区块
                    // 就可能被卸载，顶点传送时服务端又得重新加载，表现为空白更久。
                    future.whenComplete((chunk, error) -> {
                        if (error != null || chunk == null) return;
                        try {
                            scheduler.runAtEntity(animation.player,
                                    () -> pinPreloadChunk(animation, world, chunkX, chunkZ));
                        } catch (RuntimeException | LinkageError suppressedError) {
                            com.xrwarp.util.CatchLog.suppressed("RtpAnimationService", "可选兼容或清理路径", suppressedError);
                            // 玩家已离线/插件正在关闭：无需补票据，后续流程会正常清理。
                        }
                    });
                }
            }
        } catch (Throwable t) {
            logger.log(Level.FINE, "RTP 目的地区块异步预加载不可用", t);
            animation.preparing = false;
            return false;
        }
        // 必须等预加载半径内全部完成，而不是中心区块一好就起飞。中心先完成就起飞，
        // 客户端到达后仍要等邻区块生成，正是“天空卡住十几秒”的来源。
        CompletableFuture<Void> all = CompletableFuture.allOf(
                futures.toArray(new CompletableFuture<?>[0]));
        all.whenComplete((ignored, error) -> {
            if (animation.finished || !animation.preparing) return;
            boolean loaded = error == null;
            try {
                scheduler.runAtEntity(animation.player,
                        () -> finishPreload(animation, loaded));
            } catch (Throwable t) {
                logger.log(Level.FINE, "RTP 预加载完成但无法回到实体线程", t);
            }
        });
        try {
            // 预生成多个区块可能比单区块慢，上限 20 秒；仍然失败就回退直传。
            scheduler.runLater(() -> {
                if (animation.finished || !animation.preparing) return;
                if (!animation.prepareSettled.compareAndSet(false, true)) return;
                animation.preparing = false;
                try {
                    scheduler.runAtEntity(animation.player,
                            () -> watchdog.abort(animation, AnimationAbortMode.FALLBACK));
                } catch (Throwable t) {
                    logger.log(Level.FINE, "RTP 预加载超时清理失败", t);
                }
            }, AnimationWatchdog.PRELOAD_TIMEOUT_TICKS);
        } catch (Throwable t) {
            animation.preparing = false;
            return false;
        }
        return true;
    }

    /** 预加载期间每 tick 给客户端补发少量落点区块包，发完自动停表。 */
    private void startWarmupTimer(AnimationSession animation) {
        Runnable holder = scheduler.runTimer(() -> {
            ClientChunkCacheWarmup warmup = animation.chunkWarmup;
            if (animation.finished || warmup == null || warmup.isComplete()) {
                cancelWarmupTimer(animation);
                return;
            }
            warmup.sendBatch(WARMUP_CHUNKS_PER_TICK);
            if (warmup.isComplete()) cancelWarmupTimer(animation);
        }, 1L, 1L);
        animation.warmupTimer = holder;
    }
    private void cancelWarmupTimer(AnimationSession animation) {
        Runnable timer = animation.warmupTimer;
        animation.warmupTimer = null;
        if (timer == null) return;
        try {
            timer.run();
        } catch (RuntimeException | LinkageError suppressedError) {
            com.xrwarp.util.CatchLog.suppressed("RtpAnimationService", "可选兼容或清理路径", suppressedError);
            // 定时器已结束或插件正在卸载：无需额外处理。
        }
    }

    /** 给已生成的落点预加载区块挂插件票据，防止在动画开始前被服务端卸载。 */
    @SuppressWarnings("deprecation")
    private void pinPreloadChunk(AnimationSession animation, World world, int chunkX, int chunkZ) {
        if (animation.finished || !watchdog.owns(animation)) return;
        if (animation.phase == AnimationPhase.TOP_HOLD || animation.phase == AnimationPhase.DESCENT) return;
        long key = packChunkKey(chunkX, chunkZ);
        if (!animation.pinnedChunks.add(key)) return;
        // 不在主线程触发同步区块加载：只给此刻仍在内存里的区块补票据；
        // 万一已被卸载就放弃这个区块，动画照常继续，绝不卡主线程。
        if (!world.isChunkLoaded(chunkX, chunkZ)) {
            animation.pinnedChunks.remove(key);
            return;
        }
        try {
            if (!world.addPluginChunkTicket(chunkX, chunkZ, plugin)) animation.pinnedChunks.remove(key);
        } catch (Throwable t) {
            animation.pinnedChunks.remove(key);
            logger.log(Level.FINE, "RTP 预加载区块票据挂载失败", t);
        }
    }

    /** 释放预加载区块票据；正常由玩家自身区块追踪接管，失败/中断路径避免区块泄漏。 */
    @SuppressWarnings("deprecation")
    private void unpinPreloadChunks(AnimationSession animation) {
        if (animation.pinnedChunks.isEmpty()) return;
        World world = animation.destination.getWorld();
        if (world != null) {
            for (long key : animation.pinnedChunks) {
                int chunkX = (int) (key >> 32);
                int chunkZ = (int) key;
                try {
                    world.removePluginChunkTicket(chunkX, chunkZ, plugin);
                } catch (RuntimeException | LinkageError suppressedError) {
                    com.xrwarp.util.CatchLog.suppressed("RtpAnimationService", "可选兼容或清理路径", suppressedError);
                    // 世界已卸载或插件关闭中：票据随世界/插件清理。
                }
            }
        }
        animation.pinnedChunks.clear();
    }
    private static long packChunkKey(int chunkX, int chunkZ) {
        return ((long) chunkX << 32) | (chunkZ & 0xffffffffL);
    }

    /** 目标预加载半径内区块是否全部已经在服务端内存里。 */
    private static boolean isAreaLoaded(World world, int centerX, int centerZ, int radius) {
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                if (!world.isChunkLoaded(centerX + dx, centerZ + dz)) return false;
            }
        }
        return true;
    }

    /** 区块预加载结果只在玩家实体线程处理，确保所有 Bukkit 玩家操作线程安全。 */
    private void finishPreload(AnimationSession animation, boolean loaded) {
        if (animation.finished || !animation.preparing) return;
        if (!animation.prepareSettled.compareAndSet(false, true)) return;
        animation.preparing = false;
        if (!loaded || !animation.player.isOnline()) {
            watchdog.abort(animation, AnimationAbortMode.FALLBACK);
            return;
        }
        animation.destinationLoaded = true;
        cancelWarmupTimer(animation);
        if (animation.chunkWarmup != null) {
            // 预加载刚完成时可能还有最后几个区块没轮到定时器发送；补发剩余区块。
            animation.chunkWarmup.flush();
            if (animation.chunkWarmup.sentCount() == 0) {
                // 一个区块都没发出去（例如所有区块在预加载完成前就被卸载）：
                // 释放放大半径，交给 start() 的常规预热路径重试。
                animation.chunkWarmup.restore();
                animation.chunkWarmup = null;
            }
        }
        if (!AnimationColumns.hasAirColumn(animation.destination.getWorld(),
                animation.destination.getX(), animation.destination.getZ(),
                animation.destination.getY(),
                animation.destination.getY() + animation.totalHeight + 2.0)) {
            watchdog.abort(animation, AnimationAbortMode.FALLBACK);
            return;
        }
        try {
            if (!start(animation)) watchdog.abort(animation, AnimationAbortMode.FALLBACK);
        } catch (Throwable t) {
            logger.log(Level.WARNING, "RTP 预加载后启动动画失败：" + animation.player.getName(), t);
            watchdog.abort(animation, AnimationAbortMode.FALLBACK);
        }
    }
    private void step(AnimationSession animation) {
        if (animation.finished || !watchdog.owns(animation)) return;
        if (!animation.player.isOnline()) {
            watchdog.abort(animation, AnimationAbortMode.FAIL);
            return;
        }
        try {
            boolean schedule = switch (animation.phase) {
                case ASCENT -> stepAscent(animation);
                case TOP_HOLD -> stepTopHold(animation);
                case DESCENT -> stepDescent(animation);
            };
            if (schedule && !animation.finished) watchdog.scheduleNext(animation, this::step);
        } catch (Throwable t) {
            logger.log(Level.WARNING, "RTP 传送动画执行失败，回退普通传送：" + animation.player.getName(), t);
            watchdog.abort(animation, AnimationAbortMode.FALLBACK);
        }
    }
    private boolean stepAscent(AnimationSession animation) {
        animation.phaseTick++;
        int totalTicks = animation.ascentTicks;
        double progress = Math.min(1.0, animation.phaseTick / (double) totalTicks);
        // 整段升空只跑一条缓动曲线，不在每个 segment 边界把速度归零。
        // 分段播放会在 20/40/60 格处各停一下，看起来像三级电梯。
        double feetY = animation.anchor.getY()
                + animation.totalHeight * AnimationMath.ease(animation.settings.easing(), progress);
        float yaw = animation.fixedYaw;
        float pitch = animation.fixedPitch;
        boolean explicitView = false;
        if (animation.settings.lockView()) {
            if (animation.takeoffLookActive) {
                // 一边升空一边下压：从起飞前的真实俯仰角平滑压到 takeoff-look-pitch，
                // 在升空前 72% 内完成，之后保持俯视地面直到顶点，不抬头、不看天。
                double lookBlend = Math.min(1.0,
                        animation.phaseTick / (double) takeoffLookTicks(animation, totalTicks));
                pitch = (float) AnimationMath.lerp(animation.takeoffStartPitch,
                        animation.fixedPitch, lookBlend, RtpAnimationSettings.Easing.SMOOTHSTEP);
            }
            explicitView = true;
        }
        if (explicitView) {
            cameraController.moveAt(animation, animation.anchor.getWorld(),
                    animation.anchor.getX(), feetY, animation.anchor.getZ(), yaw, pitch);
        } else {
            cameraController.moveAt(animation, animation.anchor.getWorld(),
                    animation.anchor.getX(), feetY, animation.anchor.getZ());
        }
        if (progress < 1.0) return true;
        animation.phaseTick = 0;
        // 升空到顶后保持同一俯视朝向与俯仰角，直接切到落点正上方；不转向天空，
        // 不做天空停留，也不额外低头，看到落点地形后由顶点门进入垂直下降。
        enterApexDirect(animation);
        return true;
    }

    /**
     * 起飞下压占用的 tick 数：限制在升空前 72% 内完成，至少 1 tick；
     * 这样无论 takeoff-look-ms 配得多长，后半段都能稳定俯视地面。
     */
    private static int takeoffLookTicks(AnimationSession animation, int totalAscentTicks) {
        int limit = Math.max(1, (int) Math.floor(totalAscentTicks * TAKEOFF_LOOK_WINDOW));
        return Math.max(1, Math.min(animation.settings.takeoffLookTicks(), limit));
    }
    private boolean stepTopHold(AnimationSession animation) {
        animation.phaseTick++;
        // 最短停留：CONDITION 模式只有 top-hold-ms（未加载时至少 1 秒），
        // FIXED 模式保持旧的 top/far 固定停留。
        if (animation.phaseTick < animation.apexBaseHoldTicks) return true;

        // 顶点不只是“停一会”，还要等客户端真正拿到目的地周边区块并完成网格构建。
        // 超远距离时服务端预加载只保证区块在内存里，客户端仍可能停在加载画面；
        // 若此时就开始下降，客户端会把所有移动包压到加载结束后一次性应用，
        // 表现就是“顶点冻结，最后一帧直接落地”。isChunkSent 是 Paper 的发送状态，
        // 比固定等待更准；非 Paper 服务端捕获异常后按已就绪处理。
        if (!animation.clientReady) {
            if (clientChunksReady(animation)) animation.clientReadyTicks++;
            // CONDITION 到达 apexDeadline 后强制放行；FIXED 的 deadline 仍保留旧版
            // “固定停留 + 最多 260 tick 客户端等待”的语义。
            if (animation.clientReadyTicks >= AnimationSession.CLIENT_MESH_SETTLE_TICKS
                    || animation.phaseTick >= animation.apexDeadlineTicks) {
                animation.clientReady = true;
            } else {
                return true;
            }
        }
        // 目的地区块在服务端仍未加载时再等一小会；预加载成功后这段通常已经满足。
        if (!animation.destinationLoaded && animation.phaseTick < animation.apexDeadlineTicks + 60
                && !destinationChunkLoaded(animation)) {
            return true;
        }
        animation.phase = AnimationPhase.DESCENT;
        animation.phaseTick = 0;
        return true;
    }
    /** 落点周围 5×5 区块是否已经发送给该玩家；异常时按已就绪处理。 */
    private boolean clientChunksReady(AnimationSession animation) {
        try {
            int chunkX = animation.destination.getBlockX() >> 4;
            int chunkZ = animation.destination.getBlockZ() >> 4;
            for (int dx = -2; dx <= 2; dx++) {
                for (int dz = -2; dz <= 2; dz++) {
                    if (!animation.player.isChunkSent(Chunk.getChunkKey(chunkX + dx, chunkZ + dz))) return false;
                }
            }
            return true;
        } catch (RuntimeException | LinkageError suppressedError) {
            com.xrwarp.util.CatchLog.suppressed("RtpAnimationService", "可选兼容或清理路径", suppressedError);
            // Spigot 或旧 Paper 没有 isChunkSent；退回固定顶点停留，保持兼容。
            return true;
        }
    }
    /** 目标区块是否已经加载；Folia 跨区域不读目标区块状态，按固定顶点停留处理。 */
    private boolean destinationChunkLoaded(AnimationSession animation) {
        if (animation.destinationLoaded) return true;
        if (scheduler.isFolia()) return true;
        World world = animation.destination.getWorld();
        return world != null && world.isChunkLoaded(
                animation.destination.getBlockX() >> 4,
                animation.destination.getBlockZ() >> 4);
    }
    private boolean stepDescent(AnimationSession animation) {
        animation.phaseTick++;
        int totalTicks = animation.descentTicks;
        double progress = Math.min(1.0, animation.phaseTick / (double) totalTicks);
        // 整段下降只跑一条缓动曲线：起步缓慢下沉、中段加速、落地前收油，
        // 不在 segment 边界停顿，也不会出现“三级电梯”式的顿挫。
        double baseY = animation.destination.getY();
        double descendHeight = Math.max(0.0, animation.descentStartY - baseY);
        double feetY = baseY + descendHeight
                * (1.0 - AnimationMath.ease(animation.settings.easing(), progress));
        if (animation.settings.lockView()) {
            // 镜头固定在落点正上方垂直下降：前 72% 持续向下看落点，最后 28%
            // 平滑拉平到目标俯仰角，避免接地瞬间从 60° 硬切回 0°。
            float pitch;
            if (progress < DESCENT_LEVEL_START) {
                float t = (float) (progress / DESCENT_LEVEL_START);
                pitch = (float) AnimationMath.lerp(animation.descentPitch, DESCENT_PITCH,
                        t, RtpAnimationSettings.Easing.SMOOTHSTEP);
            } else {
                float t = (float) ((progress - DESCENT_LEVEL_START)
                        / (1.0 - DESCENT_LEVEL_START));
                pitch = (float) AnimationMath.lerp(DESCENT_PITCH,
                        animation.destination.getPitch(), t,
                        RtpAnimationSettings.Easing.SMOOTHSTEP);
            }
            cameraController.moveAt(animation, animation.destination.getWorld(),
                    animation.destination.getX(), feetY, animation.destination.getZ(),
                    animation.fixedYaw, pitch);
        } else {
            cameraController.moveAt(animation, animation.destination.getWorld(),
                    animation.destination.getX(), feetY, animation.destination.getZ());
        }
        if (progress < 1.0) return true;
        watchdog.finish(animation, true);
        return false;
    }
    /**
     * 直接切到落点正上方并进入顶点等待：锁视角时保持原俯视朝向与俯仰角，
     * 不播放天空转场；不锁视角或到达型动画则保持玩家当前视角垂直落地。
     */
    private void enterApexDirect(AnimationSession animation) {
        cameraController.positionAtApex(animation,
                cameraController.viewYaw(animation), cameraController.viewPitch(animation));
        // 始终先进入 TOP_HOLD：即使 top-hold-ms=0，也要经过客户端区块就绪门，
        // 否则超远距离会跳过等待直接下降，回到“顶点冻结、最后一帧落地”的老问题。
        animation.descentStartY = animation.destination.getY() + animation.totalHeight;
        animation.descentPitch = cameraController.viewPitch(animation);
        animation.phase = AnimationPhase.TOP_HOLD;
        animation.phaseTick = 0;
    }
    private void releaseChunkWarmup(AnimationSession animation) {
        cancelWarmupTimer(animation);
        if (animation.chunkWarmup == null) return;
        animation.chunkWarmup.restore();
        animation.chunkWarmup = null;
    }
    // ------------------------------------------------------------------
    // 事件兼容层：CMI 等插件也会监听这些事件，不能和它们抢玩家。
    // ------------------------------------------------------------------
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onMove(PlayerMoveEvent event) {
        if (watchdog.isEmpty()) return;
        AnimationMovementLock.enforce(watchdog.find(event.getPlayer().getUniqueId()), event);
    }
    /**
     * 外部传送优先：CMI 的 /spawn、/home、/tpa，或其他插件的传送发生时，
     * 立即中止动画并恢复原状态，让外部传送继续。这里不取消事件，避免和 CMI 打架。
     */
    @EventHandler(priority = EventPriority.LOWEST)
    public void onTeleport(PlayerTeleportEvent event) {
        if (watchdog.isEmpty()) return;
        AnimationSession animation = watchdog.find(event.getPlayer().getUniqueId());
        if (animation == null || animation.finished || animation.internalTeleport) return;
        // 预加载阶段玩家还没进入旁观者状态，外部传送直接让本次 RTP 失败即可。
        watchdog.abort(animation, AnimationAbortMode.FAIL);
    }
    /**
     * 动画期间不允许第三方改游戏模式。只拦这一段时间，不做全局禁指令；
     * 这是保持旁观者/相机状态完整的必要条件。
     */
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onGameModeChange(PlayerGameModeChangeEvent event) {
        if (watchdog.isEmpty()) return;
        AnimationSession animation = watchdog.find(event.getPlayer().getUniqueId());
        if (animation == null || animation.finished || !animation.started
                || animation.internalGameModeChange) return;
        event.setCancelled(true);
        Messages.notifyError(event.getPlayer(), "animation.game-mode-locked",
                "传送动画期间不能切换游戏模式");
    }
    /** 死亡/重生时旁观者状态不可继续；中止动画，避免重生后仍被相机抓住。 */
    @EventHandler(priority = EventPriority.LOWEST)
    public void onRespawn(PlayerRespawnEvent event) {
        if (watchdog.isEmpty()) return;
        AnimationSession animation = watchdog.find(event.getPlayer().getUniqueId());
        if (animation == null || animation.finished) return;
        watchdog.abort(animation, AnimationAbortMode.FAIL);
    }
    /**
     * 退出事件用 LOWEST，抢在 CMI 保存 last location 之前把玩家送到目的地；
     * 正常退出时玩家下次上线就在 RTP 落点，不会留在半空。
     */
    @EventHandler(priority = EventPriority.LOWEST)
    public void onQuit(PlayerQuitEvent event) {
        AnimationSession animation = watchdog.find(event.getPlayer().getUniqueId());
        if (animation == null || animation.finished) return;
        if (!animation.started) {
            // 还没开始动画就退出：不能在这里把玩家传送到目标点，按失败结算。
            watchdog.abort(animation, AnimationAbortMode.FAIL);
            return;
        }
        watchdog.complete(animation, true);
    }
    /** 动画结算回调；三个方法互斥，由动画状态机保证只调用一次。 */
    public interface Callback {
        void completed();
        void fallback();
        void failed();
    }
}
