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
    private volatile boolean available = true;

    public AnimationRecovery(Plugin plugin, SchedulerAdapter scheduler) {
        this.scheduler = scheduler;
        this.logger = plugin.getLogger();
        this.store = new AnimationRecoveryStore(plugin.getDataFolder().toPath().resolve(FILE_NAME));
        if (!store.load()) {
            available = false;
            logger.warning("动画中断恢复表读取失败，本次动画改走直传（避免无法落盘时卡在旁观者）");
        }
    }

    /**
     * 动画开始前登记。写盘失败返回 false，调用方应放弃动画改走直传：
     * 宁可少一段动画，也不让玩家承担被卡在旁观者模式的风险。
     */
    public boolean begin(Player player, GameMode originalMode, Location origin) {
        if (!available || player == null || origin == null || origin.getWorld() == null) return false;
        AnimationRecoveryStore.Entry entry = new AnimationRecoveryStore.Entry(
                player.getUniqueId(),
                originalMode == null ? GameMode.SURVIVAL.name() : originalMode.name(),
                origin.getWorld().getName(),
                origin.getX(), origin.getY(), origin.getZ(),
                origin.getYaw(), origin.getPitch(),
                System.currentTimeMillis());
        if (!store.put(entry)) {
            logger.warning("动画中断恢复表写入失败：" + player.getName()
                    + "，本次改为直接传送，避免动画中途被强杀后卡在旁观者模式");
            return false;
        }
        return true;
    }

    /** 恢复成功后才调用；恢复失败或玩家离线时保留记录，留给下次登录继续兜底。 */
    public void end(UUID player) {
        if (!available || player == null) return;
        store.remove(player);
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
            store.remove(player.getUniqueId());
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
            player.sendMessage(Messages.error(world == null
                    ? "上次随机传送被服务器中断，已恢复你的状态"
                    : "上次随机传送被服务器中断，已把你送回出发点"));
            store.remove(player.getUniqueId());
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
        } catch (Throwable ignored) {
            // 旧版服务端没有 hasNoPhysics/hasGravity：只有旁观者或零速度才算卡住。
            try {
                return player.getGameMode() == GameMode.SPECTATOR || player.getWalkSpeed() <= 0.001f;
            } catch (Throwable ignoredAgain) {
                // 连基础状态都读不到时不能把玩家判定为“卡住”后强行回溯；保留记录等下次登录。
                return false;
            }
        }
    }

    /** 管理命令清除玩家状态时一并清掉中断记录，避免事后又把玩家送回旧出发点。 */
    public void clear(UUID player) {
        if (!available || player == null) return;
        store.remove(player);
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