package com.xrwarp.api;

import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.event.Cancellable;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;

/**
 * 随机传送最终落点已确认、即将扣费传送前触发，在玩家实体线程同步调用。
 * 取消后不会扣费、不会传送、不会写入冷却；监听器抛出的异常由插件记录并忽略。
 */
public final class XrWarpPreTeleportEvent extends Event implements Cancellable {

    private static final HandlerList HANDLERS = new HandlerList();

    private final Player player;
    private final Location target;
    private final String regionId;
    private final String displayName;
    private boolean cancelled;

    public XrWarpPreTeleportEvent(Player player, Location target, String regionId, String displayName) {
        super(false);
        this.player = player;
        this.target = target == null ? null : target.clone();
        this.regionId = regionId;
        this.displayName = displayName;
    }

    public Player getPlayer() {
        return player;
    }

    /** 返回副本，监听器修改不会影响实际传送。 */
    public Location getTarget() {
        return target == null ? null : target.clone();
    }

    public String getRegionId() {
        return regionId;
    }

    public String getDisplayName() {
        return displayName;
    }

    @Override
    public boolean isCancelled() {
        return cancelled;
    }

    @Override
    public void setCancelled(boolean cancel) {
        this.cancelled = cancel;
    }

    @Override
    public HandlerList getHandlers() {
        return HANDLERS;
    }

    public static HandlerList getHandlerList() {
        return HANDLERS;
    }
}
