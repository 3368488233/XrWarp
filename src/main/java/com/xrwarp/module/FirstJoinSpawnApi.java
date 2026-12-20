package com.xrwarp.module;

import org.bukkit.Location;
import org.bukkit.event.Event;

import java.lang.reflect.Method;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;

/** Paper/Folia 异步出生事件的反射桥：统一解析新玩家标记、连接 UUID 与当前有效事件的动作。 */
final class FirstJoinSpawnApi {

    record Parsed(UUID uuid, boolean newPlayer) {
    }

    private final Method isNewPlayer;
    private final Method getConnection;
    private final Method setSpawnLocation;
    private final Method getProfile;
    private final Method getId;

    private FirstJoinSpawnApi(Method isNewPlayer, Method getConnection, Method setSpawnLocation,
                              Method getProfile, Method getId) {
        this.isNewPlayer = isNewPlayer;
        this.getConnection = getConnection;
        this.setSpawnLocation = setSpawnLocation;
        this.getProfile = getProfile;
        this.getId = getId;
    }

    static FirstJoinSpawnApi probe(Logger logger) {
        try {
            Class<?> eventClass = Class.forName(
                    "io.papermc.paper.event.player.AsyncPlayerSpawnLocationEvent");
            Class<?> connectionClass = Class.forName(
                    "io.papermc.paper.connection.PlayerConfigurationConnection");
            Class<?> profileClass = Class.forName("com.destroystokyo.paper.profile.PlayerProfile");
            return new FirstJoinSpawnApi(
                    eventClass.getMethod("isNewPlayer"),
                    eventClass.getMethod("getConnection"),
                    eventClass.getMethod("setSpawnLocation", Location.class),
                    connectionClass.getMethod("getProfile"),
                    profileClass.getMethod("getId"));
        } catch (Throwable unavailable) {
            logger.log(Level.FINE, "异步出生事件不可用，尝试旧版出生事件。", unavailable);
            return null;
        }
    }

    Parsed parse(Event event) throws ReflectiveOperationException {
        boolean isNew = Boolean.TRUE.equals(isNewPlayer.invoke(event));
        Object connection = getConnection.invoke(event);
        if (connection == null) return new Parsed(null, isNew);
        Object profile = getProfile.invoke(connection);
        if (profile == null) return new Parsed(null, isNew);
        Object id = getId.invoke(profile);
        return new Parsed(id instanceof UUID uuid ? uuid : null, isNew);
    }

    void setSpawnLocation(Event event, Location location) throws ReflectiveOperationException {
        setSpawnLocation.invoke(event, location);
    }
}
