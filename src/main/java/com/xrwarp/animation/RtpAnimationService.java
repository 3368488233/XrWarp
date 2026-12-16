package com.xrwarp.animation;

import com.xrwarp.animation.camera.CameraPlanner;
import com.xrwarp.animation.camera.CameraRig;
import com.xrwarp.animation.camera.ClientChunkCacheWarmup;
import com.xrwarp.animation.camera.CameraRigs;
import com.xrwarp.animation.camera.HudMask;
import com.xrwarp.config.XrConfig;
import com.xrwarp.config.XrConfig.RtpAnimationSettings;
import com.xrwarp.scheduler.SchedulerAdapter;
import com.xrwarp.util.BlockSpaces;
import com.xrwarp.util.CmiBackBridge;
import com.xrwarp.util.Messages;
import com.xrwarp.util.SelfTeleportGuard;
import org.bukkit.Chunk;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.World;
import org.bukkit.entity.ArmorStand;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerGameModeChangeEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.plugin.Plugin;
import org.bukkit.util.Vector;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * RTP 与第三方插件共用的传送动画引擎。
 *
 * <p>RTP 路径由 {@link com.xrwarp.module.TeleportService} 在随机落点确定后调用；
 * CMI/Multiverse/其他插件路径由
 * {@link com.xrwarp.integration.TeleportAnimationService} 复用同一引擎。
 * 不监听首次进服、跨服或普通传送。核心思路是：</p>
 *
 * <ol>
 *   <li>保存玩家原来的游戏模式、飞行、速度和无敌状态；</li>
 *   <li>同世界优先生成一个只对玩家可见的隐形盔甲架，玩家旁观它，镜头脱离玩家本体；</li>
 *   <li>玩家本体在升空阶段留在原点，到顶点才传送一次到最终落点；CMI 的
 *       {@code /back} 由 {@link CmiBackBridge} 在成功结算后修正到动画起点；</li>
 *   <li>镜头在目的地上空下降，结束后清掉相机、恢复状态并把控制权交还玩家；</li>
 *   <li>任何外部传送、退出、关服或异常都会先清理相机和状态，绝不把玩家留在旁观者模式。</li>
 * </ol>
 *
 * <p>相机实体使用 Paper API，不依赖 PacketEvents、ProtocolLib、YukiNoaAPI 或 NBT-API。
 * 如果相机实体生成或旁观失败，会自动退回玩家视角升降；如果连玩家视角也不可用，
 * 调用方会收到 fallback 并直接传送到同一个落点。</p>
 */
public final class RtpAnimationService implements Listener {

    /** 只允许一个玩家同时存在一个动画，避免重复 RTP 把相机状态叠在一起。 */
    private static final String BYPASS_PERMISSION = "xrwarp.rtp.animation.bypass";
    /** 第三方插件传送动画的跳过权限；与 RTP 的分开，避免给一个人关动画要改两处。 */
    private static final String INTEGRATION_BYPASS_PERMISSION = "xrwarp.animation.bypass";
    private static final double EYE_HEIGHT_FALLBACK = 1.62;
    private static final int PARTICLE_COUNT = 3;
    /** 客户端收到目标区块后，再等其完成网格构建的 tick 数（1 秒）。 */
    private static final int CLIENT_MESH_SETTLE_TICKS = 20;
    /** 等待客户端目标区块的最大额外 tick 数，避免坏网络把动画卡死。 */
    private static final int CLIENT_CHUNK_WAIT_MAX_TICKS = 260;
    /** 目的地预加载区块异步预生成的最长等待 tick 数；与 beginPreload 的定时器一致。 */
    private static final int PRELOAD_TIMEOUT_TICKS = 400;
    /** 目标区块未加载时，顶点至少停留的 tick 数（1 秒），给区块加载和客户端收包留时间。 */
    private static final int MIN_UNLOADED_APEX_HOLD_TICKS = 20;
    /** watchdog 在理论最坏耗时之外额外预留的 tick 数，覆盖调度抖动与一次实体传送。 */
    private static final int WATCHDOG_SAFETY_MARGIN_TICKS = 100;
    /** 起飞下压必须在升空前多少比例内完成；余下时间保持稳定俯视地面。 */
    private static final double TAKEOFF_LOOK_WINDOW = 0.72;
    /** 下降段最终俯仰角：保持向下看落点，落地前 28% 再平滑回正。 */
    private static final float DESCENT_PITCH = 60.0f;
    /** 下降段最后多少比例用于从俯视落点拉平到目标俯仰角。 */
    private static final double DESCENT_LEVEL_START = 0.72;
    /** 目的地预加载期间每 tick 最多发给客户端的区块包数，避免起飞同一 tick 一次性砸包掉帧。 */
    private static final int WARMUP_CHUNKS_PER_TICK = 8;

    private final Plugin plugin;
    private final XrConfig config;
    private final SchedulerAdapter scheduler;
    private final AnimationRecovery recovery;
    private final Logger logger;
    private final Map<UUID, Animation> active = new ConcurrentHashMap<>();
    private volatile boolean shuttingDown;

    public RtpAnimationService(Plugin plugin, XrConfig config, SchedulerAdapter scheduler,
                               AnimationRecovery recovery) {
        this.plugin = plugin;
        this.config = config;
        this.scheduler = scheduler;
        this.recovery = recovery;
        this.logger = plugin.getLogger();
        if (CameraRigs.available(plugin)) {
            logger.info("PacketEvents 包相机已启用：" + CameraRigs.status(plugin)
                    + "；AUTO/PACKET 模式会优先使用客户端假相机。");
        }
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
        return new Policy(true, config.rtpAnimation().sameWorldOnly(), false, BYPASS_PERMISSION);
    }

    /**
     * 第三方插件（CMI/MV）的策略：由 integrations 段单独开关，视觉参数共用 rtp.animation。
     *
     * @param arrivalOnly true 表示跨世界只播到达下降；false 表示同世界完整动画
     */
    public Policy integrationPolicy(boolean arrivalOnly) {
        return new Policy(false, !arrivalOnly, arrivalOnly, INTEGRATION_BYPASS_PERMISSION);
    }

    /**
     * 尝试启动动画。返回 false 表示没有接管，调用方应直接传送；
     * 返回 true 表示动画已启动，最终只能通过 callback 的 completed/fallback/failed 结算。
     */
    public boolean play(Player player, Location destination, Callback callback) {
        return play(player, destination, callback, rtpPolicy());
    }

