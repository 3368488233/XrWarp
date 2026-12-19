package com.xrwarp;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.PluginManager;
import org.spigotmc.event.player.PlayerSpawnLocationEvent;

import java.lang.reflect.Method;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * P1-01：最早注册的纯内存启动事件缓冲。
 *
 * <p>onEnable 在提交配置/数据库启动 IO 之前注册本监听器，只做内存记录、不触碰磁盘：
 * 早登录玩家的 AsyncPlayerPreLoginEvent、AsyncPlayerSpawnLocationEvent/旧 PlayerSpawnLocationEvent、
 * PlayerJoinEvent、PlayerQuitEvent 按玩家原顺序缓存。配置与数据库完全就绪、运行时监听器
 * 全部注册后，插件在同一把锁内关闭缓冲并取出事件队列，随后在就绪后按原顺序重放：
 * prelogin 在启动 IO 线程补跑（原登录线程语义，避免主线程 JDBC），spawn/join 回到主线程；
 * 只有 spawn/join 而没有 prelogin 的新玩家会先补跑一次登录计划，保证首次进服只处理一次。</p>
 */
@SuppressWarnings("deprecation")
final class StartupEventBuffer implements Listener {

    enum Kind {
        PRELOGIN, SPAWN, JOIN, QUIT
    }

    record BufferedEvent(Kind kind, Event event, boolean newPlayerHint) {
    }

    record PlayerEvents(UUID playerId, List<BufferedEvent> events) {
    }

    private final XrWarpPlugin plugin;
    private final LinkedHashMap<UUID, ArrayDeque<BufferedEvent>> pending = new LinkedHashMap<>();
    private boolean accepting = true;
    private boolean registered;

    private Method asyncIsNewPlayer;
    private Method asyncGetConnection;
    private Method connectionGetProfile;
    private Method profileGetId;

    StartupEventBuffer(XrWarpPlugin plugin) {
        this.plugin = plugin;
    }

    /** 尽早注册：注解事件负责 prelogin/join/quit，出生事件按 FirstJoinService 相同优先级反射注册。 */
    void register() {
        PluginManager manager = Bukkit.getPluginManager();
        if (manager == null) return;
        synchronized (plugin) {
            accepting = true;
            pending.clear();
        }
        try {
            manager.registerEvents(this, plugin);
        } catch (Throwable registerError) {
            logWarning("启动事件缓冲监听注册失败：", registerError);
        }
        boolean spawnRegistered = registerAsyncSpawn(manager);
        if (!spawnRegistered) {
            registerLegacySpawn(manager);
        }
        registered = true;
    }

    @SuppressWarnings("unchecked")
    private boolean registerAsyncSpawn(PluginManager manager) {
        try {
            Class<? extends Event> eventClass = (Class<? extends Event>) Class.forName(
                    "io.papermc.paper.event.player.AsyncPlayerSpawnLocationEvent");
            Class<?> connectionClass = Class.forName(
                    "io.papermc.paper.connection.PlayerConfigurationConnection");
            Class<?> profileClass = Class.forName("com.destroystokyo.paper.profile.PlayerProfile");
            asyncIsNewPlayer = eventClass.getMethod("isNewPlayer");
            asyncGetConnection = eventClass.getMethod("getConnection");
            connectionGetProfile = connectionClass.getMethod("getProfile");
            profileGetId = profileClass.getMethod("getId");
            manager.registerEvent(eventClass, this, EventPriority.MONITOR,
                    (listener, event) -> captureAsyncSpawn(event), plugin);
            return true;
        } catch (Throwable unavailable) {
            logger().log(Level.FINE, "启动缓冲异步出生事件不可用，尝试旧版出生事件", unavailable);
            return false;
        }
    }

