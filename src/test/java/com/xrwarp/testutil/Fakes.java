package com.xrwarp.testutil;

import com.xrwarp.scheduler.SchedulerAdapter;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.OfflinePlayer;
import org.bukkit.Server;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.plugin.Plugin;
import org.bukkit.util.Vector;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.logging.Logger;

/**
 * 编排层测试用的可观察 Bukkit 假对象：玩家/世界/插件/服务器 + 可逐 tick 推进的调度器。
 *
 * <p>只实现被测编排层真正会调用的门面方法，其余按 Java 基元默认值返回，避免为了单测引入
 * 服务端或额外 mock 依赖。测试通过这些公开状态断言“动画结束后玩家状态一定完整还原”。</p>
 */
public final class Fakes {

    public static volatile boolean offlineHasPlayedBefore = true;

    private Fakes() {
    }

    public static Object defaultValue(Class<?> type) {
        if (!type.isPrimitive()) return null;
        if (type == boolean.class) return false;
        if (type == char.class) return '\0';
        if (type == byte.class) return (byte) 0;
        if (type == short.class) return (short) 0;
        if (type == int.class) return 0;
        if (type == long.class) return 0L;
        if (type == float.class) return 0f;
        if (type == double.class) return 0d;
        return null;
    }

    public static FakeWorld world(String name) {
        return new FakeWorld(name);
    }

    public static final class FakeWorld {
        public final String name;
        private final UUID uid = UUID.randomUUID();
        public int minHeight = -64;
        public int maxHeight = 320;
        public boolean chunkLoaded = true;
        public Entity spawned;
        private final World proxy;

        private FakeWorld(String name) {
            BukkitBootstrap.install();
            this.name = name;
            this.proxy = (World) Proxy.newProxyInstance(World.class.getClassLoader(),
                    new Class<?>[]{World.class}, (p, method, args) -> switch (method.getName()) {
                        case "getName" -> name;
                        case "getUID" -> uid;
                        case "getMinHeight" -> minHeight;
                        case "getMaxHeight" -> maxHeight;
                        case "getBlockAt" -> args.length == 3
                                ? block((int) args[0], (int) args[1], (int) args[2])
                                : block((int) Math.floor(((Location) args[0]).getX()),
                                (int) Math.floor(((Location) args[0]).getY()),
                                (int) Math.floor(((Location) args[0]).getZ()));
                        case "isChunkLoaded" -> chunkLoaded;
                        case "getChunkAtAsync" -> java.util.concurrent.CompletableFuture.completedFuture(null);
                        case "getSpawnLocation" -> new Location((World) p, 0, 64, 0);
                        case "getWorldBorder" -> (org.bukkit.WorldBorder) Proxy.newProxyInstance(
                                org.bukkit.WorldBorder.class.getClassLoader(),
                                new Class<?>[]{org.bukkit.WorldBorder.class},
                                (bp, bm, ba) -> switch (bm.getName()) {
                                    case "getCenter" -> new Location((World) p, 0, 0, 0);
                                    case "getSize" -> 60_000_000.0;
                                    case "getWarningDistance" -> 5;
                                    default -> defaultValue(bm.getReturnType());
                                });
                        case "getEnvironment" -> World.Environment.NORMAL;
                        case "getPlayers" -> List.of();
                        case "spawn" -> spawned;
                        case "toString" -> "FakeWorld(" + name + ")";
                        case "hashCode" -> System.identityHashCode(p);
                        case "equals" -> p == args[0];
                        default -> defaultValue(method.getReturnType());
                    });
        }

        public World proxy() {
            return proxy;
        }

        private static Block block(int x, int y, int z) {
            return (Block) Proxy.newProxyInstance(Block.class.getClassLoader(),
                    new Class<?>[]{Block.class}, (p, method, args) -> switch (method.getName()) {
                        case "getType" -> Material.AIR;
                        case "isPassable" -> true;
                        case "isEmpty" -> true;
                        case "isLiquid" -> false;
                        case "getX" -> x;
                        case "getY" -> y;
                        case "getZ" -> z;
                        case "getLocation" -> new Location(null, x, y, z);
                        case "hashCode" -> x * 31 + y * 17 + z;
                        case "equals" -> p == args[0];
                        default -> defaultValue(method.getReturnType());
                    });
        }
    }

