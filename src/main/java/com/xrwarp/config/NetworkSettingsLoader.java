package com.xrwarp.config;

import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.plugin.Plugin;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

/**
 * 存储 / 跨服 / Redis 配置域加载器。
 *
 * <p>每次 {@link XrConfig#reload()} 都会新建一个加载器实例，实例内固定持有当次重载的
 * {@link FileConfiguration} 快照并懒加载各设置 record；因此重载前的调用方拿到的旧设置
 * 对象不会被新配置修改，重载后各缓存自然失效，不需要在多个域之间共享可变缓存字段。</p>
 */
final class NetworkSettingsLoader {

    private final Plugin plugin;
    private final FileConfiguration cfg;
    private volatile XrConfig.StorageSettings storageCache;
    private volatile XrConfig.IntegrationSettings integrationCache;
    private volatile XrConfig.CrossServerSettings crossServerCache;
    private volatile XrConfig.RedisSettings redisCache;

    NetworkSettingsLoader(Plugin plugin, FileConfiguration cfg) {
        this.plugin = plugin;
        this.cfg = cfg;
    }

    XrConfig.StorageSettings storage() {
        XrConfig.StorageSettings cached = storageCache;
        if (cached != null) return cached;
        String type = cfg.getString("storage.type", "h2");
        if (type == null || type.isBlank()) type = "h2";
        type = type.trim().toLowerCase(Locale.ROOT);
        if (!"h2".equals(type) && !"mysql".equals(type) && !"mariadb".equals(type)) {
            plugin.getLogger().warning("storage.type 非法，已回退 h2：" + type);
            type = "h2";
        }
        int maxPool = clamp(cfg.getInt("storage.pool.maximum-size", 6), 1, 32);
        int minIdle = clamp(cfg.getInt("storage.pool.minimum-idle", 1), 0, maxPool);
        String timezone = sqlTimezone(cfg.getString("storage.sql.server-timezone", "UTC"));
        XrConfig.StorageSettings built = new XrConfig.StorageSettings(
                type,
                cfg.getString("storage.table-prefix", "xrwarp_"),
                cfg.getString("storage.h2.file", "data/xrwarp"),
                cfg.getBoolean("storage.h2.auto-server", true),
                cfg.getString("storage.sql.host", "127.0.0.1"),
                clamp(cfg.getInt("storage.sql.port", 3306), 1, 65535),
                cfg.getString("storage.sql.database", "minecraft"),
                cfg.getString("storage.sql.username", "root"),
                cfg.getString("storage.sql.password", ""),
                cfg.getBoolean("storage.sql.use-ssl", false),
                timezone,
                maxPool,
                minIdle,
                ConfigDurations.millis(plugin, cfg,
                        "storage.pool.connection-timeout-seconds", "storage.pool.connection-timeout-ms",
                        5.0, 500, 60_000, "storage.pool.connection-timeout-seconds")
        );
        storageCache = built;
        return built;
    }

    /**
     * 校验 JDBC 的 serverTimezone。
     *
     * <p>这个值会原样拼进连接串，因此只允许 IANA 时区名和 GMT±N 这类安全字符；
     * 以前用 URLEncoder 兜底，结果 {@code Asia/Shanghai} 被写成 {@code Asia%2FShanghai}，
     * 驱动解析不到就当 UTC 用，跨服审计时间会整体偏移。这里改成白名单校验：
     * 合法值原样保留，非法值回退 UTC 并给出一次警告。</p>
     */
    private String sqlTimezone(String raw) {
        if (raw == null) return "UTC";
        String value = raw.trim();
        if (value.isEmpty()) return "UTC";
        if (value.length() > 64 || !value.matches("[A-Za-z0-9_+\\-/:]+")) {
            plugin.getLogger().warning("storage.sql.server-timezone 非法，已回退 UTC：" + value);
            return "UTC";
        }
        return value;
    }

