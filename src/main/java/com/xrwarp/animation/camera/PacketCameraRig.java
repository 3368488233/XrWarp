package com.xrwarp.animation.camera;

import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * PacketEvents 包相机：只给一个玩家生成客户端假 MARKER，用 Set Camera 包把镜头接到它身上。
 *
 * <p>为什么用反射而不是把 PacketEvents API 写进 pom：PacketEvents 是软依赖，服务器可以
 * 不装；而且 Bukkit 每个插件有独立类加载器，直接把 API 当 provided 依赖时，软依赖的
 * 类可见性依赖服务端实现。反射通过 PacketEvents 插件自己的类加载器取类，装与不装都安全。</p>
 *
 * <p>相机实体 ID 使用负数，避免和服务器真实实体 ID 冲突；实体只存在于该玩家客户端，
 * 不进入服务端实体列表、不 tick、不占内存、不会被其他玩家看到。</p>
 */
public final class PacketCameraRig implements CameraRig {

    /** 显示实体没有碰撞箱，眼睛高度就是实体位置。 */
    private static final double CAMERA_EYE_HEIGHT = 0.0;
    private static final int INVISIBLE_FLAG = 0x20;
    /**
     * Display 实体的 DATA_POS_ROT_INTERPOLATION_DURATION_ID：客户端线性插值移动/转向的 tick 数。
     * Entity 基础数据占 0..7；Display 静态初始化依次分配“变形起始延迟=8、变形时长=9、
     * 位置/朝向插值时长=10”，所以位置平滑必须写索引 10。
     */
    private static final int DISPLAY_POS_ROT_INTERPOLATION_ID = 10;
    private static final int INTERPOLATION_TICKS = 3;
    private static final AtomicInteger NEXT_ENTITY_ID = new AtomicInteger(-1_000_000);
    private static volatile CachedApi cachedApi;

    private final Player player;
    private final CachedApi api;
    private final Object playerManager;
    private int entityId = NEXT_ENTITY_ID.getAndDecrement();
    private UUID entityUuid = UUID.randomUUID();
    private final int originalGameModeId;
    private boolean active;
    /** 是否已经成功把客户端镜头接到假实体；move 失败会把 active 置 false，但镜头仍需归还。 */
    private boolean cameraAssigned;
    private boolean clientGameModeChanged;
    private boolean entitySpawned;
    /** 上一次成功发送给客户端的相机坐标；相对移动包按它与目标位置的差值逐步推进。 */
    private double lastX;
    private double lastY;
    private double lastZ;
    private boolean hasSentPosition;
    /** 单次相对移动上限；超过 7.5 格（协议上限 8 格）就回退一次绝对传送。 */
    private static final double MAX_RELATIVE_STEP = 7.5;

    /** 相对位移是否在安全范围内；超出时调用方改发绝对传送，避免客户端拒收或截断。 */
    public static boolean canUseRelativeMove(double dx, double dy, double dz) {
        return Math.abs(dx) <= MAX_RELATIVE_STEP
                && Math.abs(dy) <= MAX_RELATIVE_STEP
                && Math.abs(dz) <= MAX_RELATIVE_STEP;
    }

    PacketCameraRig(Player player, Plugin packetEvents) throws Exception {
        this.player = player;
        this.originalGameModeId = switch (player.getGameMode()) {
            case CREATIVE -> 1;
            case ADVENTURE -> 2;
            case SPECTATOR -> 3;
            default -> 0;
        };
        this.api = CachedApi.get(packetEvents.getClass().getClassLoader());
        Object apiInstance = api.getApi.invoke(null);
        if (apiInstance == null) throw new IllegalStateException("PacketEvents API 尚未初始化");
        this.playerManager = api.getPlayerManager.invoke(apiInstance);
        if (playerManager == null) throw new IllegalStateException("PacketEvents PlayerManager 不可用");
    }