    /** 可观察玩家状态；所有 setter 都真实改状态，便于发现动画恢复漏项。 */
    public static final class FakePlayer {
        public final UUID uuid;
        public final String name;
        public World world;
        public final Location location;
        public final List<String> messages = new ArrayList<>();
        public final List<String> actionBars = new ArrayList<>();
        public final List<String> titles = new ArrayList<>();
        public final Map<String, Boolean> permissions = new HashMap<>();
        public boolean online = true;
        public boolean dead;
        public GameMode gameMode = GameMode.SURVIVAL;
        public boolean allowFlight;
        public boolean flying;
        public boolean invulnerable;
        public float walkSpeed = 0.2f;
        public float flySpeed = 0.1f;
        public boolean noPhysics;
        public boolean gravity = true;
        public Vector velocity = new Vector();
        public float fallDistance;
        public Entity spectatorTarget;
        public boolean chunkSent = true;
        public boolean insideVehicle;
        public boolean teleportSuccess = true;
        public boolean teleportAsyncSuccess = true;
        public boolean holdTeleportAsync;
        public CompletableFuture<Boolean> pendingTeleportAsync;
        public boolean flyingSetterThrows;
        public boolean hasPlayedBefore = true;
        public Location bedSpawn;
        public int teleports;
        public final Deque<Location> teleportHistory = new ArrayDeque<>();
        private final Player proxy;

