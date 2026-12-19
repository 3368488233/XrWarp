package io.papermc.paper.event.player;

import io.papermc.paper.connection.PlayerConfigurationConnection;
import org.bukkit.Location;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;

/** 测试桩：模拟 Paper 26.x 配置阶段异步出生事件，供启动竞态回归注入早登录。 */
public class AsyncPlayerSpawnLocationEvent extends Event {
    private static final HandlerList HANDLERS = new HandlerList();
    private final PlayerConfigurationConnection connection;
    private final boolean newPlayer;
    private Location spawnLocation;

    public AsyncPlayerSpawnLocationEvent(PlayerConfigurationConnection connection,
                                         boolean newPlayer, Location spawnLocation) {
        this.connection = connection;
        this.newPlayer = newPlayer;
        this.spawnLocation = spawnLocation;
    }

    public boolean isNewPlayer() {
        return newPlayer;
    }

    public PlayerConfigurationConnection getConnection() {
        return connection;
    }

    public Location getSpawnLocation() {
        return spawnLocation;
    }

    public void setSpawnLocation(Location spawnLocation) {
        this.spawnLocation = spawnLocation;
    }

    @Override
    public HandlerList getHandlers() {
        return HANDLERS;
    }

    public static HandlerList getHandlerList() {
        return HANDLERS;
    }
}
