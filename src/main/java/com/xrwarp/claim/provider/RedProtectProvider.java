package com.xrwarp.claim.provider;

import com.xrwarp.model.ClaimRef;
import org.bukkit.Location;
import org.bukkit.plugin.Plugin;

import java.util.Optional;
import java.util.function.Supplier;

/**
 * RedProtect 适配器：同时支持 7.x 旧包与 8.x 新包。
 *
 * <p>8.x 入口类为 {@code br.net.fabiozumbi12.RedProtect.Bukkit.RedProtect}，
 * 优先调用 {@code getAPI().getRegion(Location)}；老版本退回
 * {@code getRegionManager()} 的 {@code getRegion(Location)} 或
 * {@code getTopRegion(Location)}。所有方法缺失都抛异常，由 ClaimRegistry 失败关闭。</p>
 */
public final class RedProtectProvider extends AbstractProvider {

    private final Supplier<Object> instanceSupplier;

    public RedProtectProvider(Plugin plugin) {
        this(plugin, null);
    }

    RedProtectProvider(Plugin plugin, Supplier<Object> instanceSupplier) {
        super(plugin, "redprotect", "RedProtect");
        this.instanceSupplier = instanceSupplier;
    }

    private Object redProtectPlugin() {
        return instanceSupplier == null ? pluginInstance() : instanceSupplier.get();
    }

    @Override
    public boolean available() {
        return cachedAvailability(() -> super.available()
                && apiPresent("br.net.woodlandking.redprotect.RedProtect",
                "br.net.fabiozumbi12.RedProtect.Bukkit.RedProtect"));
    }

    @Override
    public Optional<ClaimRef> claimAt(Location location) {
        Object redProtect = redProtectPlugin();
        if (redProtect == null) {
            if (super.available()) throw new IllegalStateException("RedProtect 已安装但插件实例不可用");
            return Optional.empty();
        }

        Object region = null;
        boolean compatible = false;

        if (Reflect.hasMethod(redProtect.getClass(), "getAPI", 0)) {
            Object api = Reflect.invoke(redProtect, "getAPI");
            if (api != null && Reflect.hasMethod(api.getClass(), "getRegion", 1)) {
                compatible = true;
                region = Reflect.callOneArg(api, location, "getRegion");
            }
        }

        Object manager = Reflect.invoke(redProtect, "getRegionManager");
        if (manager != null) {
            if (Reflect.hasMethod(manager.getClass(), "getRegion", 1)) {
                compatible = true;
                if (region == null) region = Reflect.callOneArg(manager, location, "getRegion");
            } else if (Reflect.hasMethod(manager.getClass(), "getTopRegion", 1)
                    || Reflect.hasMethod(manager.getClass(), "getLowRegion", 1)) {
                compatible = true;
                if (region == null) {
                    region = Reflect.callOneArg(manager, location, "getTopRegion", "getLowRegion");
                }
            }
        }

        if (!compatible) {
            if (super.available()) {
                throw new IllegalStateException("RedProtect API 不兼容：缺少领地查询方法");
            }
            return Optional.empty();
        }
        if (region == null) return Optional.empty();
        Object rawName = Reflect.invoke(region, "getName", "getID");
        String name = rawName == null ? "region" : String.valueOf(rawName);
        return Optional.of(new ClaimRef(id(), name));
    }
}
