package com.xrwarp.integration;

import java.util.Locale;
import java.util.Set;

/**
 * 命令名到“谁的命令”的静态映射，用于把命令传送和传送门传送分开。
 *
 * <p>只做前缀匹配、不做权限和参数解析：真正的权限、冷却、费用仍由 CMI / MV 判定，
 * 本插件只决定“这次传送要不要套动画”。</p>
 */
public final class TeleportCommands {

    private static final Set<String> CMI_COMMANDS = Set.of(
            "cmi", "home", "sethome", "delhome", "warp", "warps", "spawn", "setspawn",
            "back", "tpa", "tpahere", "tpaccept", "tpyes", "tpdeny", "tpno",
            "tp", "tphere", "tppos", "tpaall", "tpall", "rtp", "tptoggle"
    );

    private static final Set<String> MULTIVERSE_COMMANDS = Set.of(
            "mv", "mvtp", "mvp", "multiverse", "mvportals"
    );

    private TeleportCommands() {
    }

    /**
     * 从 {@code /xxx args} 识别来源；无法识别时返回 {@link TeleportSource#NONE}。
     *
     * <p>命令可能带命名空间（{@code cmi:home}），统一去掉后再比较。</p>
     */
    public static TeleportSource of(String rawMessage) {
        if (rawMessage == null) return TeleportSource.NONE;
        String text = rawMessage.trim();
        if (text.isEmpty() || text.charAt(0) != '/') return TeleportSource.NONE;
        int end = 1;
        while (end < text.length() && !Character.isWhitespace(text.charAt(end))) {
            end++;
        }
        String token = text.substring(1, end).toLowerCase(Locale.ROOT);
        int colon = token.indexOf(':');
        if (colon >= 0) token = token.substring(colon + 1);
        if (token.isEmpty()) return TeleportSource.NONE;
        if (MULTIVERSE_COMMANDS.contains(token)) return TeleportSource.MULTIVERSE;
        if (CMI_COMMANDS.contains(token)) return TeleportSource.CMI;
        return TeleportSource.NONE;
    }
}