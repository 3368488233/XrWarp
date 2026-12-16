package com.xrwarp.util;

import org.bukkit.ChatColor;

/**
 * 统一消息前缀与颜色转义。全部使用旧版字符串消息，兼容 1.20 / 1.21 / 26.3。
 */
@SuppressWarnings("deprecation") // ChatColor 在 1.20.6 仍是唯一无需额外依赖的着色方式。
public final class Messages {

    private Messages() {}

    public static final String PREFIX = ChatColor.AQUA + "[XrWarp] " + ChatColor.RESET;

    public static String color(String input) {
        if (input == null) return "";
        return ChatColor.translateAlternateColorCodes('&', input);
    }

    public static String msg(String body) {
        return PREFIX + color(body);
    }

    public static String error(String body) {
        return PREFIX + ChatColor.RED + color(body);
    }

    public static String ok(String body) {
        return PREFIX + ChatColor.GREEN + color(body);
    }
}
