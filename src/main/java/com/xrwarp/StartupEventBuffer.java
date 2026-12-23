package com.xrwarp;

import com.xrwarp.animation.AnimationRecovery;
import com.xrwarp.module.FirstJoinService;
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
 * P1-01：最早注册且在成功启用期间常驻的登录事件门控。
 *
 * <p>启动期（配置/数据库 IO 与运行时装配期间）只做内存缓冲，不触碰磁盘。配置与数据库
 * 完全就绪、运行时服务装配完成后，插件在同一把锁内进入重放阶段并取走快照；重放期间
 * 新到的登录事件继续进入同一队列，由 {@link #finishReplayBatchAndDrain()} 接续重放，
 * 直到队列清空才原子切换到实时直通。运行时首登监听不再单独注册，所有 prelogin/spawn/
 * join/quit 都经由本门控唯一分派，因此在 completeStartup 与 HandlerList 快照并发时
 * 不存在“缓冲已关闭但运行时监听尚未进入旧快照”的丢事件窗口，也不会重复处理。</p>
 *
 * <p>启动期已派发完毕的旧 AsyncPlayerSpawnLocationEvent/PlayerSpawnLocationEvent 不会被
 * 事后 setter 改写：服务器在监听器返回时已经固定了真实初始落点。重放只登记“启动期出生
 * 事件已过期”的事实，由首登服务在玩家进服后通过明确补偿传送到计划点并核对实际位置，
 * 绝不伪造 DONE/已改写。就绪后的实时出生事件仍在原回调栈内同步改写有效落点。</p>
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

    record AsyncSpawnMethods(Class<? extends Event> eventClass, Method isNewPlayer,
                             Method getConnection, Method getProfile, Method getId) {
    }

    private final XrWarpPlugin plugin;
    private final LinkedHashMap<UUID, ArrayDeque<BufferedEvent>> pending = new LinkedHashMap<>();
    /** 仅在队列已清空且启动完成时置 true；此后事件在回调线程实时直通。 */
    private boolean live;
    private boolean closed;
    private boolean registered;

    private Method asyncIsNewPlayer;
    private Method asyncGetConnection;
    private Method connectionGetProfile;
    private Method profileGetId;

    StartupEventBuffer(XrWarpPlugin plugin) {
        this.plugin = plugin;
    }

    /** 尽早注册：注解事件负责 prelogin/join/quit，出生事件按首登服务相同优先级反射注册。 */
    void register() {
        PluginManager manager = Bukkit.getPluginManager();
        if (manager == null) return;
        synchronized (plugin) {
            closed = false;
            live = false;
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
        Class<? extends Event> eventClass;
        Class<?> connectionClass;
        Class<?> profileClass;
        try {
            eventClass = (Class<? extends Event>) Class.forName(
                    "io.papermc.paper.event.player.AsyncPlayerSpawnLocationEvent");
            connectionClass = Class.forName(
                    "io.papermc.paper.connection.PlayerConfigurationConnection");
            profileClass = Class.forName("com.destroystokyo.paper.profile.PlayerProfile");
        } catch (ClassNotFoundException | NoClassDefFoundError missing) {
            logger().log(Level.FINE, "启动缓冲：服务端不提供 Paper 异步出生事件，降级旧版出生事件", missing);
            return false;
        } catch (Throwable unavailable) {
            logger().log(Level.WARNING, "启动缓冲：Paper 异步出生事件加载失败，显式降级旧版出生事件："
                    + unavailable.getMessage(), unavailable);
            return false;
        }
        AsyncSpawnMethods methods = bindAsyncSpawn(eventClass, connectionClass, profileClass,
                logger());
        if (methods == null) return false;
        asyncIsNewPlayer = methods.isNewPlayer();
        asyncGetConnection = methods.getConnection();
        connectionGetProfile = methods.getProfile();
        profileGetId = methods.getId();
        manager.registerEvent(methods.eventClass(), this, EventPriority.MONITOR,
                (listener, event) -> captureAsyncSpawn(event), plugin);
        return true;
    }

    /** 独立签名绑定入口：失败输出 WARNING 并返回 null，由调用方显式降级旧版出生事件。 */
    @SuppressWarnings("unchecked")
    static AsyncSpawnMethods bindAsyncSpawn(Class<?> eventClass, Class<?> connectionClass,
                                            Class<?> profileClass, Logger logger) {
        try {
            return new AsyncSpawnMethods((Class<? extends Event>) eventClass,
                    eventClass.getMethod("isNewPlayer"),
                    eventClass.getMethod("getConnection"),
                    connectionClass.getMethod("getProfile"),
                    profileClass.getMethod("getId"));
        } catch (Throwable bindingFailure) {
            logger.log(Level.WARNING, "启动缓冲：Paper 异步出生事件类存在但绑定失败，"
                    + "显式降级旧版出生事件（首次落点改由旧版 SpawnLocation 事件处理）："
                    + bindingFailure.getMessage(), bindingFailure);
            return null;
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
        route(event.getUniqueId(), Kind.PRELOGIN, event, false);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        if (event == null || event.getPlayer() == null) return;
        Player player = event.getPlayer();
        route(player.getUniqueId(), Kind.JOIN, event, !player.hasPlayedBefore());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        if (event == null || event.getPlayer() == null) return;
        route(event.getPlayer().getUniqueId(), Kind.QUIT, event, false);
    }

    private void captureLegacySpawn(PlayerSpawnLocationEvent event) {
        if (event == null || event.getPlayer() == null) return;
        Player player = event.getPlayer();
        route(player.getUniqueId(), Kind.SPAWN, event, !player.hasPlayedBefore());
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
                route(uuid, Kind.SPAWN, event, isNew);
            }
        } catch (Throwable failure) {
            logger().log(Level.FINE, "启动缓冲读取异步出生事件失败，已忽略本次捕获", failure);
        }
    }

    private void route(UUID uuid, Kind kind, Event event, boolean newPlayerHint) {
        if (uuid == null || event == null) return;
        synchronized (plugin) {
            if (closed) return;
            if (!live) {
                ArrayDeque<BufferedEvent> queue = pending.computeIfAbsent(uuid, key -> new ArrayDeque<>());
                // 单个玩家启动窗口内的登录链路最多几个事件；设置上限避免异常重放导致无界缓存。
                if (queue.size() < 32) {
                    queue.addLast(new BufferedEvent(kind, event, newPlayerHint));
                }
                return;
            }
        }
        dispatchLive(kind, event);
    }

    /** 实时路径：回调线程同步执行，出生事件必须在服务器读取 getSpawnLocation 之前完成改写。 */
    private void dispatchLive(Kind kind, Event event) {
        if (!plugin.replayActive()) return;
        try {
            FirstJoinService firstJoin = plugin.replayFirstJoin();
            if (kind == Kind.PRELOGIN && event instanceof AsyncPlayerPreLoginEvent preLogin) {
                if (firstJoin != null) firstJoin.onPreLogin(preLogin);
            } else if (kind == Kind.SPAWN) {
                if (firstJoin != null) firstJoin.handleLiveSpawn(event);
            } else if (kind == Kind.JOIN && event instanceof PlayerJoinEvent join) {
                AnimationRecovery recovery = plugin.replayAnimationRecovery();
                if (recovery != null) recovery.onJoin(join);
                if (firstJoin != null) firstJoin.onJoin(join);
                var worldFirst = plugin.replayWorldFirstEntry();
                if (worldFirst != null) worldFirst.onJoin(join);
            } else if (kind == Kind.QUIT && event instanceof PlayerQuitEvent quit) {
                if (firstJoin != null) firstJoin.onQuit(quit);
                var worldFirst = plugin.replayWorldFirstEntry();
                if (worldFirst != null) worldFirst.onQuit(quit);
            }
        } catch (Throwable dispatchError) {
            logger().log(Level.WARNING, "实时处理登录事件失败（kind=" + kind + "）："
                    + plugin.replayRootMessage(dispatchError), dispatchError);
        }
    }

    /**
     * 必须在持有插件锁且运行时服务全部装配后调用：关闭启动缓冲并取走早期快照。
     * 若快照非空则门控保持重放态（新事件继续入队），由重放协调器逐批接续；若为空则立即切实时。
     */
    List<PlayerEvents> completeStartupAndDrain() {
        synchronized (plugin) {
            if (closed) return List.of();
            List<PlayerEvents> out = drainPendingLocked();
            live = out.isEmpty();
            return out;
        }
    }

    /**
     * 重放协调器完成一批事件后调用：取走重放期间新入队的事件；队列为空时原子切换实时直通。
     * 因与 route() 共用插件锁，不会在“最后一次排空”和“开启实时”之间丢事件。
     */
    List<PlayerEvents> finishReplayBatchAndDrain() {
        synchronized (plugin) {
            if (closed) return List.of();
            List<PlayerEvents> out = drainPendingLocked();
            if (out.isEmpty()) live = true;
            return out;
        }
    }

    private List<PlayerEvents> drainPendingLocked() {
        List<PlayerEvents> out = new ArrayList<>(pending.size());
        for (Map.Entry<UUID, ArrayDeque<BufferedEvent>> entry : pending.entrySet()) {
            if (!entry.getValue().isEmpty()) {
                out.add(new PlayerEvents(entry.getKey(), List.copyOf(entry.getValue())));
            }
        }
        pending.clear();
        return out;
    }

    /** 停用/启动失败清理：关闭门控、取消注册所有早期监听，不遗留任何线程或事件。 */
    void shutdown() {
        synchronized (plugin) {
            closed = true;
            live = false;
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
