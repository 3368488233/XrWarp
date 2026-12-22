package com.xrwarp.animation;

import com.xrwarp.animation.camera.CameraPlanner;
import com.xrwarp.animation.camera.CameraRig;
import com.xrwarp.animation.camera.ClientChunkCacheWarmup;
import com.xrwarp.animation.camera.HudMask;
import com.xrwarp.config.XrConfig.RtpAnimationSettings;
import org.bukkit.Chunk;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.ArmorStand;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;

import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 单次动画的状态容器。
 *
 * <p>只保存数据与“内部传送/内部游戏模式切换”这两个防误杀标记方法；
 * 策略判定、相机、watchdog 结算与状态恢复分别位于独立协作类，避免再次膨胀成上帝类。</p>
 */
final class AnimationSession {

    /** 客户端收到目标区块后，再等其完成网格构建的 tick 数（1 秒）。 */
    static final int CLIENT_MESH_SETTLE_TICKS = 20;
    /** 等待客户端目标区块的最大额外 tick 数，避免坏网络把动画卡死。 */
    static final int CLIENT_CHUNK_WAIT_MAX_TICKS = 260;
    /** 目标区块未加载时，顶点至少停留的 tick 数（1 秒），给区块加载和客户端收包留时间。 */
    static final int MIN_UNLOADED_APEX_HOLD_TICKS = 20;

    final Player player;
    final Location destination;
    final Location anchor;
    final Location origin;
    final RtpAnimationSettings settings;
    final RtpAnimationService.Callback callback;
    final double eyeHeight;
    final double totalHeight;
    float fixedYaw;
    float fixedPitch;
    final float takeoffStartPitch;
    final boolean takeoffLookActive;
    final boolean sameWorld;
    final boolean arrivalOnly;
    volatile boolean destinationLoaded;
    final int apexBaseHoldTicks;
    final int apexDeadlineTicks;
    final AtomicBoolean prepareSettled = new AtomicBoolean();
    final GameMode originalGameMode;
    final boolean originalAllowFlight;
    final boolean originalFlying;
    final boolean originalInvulnerable;
    final float originalWalkSpeed;
    final float originalFlySpeed;
    final float originalYaw;
    final float originalPitch;
    final boolean originalNoPhysics;
    final boolean originalGravity;

    AnimationPhase phase = AnimationPhase.ASCENT;
    int phaseTick;
    final int ascentTicks;
    final int descentTicks;
    boolean entityMode;
    boolean packetMode;
    boolean packetBodyParked;
    CameraRig packetCamera;
    ClientChunkCacheWarmup chunkWarmup;
    Runnable warmupTimer;
    final Set<Long> pinnedChunks = new HashSet<>();
    HudMask hudMask;
    boolean clientReady;
    int clientReadyTicks;
    ArmorStand camera;
    boolean internalGameModeChange;
    boolean internalTeleport;
    double descentStartY;
    float descentPitch;
    volatile boolean preparing;
    volatile boolean started;
    volatile boolean finished;
    /** 是否已写入中断恢复记录，以及是否已经真正修改过玩家状态（供 failStart 精确还原）。 */
    boolean recoveryBegun;
    volatile boolean recoveryPending;
    boolean stateDirty;

    AnimationSession(Player player, Location destination, Location anchor,
                     RtpAnimationSettings settings, RtpAnimationService.Callback callback,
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
            } catch (RuntimeException | LinkageError suppressedError) {
                com.xrwarp.util.CatchLog.suppressed("AnimationSession", "可选兼容或清理路径", suppressedError);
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

    /** 内部游戏模式切换必须打标记，避免被自己的 PlayerGameModeChangeEvent 拦截。 */
    void setGameModeInternal(GameMode mode) {
        internalGameModeChange = true;
        try {
            player.setGameMode(mode);
        } finally {
            internalGameModeChange = false;
        }
    }

    /**
     * 旁观目标切换本身会触发 cause=SPECTATE 的 PlayerTeleportEvent；这是动画内部动作，
     * 不是外部传送。必须和玩家传送一样打内部标记，否则动画会在启动第一毫秒被自己中止。
     */
    void setSpectatorTargetInternal(Entity target) {
        internalTeleport = true;
        try {
            player.setSpectatorTarget(target);
        } finally {
            internalTeleport = false;
        }
    }

    boolean teleportPlayerInternal(Location target) {
        internalTeleport = true;
        try {
            return player.teleport(target);
        } catch (Throwable t) {
            return false;
        } finally {
            internalTeleport = false;
        }
    }
}
