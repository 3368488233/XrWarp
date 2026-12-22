package com.xrwarp.animation;

import com.xrwarp.scheduler.SchedulerAdapter;
import com.xrwarp.util.Messages;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.plugin.Plugin;
import org.bukkit.util.Vector;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * 动画中断保护的 Bukkit 侧。
 *
 * <p>{@link RtpAnimationService} 播放期间会临时改游戏模式、飞行、物理与无敌，这些状态
 * 会被写进 playerdata。正常结算会全部还原；但如果服务端被强杀（kill -9、断电、OOM），
 * 玩家下次上线就可能是旁观者，或者以“无物理、无重力”的姿态悬在半空。这里把动画开始
 * 前的状态落盘，上线时补上还原。</p>
 *
 * <p>只处理“上次确实异常中断”的情况：正常结算会立刻删掉记录，因此不会干扰正常玩家。
 * 恢复动作放到玩家落地后的下一 tick，避免和其他登录类插件（CMI 出生点等）抢位置。</p>
 */
public final class AnimationRecovery implements Listener {

    private static final String FILE_NAME = "animation-recovery.tsv";

    private final SchedulerAdapter scheduler;
    private final Logger logger;
    private final AnimationRecoveryStore store;
    private final ExecutorService io;
    private final AtomicBoolean accepting = new AtomicBoolean(true);
    private volatile boolean available = true;

    public AnimationRecovery(Plugin plugin, SchedulerAdapter scheduler) {
        this(plugin, scheduler, loadOnCallingThread(plugin));
    }

