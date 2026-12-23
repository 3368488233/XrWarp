package com.xrwarp.claim.provider;

import com.xrwarp.model.ClaimRef;
import com.xrwarp.scheduler.SchedulerAdapter;
import com.xrwarp.scheduler.ThreadOwnership;
import org.bukkit.Location;
import org.bukkit.plugin.Plugin;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * WorldGuard 适配器：只做区域过滤。
 * blocked-regions 与 block-all 白名单逻辑在 SafetyGate 中处理。
 * 真实路径：WorldGuard.getInstance().getPlatform().getRegionContainer()
 *          → createQuery() → getApplicableRegions(Location) → Iterable&lt;ProtectedRegion&gt; → getId()
 * 兼容旧版 WorldGuardPlugin#getRegionContainer()。
 */
public final class WorldGuardProvider extends AbstractProvider {

    private static final boolean FOLIA = SchedulerAdapter.detectFolia();

    private volatile Object container;
    private volatile boolean resolved;
    private volatile long resolvedAt;
    /** WorldEdit 适配器解析结果缓存：点池热路径每个候选都做 Class.forName 会明显拖慢搜索。 */
    private volatile Method worldEditAdapt;
    private volatile Constructor<?> worldEditLocationCtor;
    private volatile boolean weResolved;
    private volatile long weResolvedAt;

    public WorldGuardProvider(Plugin plugin) {
        super(plugin, "worldguard", "WorldGuard");
    }

    private Object container() {
        // WorldGuard 插件未安装/未启用时直接返回空，避免干净服务器在候选热路径上反复探测
        // 不存在的 WorldGuard 类并产生无意义的 ClassNotFoundException 告警。
        if (!super.available()) return null;
        if (container != null) return container;
        long now = System.currentTimeMillis();
        if (resolved && now - resolvedAt < 30_000L) return null;
        resolved = true;
        resolvedAt = now;
        try {
            Class<?> clazz = apiClass("com.sk89q.worldguard.WorldGuard");
            Object instance = clazz.getMethod("getInstance").invoke(null);
            Object platform = Reflect.invoke(instance, "getPlatform");
            container = Reflect.invoke(platform, "getRegionContainer");
        } catch (Throwable suppressedError) {
            com.xrwarp.util.CatchLog.suppressed("WorldGuardProvider", "可选兼容或清理路径", suppressedError);
            // 继续尝试 WG6 路径
        }
        if (container == null) {
            try {
                Class<?> clazz = apiClass("com.sk89q.worldguard.bukkit.WorldGuardPlugin");
                Object instance = clazz.getMethod("inst").invoke(null);
                container = Reflect.invoke(instance, "getRegionContainer");
            } catch (Throwable suppressedError) {
                com.xrwarp.util.CatchLog.suppressed("WorldGuardProvider", "可选兼容或清理路径", suppressedError);
                // 保持 null，由 claimAt fail-closed
            }
        }
        return container;
    }

    @Override
    public boolean available() {
        return cachedAvailability(() -> super.available()
                && apiPresent("com.sk89q.worldguard.WorldGuard",
                "com.sk89q.worldguard.bukkit.WorldGuardPlugin"));
    }