    @Override
    public boolean start(Location eye, float yaw, float pitch) {
        if (active) stop();
        if (eye == null || eye.getWorld() == null || !player.isOnline()) return false;
        try {
            if (!spawnEntityAt(eye, yaw, pitch)) return false;
            // 只对客户端伪发旁观模式：隐藏手和 HUD，镜头才像过场；服务端仍是原游戏模式。
            // 先改客户端游戏模式，再发 Set Camera，避免部分客户端在游戏模式切换时把镜头
            // 重置回玩家本体，出现一帧黑屏/贴脸。
            clientGameModeChanged = send(api.changeGameStateConstructor.newInstance(
                    api.changeGameModeReason, 3.0f));
            if (!send(api.cameraConstructor.newInstance(entityId))) {
                restoreClientGameMode();
                destroyCurrent();
                return false;
            }
            cameraAssigned = true;
            active = true;
            return true;
        } catch (Throwable t) {
            restoreClientGameMode();
            destroyCurrent();
            return false;
        }
    }

    /**
     * 生成假相机实体并设好位置与 3 tick 位置/朝向插值。新实体包会让客户端把相对坐标
     * 基准重置到出生位置，后续相对移动包的增量才能正确解码。
     */
    private boolean spawnEntityAt(Location eye, float yaw, float pitch) throws Exception {
        Object spawn = api.spawnConstructor.newInstance(
                entityId, entityUuid, api.cameraType,
                api.location(eye.getX(), eye.getY() - CAMERA_EYE_HEIGHT, eye.getZ(), yaw, pitch),
                yaw, 0, api.vector(0, 0, 0));
        if (!send(spawn)) return false;
        entitySpawned = true;
        lastX = eye.getX();
        lastY = eye.getY() - CAMERA_EYE_HEIGHT;
        lastZ = eye.getZ();
        hasSentPosition = true;

        Object metadata = api.entityDataConstructor.newInstance(
                0, api.byteType, (byte) INVISIBLE_FLAG);
        Object metadataPacket;
        if (api.intType != null && api.displayCamera) {
            // 显示实体默认位置插值时长是 0；写入正确索引后，客户端用
            // LinearInterpolationHandler 把每 tick 收到的相对移动铺成连续运动。
            Object interpolation = api.entityDataConstructor.newInstance(
                    DISPLAY_POS_ROT_INTERPOLATION_ID, api.intType, INTERPOLATION_TICKS);
            metadataPacket = api.metadataConstructor.newInstance(
                    entityId, List.of(metadata, interpolation));
        } else {
            metadataPacket = api.metadataConstructor.newInstance(
                    entityId, List.of(metadata));
        }
        if (!send(metadataPacket)) {
            destroyCurrent();
            return false;
        }
        return true;
    }

    /**
     * 大跨度跳转（例如顶点从起点切到落点正上方）重建假相机：先给新实体发 Set Camera，
     * 再销毁旧实体。新实体出生包同步重置客户端 VecDeltaCodec 基准，随后相对移动包
     * 不会按旧起点解码；新旧镜头同 tick 切换，画面不中断。
     */
    private boolean respawnAt(Location eye, float yaw, float pitch) {
        int oldEntityId = entityId;
        boolean hadOldEntity = entitySpawned;
        int newEntityId = NEXT_ENTITY_ID.getAndDecrement();
        UUID newEntityUuid = UUID.randomUUID();
        entityId = newEntityId;
        entityUuid = newEntityUuid;
        try {
            if (!spawnEntityAt(eye, yaw, pitch)) {
                entityId = oldEntityId;
                entityUuid = UUID.randomUUID();
                entitySpawned = hadOldEntity;
                return false;
            }
            if (!send(api.cameraConstructor.newInstance(newEntityId))) {
                destroyCurrent();
                entityId = oldEntityId;
                entityUuid = UUID.randomUUID();
                entitySpawned = hadOldEntity;
                return false;
            }
            if (hadOldEntity) {
                try {
                    send(api.destroyConstructor.newInstance((Object) new int[]{oldEntityId}));
                } catch (Throwable suppressedError) {
                    com.xrwarp.util.CatchLog.suppressed("PacketCameraRig", "可选兼容或清理路径", suppressedError);
                    // 旧实体只是一次性客户端假实体，断开连接会一起清掉；这里不影响新镜头。
                }
            }
            return true;
        } catch (Throwable t) {
            destroyCurrent();
            entityId = oldEntityId;
            entityUuid = UUID.randomUUID();
            entitySpawned = hadOldEntity;
            return false;
        }
    }