        public FakePlayer(UUID uuid, String name, World initialWorld, double x, double y, double z,
                          float yaw, float pitch) {
            BukkitBootstrap.install();
            this.uuid = uuid;
            this.name = name;
            this.world = initialWorld;
            this.location = new Location(initialWorld, x, y, z, yaw, pitch);
            this.proxy = (Player) Proxy.newProxyInstance(Player.class.getClassLoader(),
                    new Class<?>[]{Player.class}, (p, method, args) -> {
                        switch (method.getName()) {
                            case "getUniqueId": return uuid;
                            case "getName": case "getDisplayName": return name;
                            case "getWorld": return world;
                            case "getLocation": return location.clone();
                            case "getEyeLocation": return location.clone().add(0, 1.62, 0);
                            case "getEyeHeight": return 1.62;
                            case "isOnline": return online;
                            case "isDead": return dead;
                            case "isValid": return online && !dead;
                            case "getGameMode": return gameMode;
                            case "setGameMode": gameMode = (GameMode) args[0]; return null;
                            case "getAllowFlight": case "getAllowFlight0": return allowFlight;
                            case "setAllowFlight": allowFlight = (boolean) args[0]; return null;
                            case "isFlying": return flying;
                            case "setFlying":
                                if (flyingSetterThrows) throw new IllegalStateException("flying denied");
                                flying = (boolean) args[0]; return null;
                            case "isInvulnerable": return invulnerable;
                            case "setInvulnerable": invulnerable = (boolean) args[0]; return null;
                            case "getWalkSpeed": return walkSpeed;
                            case "setWalkSpeed": walkSpeed = (float) args[0]; return null;
                            case "getFlySpeed": return flySpeed;
                            case "setFlySpeed": flySpeed = (float) args[0]; return null;
                            case "hasNoPhysics": return noPhysics;
                            case "setNoPhysics": noPhysics = (boolean) args[0]; return null;
                            case "hasGravity": return gravity;
                            case "setGravity": gravity = (boolean) args[0]; return null;
                            case "getVelocity": return velocity.clone();
                            case "setVelocity": velocity = ((Vector) args[0]).clone(); return null;
                            case "getFallDistance": return fallDistance;
                            case "setFallDistance": fallDistance = (float) args[0]; return null;
                            case "getSpectatorTarget": return spectatorTarget;
                            case "setSpectatorTarget": spectatorTarget = (Entity) args[0]; return null;
                            case "isChunkSent": return chunkSent;
                            case "setRotation":
                                location.setYaw((float) args[0]);
                                location.setPitch((float) args[1]);
                                return null;
                            case "teleport": {
                                Location target = (Location) args[0];
                                if (args.length >= 2) {
                                    teleports++;
                                    teleportHistory.add(target.clone());
                                }
                                if (!teleportSuccess) return false;
                                if (target.getWorld() != null) this.world = target.getWorld();
                                location.setWorld(target.getWorld());
                                location.setX(target.getX());
                                location.setY(target.getY());
                                location.setZ(target.getZ());
                                location.setYaw(target.getYaw());
                                location.setPitch(target.getPitch());
                                return true;
                            }
                            case "teleportAsync": {
                                Location target = (Location) args[0];
                                teleports++;
                                teleportHistory.add(target.clone());
                                if (holdTeleportAsync) {
                                    pendingTeleportAsync = new CompletableFuture<>();
                                    return pendingTeleportAsync;
                                }
                                if (!teleportAsyncSuccess) {
                                    return CompletableFuture.completedFuture(false);
                                }
                                if (target.getWorld() != null) this.world = target.getWorld();
                                location.setWorld(target.getWorld());
                                location.setX(target.getX());
                                location.setY(target.getY());
                                location.setZ(target.getZ());
                                location.setYaw(target.getYaw());
                                location.setPitch(target.getPitch());
                                return CompletableFuture.completedFuture(true);
                            }
                            case "sendMessage": {
                                if (args != null && args.length > 0) {
                                    if (args[0] instanceof String text) messages.add(text);
                                    else if (args[0] instanceof String[] arr) messages.addAll(List.of(arr));
                                    else if (args[0] instanceof Collection<?> c) {
                                        for (Object o : c) messages.add(String.valueOf(o));
                                    }
                                }
                                return null;
                            }
                            case "sendActionBar": {
                                if (args != null && args.length > 0) {
                                    String text = String.valueOf(args[0]);
                                    actionBars.add(text);
                                    messages.add(text);
                                }
                                return null;
                            }
                            case "sendTitle": {
                                String title = args != null && args.length > 0 ? String.valueOf(args[0]) : "";
                                String subtitle = args != null && args.length > 1 ? String.valueOf(args[1]) : "";
                                titles.add(title + "|" + subtitle);
                                if (!title.isEmpty()) messages.add(title);
                                else if (!subtitle.isEmpty()) messages.add(subtitle);
                                return null;
                            }
                            case "hasPermission": return permissions.getOrDefault(String.valueOf(args[0]), true);
                            case "isPermissionSet": return permissions.containsKey(String.valueOf(args[0]));
                            case "isInsideVehicle": return insideVehicle;
                            case "hasPlayedBefore": return hasPlayedBefore;
                            case "getBedSpawnLocation": return bedSpawn;
                            case "setBedSpawnLocation":
                                bedSpawn = (Location) args[0]; return null;
                            case "getServer": return Bukkit.getServer();
                            case "isOp": return false;
                            case "getEntityId": return 1;
                            case "getRemainingAir": return 300;
                            case "getMaximumAir": return 300;
                            case "getHealth": case "getMaxHealth": return 20.0;
                            case "getAbsorptionAmount": return 0.0;
                            case "toString": return "FakePlayer(" + name + ")";
                            case "hashCode": return System.identityHashCode(p);
                            case "equals": return p == args[0];
                            default: return defaultValue(method.getReturnType());
                        }
                    });
        }

        public Player proxy() {
            return proxy;
        }

        public World getWorld() {
            return world;
        }

        public Location getLocation() {
            return location.clone();
        }
    }

    /** 可观察盔甲架：记录传送、旋转与移除，供真实实体相机路径测试。 */
    public static final class FakeArmorStand {
        public final Location location;
        public boolean removed;
        public boolean teleportSuccess = true;
        public boolean dead;
        public boolean gravity = true;
        public boolean persistent = true;
        public double eyeHeight = 0.4;
        public int teleports;
        private final org.bukkit.entity.ArmorStand proxy;