    private AnimationRecovery(Plugin plugin, SchedulerAdapter scheduler,
                              AnimationRecoveryStore loadedStore) {
        this.scheduler = scheduler;
        this.logger = plugin.getLogger();
        this.store = loadedStore;
        if (!loadedStore.available()) {
            this.available = false;
            this.logger.warning("动画中断恢复表读取失败，本次动画改走直传（避免无法落盘时卡在旁观者）");
        }
        this.io = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "XrWarp-AnimationRecovery-IO");
            thread.setDaemon(true);
            return thread;
        });
    }

    /** 只允许在启动 IO 线程调用：载入恢复表并完成内存装配，主线程只接收结果。 */
    public static AnimationRecovery createOnIo(Plugin plugin, SchedulerAdapter scheduler) {
        return new AnimationRecovery(plugin, scheduler, loadOnCallingThread(plugin));
    }

    /**
     * 启动 IO 线程异步装配入口；返回的 Future 完成时恢复表已加载完毕，
     * 主线程可安全执行 {@code new AnimationRecovery} 的内存接线而不读盘。
     */
    public static CompletableFuture<AnimationRecovery> createAsync(
            Plugin plugin, SchedulerAdapter scheduler, ExecutorService ioExecutor) {
        if (ioExecutor == null) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("ioExecutor 不能为空"));
        }
        return CompletableFuture.supplyAsync(() -> createOnIo(plugin, scheduler), ioExecutor);
    }

    /** 无执行器参数的异步入口：使用专用短生命周期 IO 线程，不在调用线程读盘。 */
    public static CompletableFuture<AnimationRecovery> createAsync(
            Plugin plugin, SchedulerAdapter scheduler) {
        return CompletableFuture.supplyAsync(() -> createOnIo(plugin, scheduler));
    }

    private static AnimationRecoveryStore loadOnCallingThread(Plugin plugin) {
        AnimationRecoveryStore store = new AnimationRecoveryStore(
                plugin.getDataFolder().toPath().resolve(FILE_NAME));
        if (!store.load()) {
            store.markUnavailable();
        }
        return store;
    }

    /**
     * 兼容旧调用方的登记入口：仅更新内存并在专用 IO 线程排队落盘，绝不在调用线程写文件。
     *
     * <p>返回 true 只表示已接受排队，不代表已经持久化；依赖“落盘成功后才改玩家状态”的
     * 新调用方必须使用 {@link #beginAsync(Player, GameMode, Location, Consumer)}。
     * 该入口已弃用，内部主流程只使用 beginAsync。</p>
     *
     * @deprecated 仅排队不等待落盘，请改用 {@link #beginAsync}
     */
    @Deprecated
    public boolean begin(Player player, GameMode originalMode, Location origin) {
        if (!available || player == null || origin == null || origin.getWorld() == null) return false;
        return beginAsync(player, originalMode, origin, null);
    }

    /**
     * 异步登记动画中断恢复记录。内存可见性立即生效，落盘在专用 IO 线程完成；
     * 回调只调用一次，true 表示已安全落盘，false 表示写盘失败（调用方必须回退直传）。
     */
    public boolean beginAsync(Player player, GameMode originalMode, Location origin,
                              Consumer<Boolean> onPersisted) {
        if (!available || player == null || origin == null || origin.getWorld() == null
                || !accepting.get()) {
            return false;
        }
        AnimationRecoveryStore.Entry entry;
        try {
            entry = new AnimationRecoveryStore.Entry(
                    player.getUniqueId(),
                    originalMode == null ? GameMode.SURVIVAL.name() : originalMode.name(),
                    origin.getWorld().getName(),
                    origin.getX(), origin.getY(), origin.getZ(),
                    origin.getYaw(), origin.getPitch(),
                    System.currentTimeMillis());
        } catch (RuntimeException e) {
            return false;
        }
        // 内存先更新，保证 pending/onJoin 在落盘完成前也能一致看到 PENDING 状态；
        // 落盘失败会回滚并回调 false，调用方不得修改玩家状态。
        final AnimationRecoveryStore.Entry previous = store.stagePut(entry);
        try {
            io.execute(() -> {
                boolean ok = false;
                try {
                    ok = store.flushSnapshot();
                } catch (RuntimeException e) {
                    ok = false;
                }
                if (!ok) {
                    store.rollback(entry.player(), previous);
                    logger.warning("动画中断恢复表写入失败：" + player.getName()
                            + "，本次改为直接传送，避免动画中途被强杀后卡在旁观者模式");
                }
                if (onPersisted != null) {
                    try {
                        onPersisted.accept(ok);
                    } catch (Throwable t) {
                        logger.log(Level.WARNING, "动画恢复落盘回调异常", t);
                    }
                }
            });
        } catch (RejectedExecutionException e) {
            store.rollback(entry.player(), previous);
            return false;
        }
        return true;
    }

    /** 恢复成功后才调用；恢复失败或玩家离线时保留记录，留给下次登录继续兜底。 */
    public void end(UUID player) {
        if (!available || player == null) return;
        removeAsyncInternal(player);
    }

    private void removeAsyncInternal(UUID player) {
        AnimationRecoveryStore.Entry removed = store.stageRemove(player);
        if (removed == null) return;
        if (!accepting.get()) return;
        try {
            io.execute(() -> {
                if (!store.flushSnapshot()) {
                    logger.warning("动画中断恢复表清理落盘失败：" + player);
                }
            });
        } catch (RejectedExecutionException ignored) {
            // 关服收尾阶段由 flushBlocking 统一落盘。
        }
    }

    /** 管理命令异步清理恢复记录；不阻塞调用线程，完成回调在 IO 线程触发。 */
    public CompletableFuture<Boolean> clearAsync(UUID player) {
        CompletableFuture<Boolean> future = new CompletableFuture<>();
        if (!available || player == null) {
            future.complete(true);
            return future;
        }
        removeAsyncInternal(player);
        if (!accepting.get()) {
            future.complete(true);
            return future;
        }
        try {
            io.execute(() -> future.complete(store.flushSnapshot()));
        } catch (RejectedExecutionException e) {
            future.complete(false);
        }
        return future;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        if (!available) return;
        Player player = event.getPlayer();
        store.get(player.getUniqueId()).ifPresent(entry -> {
            try {
                // 下一 tick 再动：让 CMI 等登录类插件先摆好出生点，恢复动作以本插件为准。
                // 记录先保留：恢复失败/玩家在延迟期间退出时，下次登录还能再试一次。
                scheduler.runAtEntityLater(player, () -> restore(player, entry), 1L);
            } catch (Throwable t) {
                restore(player, entry);
            }
        });
    }

    private void restore(Player player, AnimationRecoveryStore.Entry entry) {
        if (player == null || !player.isOnline()) return;
        // 只有“真的被卡住”才做完整恢复：旁观者、没有重力、速度被压成 0，三者任一即可。
        // 记录也可能来自另一个窗口——动画已经结算完、刚删完记录前进程被杀，此时玩家状态
        // 完全正常，再把人家传送回很久以前的出发点就是纯打扰；这种情况只清记录。
        if (!looksStuck(player)) {
            removeAsyncInternal(player.getUniqueId());
            logger.info("动画恢复表里有一条已完成记录（玩家状态正常），直接清理：" + player.getName());
            return;
        }
        try {
            player.setNoPhysics(false);
            player.setGravity(true);
            player.setFallDistance(0.0f);
            player.setVelocity(new Vector(0, 0, 0));
            player.setInvulnerable(false);
            // 动画会把行走/飞行速度压到 0，被强杀时可能留在 playerdata 里；
            // 恢复时回到服务端默认值，避免玩家“能飞但挪不动”。
            player.setWalkSpeed(0.2f);
            player.setFlySpeed(0.1f);
            World world = Bukkit.getWorld(entry.world());
            if (world != null) {
                if (!player.teleport(new Location(world, entry.x(), entry.y(), entry.z(),
                        entry.yaw(), entry.pitch()))) {
                    throw new IllegalStateException("未能回到动画出发点");
                }
            } else {
                logger.warning("动画中断恢复的世界未加载，已只恢复玩家状态：" + entry.world());
            }
            GameMode mode = parseMode(entry.gameMode());
            if (mode == null) {
                throw new IllegalStateException("恢复记录里的游戏模式非法：" + entry.gameMode());
            }
            if (player.getGameMode() != mode) {
                player.setGameMode(mode);
            }
            if (player.getGameMode() != mode) {
                throw new IllegalStateException("游戏模式恢复被其他插件取消：" + mode);
            }
            // 创造/旁观允许飞行；其余模式收起飞行，避免残留“能飞但不能飞”的错位状态。
            boolean mayFly = player.getGameMode() == GameMode.CREATIVE
                    || player.getGameMode() == GameMode.SPECTATOR;
            player.setAllowFlight(mayFly);
            if (!mayFly) {
                player.setFlying(false);
            }
            if (world == null) {
                Messages.notifyError(player, "animation.interrupted-restore",
                        "上次随机传送被服务器中断，已恢复你的状态");
            } else {
                Messages.notifyError(player, "animation.interrupted-return",
                        "上次随机传送被服务器中断，已把你送回出发点");
            }
            removeAsyncInternal(player.getUniqueId());
            logger.info("已恢复动画被中断的玩家：" + player.getName()
                    + "（游戏模式=" + entry.gameMode() + "）");
        } catch (Throwable t) {
            // 保留记录：下次登录再尝试，不能把仍处于异常状态的玩家当成已恢复。
            logger.log(Level.WARNING, "动画中断恢复失败，已保留记录等待下次登录：" + player.getName(), t);
        }
    }

    /** 判断玩家是否仍停留在动画中途的状态。读不到 Paper 的 hasGravity 时按“没卡住”处理。 */
    private static boolean looksStuck(Player player) {
        try {
            if (player.getGameMode() == GameMode.SPECTATOR) return true;
            if (player.hasNoPhysics() || !player.hasGravity()) return true;
            return player.getWalkSpeed() <= 0.001f;
        } catch (Throwable suppressedError) {
            com.xrwarp.util.CatchLog.suppressed("AnimationRecovery", "可选兼容或清理路径", suppressedError);
            // 旧版服务端没有 hasNoPhysics/hasGravity：只有旁观者或零速度才算卡住。
            try {
                return player.getGameMode() == GameMode.SPECTATOR || player.getWalkSpeed() <= 0.001f;
            } catch (Throwable suppressedFailure) {
                com.xrwarp.util.CatchLog.suppressed("AnimationRecovery", "可选兼容或清理路径", suppressedFailure);
                // 连基础状态都读不到时不能把玩家判定为“卡住”后强行回溯；保留记录等下次登录。
                return false;
            }
        }
    }

    /** 管理命令清除玩家状态时一并清掉中断记录，避免事后又把玩家送回旧出发点。 */
    public void clear(UUID player) {
        if (!available || player == null) return;
        removeAsyncInternal(player);
    }

    /** 插件关闭时停止接收新登记；已排队任务由 shutdown 后 flushBlocking 收尾。 */
    public void shutdown() {
        accepting.set(false);
        io.shutdown();
    }

    /** 在插件专用 IO 线程等待收尾并确保最终内存快照落盘；禁止在主线程调用。 */
    public void flushBlocking() {
        try {
            if (!io.isTerminated()) {
                io.shutdown();
                io.awaitTermination(3, TimeUnit.SECONDS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (available) store.flushSnapshot();
    }

    private static GameMode parseMode(String name) {
        if (name == null) return null;
        try {
            return GameMode.valueOf(name);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** 当前是否还有未结算的动画记录，供诊断命令使用。 */
    public int pending() {
        return available ? store.size() : 0;
    }
}