    /**
     * 只把客户端游戏模式伪发成旁观，用来隐藏第一人称手和 HUD，不接管相机、不生成实体。
     * 玩家视角动画使用它保持“原游戏模式 + 干净画面”；失败时返回 false，画面退回原样。
     */
    public boolean startHudOnly() {
        if (active || clientGameModeChanged || !player.isOnline()) return false;
        try {
            clientGameModeChanged = send(api.changeGameStateConstructor.newInstance(
                    api.changeGameModeReason, 3.0f));
            return clientGameModeChanged;
        } catch (Throwable t) {
            clientGameModeChanged = false;
            return false;
        }
    }

    @Override
    public boolean move(Location eye, float yaw, float pitch) {
        if (!active || eye == null || !player.isOnline()) return false;
        double targetX = eye.getX();
        double targetY = eye.getY() - CAMERA_EYE_HEIGHT;
        double targetZ = eye.getZ();
        try {
            double dx = targetX - lastX;
            double dy = targetY - lastY;
            double dz = targetZ - lastZ;
            if (api.relativeConstructor != null && hasSentPosition) {
                if (canUseRelativeMove(dx, dy, dz)) {
                    Object packet = api.relativeConstructor.newInstance(
                            entityId, dx, dy, dz, yaw, pitch, false);
                    if (!send(packet)) {
                        active = false;
                        return false;
                    }
                    lastX = targetX;
                    lastY = targetY;
                    lastZ = targetZ;
                    return true;
                }
                // 相对包有 8 格位移上限且客户端绝对传送不会刷新相对坐标基准；
                // 顶点大跳转直接重建假相机，保持新基准并避免整屏空白。
                return respawnAt(eye, yaw, pitch);
            }
            // 旧版 PacketEvents 没有相对移动包时退回绝对传送，功能仍可用。
            Object packet = api.teleportConstructor.newInstance(
                    entityId, api.vector(targetX, targetY, targetZ), yaw, pitch, false);
            if (!send(packet)) {
                active = false;
                return false;
            }
            lastX = targetX;
            lastY = targetY;
            lastZ = targetZ;
            hasSentPosition = true;
            return true;
        } catch (Throwable t) {
            active = false;
            return false;
        }
    }

    @Override
    public void stop() {
        boolean wasActive = active;
        boolean assigned = cameraAssigned;
        active = false;
        cameraAssigned = false;
        if (!wasActive && !assigned && !clientGameModeChanged) return;
        // move() 发包失败会把 active 置 false；此时客户端镜头仍停在假实体上，
        // 不能因为 active=false 就跳过“镜头还给玩家”，否则会黑屏到重连。
        if (wasActive || assigned) {
            try {
                send(api.cameraConstructor.newInstance(player.getEntityId()));
            } catch (Throwable suppressedError) {
                com.xrwarp.util.CatchLog.suppressed("PacketCameraRig", "可选兼容或清理路径", suppressedError);
                // 玩家已离线/客户端已断开：没有可恢复的镜头，继续清理实体包。
            }
        }
        if (entitySpawned) {
            entitySpawned = false;
            destroyCurrent();
        }
        restoreClientGameMode();
    }

    private void restoreClientGameMode() {
        if (!clientGameModeChanged) return;
        clientGameModeChanged = false;
        try {
            send(api.changeGameStateConstructor.newInstance(
                    api.changeGameModeReason, (float) originalGameModeId));
        } catch (Throwable suppressedError) {
            com.xrwarp.util.CatchLog.suppressed("PacketCameraRig", "可选兼容或清理路径", suppressedError);
            // 客户端重连/退出时游戏模式本来就会按服务端状态重建，不需要额外补偿。
        }
    }

    private void destroyCurrent() {
        entitySpawned = false;
        try {
            send(api.destroyConstructor.newInstance((Object) new int[]{entityId}));
        } catch (Throwable suppressedError) {
            com.xrwarp.util.CatchLog.suppressed("PacketCameraRig", "可选兼容或清理路径", suppressedError);
            // 客户端实体本来就只活到本次连接，清理失败不需要影响服务端状态。
        }
    }

