package com.xrwarp.testutil;

import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.Plugin;

import java.io.File;
import java.lang.reflect.Proxy;
import java.util.logging.Logger;

/** 测试公共夹具：只构造配置解析所需的 Plugin 代理，不启动 Bukkit 服务端。 */
public final class TestSupport {
    private TestSupport() {}

    public static YamlConfiguration defaultYaml() {
        return YamlConfiguration.loadConfiguration(new File("src/main/resources/config.yml"));
    }

    public static XrConfigView config(YamlConfiguration yaml) {
        return new XrConfigView(yaml);
    }

    /** 持有解析后的 XrConfig 与原始 YAML，避免每个测试重复拼代理。 */
    public static final class XrConfigView {
        private final YamlConfiguration yaml;
        private final Plugin plugin;
        private final com.xrwarp.config.XrConfig config;

        private XrConfigView(YamlConfiguration yaml) {
            this.yaml = yaml;
            this.plugin = fakePlugin(yaml);
            this.config = new com.xrwarp.config.XrConfig(plugin);
        }

        public YamlConfiguration yaml() { return yaml; }
        public Plugin plugin() { return plugin; }
        public com.xrwarp.config.XrConfig config() { return config; }
    }

    public static Plugin fakePlugin(YamlConfiguration yaml) {
        Logger logger = Logger.getLogger("XrWarpTest");
        logger.setUseParentHandlers(false);
        return (Plugin) Proxy.newProxyInstance(Plugin.class.getClassLoader(), new Class<?>[]{Plugin.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getConfig" -> yaml;
                    case "reloadConfig" -> null;
                    case "getLogger" -> logger;
                    case "getName" -> "XrWarpTest";
                    case "toString" -> "XrWarpTestPlugin";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> null;
                });
    }
}
