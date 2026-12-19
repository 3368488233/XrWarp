package com.xrwarp.integration;

import com.xrwarp.config.XrConfig;

/**
 * 来源 + 传送类型 → 是否接管。抽成纯函数便于测试：四个开关（CMI 命令/传送门、
 * MV 命令/传送门）与“其他插件”总开关都在这里判定，监听器只负责认来源。
 */
public final class IntegrationPolicy {

    private IntegrationPolicy() {
    }

    /**
     * @param settings 当前 integrations 配置
     * @param source   传送来源，不能是 {@link TeleportSource#SELF} / {@link TeleportSource#NONE}
     * @param command  true 表示命令传送（命令归因窗口内），false 表示传送门类传送
     */
    public static boolean allowed(XrConfig.IntegrationSettings settings, TeleportSource source,
                                  boolean command) {
        if (settings == null || source == null) return false;
        return switch (source) {
            case CMI -> settings.cmiEnabled()
                    && (command ? settings.cmiCommands() : settings.cmiPortals());
            case MULTIVERSE -> settings.multiverseEnabled()
                    && (command ? settings.multiverseCommands() : settings.multiversePortals());
            case OTHER -> settings.otherEnabled();
            case SELF, NONE -> false;
        };
    }

    /**
     * 时间接管判定：与动画接管（{@link #allowed}）完全独立，只决定这次传送
     * 是否先进入 XrWarp 的等待倒计时。
     */
    public static boolean timingAllowed(XrConfig.TimingTakeoverSettings settings,
                                        TeleportSource source, boolean command) {
        if (settings == null || source == null) return false;
        return switch (source) {
            case CMI -> settings.cmiEnabled()
                    && (command ? settings.cmiCommands() : settings.cmiPortals());
            case MULTIVERSE -> settings.multiverseEnabled()
                    && (command ? settings.multiverseCommands() : settings.multiversePortals());
            case OTHER -> settings.otherEnabled();
            case SELF, NONE -> false;
        };
    }
}