        public FakeArmorStand(World world) {
            BukkitBootstrap.install();
            this.location = new Location(world, 0, 0, 0);
            this.proxy = (org.bukkit.entity.ArmorStand) Proxy.newProxyInstance(
                    org.bukkit.entity.ArmorStand.class.getClassLoader(),
                    new Class<?>[]{org.bukkit.entity.ArmorStand.class},
                    (p, method, args) -> switch (method.getName()) {
                        case "isValid" -> !removed && !dead;
                        case "isDead" -> dead || removed;
                        case "remove" -> {
                            removed = true;
                            yield null;
                        }
                        case "getEyeHeight" -> eyeHeight;
                        case "getLocation" -> location.clone();
                        case "teleport" -> {
                            Location t = (Location) args[0];
                            if (!teleportSuccess) yield false;
                            teleports++;
                            location.setWorld(t.getWorld());
                            location.setX(t.getX());
                            location.setY(t.getY());
                            location.setZ(t.getZ());
                            location.setYaw(t.getYaw());
                            location.setPitch(t.getPitch());
                            yield true;
                        }
                        case "setRotation" -> {
                            location.setYaw((float) args[0]);
                            location.setPitch((float) args[1]);
                            yield null;
                        }
                        case "setGravity" -> {
                            gravity = (boolean) args[0];
                            yield null;
                        }
                        case "setPersistent" -> {
                            persistent = (boolean) args[0];
                            yield null;
                        }
                        case "setInvulnerable", "setSilent", "setMarker", "setVisible",
                             "setBasePlate", "setArms", "setSmall", "setCollidable",
                             "setCanTick" -> null;
                        case "toString" -> "FakeArmorStand";
                        case "hashCode" -> System.identityHashCode(p);
                        case "equals" -> p == args[0];
                        default -> defaultValue(method.getReturnType());
                    });
        }

        public org.bukkit.entity.ArmorStand proxy() {
            return proxy;
        }
    }

    /** 可由测试手动推进的可重复调度器；runAtEntity/runAsync 立即执行，延迟任务按 tick 队列执行。 */
    public static final class SyncScheduler implements SchedulerAdapter {
        public long nowTick;
        public boolean folia;
        public boolean throwOnEntity;
        public boolean throwOnEntityLater;
        /** 模拟 Folia 区域转移期间任务被静默退休：不抛异常、也不执行。 */
        public boolean dropNextEntityLater;
        public int droppedEntityLater;
        /** 模拟异步回调投递到实体线程的任务被静默退休（任意线程或仅非主测试线程）。 */
        public boolean dropNextEntity;
        public boolean dropNextForeignEntity;
        public int droppedEntity;
        public int ticketsHeld;
        public int ticketsReleased;
        public final List<String> log = new ArrayList<>();
        /** 最近一次 runAtChunk 的区块键（cx:cz）；用于 Folia 跨区域读取回归断言。 */
        public final ThreadLocal<String> currentChunk = new ThreadLocal<>();
        private final PriorityQueue<TimedTask> queue = new PriorityQueue<>(
                Comparator.comparingLong(TimedTask::due).thenComparingLong(TimedTask::seq));
        private final List<PeriodicTask> timers = new ArrayList<>();
        /** 非主测试线程（如 AnimationRecovery 的 IO 线程）投递的回调，只在推进 tick 的线程执行。 */
        private final ConcurrentLinkedQueue<Runnable> foreignTasks = new ConcurrentLinkedQueue<>();
        private final Thread ownerThread = Thread.currentThread();
        private long seq;
        private volatile boolean shutDown;

        private record TimedTask(long due, long seq, Runnable runnable) {
        }

        private boolean onOwnerThread() {
            return Thread.currentThread() == ownerThread;
        }

        /** 模拟真实服务端：异步线程调用 runAtEntity 只能投递到主线程，不能直接改玩家状态。 */
        private void runOrEnqueue(Runnable runnable) {
            if (shutDown) return;
            if (onOwnerThread()) {
                runnable.run();
            } else {
                foreignTasks.add(runnable);
            }
        }