    public boolean play(Player player, Location destination, Callback callback, Policy policy) {
        if (shuttingDown || player == null || destination == null || callback == null) return false;
        // 第三方插件的事件目标可能是被改坏的 Location；NaN 会一路传进 teleport 和相机，
        // 在早期直接拒绝，交给调用方直传/原逻辑处理，避免动画状态机进入不可恢复状态。
        if (!Double.isFinite(destination.getX()) || !Double.isFinite(destination.getY())
                || !Double.isFinite(destination.getZ())
                || !Float.isFinite(destination.getYaw()) || !Float.isFinite(destination.getPitch())) {
            return false;
        }
        RtpAnimationSettings settings = config.rtpAnimation();
        if (policy == null) policy = rtpPolicy();
        if (policy.requireEnabled() && !settings.enabled()) return false;
        // Folia 的实体传送必须由区块所属 region 线程发起：跨区域时 Player#teleport 会抛异常，
        // 而动画是逐 tick 传送的状态机，无法安全地跨区域等待 teleportAsync。
        // 因此在 Folia 上直接跳过动画，交给 TeleportService 的 teleportAsync 完成传送。
        if (scheduler.isFolia()) {
            logger.fine("Folia 环境跳过 RTP 动画，直接使用 teleportAsync");
            return false;
        }
        // 只认“显式授予”的 bypass：OP 默认拥有全部权限，如果直接用 hasPermission(true)，
        // 管理员测试时会被 OP 隐式跳过动画。用 isPermissionSet 过滤掉 OP 的隐式权限。
        String bypass = policy.bypassPermission();
        if (bypass != null && !bypass.isBlank()
                && player.isPermissionSet(bypass) && player.hasPermission(bypass)) {
            return false;
        }
        if (!player.isOnline() || player.isDead() || player.getGameMode() == GameMode.SPECTATOR) {
            return false;
        }
        World sourceWorld = player.getWorld();
        World destinationWorld = destination.getWorld();
        if (sourceWorld == null || destinationWorld == null) return false;
        boolean sameWorld = sourceWorld.equals(destinationWorld);
        if (policy.sameWorldOnly() && !sameWorld) return false;

        // 目的地区块可能已经被服务端卸载。这里只用 isChunkLoaded 判断，绝不调用
        // destination.getChunk() 同步加载区块；未加载时跳过逐格空气扫描（落点已由 RTP
        // 安全预检验证），仍允许动画，等相机/玩家真正传送时再由服务端加载该区块。
        // 跨世界时也不在源世界实体线程读取目标世界方块，避免 Folia 跨区域访问。
        boolean destinationLoaded = !scheduler.isFolia() && sameWorld
                && destinationWorld.isChunkLoaded(
                destination.getBlockX() >> 4, destination.getBlockZ() >> 4);

        double totalHeight = AnimationMath.totalHeight(settings.segments(), settings.segmentHeight());
        double eyeHeight = player.getEyeHeight();
        if (!Double.isFinite(eyeHeight) || eyeHeight < 0.1) eyeHeight = EYE_HEIGHT_FALLBACK;
        Location anchor = player.getLocation().clone();
        // 到达型动画不需要从起点升空，起点有没有屋顶无所谓；完整动画要求起点头顶净空。
        if (!policy.arrivalOnly() && !hasAscentColumn(sourceWorld, anchor.getX(), anchor.getZ(),
                anchor.getY() + eyeHeight, anchor.getY() + eyeHeight + totalHeight)) {
            return false;
        }
        // 只检查落点脚/头附近的净空，不再要求整条 60 格相机柱全是空气。
        // 树叶允许穿过，树干/石头仍然拒绝；森林、蘑菇岛、丛林不会因为树冠
        // 把整次动画判为不适用。下降穿过树冠只是视觉瑕疵，比“没有动画”好。
        if (!scheduler.isFolia() && destinationLoaded && !hasLandingColumn(destinationWorld,
                destination.getX(), destination.getZ(), destination.getY(),
                destination.getY() + 4.0)) {
            return false;
        }
        if (!policy.arrivalOnly() && !AnimationMath.insideHeight(anchor.getY(),
                sourceWorld.getMinHeight(), sourceWorld.getMaxHeight(),
                (int) Math.ceil(totalHeight) + 3)) {
            return false;
        }
        if (!AnimationMath.insideHeight(destination.getY(), destinationWorld.getMinHeight(),
                destinationWorld.getMaxHeight(), (int) Math.ceil(totalHeight) + 3)) {
            return false;
        }

        Animation animation = new Animation(player, destination.clone(), anchor, settings, callback,
                eyeHeight, sourceWorld.equals(destinationWorld), destinationLoaded,
                policy.arrivalOnly());
        if (active.putIfAbsent(player.getUniqueId(), animation) != null) return false;
        try {
            // 超远距离时目标区块通常已被服务端卸载。先在后台把它加载好，再进入
            // 旁观者/相机状态；否则顶点传送会因为目标区块未就绪而失败，动画只能
            // 回退成“直接落地”，玩家就看不到下降。Paper 的异步接口可用时才走这里，
            // Folia 不跨区域预加载，保留玩家视角 + 顶点有限等待方案。
            // 点池只保证“中心区块”在内存里，周围预加载邻区块往往还没生成。
            // 如果只等中心就升空，客户端到达落点上方后要现生成 24 个邻区块，
            // 表现就是整段天空冻结、最后突然出现地形。这里把预加载半径内全部区块预生成完
            // 再起飞；玩家在起点地面等待，看到的是聊天提示，不是天空卡死。
            int radius = Math.max(0, settings.preloadChunkRadius());
            boolean areaLoaded = destinationLoaded && isAreaLoaded(destinationWorld,
                    destination.getBlockX() >> 4, destination.getBlockZ() >> 4, radius);
            if (!scheduler.isFolia() && sameWorld && (!destinationLoaded || !areaLoaded)) {
                if (!beginPreload(animation)) {
                    failStart(animation);
                    return false;
                }
                return true;
            }
            if (!start(animation)) {
                failStart(animation);
                return false;
            }
            return true;
        } catch (Throwable t) {
            failStart(animation);
            logger.log(Level.WARNING, "RTP 传送动画启动失败，已回退普通传送：" + player.getName(), t);
            return false;
        }
    }

    /**
     * 启动失败的统一清理：相机可能已经生成/旁观目标可能已切换，恢复记录也可能已经落盘。
     * 少清任何一项都会留下隐形盔甲架、旁观者状态或下一次登录的假“中断恢复”。
     */
    private void failStart(Animation animation) {
        active.remove(animation.player.getUniqueId(), animation);
        releaseChunkWarmup(animation);
        unpinPreloadChunks(animation);
        cleanupCamera(animation);
        if (!animation.recoveryBegun || recovery == null) return;
        if (!animation.stateDirty) {
            // 尚未改动玩家状态（例如相机不可用、落点净空复核失败）：只删恢复记录。
            recovery.end(animation.player.getUniqueId());
            return;
        }
        // 只有确实恢复成功才删恢复记录；玩家已离线/恢复抛异常时保留，留给下次登录兜底。
        if (restore(animation)) {
            recovery.end(animation.player.getUniqueId());
        }
    }

    /**
     * 单次动画的理论最坏 tick 数，供 TeleportService 设置 watchdog。
     *
     * <p>不能只用 {@code totalTicks()}：超远距离还要叠加目的地区块异步预加载（最多 200 tick）
     * 和顶点客户端区块就绪门（最多 260 tick）。只按动画时长设 watchdog，会在等待客户端
     * 加载时被误判为卡死并强制取消。</p>
     */
    public int maximumTicks() {
        return config.rtpAnimation().worstCaseTicks(
                PRELOAD_TIMEOUT_TICKS, CLIENT_CHUNK_WAIT_MAX_TICKS, WATCHDOG_SAFETY_MARGIN_TICKS);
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
        if (uuid == null) return false;
        Animation animation = active.get(uuid);
        return animation != null && !animation.finished;
    }

    /** 按 UUID 取消；watchdog 没有 Player 引用时使用，避免主线程外查玩家。 */
    public void cancel(UUID uuid) {
        if (uuid == null) return;
        Animation animation = active.get(uuid);
        if (animation != null && !animation.finished) {
            abort(animation, AbortMode.FAIL);
        }
    }

    /** 插件关闭时把所有进行中的动画直接完成到目的地并恢复状态。 */
    public void shutdown() {
        shuttingDown = true;
        for (Animation animation : new ArrayList<>(active.values())) {
            if (animation.started) {
                complete(animation, true);
            } else {
                abort(animation, AbortMode.FAIL);
            }
        }
        active.clear();
    }

