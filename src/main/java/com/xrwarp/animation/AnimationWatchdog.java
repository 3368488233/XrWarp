package com.xrwarp.animation;

import com.xrwarp.config.XrConfig;
import com.xrwarp.util.CmiBackBridge;
import com.xrwarp.scheduler.SchedulerAdapter;

import java.util.ArrayList;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * 动画 watchdog 与结算块。
 *
 * <p>维护唯一活跃动画注册表、理论上限 tick 预算、取消/关服入口，并统一收口
 * finish/complete/abort/failStart 四条结算路径：先释放预热与预加载占位，再清相机、
 * 补传目的地、恢复状态，最后才回调调用方，避免任何一条路径漏清理或双重结算。</p>
 */
final class AnimationWatchdog {

    /** 目的地预加载区块异步预生成的最长等待 tick 数；与 beginPreload 的定时器一致。 */
    static final int PRELOAD_TIMEOUT_TICKS = 400;
    /** watchdog 在理论最坏耗时之外额外预留的 tick 数，覆盖调度抖动与一次实体传送。 */
    static final int WATCHDOG_SAFETY_MARGIN_TICKS = 100;

    private final XrConfig config;
    private final SchedulerAdapter scheduler;
    private final AnimationCameraController camera;
    private final AnimationStateRecovery recovery;
    private final Consumer<AnimationSession> releaseWarmup;
    private final Consumer<AnimationSession> unpinPreloadChunks;
    private final Logger logger;
    /** 只允许一个玩家同时存在一个动画，避免重复 RTP 把相机状态叠在一起。 */
    private final Map<UUID, AnimationSession> active = new ConcurrentHashMap<>();
    private volatile boolean shuttingDown;

    AnimationWatchdog(XrConfig config, SchedulerAdapter scheduler,
                      AnimationCameraController camera, AnimationStateRecovery recovery,
                      Consumer<AnimationSession> releaseWarmup,
                      Consumer<AnimationSession> unpinPreloadChunks,
                      Logger logger) {
        this.config = config;
        this.scheduler = scheduler;
        this.camera = camera;
        this.recovery = recovery;
        this.releaseWarmup = releaseWarmup;
        this.unpinPreloadChunks = unpinPreloadChunks;
        this.logger = logger;
    }

    boolean shuttingDown() {
        return shuttingDown;
    }

    /** 注册成功返回 true；已有同名活跃动画时返回 false。 */
    boolean register(AnimationSession animation) {
        return active.putIfAbsent(animation.player.getUniqueId(), animation) == null;
    }

    AnimationSession find(UUID uuid) {
        return active.get(uuid);
    }

    /** 仅当映射仍指向这一次动画时才视为活跃，防止旧回调误操作新动画。 */
    boolean owns(AnimationSession animation) {
        return active.get(animation.player.getUniqueId()) == animation;
    }

    boolean isEmpty() {
        return active.isEmpty();
    }

    void remove(AnimationSession animation) {
        active.remove(animation.player.getUniqueId(), animation);
    }

    /**
     * 单次动画的理论最坏 tick 数，供 TeleportService 设置 watchdog。
     *
     * <p>不能只用 {@code totalTicks()}：超远距离还要叠加目的地区块异步预加载（最多 400 tick）
     * 和顶点客户端区块就绪门（最多 260 tick）。只按动画时长设 watchdog，会在等待客户端
     * 加载时被误判为卡死并强制取消。</p>
     */
    int maximumTicks() {
        return config.rtpAnimation().worstCaseTicks(PRELOAD_TIMEOUT_TICKS,
                AnimationSession.CLIENT_CHUNK_WAIT_MAX_TICKS, WATCHDOG_SAFETY_MARGIN_TICKS);
    }

    /** 该玩家是否正在播放动画；第三方传送拦截用它避免叠加两段动画。 */
    boolean isAnimating(UUID uuid) {
        if (uuid == null) return false;
        AnimationSession animation = active.get(uuid);
        return animation != null && !animation.finished;
    }

    /** 按 UUID 取消；watchdog 没有 Player 引用时使用，避免主线程外查玩家。 */
    void cancel(UUID uuid) {
        if (uuid == null) return;
        AnimationSession animation = active.get(uuid);
        if (animation != null && !animation.finished) {
            abort(animation, AnimationAbortMode.FAIL);
        }
    }

    /** 插件关闭时把所有进行中的动画直接完成到目的地并恢复状态。 */
    void shutdown() {
        shuttingDown = true;
        for (AnimationSession animation : new ArrayList<>(active.values())) {
            if (animation.started) {
                complete(animation, true);
            } else {
                abort(animation, AnimationAbortMode.FAIL);
            }
        }
        active.clear();
    }

