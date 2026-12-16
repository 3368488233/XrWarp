import com.xrwarp.config.XrConfig;
import com.xrwarp.integration.IntegrationPolicy;
import com.xrwarp.integration.TeleportCommands;
import com.xrwarp.integration.TeleportSource;

/**
 * CMI / MV 传送归因的纯 Java 测试：不加载服务端，只验证调用栈分类和命令映射。
 *
 * <p>这两个函数是“要不要接管动画”的唯一判据，出错的表现是：要么动画不出来，
 * 要么本插件自己的落地传送被再次拦截。因此覆盖到自拦截、无关帧、命名空间命令等边界。</p>
 */
public final class IntegrationTest {

    private static int passed;
    private static int failed;

    public static void main(String[] args) {
        // 调用栈分类
        check("CMI 帧识别为 CMI",
                TeleportSource.classify(stack("com.Zrips.CMI.Modules.Teleportation.CMIPlayerTeleport.teleport")) == TeleportSource.CMI);
        check("CMI 子包识别为 CMI",
                TeleportSource.classify(stack("com.Zrips.CMI.events.CMIPlayerTeleportEvent.callEvent")) == TeleportSource.CMI);
        check("Multiverse 帧识别为 MV",
                TeleportSource.classify(stack("com.onarandombox.MultiverseCore.api.MVTeleport.teleport")) == TeleportSource.MULTIVERSE);
        check("Multiverse-Portals 帧识别为 MV",
                TeleportSource.classify(stack("com.onarandombox.MultiversePortals.PortalPlayerSession.teleport")) == TeleportSource.MULTIVERSE);
        check("其他插件帧识别为 OTHER",
                TeleportSource.classify(stack("com.example.homes.HomeManager.goHome")) == TeleportSource.OTHER);
        check("纯服务端帧识别为 NONE",
                TeleportSource.classify(stack("net.minecraft.server.level.ServerPlayer.teleportTo",
                        "org.bukkit.craftbukkit.entity.CraftPlayer.teleport")) == TeleportSource.NONE);
        check("空栈识别为 NONE", TeleportSource.classify(new StackTraceElement[0]) == TeleportSource.NONE);
        check("null 栈识别为 NONE", TeleportSource.classify(null) == TeleportSource.NONE);
        check("当前线程栈可判定（测试类按其他插件处理）",
                TeleportSource.classifyCurrentThread() == TeleportSource.OTHER);

        // 自拦截：本插件动画/落地传送必须跳过
        check("RTP 动画内部传送识别为 SELF",
                TeleportSource.classify(stack("com.xrwarp.animation.RtpAnimationService.moveAt",
                        "org.bukkit.craftbukkit.entity.CraftPlayer.teleport")) == TeleportSource.SELF);
        check("本插件落地传送识别为 SELF",
                TeleportSource.classify(stack("com.xrwarp.integration.TeleportAnimationService.direct",
                        "org.bukkit.craftbukkit.entity.CraftPlayer.teleportAsync")) == TeleportSource.SELF);
        check("自身帧优先于 CMI 帧",
                TeleportSource.classify(stack("com.xrwarp.module.TeleportService.teleport",
                        "com.Zrips.CMI.Modules.Teleportation.CMIPlayerTeleport.teleport")) == TeleportSource.SELF);
        check("监听器自身帧不算 SELF",
                TeleportSource.classify(stack("com.xrwarp.integration.TeleportAnimationService.onTeleport",
                        "com.Zrips.CMI.Modules.Teleportation.CMIPlayerTeleport.teleport")) == TeleportSource.CMI);
        check("只有监听器帧时不算 SELF",
                TeleportSource.classify(stack("com.xrwarp.integration.TeleportAnimationService.onTeleport",
                        "org.bukkit.plugin.RegisteredListener.callEvent")) == TeleportSource.NONE);

        // 命令映射
        check("/cmi tp 是 CMI 命令", TeleportCommands.of("/cmi tp A B") == TeleportSource.CMI);
        check("/home 是 CMI 命令", TeleportCommands.of("/home") == TeleportSource.CMI);
        check("/warp spawn 是 CMI 命令", TeleportCommands.of("/warp spawn") == TeleportSource.CMI);
        check("/back 是 CMI 命令", TeleportCommands.of("/back") == TeleportSource.CMI);
        check("/tp 被当作 CMI 命令（CMI 会接管 /tp）", TeleportCommands.of("/tp A B") == TeleportSource.CMI);
        check("/tpahere 是 CMI 命令", TeleportCommands.of("/tpahere A") == TeleportSource.CMI);
        check("带命名空间 /cmi:home", TeleportCommands.of("/cmi:home") == TeleportSource.CMI);
        check("大小写不敏感 /HOME", TeleportCommands.of("/HOME") == TeleportSource.CMI);
        check("/mv tp 是 MV 命令", TeleportCommands.of("/mv tp world") == TeleportSource.MULTIVERSE);
        check("/mvtp 是 MV 命令", TeleportCommands.of("/mvtp world") == TeleportSource.MULTIVERSE);
        check("/mvp 是 MV 命令", TeleportCommands.of("/mvp") == TeleportSource.MULTIVERSE);
        check("MV 优先于 CMI 的歧义命令表", TeleportCommands.of("/multiverse") == TeleportSource.MULTIVERSE);
        check("未知命令返回 NONE", TeleportCommands.of("/gamemode creative") == TeleportSource.NONE);
        check("空消息返回 NONE", TeleportCommands.of("") == TeleportSource.NONE);
        check("null 返回 NONE", TeleportCommands.of(null) == TeleportSource.NONE);
        check("不带斜杠不算命令", TeleportCommands.of("cmi home") == TeleportSource.NONE);
        check("只有斜杠返回 NONE", TeleportCommands.of("/") == TeleportSource.NONE);
        check("多余空白仍可解析", TeleportCommands.of("   /home  ") == TeleportSource.CMI);

        // 开关组合：四个开关互不影响
        XrConfig.IntegrationSettings off = settings(false, true, true, false, true, true, false);
        check("全关时 CMI 命令不接管", !IntegrationPolicy.allowed(off, TeleportSource.CMI, true));
        check("全关时 MV 传送门不接管", !IntegrationPolicy.allowed(off, TeleportSource.MULTIVERSE, false));
        check("全关时其他插件不接管", !IntegrationPolicy.allowed(off, TeleportSource.OTHER, false));

        XrConfig.IntegrationSettings cmiCmdOnly = settings(true, true, false, false, true, true, false);
        check("CMI 只开命令：命令接管", IntegrationPolicy.allowed(cmiCmdOnly, TeleportSource.CMI, true));
        check("CMI 只开命令：传送门不接管", !IntegrationPolicy.allowed(cmiCmdOnly, TeleportSource.CMI, false));
        check("CMI 只开命令：MV 不受影响", !IntegrationPolicy.allowed(cmiCmdOnly, TeleportSource.MULTIVERSE, true));

        XrConfig.IntegrationSettings cmiPortalOnly = settings(true, false, true, false, true, true, false);
        check("CMI 只开传送门：传送门接管", IntegrationPolicy.allowed(cmiPortalOnly, TeleportSource.CMI, false));
        check("CMI 只开传送门：命令不接管", !IntegrationPolicy.allowed(cmiPortalOnly, TeleportSource.CMI, true));

        XrConfig.IntegrationSettings mv = settings(false, true, true, true, false, true, false);
        check("MV 关命令开传送门：命令不接管", !IntegrationPolicy.allowed(mv, TeleportSource.MULTIVERSE, true));
        check("MV 关命令开传送门：传送门接管", IntegrationPolicy.allowed(mv, TeleportSource.MULTIVERSE, false));

        XrConfig.IntegrationSettings other = settings(false, true, true, false, true, true, true);
        check("只开其他插件：OTHER 接管", IntegrationPolicy.allowed(other, TeleportSource.OTHER, false));
        check("只开其他插件：CMI 不接管", !IntegrationPolicy.allowed(other, TeleportSource.CMI, true));
        check("SELF 永远不接管", !IntegrationPolicy.allowed(other, TeleportSource.SELF, true));
        check("NONE 永远不接管", !IntegrationPolicy.allowed(other, TeleportSource.NONE, false));
        check("null 配置不接管", !IntegrationPolicy.allowed(null, TeleportSource.CMI, true));
        check("null 来源不接管", !IntegrationPolicy.allowed(other, null, true));

        System.out.println("通过 " + passed + " 项，失败 " + failed + " 项");
        if (failed > 0) System.exit(1);
    }

    /** 每个参数写成“完整类名.方法名”，按最后一个点拆开，避免把方法名并进类名。 */
    private static XrConfig.IntegrationSettings settings(boolean cmi, boolean cmiCmd, boolean cmiPortal,
                                                         boolean mv, boolean mvCmd, boolean mvPortal,
                                                         boolean other) {
        return new XrConfig.IntegrationSettings(cmi, cmiCmd, cmiPortal, mv, mvCmd, mvPortal, other,
                24, 0, 3, true, true, 3000);
    }

    private static StackTraceElement[] stack(String... frames) {
        StackTraceElement[] stack = new StackTraceElement[frames.length];
        for (int i = 0; i < frames.length; i++) {
            String frame = frames[i];
            int dot = frame.lastIndexOf('.');
            String type = dot > 0 ? frame.substring(0, dot) : frame;
            String method = dot > 0 ? frame.substring(dot + 1) : "run";
            stack[i] = new StackTraceElement(type, method, "Test.java", 1);
        }
        return stack;
    }

    private static void check(String name, boolean ok) {
        if (ok) {
            passed++;
            System.out.println("[通过] " + name);
        } else {
            failed++;
            System.out.println("[失败] " + name);
        }
    }
}