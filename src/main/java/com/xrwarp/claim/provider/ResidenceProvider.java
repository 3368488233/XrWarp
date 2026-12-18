package com.xrwarp.claim.provider;

import com.xrwarp.model.ClaimRef;
import org.bukkit.Location;
import org.bukkit.plugin.Plugin;

import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Residence 适配器：兼容老版 {@code getResidence(Location)} 与 5.x/6.x
 * {@code getByLoc(Location)}。
 */
public final class ResidenceProvider extends AbstractProvider {

    private final Supplier<Object> instanceSupplier;

    public ResidenceProvider(Plugin plugin) {
        this(plugin, null);
    }

    ResidenceProvider(Plugin plugin, Supplier<Object> instanceSupplier) {
        super(plugin, "residence", "Residence");
        this.instanceSupplier = instanceSupplier;
    }

    private Object residencePlugin() {
        return instanceSupplier == null ? pluginInstance() : instanceSupplier.get();
    }

    @Override
    public boolean available() {
        return cachedAvailability(() -> super.available()
                && apiPresent("com.bekvon.bukkit.residence.Residence"));
    }

    @Override
    public Optional<ClaimRef> claimAt(Location location) {
        Object residencePlugin = residencePlugin();
        Object manager = Reflect.invoke(residencePlugin, "getResidenceManager", "getResidenceManagerAPI");
        if (manager == null) {
            // 6.x 在未安装 WorldEdit/WorldGuard 时，主类部分方法签名引用其软依赖类，
            // Class.getMethod 的反射解析会触发 LinkageError；改用独立的静态 API 入口或字段兜底。
            manager = Reflect.invokeStatic(apiClass("com.bekvon.bukkit.residence.api.ResidenceApi"),
                    "getResidenceManager");
        }
        if (manager == null) manager = Reflect.field(residencePlugin, "rmanager");
        if (manager == null) {
            if (super.available()) throw new IllegalStateException("Residence 已安装但 ResidenceManager 不可用");
            return Optional.empty();
        }
        if (!Reflect.hasMethod(manager.getClass(), "getByLoc", 1)
                && !Reflect.hasMethod(manager.getClass(), "getResidence", 1)) {
            throw new IllegalStateException("Residence API 不兼容：缺少 getByLoc/getResidence");
        }
        Object residence = Reflect.callOneArg(manager, location, "getByLoc", "getResidence");
        if (residence == null) return Optional.empty();
        UUID owner = Reflect.toUuid(Reflect.invoke(residence, "getOwnerUUID"));
        Object rawName = Reflect.invoke(residence, "getName");
        String name = rawName == null ? "residence" : String.valueOf(rawName);
        return Optional.of(new ClaimRef(id(), name + (owner == null ? "" : ":" + owner)));
    }
}