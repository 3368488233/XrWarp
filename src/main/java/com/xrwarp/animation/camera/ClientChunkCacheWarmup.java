package com.xrwarp.animation.camera;

import org.bukkit.Location;
import org.bukkit.entity.Player;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.BitSet;

/**
 * 升空前的目的地区块预热：临时放大客户端区块缓存半径，把已加载的落点周边
 * 区块分批发给客户端，使万格直切落点时落点地形已经在客户端内存里。
 *
 * <p>预热包不再在起飞同一 tick 一次性砸给客户端：调用方可以先 {@link #prepare}
 * 放大缓存半径，再在区块异步预加载期间每 tick 调 {@link #sendBatch} 少量发送，
 * 最后用 {@link #flush} 补发剩余区块。这样 289 个区块包的解码与光照更新分散到
 * 等待预加载的几秒里，不会和起飞首帧抢 CPU 造成掉帧。</p>
 *
 * <p>只改客户端缓存半径包，不动服务端发送视距和区块追踪；切到落点正上方后
 * 立刻恢复原半径，缓存回落到正常大小并只保留落点周边区块。任何反射细节不匹配
 * 都会安全放弃并恢复原半径，动画照常播放。</p>
 */
public final class ClientChunkCacheWarmup {

    /** 单次动画最多临时放大的缓存半径；再大就放弃预热，避免客户端分配过大数组。 */
    private static final int MAX_RADIUS = 2048;

    private final Player player;
    private final Object connection;
    private final Method sendMethod;
    private final Constructor<?> chunkPacketConstructor;
    private final Constructor<?> radiusPacketConstructor;
    private final int originalRadius;
    private final Object level;
    private final Method getChunk;
    private final Class<?> chunkClass;
    private final Object light;
    private final int centerChunkX;
    private final int centerChunkZ;
    /** 按离落点由近到远排好的区块偏移，确保中心 5×5 优先送达。 */
    private final int[] order;
    private final int side;
    private final BitSet sent;
    private int sentCount;
    private boolean restored;

    private ClientChunkCacheWarmup(Player player, Object connection, Method sendMethod,
                                   Constructor<?> chunkPacketConstructor,
                                   Constructor<?> radiusPacketConstructor,
                                   int originalRadius, Object level, Method getChunk,
                                   Class<?> chunkClass, Object light,
                                   int centerChunkX, int centerChunkZ,
                                   int radiusAroundDestination) {
        this.player = player;
        this.connection = connection;
        this.sendMethod = sendMethod;
        this.chunkPacketConstructor = chunkPacketConstructor;
        this.radiusPacketConstructor = radiusPacketConstructor;
        this.originalRadius = originalRadius;
        this.level = level;
        this.getChunk = getChunk;
        this.chunkClass = chunkClass;
        this.light = light;
        this.centerChunkX = centerChunkX;
        this.centerChunkZ = centerChunkZ;
        this.side = radiusAroundDestination * 2 + 1;
        this.order = buildOrder(radiusAroundDestination);
        this.sent = new BitSet(order.length);
    }