        private void drainForeign() {
            Runnable task;
            while ((task = foreignTasks.poll()) != null) {
                runSafely(task);
            }
        }

        public final class PeriodicTask {
            final long period;
            long due;
            final Runnable runnable;
            boolean cancelled;

            PeriodicTask(long period, long due, Runnable runnable) {
                this.period = Math.max(1, period);
                this.due = due;
                this.runnable = runnable;
            }

            public void cancel() {
                cancelled = true;
            }
        }

        public void advanceTicks(int count) {
            for (int i = 0; i < count; i++) {
                nowTick++;
                drainForeign();
                while (true) {
                    TimedTask head = queue.peek();
                    if (head == null || head.due > nowTick) break;
                    queue.poll();
                    runSafely(head.runnable);
                    drainForeign();
                }
                drainForeign();
                for (PeriodicTask timer : new ArrayList<>(timers)) {
                    if (timer.cancelled) continue;
                    if (timer.due <= nowTick) {
                        timer.due += timer.period;
                        runSafely(timer.runnable);
                    }
                }
                timers.removeIf(t -> t.cancelled);
                drainForeign();
            }
        }

        public int pendingDelayed() {
            return queue.size();
        }

        private void runSafely(Runnable runnable) {
            try {
                runnable.run();
            } catch (Throwable t) {
                throw new IllegalStateException("scheduled task failed", t);
            }
        }

        @Override public void runGlobal(Runnable runnable) { runOrEnqueue(runnable); }
        @Override public void runAtEntity(Player player, Runnable runnable) {
            if (dropNextEntity || (dropNextForeignEntity && !onOwnerThread())) {
                dropNextEntity = false;
                dropNextForeignEntity = false;
                droppedEntity++;
                return;
            }
            if (throwOnEntity) throw new IllegalStateException("scheduler-closed");
            runOrEnqueue(runnable);
        }
        @Override public void runAtChunk(World world, int chunkX, int chunkZ, Runnable runnable) {
            String previous = currentChunk.get();
            currentChunk.set(chunkX + ":" + chunkZ);
            try {
                runOrEnqueue(runnable);
            } finally {
                if (previous == null) currentChunk.remove();
                else currentChunk.set(previous);
            }
        }
        @Override public void runAtEntityLater(Player player, Runnable runnable, long delayTicks) {
            if (dropNextEntityLater) { dropNextEntityLater = false; droppedEntityLater++; return; }
            if (throwOnEntityLater) throw new IllegalStateException("scheduler-closed");
            if (shutDown) return;
            if (onOwnerThread()) {
                queue.add(new TimedTask(nowTick + Math.max(1, delayTicks), seq++, runnable));
            } else {
                // 非主线程投递延迟任务：等主线程下一次推进 tick 时再登记，避免并发改优先队列。
                foreignTasks.add(() -> {
                    if (!shutDown) {
                        queue.add(new TimedTask(nowTick + Math.max(1, delayTicks), seq++, runnable));
                    }
                });
            }
        }
        @Override public void runAsync(Runnable runnable) { runOrEnqueue(runnable); }
        @Override public void runLater(Runnable runnable, long delayTicks) {
            if (shutDown) return;
            if (onOwnerThread()) {
                queue.add(new TimedTask(nowTick + Math.max(1, delayTicks), seq++, runnable));
            } else {
                foreignTasks.add(() -> {
                    if (!shutDown) {
                        queue.add(new TimedTask(nowTick + Math.max(1, delayTicks), seq++, runnable));
                    }
                });
            }
        }
        @Override public Runnable runTimer(Runnable runnable, long delayTicks, long periodTicks) {
            if (!onOwnerThread()) {
                foreignTasks.add(() -> runTimer(runnable, delayTicks, periodTicks));
                return () -> { };
            }
            PeriodicTask task = new PeriodicTask(periodTicks, nowTick + Math.max(1, delayTicks),
                    runnable);
            timers.add(task);
            return task::cancel;
        }
        @Override public boolean holdChunkTicket(World world, int chunkX, int chunkZ) {
            if (!folia || world == null) return false;
            ticketsHeld++;
            return true;
        }
        @Override public void releaseChunkTicket(World world, int chunkX, int chunkZ) {
            if (world != null) ticketsReleased++;
        }
        @Override public boolean isFolia() { return folia; }
        @Override public void shutdown() {
            shutDown = true;
            foreignTasks.clear();
            if (!onOwnerThread()) return;
            queue.clear();
            for (PeriodicTask task : timers) task.cancelled = true;
            timers.clear();
        }
    }

