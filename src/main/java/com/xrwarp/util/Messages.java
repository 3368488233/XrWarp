package com.xrwarp.util;

import org.bukkit.ChatColor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 统一文案中心：默认内置中文，启动/重载时由 {@code messages.yml} 覆盖；
 * 玩家提示通过 {@link #notify(Player, String)} 按 {@code messages.position}
 * 发送到聊天栏、物品栏上方动作栏或屏幕中央标题。
 *
 * <p>静态方法保留原有 {@code msg/error/ok} 语义，方便命令、控制台与单元测试复用；
 * 所有可变状态只保存不可变快照，重载时整体替换。</p>
 */
@SuppressWarnings({"deprecation", "removal"})
public final class Messages {

    public static final String PREFIX = ChatColor.AQUA + "[XrWarp] " + ChatColor.RESET;

    /** 玩家提示显示位置。 */
    public enum DisplayPosition {
        /** 聊天栏。 */
        CHAT,
        /** 物品栏上方动作栏（CMI 随机传送提示的默认位置）。 */
        ACTIONBAR,
        /** 屏幕中央大标题。 */
        TITLE
    }

    /** 不可变消息设置快照。 */
    public record Settings(DisplayPosition position, String prefix,
                           int titleFadeInMs, int titleStayMs, int titleFadeOutMs) {
        public Settings {
            if (position == null) position = DisplayPosition.ACTIONBAR;
            if (prefix == null) prefix = "&b[XrWarp] &r";
            titleFadeInMs = clamp(titleFadeInMs, 0, 10_000);
            titleStayMs = clamp(titleStayMs, 100, 60_000);
            titleFadeOutMs = clamp(titleFadeOutMs, 0, 10_000);
        }

        public static Settings defaults() {
            return new Settings(DisplayPosition.ACTIONBAR, "&b[XrWarp] &r", 0, 1500, 300);
        }

        private static int clamp(int value, int lo, int hi) {
            return Math.max(lo, Math.min(hi, value));
        }
    }

    private static volatile Settings settings = Settings.defaults();
    private static volatile Map<String, String> templates = Map.of();

    private Messages() {}

    /** 原子替换消息设置与文案表；只允许传入不可变副本。 */
    public static void configure(Settings nextSettings, Map<String, String> nextTemplates) {
        settings = nextSettings == null ? Settings.defaults() : nextSettings;
        if (nextTemplates == null || nextTemplates.isEmpty()) {
            templates = Map.of();
        } else {
            Map<String, String> copy = new LinkedHashMap<>();
            for (Map.Entry<String, String> entry : nextTemplates.entrySet()) {
                if (entry.getKey() == null || entry.getValue() == null) continue;
                copy.put(entry.getKey(), entry.getValue());
            }
            templates = Collections.unmodifiableMap(copy);
        }
    }

    public static Settings settings() {
        return settings;
    }

    /** 当前配置的聊天前缀（已转义颜色符）。 */
    public static String prefix() {
        String raw = settings.prefix();
        return raw == null || raw.isEmpty() ? "" : color(raw);
    }

    public static String color(String input) {
        if (input == null) return "";
        return ChatColor.translateAlternateColorCodes('&', input);
    }

    /**
     * 按 key 取文案并替换 {@code {name}} 占位符。配置缺失时回退到 fallback，
     * 因此旧配置文件/旧测试即使没有 messages.yml 也保持原文案不变。
     */
    public static String body(String key, String fallback, Object... placeholders) {
        String template = null;
        if (key != null && !key.isEmpty()) {
            Map<String, String> current = templates;
            template = current.get(key);
        }
        if (template == null || template.isEmpty()) template = fallback == null ? "" : fallback;
        String rendered = template;
        if (placeholders != null) {
            for (int i = 0; i + 1 < placeholders.length; i += 2) {
                String name = String.valueOf(placeholders[i]);
                String value = sanitizePlaceholder(placeholders[i + 1]);
                rendered = rendered.replace("{" + name + "}", value);
            }
        }
        return color(rendered);
    }

    /**
     * 转义玩家/命令输入占位符：去除 & 颜色码、§ 颜色码、十六进制颜色码与控制字符，
     * 防止玩家名/世界名/命令参数伪造带样式的系统提示。模板本身仍保留颜色码能力。
     */
    public static String sanitizePlaceholder(Object raw) {
        if (raw == null) return "";
        String cleaned = String.valueOf(raw)
                .replace('\r', ' ').replace('\n', ' ').replace('\t', ' ');
        cleaned = cleaned.replaceAll("(?i)&#[0-9a-f]{6}", "");
        cleaned = cleaned.replaceAll("(?i)[&§][0-9a-fk-orx]", "");
        cleaned = cleaned.replace("§", "");
        cleaned = cleaned.replaceAll("\\p{Cntrl}", "");
        return cleaned;
    }

    /** 旧版直接传入完整正文的方法，保留原语义。 */
    public static String msg(String body) {
        return prefix() + color(body);
    }

    public static String error(String body) {
        return prefix() + ChatColor.RED + color(body);
    }

    public static String ok(String body) {
        return prefix() + ChatColor.GREEN + color(body);
    }

    public static String msgKey(String key, String fallback, Object... placeholders) {
        return prefix() + body(key, fallback, placeholders);
    }

    public static String errorKey(String key, String fallback, Object... placeholders) {
        return colorWithPrefix(ChatColor.RED, body(key, fallback, placeholders));
    }

    public static String okKey(String key, String fallback, Object... placeholders) {
        return colorWithPrefix(ChatColor.GREEN, body(key, fallback, placeholders));
    }

    private static String colorWithPrefix(ChatColor color, String body) {
        String code = color.toString();
        return prefix() + (body.startsWith(code) ? body : code + body);
    }

    /** 命令/控制台/管理反馈：始终走聊天栏，避免多行状态被动作栏覆盖。 */
    public static void send(CommandSender sender, String rendered) {
        if (sender == null || rendered == null) return;
        sender.sendMessage(rendered);
    }

    public static void sendError(CommandSender sender, String key, String fallback, Object... placeholders) {
        send(sender, errorKey(key, fallback, placeholders));
    }

    public static void sendOk(CommandSender sender, String key, String fallback, Object... placeholders) {
        send(sender, okKey(key, fallback, placeholders));
    }

    public static void sendMsg(CommandSender sender, String key, String fallback, Object... placeholders) {
        send(sender, msgKey(key, fallback, placeholders));
    }

    /** 玩家提示：按 messages.position 发送到聊天栏 / 动作栏 / 标题。 */
    public static void notify(Player player, String rendered) {
        if (player == null || rendered == null) return;
        if (!player.isOnline()) return;
        Settings current = settings;
        try {
            switch (current.position()) {
                case CHAT -> player.sendMessage(rendered);
                case ACTIONBAR -> player.sendActionBar(rendered);
                case TITLE -> player.sendTitle(rendered, "", toTicks(current.titleFadeInMs()),
                        toTicks(current.titleStayMs()), toTicks(current.titleFadeOutMs()));
                default -> player.sendMessage(rendered);
            }
        } catch (Throwable t) {
            // 旧服务端或测试桩缺少对应方法时退回聊天栏，提示不能丢。
            player.sendMessage(rendered);
        }
    }

    public static void notifyKey(Player player, String key, String fallback, Object... placeholders) {
        notify(player, msgKey(key, fallback, placeholders));
    }

    public static void notifyError(Player player, String key, String fallback, Object... placeholders) {
        notify(player, errorKey(key, fallback, placeholders));
    }

    public static void notifyOk(Player player, String key, String fallback, Object... placeholders) {
        notify(player, okKey(key, fallback, placeholders));
    }

    private static int toTicks(int millis) {
        return Math.max(0, (int) Math.round(millis / 50.0));
    }

    /** 供诊断/测试读取已加载的文案表。 */
    public static Map<String, String> templates() {
        return Map.copyOf(templates);
    }

    /** 把 messages.yml 的嵌套节点摊平成点路径（例如 rtp.no-permission）。 */
    public static Map<String, String> flatten(org.bukkit.configuration.ConfigurationSection section) {
        Map<String, String> out = new LinkedHashMap<>();
        if (section == null) return out;
        for (String key : section.getKeys(true)) {
            if (section.isConfigurationSection(key)) continue;
            Object value = section.get(key);
            if (value instanceof String text) out.put(key, text);
        }
        return out;
    }

    /** 归一化 messages.position；非法值回退动作栏。 */
    public static DisplayPosition parsePosition(String raw) {
        if (raw == null || raw.isBlank()) return DisplayPosition.ACTIONBAR;
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "chat" -> DisplayPosition.CHAT;
            case "actionbar", "action-bar", "action_bar" -> DisplayPosition.ACTIONBAR;
            case "title" -> DisplayPosition.TITLE;
            default -> DisplayPosition.ACTIONBAR;
        };
    }
}
