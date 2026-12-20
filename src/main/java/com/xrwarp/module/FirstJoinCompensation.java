package com.xrwarp.module;

import com.xrwarp.model.FirstJoinPlan;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerTeleportEvent.TeleportCause;

import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * 启动期旧出生事件已过期时的显式降级补偿：进服后真实传送到计划点并核对实际位置。
 * 传送失败绝不伪称成功，调用方按返回的真实落点记录 DONE 或放弃随机重生点。
 */
final class FirstJoinCompensation {

    record Result(Location actual, boolean matched) {
    }

    private FirstJoinCompensation() {
    }

    static boolean matches(FirstJoinPlan plan, Location actual) {
        return actual != null && actual.getWorld() != null
                && plan.matches(actual.getWorld().getName(), actual.getX(), actual.getY(), actual.getZ());
    }

    static Result compensate(Player player, FirstJoinPlan plan, Logger logger) {
        Location actual = player.getLocation();
        if (matches(plan, actual)) return new Result(actual, true);
        World planWorld = Bukkit.getWorld(plan.world());
        if (planWorld == null) {
            logger.warning("首次进服启动期补偿目标世界未加载，按真实落点记录 DONE：" + player.getName());
            return new Result(actual, false);
        }
        Location target = new Location(planWorld, plan.x(), plan.y(), plan.z(), plan.yaw(), plan.pitch());
        try {
            boolean teleported = player.teleport(target, TeleportCause.PLUGIN);
            Location after = player.getLocation();
            if (teleported && matches(plan, after)) {
                logger.info("首次进服在异步启动窗口错过原生出生事件，已补偿传送到计划点：" + player.getName());
                return new Result(after, true);
            }
            logger.warning("首次进服启动期补偿传送未生效，按真实落点记录 DONE（不写入随机重生点）："
                    + player.getName());
            return new Result(after != null ? after : actual, false);
        } catch (Throwable t) {
            Location after = player.getLocation();
            logger.log(Level.WARNING, "首次进服启动期补偿传送失败，按真实落点记录 DONE："
                    + player.getName(), t);
            return new Result(after != null ? after : actual, false);
        }
    }
}