    @SuppressWarnings("unchecked")
    private void registerLegacySpawn(PluginManager manager) {
        try {
            Class<? extends Event> eventClass = (Class<? extends Event>) Class.forName(
                    "org.spigotmc.event.player.PlayerSpawnLocationEvent");
            manager.registerEvent(eventClass, this, EventPriority.MONITOR,
                    (listener, event) -> captureLegacySpawn((PlayerSpawnLocationEvent) event), plugin);
        } catch (Throwable unavailable) {
            logger().log(Level.FINE, "启动缓冲旧版出生事件不可用", unavailable);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPreLogin(AsyncPlayerPreLoginEvent event) {
        if (event == null || event.getUniqueId() == null) return;
        capture(event.getUniqueId(), Kind.PRELOGIN, event, false);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        if (event == null || event.getPlayer() == null) return;
        Player player = event.getPlayer();
        capture(player.getUniqueId(), Kind.JOIN, event, !player.hasPlayedBefore());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        if (event == null || event.getPlayer() == null) return;
        UUID uuid = event.getPlayer().getUniqueId();
        synchronized (plugin) {
            if (!accepting) return;
            pending.remove(uuid);
        }
    }

    private void captureLegacySpawn(PlayerSpawnLocationEvent event) {
        if (event == null || event.getPlayer() == null) return;
        Player player = event.getPlayer();
        capture(player.getUniqueId(), Kind.SPAWN, event, !player.hasPlayedBefore());
    }

    private void captureAsyncSpawn(Event event) {
        try {
            if (asyncIsNewPlayer == null || asyncGetConnection == null
                    || connectionGetProfile == null || profileGetId == null) {
                return;
            }
            boolean isNew = Boolean.TRUE.equals(asyncIsNewPlayer.invoke(event));
            Object connection = asyncGetConnection.invoke(event);
            if (connection == null) return;
            Object profile = connectionGetProfile.invoke(connection);
            if (profile == null) return;
            Object id = profileGetId.invoke(profile);
            if (id instanceof UUID uuid) {
                capture(uuid, Kind.SPAWN, event, isNew);
            }
        } catch (Throwable failure) {
            logger().log(Level.FINE, "启动缓冲读取异步出生事件失败，已忽略本次捕获", failure);
        }
    }

    private void capture(UUID uuid, Kind kind, Event event, boolean newPlayerHint) {
        if (uuid == null || event == null) return;
        synchronized (plugin) {
            if (!accepting) return;
            ArrayDeque<BufferedEvent> queue = pending.computeIfAbsent(uuid, key -> new ArrayDeque<>());
            // 单个玩家启动窗口内的登录链路最多几个事件；设置上限避免异常重放导致无界缓存。
            if (queue.size() < 32) {
                queue.addLast(new BufferedEvent(kind, event, newPlayerHint));
            }
        }
    }

    /**
     * 必须在持有插件锁且运行时监听器已全部注册后调用：同一临界区关闭 accepting 并取走快照，
     * 此后新事件只走运行时监听器，不会与重放重复。
     */
    List<PlayerEvents> finishAndDrain() {
        synchronized (plugin) {
            accepting = false;
            List<PlayerEvents> out = new ArrayList<>(pending.size());
            for (Map.Entry<UUID, ArrayDeque<BufferedEvent>> entry : pending.entrySet()) {
                out.add(new PlayerEvents(entry.getKey(), List.copyOf(entry.getValue())));
            }
            pending.clear();
            return out;
        }
    }

    /** 停用/启动失败清理：关闭缓冲、取消注册所有早期监听，不遗留任何线程或事件。 */
    void shutdown() {
        synchronized (plugin) {
            accepting = false;
            pending.clear();
        }
        try {
            HandlerList.unregisterAll(this);
        } catch (Throwable cleanupError) {
            logger().log(Level.FINE, "启动事件缓冲监听注销失败", cleanupError);
        }
    }

    boolean registered() {
        return registered;
    }

    private Logger logger() {
        return plugin.getLogger();
    }

    private void logWarning(String message, Throwable error) {
        try {
            logger().log(Level.WARNING, message, error);
        } catch (RuntimeException ignored) {
            // 日志器不可用不能影响启动主线；错误本身已源于可选监听注册。
        }
    }
}