    /**
     * CMI / Multiverse 等第三方插件传送动画的开关与限制。
     *
     * <p>默认全部关闭：装完插件行为和以前完全一致，只有显式打开对应来源才会接管动画。
     * 视觉参数共用 {@code rtp.animation}，这里只管“谁的传送要播、什么情况下不播”。</p>
     */
    XrConfig.IntegrationSettings integrations() {
        XrConfig.IntegrationSettings cached = integrationCache;
        if (cached != null) return cached;
        String crossWorld = trim(cfg.getString("integrations.cross-world", "arrival"))
                .toLowerCase(Locale.ROOT);
        boolean arrival;
        if ("skip".equals(crossWorld)) {
            arrival = false;
        } else if ("arrival".equals(crossWorld)) {
            arrival = true;
        } else {
            plugin.getLogger().warning("integrations.cross-world 非法，已回退 arrival：" + crossWorld);
            arrival = true;
        }
        XrConfig.IntegrationSettings built = new XrConfig.IntegrationSettings(
                cfg.getBoolean("integrations.cmi.enabled", false),
                cfg.getBoolean("integrations.cmi.commands", true),
                cfg.getBoolean("integrations.cmi.portals", true),
                cfg.getBoolean("integrations.multiverse.enabled", false),
                cfg.getBoolean("integrations.multiverse.commands", true),
                cfg.getBoolean("integrations.multiverse.portals", true),
                cfg.getBoolean("integrations.other.enabled", false),
                clamp(cfg.getInt("integrations.min-distance", 24), 0, 100_000),
                clamp(cfg.getInt("integrations.max-distance", 0), 0, 30_000_000),
                clamp(cfg.getInt("integrations.cooldown-seconds", 3), 0, 600),
                cfg.getBoolean("integrations.ignore-combat", true),
                arrival,
                ConfigDurations.millis(plugin, cfg,
                        "integrations.command-window-seconds", "integrations.command-window-ms",
                        3.0, 200, 10_000, "integrations.command-window-seconds")
        );
        integrationCache = built;
        return built;
    }

    XrConfig.CrossServerSettings crossServer() {
        XrConfig.CrossServerSettings cached = crossServerCache;
        if (cached != null) return cached;
        String serverId = trim(cfg.getString("cross-server.server-id", "server-1"));
        if (serverId.isEmpty()) serverId = "server-1";
        Set<String> allowed = new LinkedHashSet<>();
        for (String value : cfg.getStringList("cross-server.allowed-servers")) {
            if (value == null) continue;
            String id = value.trim();
            if (!id.isEmpty()) allowed.add(id);
        }
        XrConfig.CrossServerSettings built = new XrConfig.CrossServerSettings(
                cfg.getBoolean("cross-server.enabled", false),
                serverId,
                trim(cfg.getString("cross-server.proxy-channel", "BungeeCord")),
                Collections.unmodifiableSet(allowed),
                clamp(cfg.getInt("cross-server.request-cooldown-seconds", 5), 0, 3600),
                ConfigDurations.millis(plugin, cfg,
                        "cross-server.request-timeout-seconds", "cross-server.request-timeout-ms",
                        5.0, 1000, 60_000, "cross-server.request-timeout-seconds"),
                clamp(cfg.getInt("cross-server.heartbeat-seconds", 15), 5, 300)
        );
        crossServerCache = built;
        return built;
    }

    XrConfig.RedisSettings redis() {
        XrConfig.RedisSettings cached = redisCache;
        if (cached != null) return cached;
        XrConfig.RedisSettings built = new XrConfig.RedisSettings(
                cfg.getBoolean("redis.enabled", false),
                trim(cfg.getString("redis.host", "127.0.0.1")),
                clamp(cfg.getInt("redis.port", 6379), 1, 65535),
                cfg.getString("redis.password", ""),
                clamp(cfg.getInt("redis.database", 0), 0, 15),
                ConfigDurations.millis(plugin, cfg,
                        "redis.timeout-seconds", "redis.timeout-ms",
                        3.0, 500, 30_000, "redis.timeout-seconds"),
                trim(cfg.getString("redis.channel", "xrwarp:network")),
                trim(cfg.getString("redis.shared-secret", "")),
                cfg.getBoolean("redis.use-ssl", false),
                trim(cfg.getString("redis.username", ""))
        );
        redisCache = built;
        return built;
    }

    private static int clamp(int value, int lo, int hi) {
        return Math.max(lo, Math.min(hi, value));
    }

    private static String trim(String value) {
        return value == null ? "" : value.trim();
    }
}
