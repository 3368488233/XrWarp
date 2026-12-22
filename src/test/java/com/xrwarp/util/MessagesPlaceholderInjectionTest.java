package com.xrwarp.util;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** P1-2：玩家输入占位符不得注入 & / § 颜色码或控制字符，模板自身颜色码仍保留。 */
public final class MessagesPlaceholderInjectionTest {

    @Test
    void playerControlledPlaceholdersCannotInjectColorsOrControlCharacters() {
        String rendered = Messages.body("test.injection", "&a目标：{target}",
                "target", "&c危险\n§c伪造&#ff0000X\tY");
        assertTrue(rendered.contains("目标："), "模板应正常渲染");
        assertFalse(rendered.contains("§c"), "不得保留 § 颜色码");
        assertFalse(rendered.contains("&c"), "不得保留 & 颜色码");
        assertFalse(rendered.contains("&#ff0000"), "不得保留十六进制颜色码");
        assertFalse(rendered.contains("\n") || rendered.contains("\t"), "不得保留换行/制表控制符");
        // 模板首部的 &a 仍应转换为 Bukkit 颜色码（§a）。
        assertTrue(rendered.contains("§a"), "模板自身颜色码必须保留");
    }

    @Test
    void sanitizePlaceholderHandlesNullAndPlainText() {
        assertTrue(Messages.sanitizePlaceholder(null).isEmpty());
        assertTrue(Messages.sanitizePlaceholder("普通世界名").equals("普通世界名"));
        assertFalse(Messages.sanitizePlaceholder("&l&n§k\u0000x").contains("§"));
        assertFalse(Messages.sanitizePlaceholder("&l&n§kx").contains("&l"));
    }
}
