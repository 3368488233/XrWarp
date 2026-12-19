package com.xrwarp.util;

import com.xrwarp.testutil.BukkitBootstrap;
import com.xrwarp.testutil.Fakes;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 消息中心：外部化文案、占位符、颜色与 聊天栏/动作栏/标题 三种显示位置。 */
public final class MessagesDisplayTest {

    @BeforeAll
    static void bootstrap() {
        BukkitBootstrap.install();
    }

    @AfterEach
    void reset() {
        Messages.configure(Messages.Settings.defaults(), Map.of());
    }

    @Test
    void parsePositionAcceptsAliasesAndFallsBackToActionbar() {
        assertEquals(Messages.DisplayPosition.CHAT, Messages.parsePosition("CHAT"));
        assertEquals(Messages.DisplayPosition.ACTIONBAR, Messages.parsePosition("actionbar"));
        assertEquals(Messages.DisplayPosition.ACTIONBAR, Messages.parsePosition(" action-bar "));
        assertEquals(Messages.DisplayPosition.ACTIONBAR, Messages.parsePosition("action_bar"));
        assertEquals(Messages.DisplayPosition.TITLE, Messages.parsePosition("Title"));
        assertEquals(Messages.DisplayPosition.ACTIONBAR, Messages.parsePosition(null));
        assertEquals(Messages.DisplayPosition.ACTIONBAR, Messages.parsePosition("   "));
        assertEquals(Messages.DisplayPosition.ACTIONBAR, Messages.parsePosition("somewhere"));
        assertEquals(Messages.DisplayPosition.ACTIONBAR, Messages.Settings.defaults().position());
        assertEquals(1500, Messages.Settings.defaults().titleStayMs());
        assertEquals(100, new Messages.Settings(Messages.DisplayPosition.TITLE, "x", -1, 1, -5).titleStayMs());
    }

    @Test
    void actionbarPositionSendsNotifiesToActionBarAndCommandsToChat() {
        Messages.configure(new Messages.Settings(Messages.DisplayPosition.ACTIONBAR, "&b[XrWarp] &r",
                0, 1500, 300), Map.of(
                "rtp.success", "&a已随机传送到 {target}（{x}, {z}）",
                "error.key", "&c错误 {detail}"));
        Fakes.FakePlayer player = player();
        Messages.notifyKey(player.proxy(), "rtp.success", "fallback",
                "target", "world", "x", 12, "z", -34);
        assertEquals(1, player.actionBars.size());
        assertEquals("§b[XrWarp] §r§a已随机传送到 world（12, -34）", player.actionBars.get(0));
        assertTrue(player.messages.contains(player.actionBars.get(0)));

        Messages.sendError(player.proxy(), "error.key", "fallback {detail}", "detail", "boom");
        assertEquals("§b[XrWarp] §r§c错误 boom", player.messages.get(player.messages.size() - 1));
        assertEquals(1, player.actionBars.size(), "命令/管理反馈必须走聊天栏，不覆盖动作栏");
    }

    @Test
    void chatPositionSendsPlayerNotifiesToChat() {
        Messages.configure(new Messages.Settings(Messages.DisplayPosition.CHAT, "&6[提示] &r",
                0, 1500, 300), Map.of("hint", "&e你好 &b{player}"));
        Fakes.FakePlayer player = player();
        Messages.notifyKey(player.proxy(), "hint", "fallback", "player", "小明");
        assertTrue(player.actionBars.isEmpty());
        assertTrue(player.titles.isEmpty());
        assertEquals(1, player.messages.size());
        assertEquals("§6[提示] §r§e你好 §b小明", player.messages.get(0));
    }

    @Test
    void titlePositionSendsTitleAndSubtitleWithConfiguredTiming() {
        Messages.configure(new Messages.Settings(Messages.DisplayPosition.TITLE, "&d[标题] &r",
                100, 2000, 400), Map.of("join", "&a欢迎 {player}"));
        Fakes.FakePlayer player = player();
        Messages.notifyOk(player.proxy(), "join", "fallback", "player", "Steve");
        assertTrue(player.actionBars.isEmpty());
        assertEquals(1, player.titles.size());
        assertEquals("§d[标题] §r§a欢迎 Steve|", player.titles.get(0));
        assertEquals("§d[标题] §r§a欢迎 Steve", player.messages.get(0));
    }

    @Test
    void missingTemplateUsesFallbackAndColorsStillApply() {
        Messages.configure(Messages.Settings.defaults(), Map.of());
        assertEquals("§e默认 10 10", Messages.body("missing", "&e默认 {x} {x}",
                "x", 10, "unused", "v"));
        assertEquals("§b[XrWarp] §r§e默认 10 10", Messages.msgKey("missing", "&e默认 {x} {x}",
                "x", 10, "unused", "v"));
        assertEquals("§b[XrWarp] §r§c失败", Messages.errorKey("missing", "&c失败"));
        assertEquals("§b[XrWarp] §r§a成功", Messages.okKey("missing", "&a成功"));
        assertEquals("", Messages.body(null, null));
        // 空模板按缺失处理，回退 fallback，避免配置留空导致提示消失。
        Messages.configure(Messages.Settings.defaults(), Map.of("empty", ""));
        assertEquals("回退", Messages.body("empty", "回退"));
    }

    @Test
    void flattenReadsNestedYamlAndConfiguredPrefixIsRenderedLive() {
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.set("rtp.success", "ok {x}");
        yaml.set("group.nested.text", "nested");
        yaml.set("group.nested.number", 42);
        Map<String, String> flat = Messages.flatten(yaml);
        assertEquals("ok {x}", flat.get("rtp.success"));
        assertEquals("nested", flat.get("group.nested.text"));
        assertFalse(flat.containsKey("group.nested.number"), "非字符串节点不进入文案表");
        assertTrue(Messages.flatten(null).isEmpty());

        Messages.configure(new Messages.Settings(Messages.DisplayPosition.CHAT, "", 0, 1500, 300),
                Map.of("rtp.success", "ok {x}"));
        assertEquals("", Messages.prefix());
        assertEquals("ok 7", Messages.msgKey("rtp.success", "fallback", "x", 7));
    }

    @Test
    void offlinePlayerIsIgnoredByNotifyButSendStillRecords() {
        Messages.configure(Messages.Settings.defaults(), Map.of());
        Fakes.FakePlayer player = player();
        player.online = false;
        Messages.notifyKey(player.proxy(), "any", "hello");
        assertTrue(player.messages.isEmpty());
        assertTrue(player.actionBars.isEmpty());
        Messages.sendMsg(player.proxy(), "any", "hello");
        assertEquals(1, player.messages.size(), "send 直接走 CommandSender，不受在线检查影响");
    }

    private static Fakes.FakePlayer player() {
        Fakes.FakeWorld world = Fakes.world("world");
        return new Fakes.FakePlayer(UUID.randomUUID(), "Tester", world.proxy(), 0, 64, 0, 0f, 0f);
    }
}
