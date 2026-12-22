package com.xrwarp.config;

import org.junit.jupiter.api.Test;

import com.xrwarp.config.XrConfig;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.Plugin;

import java.io.File;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.util.List;
import java.util.logging.Logger;

/**
 * 默认配置真解析测试：用真实 config.yml 构造 XrConfig，确认旧模块键不存在、
 * join/rtp 两个区域独立、预检点池尺寸正确。
 */
public final class ConfigTest {

    private static int passed;
    private static int failed;

    @Test
    void run() throws Exception {
        File configFile = new File("src/main/resources/config.yml");
        YamlConfiguration yaml = YamlConfiguration.loadConfiguration(configFile);
        Plugin plugin = fakePlugin(yaml);
        XrConfig config = new XrConfig(plugin);

        check("join 模块默认开启", config.joinEnabled());
        check("rtp 模块默认开启", config.rtpEnabled());
        check("旧顶层 worlds 段已删除", config.raw().getConfigurationSection("worlds") == null);
        check("旧 nation 段已删除", config.raw().getConfigurationSection("nation") == null);
        check("旧 portal-guard 段已删除", config.raw().getConfigurationSection("portal-guard") == null);
        check("旧 gui 段已删除", config.raw().getConfigurationSection("gui") == null);
        check("旧 database 段仍不存在（已迁移到 storage）", config.raw().getConfigurationSection("database") == null);
        check("storage 段存在", config.raw().getConfigurationSection("storage") != null);
        check("cross-server 段存在", config.raw().getConfigurationSection("cross-server") != null);
        check("redis 段存在", config.raw().getConfigurationSection("redis") != null);

        XrConfig.JoinSettings join = config.join();
        check("join 世界解析", "world".equals(join.world()));
        check("join 默认落点池 8", join.poolSize() == 8);
        check("join 默认直接写重生点", join.setRespawn());
        check("join 默认 5 秒登录等待", join.prepareTimeoutMs() == 5000);
        check("join 默认方形范围", join.shape() == com.xrwarp.random.RegionSpec.Shape.SQUARE
                && join.region().contains(0, 0) && join.region().contains(10000, 10000)
                && !join.region().contains(-1, 0) && !join.region().contains(10001, 5000));

        XrConfig.RtpSettings rtp = config.rtp();
        check("rtp 默认世界解析", "world".equals(rtp.defaultWorld()));
        check("rtp 默认冷却 30 秒", rtp.cooldownSeconds() == 30);
        check("旧全局费用字段恒为 0（已移除全局扣费）", rtp.cost() == 0);
        check("费用只按世界 rtp-cost 解析，默认世界免费", config.rtpCost("world", "world") == 0);
        check("rtp 世界表解析", rtp.world("world") != null);

        check("join 是独立区域", config.regions().containsKey("join"));
        check("rtp 区域存在", config.rtpRegions().containsKey("world"));
        check("rtp 区域列表不包含 join", !config.rtpRegions().containsKey("join"));
        check("join 区域池容量 8", config.regions().get("join").targetSize() == 8);
        check("rtp 区域池容量 4", config.rtpRegions().get("world").targetSize() == 4);
        check("join 与 rtp 使用同一世界但不同区域 id",
                config.regions().get("join").world().equals(config.rtpRegions().get("world").world()));

        XrConfig.PoolSettings pool = config.pool();
        check("点池默认开启", pool.enabled());
        check("点池默认目标 4", pool.targetSize() == 4);
        check("点池默认并发加载 6", pool.maxConcurrentLoads() == 6);
        check("默认不强制领地插件", !config.requireProvider());
        check("默认 WG block-all", "block-all".equals(config.worldGuard().mode()));

        XrConfig.RtpAnimationSettings animation = config.rtpAnimation();
        check("RTP 动画默认开启", animation.enabled());
        check("RTP 动画默认只同世界", animation.sameWorldOnly());
        check("RTP 动画默认 3 段", animation.segments() == 3);
        check("RTP 动画默认每段 20 格", animation.segmentHeight() == 20);
        check("RTP 动画默认每段 800ms", animation.segmentDurationMs() == 800);
        check("RTP 动画默认升空总时长 2400ms（3×800）",
                animation.segmentTicks() == 16 && animation.segments() * animation.segmentTicks() == 48);
        check("RTP 动画默认下降 2400ms", animation.descentDurationMs() == 2400);
        check("RTP 动画默认下降 48 tick", animation.descentTicks() == 48);
        check("RTP 动画默认升降时长一致（各 48 tick）",
                animation.segments() * animation.segmentTicks() == animation.descentTicks());
        check("RTP 动画默认停留 100ms", animation.topHoldMs() == 100);
        check("RTP 动画默认远距顶点停留 1500ms", animation.farApexHoldMs() == 1_500);
        check("RTP 动画远距顶点停留 30 tick", animation.farApexHoldTicks() == 30);
        check("RTP 动画默认条件等待", animation.apexWaitMode()
                == XrConfig.RtpAnimationSettings.ApexWaitMode.CONDITION);
        check("RTP 动画默认 17×17 预加载（半径 8）", animation.preloadChunkRadius() == 8
                && animation.preloadAreaChunks() == 289);
        check("RTP 动画默认开启起飞下压", animation.takeoffLookEnabled());
        check("RTP 动画默认起飞下压 62°",
                Math.abs(animation.takeoffLookPitch() - 62.0) < 1.0E-9);
        check("RTP 动画默认起飞下压 700ms", animation.takeoffLookMs() == 700);
        check("RTP 动画起飞下压 14 tick", animation.takeoffLookTicks() == 14);
        check("RTP 动画默认 SMOOTHSTEP", animation.easing()
                == XrConfig.RtpAnimationSettings.Easing.SMOOTHSTEP);
        check("RTP 动画默认锁视角", animation.lockView());
        check("RTP 动画默认锁移动", animation.lockMovement());
        check("RTP 动画默认 AUTO 相机", animation.cameraMode()
                == XrConfig.RtpAnimationSettings.CameraMode.AUTO);
        check("RTP 动画默认俯仰 65", Math.abs(animation.viewPitch() - 65.0) < 1.0E-9);
        check("RTP 动画默认音效", animation.sound());
        check("RTP 动画默认不生成粒子", !animation.particles());
        yaml.set("rtp.animation.takeoff-look-pitch", 200.0);
        check("起飞下压俯仰封顶 90°",
                Math.abs(new XrConfig(fakePlugin(yaml)).rtpAnimation().takeoffLookPitch() - 90.0) < 1.0E-9);
        yaml.set("rtp.animation.takeoff-look-pitch", 62.0);
        yaml.set("rtp.animation.takeoff-look-seconds", 99.999);
        check("起飞下压时长封顶 3000ms",
                new XrConfig(fakePlugin(yaml)).rtpAnimation().takeoffLookMs() == 3000);
        yaml.set("rtp.animation.takeoff-look-seconds", 0.7);
        check("RTP 动画默认总时长 98 tick（48 升 + 48 降 + 2 顶点，无平移段）",
                animation.totalTicks() == 98);
        yaml.set("rtp.animation.top-hold-seconds", null);
        XrConfig.RtpAnimationSettings fallback = new XrConfig(fakePlugin(yaml)).rtpAnimation();
        check("缺省 top-hold-seconds 回退 100ms（与 6 秒方案一致）", fallback.topHoldMs() == 100);
        yaml.set("rtp.animation.top-hold-seconds", 0.1);
        yaml.set("rtp.animation.camera-mode", "PACKET");
        check("PACKET 相机模式可解析", new XrConfig(fakePlugin(yaml)).rtpAnimation().cameraMode()
                == XrConfig.RtpAnimationSettings.CameraMode.PACKET);
        yaml.set("rtp.animation.camera-mode", "乱填");
        check("非法相机模式回退 AUTO", new XrConfig(fakePlugin(yaml)).rtpAnimation().cameraMode()
                == XrConfig.RtpAnimationSettings.CameraMode.AUTO);
        yaml.set("rtp.animation.camera-mode", "AUTO");
        yaml.set("rtp.animation.apex-wait-mode", "FIXED");
        check("FIXED 等待模式可解析", new XrConfig(fakePlugin(yaml)).rtpAnimation().apexWaitMode()
                == XrConfig.RtpAnimationSettings.ApexWaitMode.FIXED);
        yaml.set("rtp.animation.apex-wait-mode", "乱填");
        check("非法等待模式回退 CONDITION", new XrConfig(fakePlugin(yaml)).rtpAnimation().apexWaitMode()
                == XrConfig.RtpAnimationSettings.ApexWaitMode.CONDITION);
        yaml.set("rtp.animation.apex-wait-mode", "CONDITION");
        yaml.set("rtp.animation.descent-duration-seconds", 99.999);
        XrConfig.RtpAnimationSettings longDescent = new XrConfig(fakePlugin(yaml)).rtpAnimation();
        check("超长下降时长被压进 15 秒总预算",
                longDescent.totalTicks() * 50L <= 15_000L);
        check("超长下降时长仍保留有效下降段", longDescent.descentTicks() >= 1);
        yaml.set("rtp.animation.descent-duration-seconds", 0.001);
        check("下降时长下限 100ms", new XrConfig(fakePlugin(yaml)).rtpAnimation()
                .descentDurationMs() == 100);
        yaml.set("rtp.animation.descent-duration-seconds", 2.4);
        // 旧版默认配置对 600/3000 自动迁移为等速 800/2400；自定义非默认值原样保留。
        YamlConfiguration legacy = YamlConfiguration.loadConfiguration(configFile);
        legacy.set("rtp.animation.segment-duration-seconds", null);
        legacy.set("rtp.animation.descent-duration-seconds", null);
        legacy.set("rtp.animation.segment-duration-ms", 600);
        legacy.set("rtp.animation.descent-duration-ms", 3000);
        XrConfig.RtpAnimationSettings migrated = new XrConfig(fakePlugin(legacy)).rtpAnimation();
        check("旧默认 600/3000 自动迁移为 800/2400",
                migrated.segmentDurationMs() == 800 && migrated.descentDurationMs() == 2400);
        check("迁移后升降时长仍然一致",
                migrated.segments() * migrated.segmentTicks() == migrated.descentTicks());
        legacy.set("rtp.animation.segment-duration-ms", 600);
        legacy.set("rtp.animation.descent-duration-ms", null);
        // 模拟真实 JavaPlugin：getConfig() 会把 jar 内默认 config.yml 合并成 defaults，
        // 所以缺失键在 cfg.contains(path) 里看似存在，迁移必须忽略默认值判断。
        YamlConfiguration defaults = YamlConfiguration.loadConfiguration(configFile);
        legacy.setDefaults(defaults);
        check("合并默认值后 contains(path) 看似存在（模拟真实环境）",
                legacy.contains("rtp.animation.descent-duration-seconds"));
        XrConfig.RtpAnimationSettings legacyMissingKey = new XrConfig(fakePlugin(legacy)).rtpAnimation();
        check("旧配置缺 descent 键且升空 600 时同样迁移为等速",
                legacyMissingKey.segmentDurationMs() == 800
                        && legacyMissingKey.descentDurationMs() == 2400
                        && legacyMissingKey.segments() * legacyMissingKey.segmentTicks()
                        == legacyMissingKey.descentTicks());
        legacy.set("rtp.animation.segment-duration-ms", 600);
        legacy.set("rtp.animation.descent-duration-ms", 2500);
        XrConfig.RtpAnimationSettings customSpeed = new XrConfig(fakePlugin(legacy)).rtpAnimation();
        check("自定义升降时长不被迁移覆盖",
                customSpeed.segmentDurationMs() == 600 && customSpeed.descentDurationMs() == 2500);
        yaml.set("rtp.animation.preload-chunk-radius", 99);
        check("预加载半径封顶 33×33（半径 16）", new XrConfig(fakePlugin(yaml)).rtpAnimation()
                .preloadChunkRadius() == 16);
        yaml.set("rtp.animation.preload-chunk-radius", 2);
        yaml.set("rtp.worlds.world.biomes", java.util.List.of("plains", "beach"));
        check("简易世界列表 biomes 生效", new XrConfig(fakePlugin(yaml)).biomeRules("world")
                .filterEnabled() && new XrConfig(fakePlugin(yaml)).biomeRules("world").allows("minecraft:plains")
                && !new XrConfig(fakePlugin(yaml)).biomeRules("world").allows("desert"));
        yaml.set("rtp.regions.world.biomes", java.util.List.of("desert"));
        check("高级区域 biomes 优先于简易世界列表", new XrConfig(fakePlugin(yaml)).biomeRules("world")
                .allows("desert") && !new XrConfig(fakePlugin(yaml)).biomeRules("world").allows("plains"));
        yaml.set("rtp.regions.world", null);
        yaml.set("rtp.worlds.world.biomes", null);
        check("RTP 动画最坏耗时含预加载、远距停留与客户端等待 686 tick",
                animation.worstCaseTicks(200, 260, 100) == 686);
        check("RTP 动画最坏耗时始终大于动画时长",
                animation.worstCaseTicks(0, 0, 0) > animation.totalTicks());

        // 极端配置：12 段 × 10000ms × 停留 10000ms 会被压到 15 秒以内，
        // 且按 tick 取整后仍然成立（毫秒估算容易低估取整带来的额外时间）。
        YamlConfiguration extreme = YamlConfiguration.loadConfiguration(configFile);
        extreme.set("rtp.animation.segments", 12);
        extreme.set("rtp.animation.segment-duration-seconds", 10.0);
        extreme.set("rtp.animation.top-hold-seconds", 10.0);
        extreme.set("rtp.animation.descent-duration-seconds", 10.0);
        XrConfig cappedConfig = new XrConfig(fakePlugin(extreme));
        XrConfig.RtpAnimationSettings capped = cappedConfig.rtpAnimation();
        check("极端动画配置被压到 15 秒以内",
                capped.totalTicks() * 50L <= 15_000L);
        check("极端动画段时长仍然合法", capped.segmentDurationMs() >= 100);
        check("极端动画每段至少 1 tick", capped.segmentTicks() >= 1);
        check("极端动画下降时长仍然合法", capped.descentDurationMs() >= 100);
        check("极端动画下降至少 1 tick", capped.descentTicks() >= 1);
        check("极端动画总时长仍大于 0", capped.totalTicks() > 0);
        check("极端配置不影响正常配置的原始毫秒值", animation.segmentDurationMs() == 800);

        XrConfig.StorageSettings storage = config.storage();
        check("默认存储为 h2", "h2".equals(storage.type()));
        check("存储表前缀解析", "xrwarp_".equals(storage.tablePrefix()));
        check("H2 默认文件路径", "data/xrwarp".equals(storage.h2File()));
        check("H2 默认 auto-server", storage.h2AutoServer());
        check("存储默认最大连接 6", storage.maxPoolSize() == 6);
        check("存储默认最小空闲 1", storage.minIdle() == 1);
        check("存储默认超时 5000ms", storage.connectionTimeoutMs() == 5000);
        check("存储默认时区 UTC", "UTC".equals(storage.serverTimezone()));

        // server-timezone 以前被 URLEncoder 处理，Asia/Shanghai 会变成 Asia%2FShanghai，
        // 驱动解析不到就按 UTC 走。这里锁定“合法值原样保留、非法值回退 UTC”。
        yaml.set("storage.sql.server-timezone", "Asia/Shanghai");
        check("IANA 时区原样保留", "Asia/Shanghai".equals(new XrConfig(fakePlugin(yaml)).storage().serverTimezone()));
        yaml.set("storage.sql.server-timezone", "GMT+8");
        check("GMT 偏移时区原样保留", "GMT+8".equals(new XrConfig(fakePlugin(yaml)).storage().serverTimezone()));
        yaml.set("storage.sql.server-timezone", "Asia Shanghai");
        check("非法时区回退 UTC", "UTC".equals(new XrConfig(fakePlugin(yaml)).storage().serverTimezone()));
        yaml.set("storage.sql.server-timezone", "UTC");

        XrConfig.CrossServerSettings cross = config.crossServer();
        check("跨服默认关闭", !cross.enabled());
        check("跨服默认 server-id", "server-1".equals(cross.serverId()));
        check("跨服默认代理通道", "BungeeCord".equals(cross.proxyChannel()));
        check("跨服默认不限制目标服", cross.allowedServers().isEmpty());
        check("跨服默认冷却 5 秒", cross.cooldownSeconds() == 5);
        check("跨服默认超时 5000ms", cross.requestTimeoutMs() == 5000);
        check("跨服默认心跳 15 秒", cross.heartbeatSeconds() == 15);

        XrConfig.RedisSettings redis = config.redis();
        check("Redis 默认关闭", !redis.enabled());
        check("Redis 默认端口 6379", redis.port() == 6379);
        check("Redis 默认频道", "xrwarp:network".equals(redis.channel()));
        check("Redis 默认不设共享密钥", redis.sharedSecret().isEmpty());

        XrConfig.IntegrationSettings integration = config.integrations();
        check("第三方传送动画默认全关", !integration.anyEnabled());
        check("CMI 默认命令开关为开", integration.cmiCommands());
        check("CMI 默认传送门开关为开", integration.cmiPortals());
        check("MV 默认命令开关为开", integration.multiverseCommands());
        check("MV 默认传送门开关为开", integration.multiversePortals());
        check("第三方动画默认最小距离 24", integration.minDistance() == 24);
        check("第三方动画默认不限最大距离", integration.maxDistance() == 0);
        check("第三方动画默认冷却 3 秒", integration.cooldownSeconds() == 3);
        check("第三方动画默认忽略战斗", integration.ignoreCombat());
        check("第三方动画默认跨世界到达下降", integration.crossWorldArrival());
        check("第三方动画默认命令窗口 3000ms", integration.commandWindowMs() == 3000);
        yaml.set("integrations.cmi.enabled", true);
        check("CMI 开关可读取", new XrConfig(fakePlugin(yaml)).integrations().anyEnabled());
        yaml.set("integrations.cmi.commands", false);
        yaml.set("integrations.cmi.portals", false);
        check("CMI 总闸开、分闸全关时监听器不工作",
                !new XrConfig(fakePlugin(yaml)).integrations().anyEnabled());
        yaml.set("integrations.cmi.commands", true);
        yaml.set("integrations.cmi.portals", true);
        yaml.set("integrations.cmi.enabled", false);
        yaml.set("integrations.cross-world", "SKIP");
        check("跨世界 skip 解析（大小写不敏感）",
                !new XrConfig(fakePlugin(yaml)).integrations().crossWorldArrival());
        yaml.set("integrations.cross-world", "乱填");
        check("非法跨世界值回退 arrival",
                new XrConfig(fakePlugin(yaml)).integrations().crossWorldArrival());
        yaml.set("integrations.cross-world", "arrival");
        XrConfig cached = new XrConfig(fakePlugin(yaml));
        int before = cached.integrations().minDistance();
        yaml.set("integrations.min-distance", 99);
        check("reload 前读到旧缓存", cached.integrations().minDistance() == before);
        cached.reload();
        check("reload 后第三方配置立即生效", cached.integrations().minDistance() == 99);
        yaml.set("integrations.min-distance", 24);

        List<String> lines = Files.readAllLines(configFile.toPath());
        check("配置有中文注释", lines.stream().anyMatch(line -> line.contains("是否启用首次进服")));
        check("存储配置有中文注释", lines.stream().anyMatch(line -> line.contains("存储类型")));
        check("跨服配置有中文注释", lines.stream().anyMatch(line -> line.contains("是否启用跨服传送")));
        check("配置没有启用旧国家段", config.raw().getConfigurationSection("nation") == null);
        check("动画配置有中文注释", lines.stream().anyMatch(line -> line.contains("是否启用随机传送动画")));
        check("动画相机配置有中文注释", lines.stream().anyMatch(line -> line.contains("相机模式")));
        check("第三方传送动画有中文注释", lines.stream().anyMatch(line -> line.contains("第三方插件传送动画")));
        check("第三方传送门开关有中文注释", lines.stream().anyMatch(line -> line.contains("传送门类传送")));

        System.out.println("通过 " + passed + " 项，失败 " + failed + " 项");
    }

    private static Plugin fakePlugin(YamlConfiguration yaml) {
        Logger logger = Logger.getLogger("XrWarpConfigTest");
        return (Plugin) Proxy.newProxyInstance(Plugin.class.getClassLoader(), new Class<?>[]{Plugin.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getConfig" -> yaml;
                    case "reloadConfig" -> null;
                    case "getLogger" -> logger;
                    case "getName" -> "XrWarpTest";
                    case "toString" -> "XrWarpConfigTestPlugin";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> null;
                });
    }

    private static void check(String name, boolean ok) {
        if (!ok) {
            throw new AssertionError(name);
        }
        passed++;
        System.out.println("[通过] " + name);
    }
}
