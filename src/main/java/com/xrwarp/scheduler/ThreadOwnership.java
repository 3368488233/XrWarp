package com.xrwarp.scheduler;

import org.bukkit.Bukkit;
import org.bukkit.Location;

import java.lang.reflect.Method;

/**
 * 世界/第三方插件 API 的线程归属断言。
 *
 * <p>Paper 只有主线程可以调用 Bukkit / 领地插件 API；Folia 只有在目标区块所属区域线程
 * 才允许调用。断言失败抛异常并由调用方按 fail-closed 处理，绝不在错误线程继续执行。</p>
 */
public final class ThreadOwnership {

    private static final Method IS_OWNED_BY_CURRENT_REGION = resolveOwnedByCurrentRegion();

    private ThreadOwnership() {
    }

    private static Method resolveOwnedByCurrentRegion() {
        try {
            return Bukkit.class.getMethod("isOwnedByCurrentRegion", Location.class);
        } catch (NoSuchMethodException | SecurityException | LinkageError ignored) {
            return null;
        }
    }

    /** 断言当前线程拥有该位置所属区块；不满足时抛 IllegalStateException。 */
    public static void assertChunkOwner(Location location, boolean folia) {
        if (location == null || location.getWorld() == null) {
            throw new IllegalStateException("领地查询缺少世界上下文");
        }
        if (!folia) {
            if (!Bukkit.isPrimaryThread()) {
                throw new IllegalStateException("非 Folia 服务端禁止在异步线程查询领地/世界 API");
            }
            return;
        }
        Method method = IS_OWNED_BY_CURRENT_REGION;
        if (method == null) {
            throw new IllegalStateException("Folia 缺少 isOwnedByCurrentRegion，无法确认区域线程归属");
        }
        try {
            Object result = method.invoke(null, location);
            if (!(result instanceof Boolean owned) || !owned) {
                throw new IllegalStateException("禁止跨区域线程查询领地/世界 API");
            }
        } catch (IllegalStateException e) {
            throw e;
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Folia 区域线程归属检查失败", e);
        }
    }
}