    private boolean start(Animation animation) {
        Player player = animation.player;
        // 预加载完成后只复核落点脚/头附近净空。树叶允许穿过，树干/石头拒绝；
        // 森林、蘑菇岛等落点上方的树冠不应该让整次动画退回瞬移。
        if (animation.destinationLoaded && !hasLandingColumn(animation.destination.getWorld(),
                animation.destination.getX(), animation.destination.getZ(),
                animation.destination.getY(),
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
            } catch (Throwable ignored) {
                // 唤醒失败不阻断动画；玩家仍在原位置，后续安全检查会兜底。
            }
        }
        if (player.isGliding()) {
            try {
                player.setGliding(false);
            } catch (Throwable ignored) {
                // 部分版本对非滑翔状态调用会抛异常，忽略即可。
            }
        }

        // 先决定相机模式。AUTO 的优先级是：PacketEvents 客户端假相机 > 真实盔甲架 > 玩家视角。
        // 包相机不切旁观者、不生成服务端实体；真实相机才需要旁观者。玩家视角保持原游戏模式，
        // 开启飞行并关闭物理，逐 tick 传送玩家，避免部分 Paper/CMI 组合下旁观者 HUD 卡住。
        // 从下面一行开始真正修改玩家状态：游戏模式、飞行、物理、无敌都会被写进 playerdata。
        // 先落一条中断记录，服务端被强杀时下次上线由 AnimationRecovery 还原。
        if (recovery != null && !recovery.begin(player, animation.originalGameMode, animation.anchor)) {
            return false;
        }
        animation.recoveryBegun = true;
        // 注意：这里不能改玩家视距。服务端一改发送视距，客户端会收到
        // SetChunkCacheRadius 并重建区块存储，约 0.2 秒内地形全部被雾遮住，
        // 正好撞在起飞下压或下降画面上。整段动画保持服务端原视距不变。
        double cameraDistance = animation.sameWorld
                ? Math.sqrt(animation.anchor.distanceSquared(animation.destination))
                : Double.MAX_VALUE;
        CameraPlanner.Choice cameraChoice = CameraPlanner.choose(
                animation.settings.cameraMode(), packetCameraAvailable(), animation.sameWorld,
                animation.arrivalOnly, animation.destinationLoaded, cameraDistance);
        if (cameraChoice == CameraPlanner.Choice.UNAVAILABLE) {
            return false;
        }
        // 从这里开始才会真正写入玩家状态；此前启动失败只清理恢复记录，不能重置
        // 玩家的速度、下落距离和朝向，否则一次被拒绝的动画也会产生可感知的副作用。
        animation.stateDirty = true;
        boolean wantEntity = cameraChoice == CameraPlanner.Choice.ENTITY;
        if (wantEntity) {
            setGameModeInternal(animation, GameMode.SPECTATOR);
            if (player.getGameMode() != GameMode.SPECTATOR) {
                return false;
            }
        } else {
            player.setAllowFlight(true);
            try {
                player.setFlying(true);
            } catch (Throwable ignored) {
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
        } catch (Throwable ignored) {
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
            if (animation.settings.sound()) {
                playSound(animation, true);
            }
            scheduleNext(animation);
            return true;
        }

        // AUTO 在目的地区块未加载时改用玩家视角：玩家会在顶点被传送到目的地，
        // 由服务端加载区块，下降过程能看到真实地形；如果继续用目的地高空相机，
        // 未加载区块会显示成天空/虚空。ENTITY 是显式“只用真实相机”，目标区块
        // 未加载时不播放动画，交给调用方直传，避免黑屏。
        if (!animation.destinationLoaded
                && animation.settings.cameraMode() == RtpAnimationSettings.CameraMode.ENTITY) {
            return false;
        }
        if (cameraChoice == CameraPlanner.Choice.PACKET) {
            CameraRig rig = CameraRigs.create(player, plugin, logger);
            Location eye = new Location(animation.anchor.getWorld(), animation.anchor.getX(),
                    animation.anchor.getY() + animation.eyeHeight, animation.anchor.getZ(),
                    viewYaw(animation), startPitch(animation));
            if (rig != null && rig.start(eye, eye.getYaw(), eye.getPitch())) {
                animation.packetMode = true;
                animation.packetCamera = rig;
            } else {
                if (rig != null) rig.stop();
                // 包相机初始化/发包失败：保持当前飞行状态，退回玩家本体视角。
                logger.fine("PacketEvents 包相机启动失败，回退玩家视角：" + player.getName());
            }
        }
        if (wantEntity) {
            ArmorStand camera = spawnCamera(animation);
            if (camera != null) {
                animation.camera = camera;
                try {
                    setSpectatorTargetInternal(animation, camera);
                    animation.entityMode = true;
                } catch (Throwable t) {
                    animation.entityMode = false;
                    removeCamera(animation);
                    if (animation.settings.cameraMode() == RtpAnimationSettings.CameraMode.ENTITY) {
                        return false;
                    }
                    // 相机失败后回到玩家视角：恢复游戏模式并开启飞行。
                    setGameModeInternal(animation, animation.originalGameMode);
                    player.setAllowFlight(true);
                    try {
                        player.setFlying(true);
                    } catch (Throwable ignored) {
                        // 保持原有兜底。
                    }
                }
            } else if (animation.settings.cameraMode() == RtpAnimationSettings.CameraMode.ENTITY) {
                return false;
            } else {
                // 没有相机实体，退回玩家视角。
                setGameModeInternal(animation, animation.originalGameMode);
                player.setAllowFlight(true);
                try {
                    player.setFlying(true);
                } catch (Throwable ignored) {
                    // 保持原有兜底。
                }
            }
        }

        // 玩家视角动画没有旁观者相机，客户端仍会渲染第一人称手和 HUD。
        // 装了 PacketEvents 时只伪发客户端旁观模式做“干净画面”，不改服务端游戏模式；
        // 没装或发包失败就保持原样，不影响动画。
        if (!animation.packetMode && !animation.entityMode) {
            HudMask hudMask = CameraRigs.createHudMask(player, plugin, logger);
            if (hudMask != null) animation.hudMask = hudMask;
        }

        // 万格同世界动画：升空阶段把落点已预加载的周边区块提前送进客户端
        // 临时放大的区块缓存，顶点直切过去时落点地形已经在内存里，不再先看到
        // 一片空白再慢慢长出来；动画结算/中断时再恢复原缓存半径。
        if (animation.sameWorld && animation.chunkWarmup == null) {
            animation.chunkWarmup = ClientChunkCacheWarmup.start(
                    player, animation.destination, animation.settings.preloadChunkRadius());
        }

        animation.phase = Phase.ASCENT;
        animation.phaseTick = 0;
        animation.started = true;
        animation.preparing = false;
        if (animation.settings.sound()) {
            playSound(animation, true);
        }
        scheduleNext(animation);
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
    private boolean beginPreload(Animation animation) {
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
            animation.chunkWarmup = ClientChunkCacheWarmup.prepare(animation.player, animation.destination, radius);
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
                        } catch (Throwable ignored) {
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
                            () -> abort(animation, AbortMode.FALLBACK));
                } catch (Throwable t) {
                    logger.log(Level.FINE, "RTP 预加载超时清理失败", t);
                }
            }, PRELOAD_TIMEOUT_TICKS);
        } catch (Throwable t) {
            animation.preparing = false;
            return false;
        }
        return true;
    }

    /** 预加载期间每 tick 给客户端补发少量落点区块包，发完自动停表。 */
    private void startWarmupTimer(Animation animation) {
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

    private void cancelWarmupTimer(Animation animation) {
        Runnable timer = animation.warmupTimer;
        animation.warmupTimer = null;
        if (timer == null) return;
        try {
            timer.run();
        } catch (Throwable ignored) {
            // 定时器已结束或插件正在卸载：无需额外处理。
        }
    }

    /** 给已生成的落点预加载区块挂插件票据，防止在动画开始前被服务端卸载。 */
    @SuppressWarnings("deprecation")
    private void pinPreloadChunk(Animation animation, World world, int chunkX, int chunkZ) {
        if (animation.finished || active.get(animation.player.getUniqueId()) != animation) return;
        if (animation.phase == Phase.TOP_HOLD || animation.phase == Phase.DESCENT) return;
        long key = packChunkKey(chunkX, chunkZ);
        if (!animation.pinnedChunks.add(key)) return;
        // 不在主线程触发同步区块加载：只给此刻仍在内存里的区块补票据；
        // 万一已被卸载就放弃这个区块，动画照常继续，绝不卡主线程。
        if (!world.isChunkLoaded(chunkX, chunkZ)) {
            animation.pinnedChunks.remove(key);
            return;
        }
        try {
            if (!world.addPluginChunkTicket(chunkX, chunkZ, plugin)) {
                animation.pinnedChunks.remove(key);
            }
        } catch (Throwable t) {
            animation.pinnedChunks.remove(key);
            logger.log(Level.FINE, "RTP 预加载区块票据挂载失败", t);
        }
    }

    /** 释放预加载区块票据；正常由玩家自身区块追踪接管，失败/中断路径避免区块泄漏。 */
    @SuppressWarnings("deprecation")
    private void unpinPreloadChunks(Animation animation) {
        if (animation.pinnedChunks.isEmpty()) return;
        World world = animation.destination.getWorld();
        if (world != null) {
            for (long key : animation.pinnedChunks) {
                int chunkX = (int) (key >> 32);
                int chunkZ = (int) key;
                try {
                    world.removePluginChunkTicket(chunkX, chunkZ, plugin);
                } catch (Throwable ignored) {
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
    private boolean isAreaLoaded(World world, int centerX, int centerZ, int radius) {
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                if (!world.isChunkLoaded(centerX + dx, centerZ + dz)) return false;
            }
        }
        return true;
    }

    /** 区块预加载结果只在玩家实体线程处理，确保所有 Bukkit 玩家操作线程安全。 */
    private void finishPreload(Animation animation, boolean loaded) {
        if (animation.finished || !animation.preparing) return;
        if (!animation.prepareSettled.compareAndSet(false, true)) return;
        animation.preparing = false;
        if (!loaded || !animation.player.isOnline()) {
            abort(animation, AbortMode.FALLBACK);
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
        if (!hasAirColumn(animation.destination.getWorld(),
                animation.destination.getX(), animation.destination.getZ(),
                animation.destination.getY(),
                animation.destination.getY() + animation.totalHeight + 2.0)) {
            abort(animation, AbortMode.FALLBACK);
            return;
        }
        try {
            if (!start(animation)) {
                abort(animation, AbortMode.FALLBACK);
            }
        } catch (Throwable t) {
            logger.log(Level.WARNING, "RTP 预加载后启动动画失败：" + animation.player.getName(), t);
            abort(animation, AbortMode.FALLBACK);
        }
    }

    private ArmorStand spawnCamera(Animation animation) {
        try {
            Location location = cameraLocation(animation, animation.anchor.getWorld(),
                    animation.anchor.getX(), animation.anchor.getY(), animation.anchor.getZ(),
                    viewYaw(animation), startPitch(animation), 0.0);
            ArmorStand stand = animation.anchor.getWorld().spawn(location, ArmorStand.class, entity -> {
                entity.setMarker(false);
                entity.setVisible(false);
                entity.setBasePlate(false);
                entity.setArms(false);
                entity.setSmall(true);
                entity.setGravity(false);
                entity.setInvulnerable(true);
                entity.setSilent(true);
                entity.setPersistent(false);
                entity.setCollidable(false);
                entity.setCanTick(false);
            });
            return stand != null && stand.isValid() ? stand : null;
        } catch (Throwable t) {
            logger.log(Level.FINE, "RTP 相机实体生成失败，改用玩家视角", t);
            return null;
        }
    }

    private void step(Animation animation) {
        if (animation.finished || active.get(animation.player.getUniqueId()) != animation) return;
        if (!animation.player.isOnline()) {
            abort(animation, AbortMode.FAIL);
            return;
        }
        try {
            boolean schedule = switch (animation.phase) {
                case ASCENT -> stepAscent(animation);
                case TOP_HOLD -> stepTopHold(animation);
                case DESCENT -> stepDescent(animation);
            };
            if (schedule && !animation.finished) scheduleNext(animation);
        } catch (Throwable t) {
            logger.log(Level.WARNING, "RTP 传送动画执行失败，回退普通传送：" + animation.player.getName(), t);
            abort(animation, AbortMode.FALLBACK);
        }
    }

    private boolean stepAscent(Animation animation) {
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
            moveAt(animation, animation.anchor.getWorld(), animation.anchor.getX(), feetY,
                    animation.anchor.getZ(), yaw, pitch);
        } else {
            moveAt(animation, animation.anchor.getWorld(), animation.anchor.getX(), feetY,
                    animation.anchor.getZ());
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
    private static int takeoffLookTicks(Animation animation, int totalAscentTicks) {
        int limit = Math.max(1, (int) Math.floor(totalAscentTicks * TAKEOFF_LOOK_WINDOW));
        return Math.max(1, Math.min(animation.settings.takeoffLookTicks(), limit));
    }

    private boolean stepTopHold(Animation animation) {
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
            if (clientChunksReady(animation)) {
                animation.clientReadyTicks++;
            }
            // CONDITION 到达 apexDeadline 后强制放行；FIXED 的 deadline 仍保留旧版
            // “固定停留 + 最多 260 tick 客户端等待”的语义。
            if (animation.clientReadyTicks >= CLIENT_MESH_SETTLE_TICKS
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
        animation.phase = Phase.DESCENT;
        animation.phaseTick = 0;
        return true;
    }

    /** 落点周围 5×5 区块是否已经发送给该玩家；异常时按已就绪处理。 */
    private boolean clientChunksReady(Animation animation) {
        try {
            int chunkX = animation.destination.getBlockX() >> 4;
            int chunkZ = animation.destination.getBlockZ() >> 4;
            for (int dx = -2; dx <= 2; dx++) {
                for (int dz = -2; dz <= 2; dz++) {
                    if (!animation.player.isChunkSent(Chunk.getChunkKey(chunkX + dx, chunkZ + dz))) {
                        return false;
                    }
                }
            }
            return true;
        } catch (Throwable ignored) {
            // Spigot 或旧 Paper 没有 isChunkSent；退回固定顶点停留，保持兼容。
            return true;
        }
    }

    /** 目标区块是否已经加载；Folia 跨区域不读目标区块状态，按固定顶点停留处理。 */
    private boolean destinationChunkLoaded(Animation animation) {
        if (animation.destinationLoaded) return true;
        if (scheduler.isFolia()) return true;
        World world = animation.destination.getWorld();
        return world != null && world.isChunkLoaded(
                animation.destination.getBlockX() >> 4,
                animation.destination.getBlockZ() >> 4);
    }

    private boolean stepDescent(Animation animation) {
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
            moveAt(animation, animation.destination.getWorld(), animation.destination.getX(),
                    feetY, animation.destination.getZ(), animation.fixedYaw, pitch);
        } else {
            moveAt(animation, animation.destination.getWorld(), animation.destination.getX(),
                    feetY, animation.destination.getZ());
        }
        if (progress < 1.0) return true;

        finish(animation, true);
        return false;
    }

    /**
     * 移动当前镜头。实体模式只动相机，玩家本体留在原地；
     * 玩家模式才移动玩家本人。所有玩家传送都标记 internal，避免被自己的外部传送监听误杀。
     */
    private void moveAt(Animation animation, World world, double x, double feetY, double z) {
        final float yaw;
        final float pitch;
        if (animation.settings.lockView()) {
            yaw = animation.fixedYaw;
            pitch = animation.fixedPitch;
        } else {
            Location eye = animation.player.getLocation();
            yaw = eye.getYaw();
            pitch = eye.getPitch();
        }
        moveAt(animation, world, x, feetY, z, yaw, pitch);
    }

    /** 指定朝向的移动重载；顶点直切落点后用它保持俯视并进入垂直下降。 */
    private void moveAt(Animation animation, World world, double x, double feetY, double z,
                        float yaw, float pitch) {
        if (animation.packetMode && animation.packetCamera != null) {
            // 包相机只移动客户端假实体，玩家本体留在原地/目的地，不走服务端实体追踪。
            Location eye = new Location(world, x, feetY + animation.eyeHeight, z, yaw, pitch);
            if (!animation.packetCamera.move(eye, yaw, pitch)) {
                throw new IllegalStateException("包相机移动失败");
            }
            if (animation.settings.lockView()) {
                animation.player.setRotation(yaw, pitch);
            }
            if (animation.settings.particles()) {
                spawnParticle(animation, eye);
            }
            return;
        }
        if (animation.entityMode && animation.camera != null) {
            Location camera = cameraLocation(animation, world, x, feetY, z,
                    yaw, pitch, animation.eyeHeight);
            if (!animation.camera.teleport(camera)) {
                throw new IllegalStateException("相机实体传送失败");
            }
            // 旁观玩家跟相机同步位移，避免实体超出客户端追踪范围导致画面冻结。
            if (!teleportPlayerInternal(animation, camera)) {
                throw new IllegalStateException("旁观玩家跟随相机失败");
            }
            animation.camera.setRotation(camera.getYaw(), camera.getPitch());
            if (animation.settings.lockView()) {
                animation.player.setRotation(camera.getYaw(), camera.getPitch());
            }
            if (animation.settings.particles()) {
                spawnParticle(animation, camera);
            }
            return;
        }
        Location target = new Location(world, x, feetY, z, yaw, pitch);
        if (!teleportPlayerInternal(animation, target)) {
            throw new IllegalStateException("玩家动画传送失败");
        }
        if (animation.settings.lockView()) {
            animation.player.setRotation(target.getYaw(), target.getPitch());
        }
        if (animation.settings.particles()) {
            spawnParticle(animation, target);
        }
    }

    /**
     * 把当前镜头（包相机/实体相机/玩家本体）放到落点正上方顶点，朝向由调用方指定。
     * 三个相机模式共用同一套放置与旁观目标校验逻辑。
     */
    private void positionAtApex(Animation animation, float yaw, float pitch) {
        Location destination = animation.destination;
        if (animation.packetMode && animation.packetCamera != null) {
            // 包相机没有服务端实体追踪距离限制：升空阶段玩家本体留在起点，
            // 顶点这里把本体停放到目的地（由本体位置推动服务端区块流送），
            // 再把客户端相机放到落点高空，下降阶段只动相机；落点地形由预加载、
            // 客户端缓存预热与顶点就绪门保证。
            if (!animation.packetBodyParked) {
                Location ground = new Location(destination.getWorld(), destination.getX(),
                        destination.getY(), destination.getZ(), yaw, pitch);
                if (!teleportPlayerInternal(animation, ground)) {
                    throw new IllegalStateException("包相机模式玩家到达目的地失败");
                }
                animation.packetBodyParked = true;
            }
            Location apexEye = new Location(destination.getWorld(), destination.getX(),
                    destination.getY() + animation.totalHeight + animation.eyeHeight,
                    destination.getZ(), yaw, pitch);
            if (!animation.packetCamera.move(apexEye, yaw, pitch)) {
                throw new IllegalStateException("包相机到达落点正上方失败");
            }
        } else if (animation.entityMode && animation.camera != null) {
            // 相机实体和旁观玩家保持在同一位置附近：Paper 实体追踪范围有限，
            // 玩家留在地面而相机在几十格高空时会收不到后续移动包。
            Location apex = cameraLocation(animation, destination.getWorld(),
                    destination.getX(), destination.getY() + animation.totalHeight,
                    destination.getZ(), yaw, pitch, animation.eyeHeight);
            if (!animation.camera.teleport(apex)) {
                throw new IllegalStateException("相机到达落点正上方失败");
            }
            if (!teleportPlayerInternal(animation, apex)) {
                throw new IllegalStateException("玩家到达落点正上方失败");
            }
            try {
                setSpectatorTargetInternal(animation, animation.camera);
                if (animation.player.getGameMode() != GameMode.SPECTATOR
                        || animation.player.getSpectatorTarget() == null
                        || !animation.player.getSpectatorTarget().equals(animation.camera)) {
                    throw new IllegalStateException("旁观相机目标未生效");
                }
                animation.player.setNoPhysics(true);
                animation.player.setGravity(false);
            } catch (Throwable t) {
                // 传送后客户端可能清掉 spectator target：退回玩家视角继续下降，
                // 先恢复原游戏模式/飞行状态，避免玩家带着旁观者 HUD 落地。
                animation.entityMode = false;
                removeCamera(animation);
                restorePlayerModeAfterCameraFailure(animation);
                Location playerApex = new Location(destination.getWorld(), destination.getX(),
                        destination.getY() + animation.totalHeight, destination.getZ(),
                        yaw, pitch);
                if (!teleportPlayerInternal(animation, playerApex)) {
                    throw new IllegalStateException("相机旁观失败且玩家无法到达落点正上方");
                }
            }
        } else {
            Location apex = new Location(destination.getWorld(), destination.getX(),
                    destination.getY() + animation.totalHeight, destination.getZ(), yaw, pitch);
            if (!teleportPlayerInternal(animation, apex)) {
                throw new IllegalStateException("玩家到达落点正上方失败");
            }
        }
    }

    /**
     * 直接切到落点正上方并进入顶点等待：锁视角时保持原俯视朝向与俯仰角，
     * 不播放天空转场；不锁视角或到达型动画则保持玩家当前视角垂直落地。
     */
    private void enterApexDirect(Animation animation) {
        positionAtApex(animation, viewYaw(animation), viewPitch(animation));
        // 始终先进入 TOP_HOLD：即使 top-hold-ms=0，也要经过客户端区块就绪门，
        // 否则超远距离会跳过等待直接下降，回到“顶点冻结、最后一帧落地”的老问题。
        animation.descentStartY = animation.destination.getY() + animation.totalHeight;
        animation.descentPitch = viewPitch(animation);
        animation.phase = Phase.TOP_HOLD;
        animation.phaseTick = 0;
    }

    private void releaseChunkWarmup(Animation animation) {
        cancelWarmupTimer(animation);
        if (animation.chunkWarmup == null) return;
        animation.chunkWarmup.restore();
        animation.chunkWarmup = null;
    }

    private void finish(Animation animation, boolean success) {
        settle(animation, success, true);
    }

    /**
     * 退出/关服时直接把玩家送到目的地并恢复状态；不播放收尾音效，
     * 落点补传失败也不回退直传，而是按失败结算。
     */
    private void complete(Animation animation, boolean success) {
        settle(animation, success, false);
    }

    /**
     * 所有结算路径的唯一收口：标记结束、移除相机、恢复玩家、补传目的地、回调调用方。
     *
     * @param normal true 为正常结束（播放音效、补传失败可回退直传）；
     *               false 为退出/关服结算（不播音效、补传失败按失败结算）
     */
    private void settle(Animation animation, boolean success, boolean normal) {
        if (animation.finished) return;
        animation.finished = true;
        releaseChunkWarmup(animation);
        active.remove(animation.player.getUniqueId(), animation);
        cleanupCamera(animation);
        unpinPreloadChunks(animation);
        // 失败路径不能把玩家强行送到目标点；只有成功结算才补一次目的地传送。
        boolean arrived = success && ensureAtDestination(animation);
        // 恢复动作成功才删中断记录；玩家已离线或恢复抛异常时保留，交给下次登录的
        // AnimationRecovery 兜底，避免把仍停在旁观者/无物理状态的玩家误当成已恢复。
        if (restore(animation) && recovery != null) {
            recovery.end(animation.player.getUniqueId());
        }
        if (success && arrived) {
            // 锁视角动画结束时沿用下降段的固定方位角（落点来向），避免最后一次转头；
            // 未锁视角时玩家自己控制朝向，保持目标 yaw 即可。
            float endYaw = animation.settings.lockView()
                    ? animation.fixedYaw : animation.destination.getYaw();
            animation.player.setRotation(endYaw, animation.destination.getPitch());
            if (normal && animation.settings.sound()) playSound(animation, false);
            // CMI 的 /back 目标覆盖为动画起点；无 CMI 时该调用直接返回。
            CmiBackBridge.setBackLocation(animation.player, animation.origin);
            scheduleBackBridge(animation);
            callbackCompleted(animation);
        } else if (success && normal) {
            // 动画结束但最后一步没落到目标点：立即交给调用方直传同一落点。
            callbackFallback(animation);
        } else {
            callbackFailed(animation);
        }
    }

    private boolean ensureAtDestination(Animation animation) {
        if (!animation.player.isOnline()) return false;
        Location current = animation.player.getLocation();
        Location target = animation.destination;
        if (current.getWorld() != null && current.getWorld().equals(target.getWorld())
                && current.distanceSquared(target) <= 0.01) {
            return true;
        }
        // 此时 active 已经移除，第三方传送拦截器会把这次“动画收尾传送”当成普通 PLUGIN
        // 传送；如果服务器打开了 integrations.other，就会在 RTP 结算里再启动一段动画。
        // 标记为自身传送，让拦截器在事件阶段直接放行。
        SelfTeleportGuard.mark(animation.player, target);
        try {
            return teleportPlayerInternal(animation, target);
        } finally {
            // Player#teleport 的传送事件是同步派发的，事件处理完立刻清掉标记，
            // 避免 10 秒 TTL 内误伤玩家紧接着发起的下一次 CMI/MV 传送。
            SelfTeleportGuard.clear(animation.player.getUniqueId());
        }
    }

    private void abort(Animation animation, AbortMode mode) {
        if (animation.finished) return;
        animation.finished = true;
        releaseChunkWarmup(animation);
        active.remove(animation.player.getUniqueId(), animation);
        cleanupCamera(animation);
        unpinPreloadChunks(animation);
        if (restore(animation) && recovery != null) {
            recovery.end(animation.player.getUniqueId());
        }
        if (mode == AbortMode.FALLBACK) {
            callbackFallback(animation);
        } else {
            callbackFailed(animation);
        }
    }

    private void scheduleNext(Animation animation) {
        try {
            scheduler.runAtEntityLater(animation.player, () -> step(animation), 1L);
        } catch (Throwable t) {
            // 调度器已经拒绝（插件关闭/玩家离线）：清理状态，让调用方走直传或退款。
            abort(animation, AbortMode.FALLBACK);
        }
    }

    /**
     * 旁观相机目标设置失败后的局部恢复：把游戏模式切回原模式，但**必须继续保留**
     * 动画用的飞行、关闭物理、关闭重力。玩家视角下降还要从目的地上空悬停，
     * 如果在这里恢复 originalAllowFlight/originalNoPhysics，生存玩家会在顶点直接坠落，
     * 等到下一 tick 才被下降传送拉回高空，画面会明显闪跳。
     * 完整恢复仍由 settle/restore 在动画结束时统一做。
     */
    private void restorePlayerModeAfterCameraFailure(Animation animation) {
        Player player = animation.player;
        if (!player.isOnline()) return;
        try {
            setGameModeInternal(animation, animation.originalGameMode);
            player.setAllowFlight(true);
            try {
                player.setFlying(true);
            } catch (Throwable ignored) {
                // 个别服务端状态不允许 setFlying；后面仍会关闭物理并保持悬停。
            }
            player.setNoPhysics(true);
            player.setGravity(false);
            player.setFallDistance(0.0f);
            player.setVelocity(new Vector(0, 0, 0));
        } catch (Throwable t) {
            logger.log(Level.FINE, "相机旁观失败后的局部状态恢复失败", t);
        }
    }

    private void setGameModeInternal(Animation animation, GameMode mode) {
        animation.internalGameModeChange = true;
        try {
            animation.player.setGameMode(mode);
        } finally {
            animation.internalGameModeChange = false;
        }
    }

    /**
     * 旁观目标切换本身会触发 cause=SPECTATE 的 PlayerTeleportEvent；这是动画内部动作，
     * 不是外部传送。必须和玩家传送一样打内部标记，否则动画会在启动第一毫秒被自己中止。
     */
    private void setSpectatorTargetInternal(Animation animation, Entity target) {
        animation.internalTeleport = true;
        try {
            animation.player.setSpectatorTarget(target);
        } finally {
            animation.internalTeleport = false;
        }
    }

    private boolean teleportPlayerInternal(Animation animation, Location target) {
        animation.internalTeleport = true;
        try {
            return animation.player.teleport(target);
        } catch (Throwable t) {
            return false;
        } finally {
            animation.internalTeleport = false;
        }
    }

    private void cleanupCamera(Animation animation) {
        HudMask hudMask = animation.hudMask;
        animation.hudMask = null;
        if (hudMask != null) {
            try {
                hudMask.stop();
            } catch (Throwable ignored) {
                // 客户端游戏模式随连接重建，清理失败不影响服务端状态。
            }
        }
        CameraRig packet = animation.packetCamera;
        animation.packetCamera = null;
        animation.packetMode = false;
        if (packet != null) {
            try {
                packet.stop();
            } catch (Throwable ignored) {
                // 客户端实体只活到本次连接，清理失败不影响服务端玩家状态。
            }
        }
        if (animation.player.isOnline()) {
            try {
                Entity target = animation.player.getSpectatorTarget();
                if (target != null && animation.camera != null && target.equals(animation.camera)) {
                    animation.player.setSpectatorTarget(null);
                }
            } catch (Throwable ignored) {
                // 玩家已离线或客户端状态失效，继续移除实体即可。
            }
        }
        removeCamera(animation);
    }

    private void removeCamera(Animation animation) {
        ArmorStand camera = animation.camera;
        animation.camera = null;
        if (camera == null) return;
        try {
            if (!camera.isDead()) camera.remove();
        } catch (Throwable ignored) {
            // 世界已卸载/实体已被其他插件清理，不再重复报错。
        }
    }

    private boolean restore(Animation animation) {
        Player player = animation.player;
        if (!player.isOnline()) return false;
        try {
            // 先恢复游戏模式，再恢复飞行权限：从旁观者切回生存时，部分服务端会重置飞行状态。
            setGameModeInternal(animation, animation.originalGameMode);
            player.setAllowFlight(animation.originalAllowFlight);
            if (animation.originalAllowFlight) {
                try {
                    player.setFlying(animation.originalFlying);
                } catch (Throwable ignored) {
                    // 部分状态下 setFlying 会抛异常；仍继续恢复速度和无敌。
                }
            }
            player.setWalkSpeed(animation.originalWalkSpeed);
            player.setFlySpeed(animation.originalFlySpeed);
            player.setInvulnerable(animation.originalInvulnerable);
            player.setNoPhysics(animation.originalNoPhysics);
            player.setGravity(animation.originalGravity);
            player.setRotation(animation.originalYaw, animation.originalPitch);
            player.setFallDistance(0.0f);
            player.setVelocity(new Vector(0, 0, 0));
            // 第三方插件可能取消游戏模式切换事件；这种“恢复调用成功但状态没回去”的情况
            // 必须当成失败，保留中断记录，否则玩家会以旁观者状态继续游戏且下次登录不再修复。
            return player.getGameMode() == animation.originalGameMode;
        } catch (Throwable t) {
            logger.log(Level.WARNING, "恢复 RTP 动画玩家状态失败：" + player.getName(), t);
            return false;
        }
    }

    private void playSound(Animation animation, boolean start) {
        try {
            Location location = animation.player.getLocation();
            animation.player.playSound(location, Sound.ENTITY_ENDERMAN_TELEPORT,
                    start ? 0.45f : 0.6f, start ? 0.8f : 1.2f);
        } catch (Throwable ignored) {
            // 音效失败不影响动画。
        }
    }

    private void spawnParticle(Animation animation, Location location) {
        try {
            World world = location.getWorld();
            if (world != null) {
                world.spawnParticle(Particle.PORTAL, location, PARTICLE_COUNT,
                        0.15, 0.15, 0.15, 0.01);
            }
        } catch (Throwable ignored) {
            // 粒子在低版本/客户端关闭粒子时可能失败，不影响传送。
        }
    }

    /**
     * 相机实体是隐形盔甲架，旁观视角取实体眼睛位置；实体脚底要减去它自己的眼高，
     * 才能让镜头正好落在玩家眼睛高度。不同版本 marker 盔甲架眼高可能不同，运行时读取。
     */
    private Location cameraLocation(Animation animation, World world, double x, double feetY, double z,
                                    float yaw, float pitch, double desiredEyeOffset) {
        double entityEye = animation.camera == null ? 0.0 : animation.camera.getEyeHeight();
        double y = feetY + desiredEyeOffset - entityEye;
        return new Location(world, x, y, z, yaw, pitch);
    }

    private float viewYaw(Animation animation) {
        if (animation.settings.lockView()) return animation.fixedYaw;
        return animation.player.getLocation().getYaw();
    }

    private float viewPitch(Animation animation) {
        if (animation.settings.lockView()) return animation.fixedPitch;
        return animation.player.getLocation().getPitch();
    }

    /** 动画首帧镜头俯仰：启用起飞下压时从玩家真实俯仰角开始，避免开镜瞬间先跳一下。 */
    private float startPitch(Animation animation) {
        if (animation.takeoffLookActive) return animation.takeoffStartPitch;
        return viewPitch(animation);
    }

    /**
     * 升空柱允许穿过树叶：森林/树下是常见起点，树叶不阻挡旁观者或关闭物理的玩家；
     * 树干、石头等仍会拒绝动画，避免镜头穿进实体方块。目的地降落仍使用严格空气柱。
     */
    private static boolean hasAscentColumn(World world, double x, double z,
                                           double fromY, double toY) {
        return columnClear(world, x, z, fromY, toY, true);
    }

    private static boolean hasAirColumn(World world, double x, double z,
                                        double fromY, double toY) {
        return columnClear(world, x, z, fromY, toY, false);
    }

    /** 落点净空：允许树叶，拒绝树干和实体方块；用于森林/蘑菇岛落点。 */
    private static boolean hasLandingColumn(World world, double x, double z,
                                            double fromY, double toY) {
        return columnClear(world, x, z, fromY, toY, true);
    }

    /**
     * 逐格检查一条竖直柱是否可穿过。
     *
     * <p>热路径细节：每格先用 {@code getBlockType} 读材质，空气（绝大多数格子）
     * 直接放行，不再为每一格创建 Block 对象；只有实心/液体等格子才去读
     * isPassable 判断碰撞体积。一次 77 格高的相机柱在平地上因此几乎没有分配。</p>
     */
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

    private void scheduleBackBridge(Animation animation) {
        for (int delay : new int[]{2, 5}) {
            try {
                scheduler.runAtEntityLater(animation.player,
                        () -> CmiBackBridge.setBackLocation(animation.player, animation.origin),
                        delay);
            } catch (Throwable ignored) {
                // 玩家已离线/调度器关闭：直接跳过，不影响成功结算。
            }
        }
    }

    private void callbackCompleted(Animation animation) {
        try {
            animation.callback.completed();
        } catch (Throwable t) {
            logger.log(Level.WARNING, "RTP 动画成功回调失败：" + animation.player.getName(), t);
        }
    }

    private void callbackFallback(Animation animation) {
        try {
            animation.callback.fallback();
        } catch (Throwable t) {
            logger.log(Level.WARNING, "RTP 动画回退回调失败：" + animation.player.getName(), t);
        }
    }

    private void callbackFailed(Animation animation) {
        try {
            animation.callback.failed();
        } catch (Throwable t) {
            logger.log(Level.WARNING, "RTP 动画失败回调失败：" + animation.player.getName(), t);
        }
    }

    // ------------------------------------------------------------------
    // 事件兼容层：CMI 等插件也会监听这些事件，不能和它们抢玩家。
    // ------------------------------------------------------------------

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onMove(PlayerMoveEvent event) {
        if (active.isEmpty() || event instanceof PlayerTeleportEvent) return;
        Animation animation = active.get(event.getPlayer().getUniqueId());
        if (animation == null || animation.finished
                // 预加载阶段也锁住位移，避免玩家走动后动画仍从旧 anchor 起飞。
                || (!animation.started && !animation.preparing)) return;
        boolean lockMove = animation.settings.lockMovement();
        boolean lockView = animation.settings.lockView();
        // 两个开关互相独立：只锁视角时也必须生效，不能因为没锁位移就整段跳过。
        if (!lockMove && !lockView) return;
        Location from = event.getFrom();
        Location to = event.getTo();
        if (to == null) return;
        boolean moved = from.getX() != to.getX() || from.getY() != to.getY() || from.getZ() != to.getZ();
        boolean turned = from.getYaw() != to.getYaw() || from.getPitch() != to.getPitch();
        if (!moved && !turned) return;
        Location locked = from.clone();
        if (!lockMove) {
            // 允许走动：保留目标坐标，只回正视角。
            locked.setX(to.getX());
            locked.setY(to.getY());
            locked.setZ(to.getZ());
        }
        locked.setYaw(lockView ? from.getYaw() : to.getYaw());
        locked.setPitch(lockView ? from.getPitch() : to.getPitch());
        event.setTo(locked);
        // 锁位移 + 锁视角时可以取消，彻底挡掉任何移动包。
        // 但 lock-view=false 时不能取消：取消事件会把客户端刚发的 yaw/pitch 一起丢掉，
        // 配置上写着“可以自己转头”却完全转不了。此时只把坐标钉回原地，视角放行。
        if (lockMove && lockView) event.setCancelled(true);
    }

    /**
     * 外部传送优先：CMI 的 /spawn、/home、/tpa，或其他插件的传送发生时，
     * 立即中止动画并恢复原状态，让外部传送继续。这里不取消事件，避免和 CMI 打架。
     */
    @EventHandler(priority = EventPriority.LOWEST)
    public void onTeleport(PlayerTeleportEvent event) {
        if (active.isEmpty()) return;
        Animation animation = active.get(event.getPlayer().getUniqueId());
        if (animation == null || animation.finished || animation.internalTeleport) return;
        // 预加载阶段玩家还没进入旁观者状态，外部传送直接让本次 RTP 失败即可。
        abort(animation, AbortMode.FAIL);
    }

    /**
     * 动画期间不允许第三方改游戏模式。只拦这一段时间，不做全局禁指令；
     * 这是保持旁观者/相机状态完整的必要条件。
     */
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onGameModeChange(PlayerGameModeChangeEvent event) {
        if (active.isEmpty()) return;
        Animation animation = active.get(event.getPlayer().getUniqueId());
        if (animation == null || animation.finished || !animation.started
                || animation.internalGameModeChange) return;
        event.setCancelled(true);
        event.getPlayer().sendMessage(Messages.error("传送动画期间不能切换游戏模式"));
    }

    /** 死亡/重生时旁观者状态不可继续；中止动画，避免重生后仍被相机抓住。 */
    @EventHandler(priority = EventPriority.LOWEST)
    public void onRespawn(PlayerRespawnEvent event) {
        if (active.isEmpty()) return;
        Animation animation = active.get(event.getPlayer().getUniqueId());
        if (animation == null || animation.finished) return;
        abort(animation, AbortMode.FAIL);
    }

    /**
     * 退出事件用 LOWEST，抢在 CMI 保存 last location 之前把玩家送到目的地；
     * 正常退出时玩家下次上线就在 RTP 落点，不会留在半空。
     */
    @EventHandler(priority = EventPriority.LOWEST)
    public void onQuit(PlayerQuitEvent event) {
        Animation animation = active.get(event.getPlayer().getUniqueId());
        if (animation == null || animation.finished) return;
        if (!animation.started) {
            // 还没开始动画就退出：不能在这里把玩家传送到目标点，按失败结算。
            abort(animation, AbortMode.FAIL);
            return;
        }
        complete(animation, true);
    }

    private enum Phase {
        ASCENT, TOP_HOLD, DESCENT
    }

    private enum AbortMode {
        FALLBACK, FAIL
    }

    /** 动画结算回调；三个方法互斥，由动画状态机保证只调用一次。 */
    public interface Callback {
        void completed();

        void fallback();

        void failed();
    }

    private static final class Animation {
        private final Player player;
        private final Location destination;
        private final Location anchor;
        private final Location origin;
        private final RtpAnimationSettings settings;
        private final Callback callback;
        private final double eyeHeight;
        private final double totalHeight;
        private float fixedYaw;
        private float fixedPitch;
        private final float takeoffStartPitch;
        private final boolean takeoffLookActive;
        private final boolean sameWorld;
        private final boolean arrivalOnly;
        private volatile boolean destinationLoaded;
        private final int apexBaseHoldTicks;
        private final int apexDeadlineTicks;
        private final AtomicBoolean prepareSettled = new AtomicBoolean();
        private final GameMode originalGameMode;
        private final boolean originalAllowFlight;
        private final boolean originalFlying;
        private final boolean originalInvulnerable;
        private final float originalWalkSpeed;
        private final float originalFlySpeed;
        private final float originalYaw;
        private final float originalPitch;
        private final boolean originalNoPhysics;
        private final boolean originalGravity;

        private Phase phase = Phase.ASCENT;
        private int phaseTick;
        private final int ascentTicks;
        private final int descentTicks;
        private boolean entityMode;
        private boolean packetMode;
        private boolean packetBodyParked;
        private CameraRig packetCamera;
        private ClientChunkCacheWarmup chunkWarmup;
        private Runnable warmupTimer;
        private final Set<Long> pinnedChunks = new HashSet<>();
        private HudMask hudMask;
        private boolean clientReady;
        private int clientReadyTicks;
        private ArmorStand camera;
        private boolean internalGameModeChange;
        private boolean internalTeleport;
        private double descentStartY;
        private float descentPitch;
        private volatile boolean preparing;
        private volatile boolean started;
        private volatile boolean finished;
        /** 是否已写入中断恢复记录，以及是否已经真正修改过玩家状态（供 failStart 精确还原）。 */
        private boolean recoveryBegun;
        private boolean stateDirty;

        private Animation(Player player, Location destination, Location anchor,
                          RtpAnimationSettings settings, Callback callback,
                          double eyeHeight, boolean sameWorld, boolean destinationLoaded,
                          boolean arrivalOnly) {
            this.player = player;
            this.destination = destination;
            this.anchor = anchor;
            this.origin = player.getLocation().clone();
            this.settings = settings;
            this.callback = callback;
            this.eyeHeight = eyeHeight;
            this.totalHeight = AnimationMath.totalHeight(settings.segments(), settings.segmentHeight());
            this.descentStartY = destination.getY() + this.totalHeight;
            this.fixedYaw = anchor.getYaw();
            float startPitch = anchor.getPitch();
            if (!Float.isFinite(startPitch)) startPitch = (float) settings.viewPitch();
            this.takeoffStartPitch = startPitch;
            this.takeoffLookActive = settings.takeoffLookEnabled() && settings.lockView()
                    && settings.takeoffLookTicks() > 0 && !arrivalOnly;
            // 启用起飞下压时，fixedPitch 是下压目标角；升空首帧从 takeoffStartPitch
            // （玩家传送前的真实俯仰角）平滑过渡过来，不会在开镜瞬间跳到目标角。
            this.fixedPitch = takeoffLookActive
                    ? (float) settings.takeoffLookPitch() : (float) settings.viewPitch();
            this.descentPitch = this.fixedPitch;
            this.sameWorld = sameWorld;
            this.arrivalOnly = arrivalOnly;
            this.destinationLoaded = destinationLoaded;
            this.ascentTicks = Math.max(1, settings.segments()) * settings.segmentTicks();
            this.descentTicks = settings.descentTicks();
            // 目标区块未加载时至少停留 20 tick（1 秒），给区块加载/客户端收包留时间；
            // 超远距离的客户端光栅化明显更慢，额外使用 far-apex-hold-ms，避免整段下降
            // 都在客户端加载画面里播完。这里看“客户端是否已经收到目标区块”，而不是
            // destinationLoaded：点池可能早已在服务端加载了目标区块，但客户端从未收到。
            double cameraDistance = sameWorld
                    ? Math.sqrt(anchor.distanceSquared(destination))
                    : Double.MAX_VALUE;
            boolean destinationSent = false;
            if (sameWorld) {
                try {
                    destinationSent = player.isChunkSent(Chunk.getChunkKey(
                            destination.getBlockX() >> 4, destination.getBlockZ() >> 4));
                } catch (Throwable ignored) {
                    // Spigot/旧 Paper 没有 isChunkSent，按未发送处理更安全。
                }
            }
            // 跨世界必然要经历客户端切世界/加载，按远距离处理；同世界则只在
            // 客户端尚未收到目标区块且距离超过 512 格时使用远距停留。
            boolean farClientLoad = !sameWorld
                    || (!destinationSent && cameraDistance > CameraPlanner.ENTITY_MAX_DISTANCE);
            // 旧版 FIXED：先站满 top/far，再最多等 260 tick。
            // 新版 CONDITION：只站 top-hold-ms，客户端落点区块一就绪就用剩余预算提前下降；
            // far-apex-hold-ms 从“固定最低停留”变成“最多额外等待”。
            this.apexBaseHoldTicks = AnimationMath.apexBaseHoldTicks(
                    settings, farClientLoad, destinationLoaded,
                    MIN_UNLOADED_APEX_HOLD_TICKS, CLIENT_CHUNK_WAIT_MAX_TICKS);
            this.apexDeadlineTicks = AnimationMath.apexDeadlineTicks(
                    settings, farClientLoad, this.apexBaseHoldTicks,
                    CLIENT_CHUNK_WAIT_MAX_TICKS);
            this.originalGameMode = player.getGameMode();
            this.originalAllowFlight = player.getAllowFlight();
            this.originalFlying = player.isFlying();
            this.originalInvulnerable = player.isInvulnerable();
            this.originalWalkSpeed = player.getWalkSpeed();
            this.originalFlySpeed = player.getFlySpeed();
            this.originalYaw = anchor.getYaw();
            this.originalPitch = anchor.getPitch();
            this.originalNoPhysics = player.hasNoPhysics();
            this.originalGravity = player.hasGravity();
        }
    }
}