    public static Plugin plugin(Path dataFolder, YamlConfiguration yaml) {
        Logger logger = Logger.getLogger("XrWarpFakePlugin");
        logger.setUseParentHandlers(false);
        return (Plugin) Proxy.newProxyInstance(Plugin.class.getClassLoader(),
                new Class<?>[]{Plugin.class}, (p, method, args) -> switch (method.getName()) {
                    case "getDataFolder" -> dataFolder.toFile();
                    case "getConfig" -> yaml;
                    case "reloadConfig" -> null;
                    case "getLogger" -> logger;
                    case "getName" -> "XrWarp";
                    case "isEnabled" -> true;
                    case "getServer" -> Bukkit.getServer();
                    case "toString" -> "FakePlugin";
                    case "hashCode" -> System.identityHashCode(p);
                    case "equals" -> p == args[0];
                    default -> defaultValue(method.getReturnType());
                });
    }

    public static Path tempFolder() {
        try {
            return Files.createTempDirectory("xrwarp-test-");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * 安装一个最小 Server 门面，支持 Bukkit.getWorld/getOfflinePlayer/getPlayer 查询；
     * 返回恢复函数，测试结束务必在 finally 中调用。
     */
    public static Runnable installServer(Map<String, World> worlds, Map<UUID, Player> players) {
        return installServer(worlds, players, Map.of(), null);
    }

    public static Runnable installServer(Map<String, World> worlds, Map<UUID, Player> players,
                                         Map<String, Plugin> plugins, Object servicesManager) {
        return installServer(worlds, players, plugins, servicesManager, () -> true, null);
    }

    /** 可注入主线程判定与调用探针的服务器门面，供线程归属/零 Bukkit 调用行为测试使用。 */
    public static Runnable installServer(Map<String, World> worlds, Map<UUID, Player> players,
                                         Map<String, Plugin> plugins, Object servicesManager,
                                         java.util.function.BooleanSupplier primaryThread,
                                         java.util.function.BiConsumer<String, String> callObserver) {
        BukkitBootstrap.install();
        try {
            Field field = Bukkit.class.getDeclaredField("server");
            field.setAccessible(true);
            Object previous = field.get(null);
            java.util.function.Supplier<Object> pmSupplier = () -> pluginManager(plugins);
            Server server = (Server) Proxy.newProxyInstance(Server.class.getClassLoader(),
                    new Class<?>[]{Server.class}, (p, method, args) -> {
                        if (callObserver != null) {
                            callObserver.accept(method.getName(), Thread.currentThread().getName());
                        }
                        return switch (method.getName()) {
                        case "getWorld" -> args != null && args.length == 1 && args[0] instanceof String name
                                ? worlds.get(name) : null;
                        case "getWorlds" -> new ArrayList<>(worlds.values());
                        case "getPlayer" -> args != null && args.length == 1 && args[0] instanceof UUID id
                                ? players.get(id) : null;
                        case "getPlayerExact" -> {
                            String name = String.valueOf(args[0]);
                            Player found = null;
                            for (Player player : players.values()) {
                                if (player.getName().equalsIgnoreCase(name)) found = player;
                            }
                            yield found;
                        }
                        case "getOnlinePlayers" -> new ArrayList<>(players.values());
                        case "getOfflinePlayer" -> {
                            UUID id = args != null && args.length == 1 && args[0] instanceof UUID u ? u : null;
                            yield offlinePlayer(id);
                        }
                        case "getPluginManager" -> pmSupplier.get();
                        case "getServicesManager" -> servicesManager;
                        case "getMessenger" -> messenger();
                        case "isPrimaryThread" -> primaryThread.getAsBoolean();
                        case "getName" -> "FakeServer";
                        case "getLogger" -> Logger.getLogger("FakeServer");
                        case "toString" -> "FakeServer";
                        case "hashCode" -> System.identityHashCode(p);
                        case "equals" -> p == args[0];
                        default -> defaultValue(method.getReturnType());
                    };
                    });
            field.set(null, server);
            return () -> {
                try {
                    field.set(null, previous);
                } catch (IllegalAccessException e) {
                    throw new IllegalStateException(e);
                }
            };
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    public static Plugin fakePlugin(String name, boolean enabled) {
        Logger logger = Logger.getLogger("FakePlugin-" + name);
        logger.setUseParentHandlers(false);
        return (Plugin) Proxy.newProxyInstance(Plugin.class.getClassLoader(),
                new Class<?>[]{Plugin.class}, (p, method, args) -> switch (method.getName()) {
                    case "getName" -> name;
                    case "isEnabled" -> enabled;
                    case "getLogger" -> logger;
                    case "getClass" -> Plugin.class;
                    case "toString" -> "FakePlugin(" + name + ")";
                    case "hashCode" -> System.identityHashCode(p);
                    case "equals" -> p == args[0];
                    default -> defaultValue(method.getReturnType());
                });
    }

    public static Object pluginManager(Map<String, Plugin> plugins) {
        return Proxy.newProxyInstance(org.bukkit.plugin.PluginManager.class.getClassLoader(),
                new Class<?>[]{org.bukkit.plugin.PluginManager.class},
                (p, method, args) -> switch (method.getName()) {
                    case "getPlugin" -> {
                        String name = String.valueOf(args[0]);
                        Plugin found = plugins.get(name);
                        if (found == null) {
                            for (var e : plugins.entrySet()) {
                                if (e.getKey().equalsIgnoreCase(name)) { found = e.getValue(); break; }
                            }
                        }
                        yield found;
                    }
                    case "isPluginEnabled" -> {
                        String name = String.valueOf(args[0]);
                        Plugin found = plugins.get(name);
                        yield found != null && found.isEnabled();
                    }
                    case "getPlugins" -> plugins.values().toArray(new Plugin[0]);
                    case "getPermission" -> null;
                    case "toString" -> "FakePluginManager";
                    case "hashCode" -> System.identityHashCode(p);
                    case "equals" -> p == args[0];
                    default -> defaultValue(method.getReturnType());
                });
    }

    private static Object messenger() {
        return Proxy.newProxyInstance(org.bukkit.plugin.messaging.Messenger.class.getClassLoader(),
                new Class<?>[]{org.bukkit.plugin.messaging.Messenger.class},
                (p, method, args) -> switch (method.getName()) {
                    case "isOutgoingChannelRegistered", "isIncomingChannelRegistered" -> false;
                    case "getOutgoingChannels", "getIncomingChannels" -> new java.util.HashSet<>();
                    case "toString" -> "FakeMessenger";
                    case "hashCode" -> System.identityHashCode(p);
                    case "equals" -> p == args[0];
                    default -> defaultValue(method.getReturnType());
                });
    }

    private static OfflinePlayer offlinePlayer(UUID id) {
        return (OfflinePlayer) Proxy.newProxyInstance(OfflinePlayer.class.getClassLoader(),
                new Class<?>[]{OfflinePlayer.class}, (p, method, args) -> switch (method.getName()) {
                    case "getUniqueId" -> id == null ? new UUID(0, 0) : id;
                    case "getName" -> "Offline";
                    case "hasPlayedBefore" -> offlineHasPlayedBefore;
                    case "isOnline" -> false;
                    case "hashCode" -> id == null ? 0 : id.hashCode();
                    case "equals" -> p == args[0];
                    default -> defaultValue(method.getReturnType());
                });
    }
}