    @Override
    public Optional<ClaimRef> claimAt(Location location) {
        // 任何第三方领地查询都必须在主线程/目标区域线程执行，直接调用入口同样强断言。
        ThreadOwnership.assertChunkOwner(location, FOLIA);
        Object container = container();
        if (container == null) {
            // 只有“WorldGuard 根本没启用”才允许放行；插件已启用但 API/容器反射失败必须失败关闭，
            // 否则所有随机点都会绕过区域保护。不能只看可用性缓存，否则 API 类缺失时会 fail-open。
            if (super.available()) {
                throw new IllegalStateException("WorldGuard 已安装但无法访问区域容器");
            }
            return Optional.empty();
        }
        Object query = Reflect.invoke(container, "createQuery");
        if (query == null) {
            throw new IllegalStateException("WorldGuard createQuery 不可用");
        }
        Object set = null;
        // WorldGuard 7 的 RegionQuery 接收 WorldEdit Location，不是 Bukkit Location；
        // 先做适配，适配失败再按 WG6 的 Bukkit Location 路径重试；两条都失败必须失败关闭。
        Object weLocation = worldEditLocation(location);
        if (weLocation != null) {
            set = Reflect.callOneArg(query, weLocation, "getApplicableRegions");
        }
        if (set == null) {
            set = Reflect.callOneArg(query, location, "getApplicableRegions");
        }
        if (set == null) {
            throw new IllegalStateException("WorldGuard 区域查询失败");
        }
        List<Object> regions = Reflect.asList(set);
        if (regions.isEmpty()) return Optional.empty();
        List<String> ids = new ArrayList<>();
        for (Object region : regions) {
            Object id = Reflect.invoke(region, "getId");
            if (id == null) continue;
            String value = String.valueOf(id);
            // __global__ 是 WG 的全局区域，永远存在；把它当成“有领地”会让 block-all 拒绝所有点。
            if ("__global__".equalsIgnoreCase(value)) continue;
            ids.add(value);
        }
        if (ids.isEmpty()) return Optional.empty();
        return Optional.of(new ClaimRef(id(), String.join(",", ids)));
    }

    /** 选取 (Extent/World 上层类型, x, y, z) 构造器；按参数可赋值性判断，兼容 WorldEdit 各版本。 */
    static Constructor<?> findLocationConstructor(Class<?> worldClass, Class<?> locationClass) {
        if (worldClass == null || locationClass == null) return null;
        for (Constructor<?> c : locationClass.getConstructors()) {
            Class<?>[] p = c.getParameterTypes();
            if (p.length == 4 && p[0].isAssignableFrom(worldClass)
                    && p[1] == double.class && p[2] == double.class && p[3] == double.class) {
                return c;
            }
        }
        return null;
    }

    private Object worldEditLocation(Location location) {
        if (location.getWorld() == null) return null;
        Method adapt = worldEditAdapt;
        Constructor<?> constructor = worldEditLocationCtor;
        if (adapt == null || constructor == null) {
            long now = System.currentTimeMillis();
            // API 解析失败时 30 秒后重试，避免插件晚加载后永远不可用。
            if (weResolved && now - weResolvedAt < 30_000L) return null;
            weResolved = true;
            weResolvedAt = now;
            try {
                Class<?> adapter = apiClass("com.sk89q.worldedit.bukkit.BukkitAdapter");
                Class<?> worldClass = apiClass("com.sk89q.worldedit.world.World");
                Class<?> locationClass = apiClass("com.sk89q.worldedit.util.Location");
                if (adapter == null || worldClass == null || locationClass == null) return null;
                Method resolvedAdapt = adapter.getMethod("adapt", org.bukkit.World.class);
                // WorldEdit 7 的 Location 构造器第一参是 Extent（World 的上层接口），
                // 按 World 精确查 getConstructor 会 NoSuchMethodException 导致所有候选被误拒。
                Constructor<?> resolvedConstructor = findLocationConstructor(worldClass, locationClass);
                if (resolvedConstructor == null) return null;
                worldEditAdapt = resolvedAdapt;
                worldEditLocationCtor = resolvedConstructor;
                adapt = resolvedAdapt;
                constructor = resolvedConstructor;
            } catch (Throwable suppressedError) {
                com.xrwarp.util.CatchLog.suppressed("WorldGuardProvider", "可选兼容或清理路径", suppressedError);
                return null;
            }
        }
        try {
            Object weWorld = adapt.invoke(null, location.getWorld());
            return constructor.newInstance(weWorld, location.getX(), location.getY(), location.getZ());
        } catch (Throwable suppressedError) {
            com.xrwarp.util.CatchLog.suppressed("WorldGuardProvider", "可选兼容或清理路径", suppressedError);
            // WorldGuard/WorldEdit 可能被热重载，旧 Class/Method 引用会永久失效；
            // 清空缓存让下一次调用重新解析，而不是一直返回 null。
            worldEditAdapt = null;
            worldEditLocationCtor = null;
            weResolved = false;
            return null;
        }
    }
}