    /** 由内向外生成区块偏移顺序，保证中心区块先被客户端拿到。 */
    private static int[] buildOrder(int radius) {
        int side = radius * 2 + 1;
        int[] result = new int[side * side];
        int index = 0;
        for (int distance = 0; distance <= radius; distance++) {
            for (int dx = -distance; dx <= distance; dx++) {
                for (int dz = -distance; dz <= distance; dz++) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != distance) continue;
                    result[index++] = ((dx + radius) * side) + (dz + radius);
                }
            }
        }
        return result;
    }

    /**
     * 只放大客户端区块缓存半径并准备批量发送，不立刻发送区块包。
     *
     * @return 预热句柄；落点已在原缓存内、客户端渲染距离不可用、预热半径超限或
     *         反射接口不匹配时返回 null，且不会残留放大半径
     */
    public static ClientChunkCacheWarmup prepare(Player player, Location destination,
                                                 int preloadedRadius) {
        if (player == null || destination == null || destination.getWorld() == null) return null;
        Location source = player.getLocation();
        if (source.getWorld() == null || !source.getWorld().equals(destination.getWorld())) return null;
        int sourceChunkX = source.getBlockX() >> 4;
        int sourceChunkZ = source.getBlockZ() >> 4;
        int destinationChunkX = destination.getBlockX() >> 4;
        int destinationChunkZ = destination.getBlockZ() >> 4;
        int offsetX = destinationChunkX - sourceChunkX;
        int offsetZ = destinationChunkZ - sourceChunkZ;
        int radiusAroundDestination = Math.max(0, preloadedRadius);
        int maxOffset = Math.max(Math.abs(offsetX), Math.abs(offsetZ)) + radiusAroundDestination;
        int currentRadius = currentSendRadius(player);
        // 客户端区块缓存实际半边长 = 半径 + 3；落点已经落在原缓存内就不用预热。
        if (maxOffset <= currentRadius + 3) return null;
        // 客户端渲染距离低于发送视距时客户端渲染上限不变；高于发送视距时，
        // 临时放大的缓存半径只会把渲染上限提到客户端自己的设置值，不会超过客户端设置。
        int clientRadius = clientRenderDistance(player);
        if (clientRadius <= 0) return null;
        int warmRadius = Math.max(maxOffset + 2, maxOffset + radiusAroundDestination - 2);
        if (warmRadius > MAX_RADIUS) return null;
        try {
            Object handle = player.getClass().getMethod("getHandle").invoke(player);
            Field connectionField = findField(handle.getClass(), "connection");
            if (connectionField == null) return null;
            connectionField.setAccessible(true);
            Object connection = connectionField.get(handle);
            if (connection == null) return null;
            ClassLoader loader = handle.getClass().getClassLoader();
            Class<?> packetBase = NmsVersionAdapter.loadClass(loader, "net.minecraft.network.protocol.Packet");
            Method send = connection.getClass().getMethod("send", packetBase);
            Object level = handle.getClass().getMethod("level").invoke(handle);
            Method getChunk = level.getClass().getMethod("getChunkIfLoaded", int.class, int.class);
            Object light = level.getClass().getMethod("getLightEngine").invoke(level);
            Class<?> chunkClass = NmsVersionAdapter.loadClass(loader, "net.minecraft.world.level.chunk.LevelChunk");
            Class<?> lightClass = NmsVersionAdapter.loadClass(loader,
                    "net.minecraft.world.level.lighting.LevelLightEngine");
            Class<?> chunkPacketClass = NmsVersionAdapter.loadClass(loader,
                    "net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket");
            Constructor<?> chunkPacketConstructor = chunkPacketClass.getConstructor(
                    chunkClass, lightClass, BitSet.class, BitSet.class);
            Class<?> radiusPacketClass = NmsVersionAdapter.loadClass(loader,
                    "net.minecraft.network.protocol.game.ClientboundSetChunkCacheRadiusPacket");
            Constructor<?> radiusPacketConstructor = radiusPacketClass.getConstructor(int.class);

            ClientChunkCacheWarmup warmup = new ClientChunkCacheWarmup(player, connection, send,
                    chunkPacketConstructor, radiusPacketConstructor, currentRadius, level, getChunk,
                    chunkClass, light, destinationChunkX, destinationChunkZ, radiusAroundDestination);
            warmup.sendRadius(warmRadius);
            return warmup;
        } catch (Throwable t) {
            if (player != null && player.getServer() != null && player.isOnline()) {
                player.getServer().getLogger().log(java.util.logging.Level.FINE,
                        "客户端区块缓存预热跳过（版本接口不匹配）", t);
            }
            restoreRadiusQuietly(player);
            return null;
        }
    }

    /**
     * 分批发一批区块包给客户端；未加载的区块保持未发送，下一批会自动重试。
     *
     * @param maxChunks 本次最多发送的区块数，必须大于 0
     * @return 本次实际发送数量
     */
    public int sendBatch(int maxChunks) {
        if (restored || maxChunks <= 0) return 0;
        int sentNow = 0;
        for (int index = 0; index < order.length && sentNow < maxChunks; index++) {
            if (sent.get(index)) continue;
            int packed = order[index];
            int dx = (packed / side) - (side - 1) / 2;
            int dz = (packed % side) - (side - 1) / 2;
            try {
                Object chunk = getChunk.invoke(level, centerChunkX + dx, centerChunkZ + dz);
                if (!chunkClass.isInstance(chunk)) continue;
                Object packet = chunkPacketConstructor.newInstance(chunk, light, null, null);
                sendMethod.invoke(connection, packet);
                sent.set(index);
                sentCount++;
                sentNow++;
            } catch (Throwable suppressedError) {
                com.xrwarp.util.CatchLog.suppressed("ClientChunkCacheWarmup", "可选兼容或清理路径", suppressedError);
                // 单个区块发包失败不阻断后续区块；连接断开时由 restore 统一收尾。
            }
        }
        return sentNow;
    }

    /** 把所有仍已加载的区块一次性补发完；只在预加载结束、起飞前调用。 */
    public int flush() {
        if (restored) return 0;
        return sendBatch(order.length);
    }

    /** 是否所有目标区块都已发送。 */
    public boolean isComplete() {
        return sentCount >= order.length;
    }

    public int sentCount() {
        return sentCount;
    }

    public int totalChunks() {
        return order.length;
    }

    /**
     * 一次性预热入口：放大缓存半径并立即发送当前已加载的全部落点区块。
     * 没有异步预加载阶段（或其它插件直接调用）时使用。
     *
     * @return 预热句柄；距离不够远、反射不可用或没有可发送区块时返回 null，且已恢复半径
     */
    public static ClientChunkCacheWarmup start(Player player, Location destination, int preloadedRadius) {
        ClientChunkCacheWarmup warmup = prepare(player, destination, preloadedRadius);
        if (warmup == null) return null;
        warmup.flush();
        if (warmup.sentCount() == 0) {
            warmup.restore();
            return null;
        }
        return warmup;
    }

    /** 恢复正常客户端区块缓存半径；重复调用无副作用，玩家离线时静默跳过。 */
    public void restore() {
        if (restored) return;
        restored = true;
        try {
            if (connection == null) return;
            sendMethod.invoke(connection, radiusPacketConstructor.newInstance(originalRadius));
        } catch (Throwable suppressedError) {
            com.xrwarp.util.CatchLog.suppressed("ClientChunkCacheWarmup", "可选兼容或清理路径", suppressedError);
            // 连接断开时客户端状态自然销毁，无需兜底。
        }
    }

    private void sendRadius(int radius) throws Exception {
        sendMethod.invoke(connection, radiusPacketConstructor.newInstance(radius));
    }

    private static void restoreRadiusQuietly(Player player) {
        try {
            if (player == null || !player.isOnline()) return;
            int radius = currentSendRadius(player);
            Object handle = player.getClass().getMethod("getHandle").invoke(player);
            Field connectionField = findField(handle.getClass(), "connection");
            if (connectionField == null) return;
            connectionField.setAccessible(true);
            Object connection = connectionField.get(handle);
            if (connection == null) return;
            ClassLoader loader = handle.getClass().getClassLoader();
            Class<?> packetBase = NmsVersionAdapter.loadClass(loader, "net.minecraft.network.protocol.Packet");
            Class<?> radiusPacketClass = NmsVersionAdapter.loadClass(loader,
                    "net.minecraft.network.protocol.game.ClientboundSetChunkCacheRadiusPacket");
            Constructor<?> constructor = radiusPacketClass.getConstructor(int.class);
            connection.getClass().getMethod("send", packetBase)
                    .invoke(connection, constructor.newInstance(radius));
        } catch (Throwable suppressedError) {
            com.xrwarp.util.CatchLog.suppressed("ClientChunkCacheWarmup", "可选兼容或清理路径", suppressedError);
            // 客户端未进入游戏或版本不支持时直接跳过。
        }
    }

    /** 客户端自身渲染距离设置；Paper 独有接口，取不到时返回 -1 以放弃预热。 */
    private static int clientRenderDistance(Player player) {
        try {
            return player.getClientViewDistance();
        } catch (Throwable suppressedError) {
            com.xrwarp.util.CatchLog.suppressed("ClientChunkCacheWarmup", "可选兼容或清理路径", suppressedError);
            return -1;
        }
    }

    private static int currentSendRadius(Player player) {
        try {
            return Math.max(2, player.getSendViewDistance());
        } catch (Throwable suppressedError) {
            com.xrwarp.util.CatchLog.suppressed("ClientChunkCacheWarmup", "可选兼容或清理路径", suppressedError);
            try {
                return Math.max(2, player.getViewDistance());
            } catch (Throwable suppressedFailure) {
                com.xrwarp.util.CatchLog.suppressed("ClientChunkCacheWarmup", "可选兼容或清理路径", suppressedFailure);
                return 10;
            }
        }
    }

    private static Field findField(Class<?> type, String name) {
        Class<?> current = type;
        while (current != null) {
            try {
                return current.getDeclaredField(name);
            } catch (NoSuchFieldException ignored) {
                current = current.getSuperclass();
            }
        }
        return null;
    }
}
