package com.xrwarp.api;

import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;

/**
 * 随机传送成功后触发，在玩家实体线程同步调用。只通知结果，不可取消；
 * 不包含费用/余额等经济细节，避免把内部结算顺序暴露成 API 契约。
 */
public final class XrWarpPostTeleportEvent extends Event {

    private static final HandlerList HANDLERS = new HandlerList();

    private final Player player;
    private final Location location;
    private final String regionId;
    private final String displayName;

    public XrWarpPostTeleportEvent(Player player, Location location, String regionId, String displayName) {
        super(false);
        this.player = player;
        this.location = location == null ? null : location.clone();
        this.regionId = regionId;
        this.displayName = displayName;
    }

    public Player getPlayer() {
        return player;
    }

    /** 返回副本，监听器修改不会影响玩家实际位置。 */
    public Location getLocation() {
        return location == null ? null : location.clone();
    }

    public String getRegionId() {
        return regionId;
    }

    public String getDisplayName() {
        return displayName;
    }

    @Override
    public HandlerList getHandlers() {
        return HANDLERS;
    }

    public static HandlerList getHandlerList() {
        return HANDLERS;
    }
}
