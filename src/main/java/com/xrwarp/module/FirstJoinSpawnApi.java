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
        Class<?> eventClass;
        Class<?> connectionClass;
        Class<?> profileClass;
        try {
            eventClass = Class.forName(
                    "io.papermc.paper.event.player.AsyncPlayerSpawnLocationEvent");
            connectionClass = Class.forName(
                    "io.papermc.paper.connection.PlayerConfigurationConnection");
            profileClass = Class.forName("com.destroystokyo.paper.profile.PlayerProfile");
        } catch (ClassNotFoundException | NoClassDefFoundError missing) {
            logger.log(Level.FINE, "服务端不提供 Paper 异步出生事件，降级旧版出生事件。", missing);
            return null;
        } catch (Throwable unavailable) {
            logger.log(Level.WARNING, "Paper 异步出生事件加载失败，显式降级旧版出生事件："
                    + unavailable.getMessage(), unavailable);
            return null;
        }
        return bind(eventClass, connectionClass, profileClass, logger);
    }

    /** 独立签名绑定入口：类已加载但方法缺失/返回类型不符时输出 WARNING 并显式降级。 */
    static FirstJoinSpawnApi bind(Class<?> eventClass, Class<?> connectionClass,
                                  Class<?> profileClass, Logger logger) {
        try {
            return new FirstJoinSpawnApi(
                    eventClass.getMethod("isNewPlayer"),
                    eventClass.getMethod("getConnection"),
                    eventClass.getMethod("setSpawnLocation", Location.class),
                    connectionClass.getMethod("getProfile"),
                    profileClass.getMethod("getId"));
        } catch (Throwable bindingFailure) {
            logger.log(Level.WARNING, "Paper 异步出生事件类存在但方法签名绑定失败，"
                    + "显式降级旧版出生事件（首次落点改由旧版 SpawnLocation 事件处理）："
                    + bindingFailure.getMessage(), bindingFailure);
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