    /**
     * 启动失败的统一清理：相机可能已经生成/旁观目标可能已切换，恢复记录也可能已经落盘。
     * 少清任何一项都会留下隐形盔甲架、旁观者状态或下一次登录的假“中断恢复”。
     */
    void failStart(AnimationSession animation) {
        active.remove(animation.player.getUniqueId(), animation);
        releaseWarmup.accept(animation);
        unpinPreloadChunks.accept(animation);
        camera.cleanupCamera(animation);
        recovery.endAfterStartFailure(animation);
    }

    void finish(AnimationSession animation, boolean success) {
        settle(animation, success, true);
    }

    /**
     * 退出/关服时直接把玩家送到目的地并恢复状态；不播放收尾音效，
     * 落点补传失败也不回退直传，而是按失败结算。
     */
    void complete(AnimationSession animation, boolean success) {
        settle(animation, success, false);
    }

    /**
     * 所有结算路径的唯一收口：标记结束、移除相机、恢复玩家、补传目的地、回调调用方。
     *
     * @param normal true 为正常结束（播放音效、补传失败可回退直传）；
     *               false 为退出/关服结算（不播音效、补传失败按失败结算）
     */
    private void settle(AnimationSession animation, boolean success, boolean normal) {
        if (animation.finished) return;
        animation.finished = true;
        releaseWarmup.accept(animation);
        active.remove(animation.player.getUniqueId(), animation);
        camera.cleanupCamera(animation);
        unpinPreloadChunks.accept(animation);
        // 失败路径不能把玩家强行送到目标点；只有成功结算才补一次目的地传送。
        boolean arrived = success && recovery.ensureAtDestination(animation);
        // 恢复动作成功才删中断记录；玩家已离线或恢复抛异常时保留，交给下次登录的
        // AnimationRecovery 兜底，避免把仍停在旁观者/无物理状态的玩家误当成已恢复。
        recovery.restoreAndEnd(animation);
        if (success && arrived) {
            // 锁视角动画结束时沿用下降段的固定方位角（落点来向），避免最后一次转头；
            // 未锁视角时玩家自己控制朝向，保持目标 yaw 即可。
            float endYaw = animation.settings.lockView()
                    ? animation.fixedYaw : animation.destination.getYaw();
            animation.player.setRotation(endYaw, animation.destination.getPitch());
            if (normal && animation.settings.sound()) camera.playSound(animation, false);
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

    void abort(AnimationSession animation, AnimationAbortMode mode) {
        if (animation.finished) return;
        animation.finished = true;
        releaseWarmup.accept(animation);
        active.remove(animation.player.getUniqueId(), animation);
        camera.cleanupCamera(animation);
        unpinPreloadChunks.accept(animation);
        recovery.restoreAndEnd(animation);
        if (mode == AnimationAbortMode.FALLBACK) {
            callbackFallback(animation);
        } else {
            callbackFailed(animation);
        }
    }

    void scheduleNext(AnimationSession animation, Consumer<AnimationSession> step) {
        try {
            scheduler.runAtEntityLater(animation.player, () -> step.accept(animation), 1L);
        } catch (Throwable t) {
            // 调度器已经拒绝（插件关闭/玩家离线）：清理状态，让调用方走直传或退款。
            abort(animation, AnimationAbortMode.FALLBACK);
        }
    }

    private void scheduleBackBridge(AnimationSession animation) {
        for (int delay : new int[]{2, 5}) {
            try {
                scheduler.runAtEntityLater(animation.player,
                        () -> CmiBackBridge.setBackLocation(animation.player, animation.origin),
                        delay);
            } catch (RuntimeException | LinkageError suppressedError) {
                com.xrwarp.util.CatchLog.suppressed("AnimationWatchdog", "可选兼容或清理路径", suppressedError);
                // 玩家已离线/调度器关闭：直接跳过，不影响成功结算。
            }
        }
    }

    private void callbackCompleted(AnimationSession animation) {
        try {
            animation.callback.completed();
        } catch (Throwable t) {
            logger.log(Level.WARNING, "RTP 动画成功回调失败：" + animation.player.getName(), t);
        }
    }

    private void callbackFallback(AnimationSession animation) {
        try {
            animation.callback.fallback();
        } catch (Throwable t) {
            logger.log(Level.WARNING, "RTP 动画回退回调失败：" + animation.player.getName(), t);
        }
    }

    private void callbackFailed(AnimationSession animation) {
        try {
            animation.callback.failed();
        } catch (Throwable t) {
            logger.log(Level.WARNING, "RTP 动画失败回调失败：" + animation.player.getName(), t);
        }
    }
}