    private boolean send(Object wrapper) {
        try {
            api.sendPacket.invoke(playerManager, player, wrapper);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 按 PacketEvents 类加载器缓存反射元数据；重载 PE 后 loader 变化会重新构建。 */
    private static final class CachedApi {
        private final ClassLoader loader;
        private final Method getApi;
        private final Method getPlayerManager;
        private final Method sendPacket;
        private final Constructor<?> spawnConstructor;
        private final Constructor<?> metadataConstructor;
        private final Constructor<?> cameraConstructor;
        private final Constructor<?> teleportConstructor;
        private final Constructor<?> relativeConstructor;
        private final Constructor<?> destroyConstructor;
        private final Constructor<?> changeGameStateConstructor;
        private final Constructor<?> entityDataConstructor;
        private final Constructor<?> vectorConstructor;
        private final Constructor<?> locationConstructor;
        private final Object cameraType;
        private final Object byteType;
        private final Object intType;
        private final boolean displayCamera;
        private final Object changeGameModeReason;

        private CachedApi(ClassLoader loader, Method getApi, Method getPlayerManager, Method sendPacket,
                          Constructor<?> spawnConstructor, Constructor<?> metadataConstructor,
                          Constructor<?> cameraConstructor, Constructor<?> teleportConstructor,
                          Constructor<?> relativeConstructor,
                          Constructor<?> destroyConstructor, Constructor<?> changeGameStateConstructor,
                          Constructor<?> entityDataConstructor, Constructor<?> vectorConstructor,
                          Constructor<?> locationConstructor, Object cameraType, Object byteType,
                          Object intType, boolean displayCamera, Object changeGameModeReason) {
            this.loader = loader;
            this.getApi = getApi;
            this.getPlayerManager = getPlayerManager;
            this.sendPacket = sendPacket;
            this.spawnConstructor = spawnConstructor;
            this.metadataConstructor = metadataConstructor;
            this.cameraConstructor = cameraConstructor;
            this.teleportConstructor = teleportConstructor;
            this.relativeConstructor = relativeConstructor;
            this.destroyConstructor = destroyConstructor;
            this.changeGameStateConstructor = changeGameStateConstructor;
            this.entityDataConstructor = entityDataConstructor;
            this.vectorConstructor = vectorConstructor;
            this.locationConstructor = locationConstructor;
            this.cameraType = cameraType;
            this.byteType = byteType;
            this.intType = intType;
            this.displayCamera = displayCamera;
            this.changeGameModeReason = changeGameModeReason;
        }

        private static CachedApi get(ClassLoader loader) {
            CachedApi local = cachedApi;
            if (local != null && local.loader == loader) return local;
            synchronized (PacketCameraRig.class) {
                local = cachedApi;
                if (local != null && local.loader == loader) return local;
                try {
                    local = build(loader);
                } catch (Throwable t) {
                    throw new IllegalStateException("PacketEvents 包相机反射初始化失败", t);
                }
                cachedApi = local;
                return local;
            }
        }

        private static CachedApi build(ClassLoader loader) throws Exception {
            Class<?> packetEvents = Class.forName(
                    "com.github.retrooper.packetevents.PacketEvents", true, loader);
            Class<?> packetWrapper = Class.forName(
                    "com.github.retrooper.packetevents.wrapper.PacketWrapper", true, loader);
            Class<?> playerManager = Class.forName(
                    "com.github.retrooper.packetevents.manager.player.PlayerManager", true, loader);
            Class<?> entityType = Class.forName(
                    "com.github.retrooper.packetevents.protocol.entity.type.EntityType", true, loader);
            Class<?> entityTypes = Class.forName(
                    "com.github.retrooper.packetevents.protocol.entity.type.EntityTypes", true, loader);
            Class<?> entityDataType = Class.forName(
                    "com.github.retrooper.packetevents.protocol.entity.data.EntityDataType", true, loader);
            Class<?> entityDataTypes = Class.forName(
                    "com.github.retrooper.packetevents.protocol.entity.data.EntityDataTypes", true, loader);
            Class<?> vector3d = Class.forName(
                    "com.github.retrooper.packetevents.util.Vector3d", true, loader);
            Class<?> peLocation = Class.forName(
                    "com.github.retrooper.packetevents.protocol.world.Location", true, loader);
            Class<?> entityData = Class.forName(
                    "com.github.retrooper.packetevents.protocol.entity.data.EntityData", true, loader);

            Class<?> spawn = Class.forName(
                    "com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSpawnEntity", true, loader);
            Class<?> metadata = Class.forName(
                    "com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityMetadata", true, loader);
            Class<?> camera = Class.forName(
                    "com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerCamera", true, loader);
            Class<?> teleport = Class.forName(
                    "com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityTeleport", true, loader);
            Class<?> destroy = Class.forName(
                    "com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerDestroyEntities", true, loader);
            Class<?> changeGameState = Class.forName(
                    "com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerChangeGameState", true, loader);
            Class<?> changeReason = Class.forName(
                    "com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerChangeGameState$Reason", true, loader);

            Method getApi = packetEvents.getMethod("getAPI");
            Method getPlayerManager = Class.forName(
                    "com.github.retrooper.packetevents.PacketEventsAPI", true, loader)
                    .getMethod("getPlayerManager");
            Method sendPacket = playerManager.getMethod("sendPacket", Object.class, packetWrapper);

            Constructor<?> spawnConstructor = spawn.getConstructor(int.class, UUID.class, entityType,
                    peLocation, float.class, int.class, vector3d);
            Constructor<?> metadataConstructor = metadata.getConstructor(int.class, List.class);
            Constructor<?> cameraConstructor = camera.getConstructor(int.class);
            Constructor<?> teleportConstructor = teleport.getConstructor(
                    int.class, vector3d, float.class, float.class, boolean.class);
            Constructor<?> relativeConstructor = null;
            try {
                Class<?> relative = Class.forName(
                        "com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityRelativeMoveAndRotation",
                        true, loader);
                relativeConstructor = relative.getConstructor(
                        int.class, double.class, double.class, double.class,
                        float.class, float.class, boolean.class);
            } catch (Throwable suppressedError) {
                com.xrwarp.util.CatchLog.suppressed("PacketCameraRig", "可选兼容或清理路径", suppressedError);
                // 旧版 PacketEvents 没有相对移动包装类时退回绝对传送，功能不受影响。
            }
            Constructor<?> destroyConstructor = destroy.getConstructor(int[].class);
            Constructor<?> changeGameStateConstructor = changeGameState.getConstructor(changeReason, float.class);
            Constructor<?> entityDataConstructor = entityData.getConstructor(
                    int.class, entityDataType, Object.class);
            Constructor<?> vectorConstructor = vector3d.getConstructor(double.class, double.class, double.class);
            Constructor<?> locationConstructor = peLocation.getConstructor(
                    double.class, double.class, double.class, float.class, float.class);

            // 相机实体用 BLOCK_DISPLAY：Display 客户端带 LinearInterpolationHandler，
            // 设置位置/旋转插值时长后会平滑过渡；旧版 PE 没有该类型时退回 MARKER。
            Object cameraType;
            boolean displayCamera;
            try {
                cameraType = entityTypes.getField("BLOCK_DISPLAY").get(null);
                displayCamera = true;
            } catch (Throwable suppressedError) {
                com.xrwarp.util.CatchLog.suppressed("PacketCameraRig", "可选兼容或清理路径", suppressedError);
                cameraType = entityTypes.getField("MARKER").get(null);
                displayCamera = false;
            }
            Object byteType = entityDataTypes.getField("BYTE").get(null);
            Object intType = null;
            if (displayCamera) {
                try {
                    intType = entityDataTypes.getField("INT").get(null);
                } catch (Throwable suppressedError) {
                    com.xrwarp.util.CatchLog.suppressed("PacketCameraRig", "可选兼容或清理路径", suppressedError);
                    displayCamera = false;
                }
            }
            Field changeGameMode = changeReason.getField("CHANGE_GAME_MODE");
            return new CachedApi(loader, getApi, getPlayerManager, sendPacket,
                    spawnConstructor, metadataConstructor, cameraConstructor, teleportConstructor,
                    relativeConstructor,
                    destroyConstructor, changeGameStateConstructor,
                    entityDataConstructor, vectorConstructor, locationConstructor,
                    cameraType, byteType, intType, displayCamera, changeGameMode.get(null));
        }

        private Object vector(double x, double y, double z) throws Exception {
            return vectorConstructor.newInstance(x, y, z);
        }

        private Object location(double x, double y, double z, float yaw, float pitch) throws Exception {
            return locationConstructor.newInstance(x, y, z, yaw, pitch);
        }
    }
}
