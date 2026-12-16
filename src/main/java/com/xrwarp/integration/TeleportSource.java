package com.xrwarp.integration;

import java.util.Iterator;

/**
 * 传送来源判定：只根据调用栈里的类名，不依赖 CMI/MV 的 API。
 *
 * <p>Bukkit 的 {@code PlayerTeleportEvent} 不会告诉你是哪个插件发起的，但事件是在
 * 调用方线程里同步派发的，所以栈里一定留着对方的方法帧。CMI 的类都在
 * {@code com.Zrips.CMI} 下，Multiverse 在 {@code com.onarandombox.Multiverse} 下，
 * 据此可以精确归属，命令传送和传送门一视同仁。</p>
 *
 * <p>自己的传送必须识别出来并跳过，否则“动画结束后的落地传送”会再次触发拦截，
 * 形成无限套娃。</p>
 */
public enum TeleportSource {

    /** CMI 发起的传送。 */
    CMI,
    /** Multiverse-Core / Multiverse-Portals 发起的传送。 */
    MULTIVERSE,
    /** 其他插件发起的传送。 */
    OTHER,
    /** 本插件自己的传送，必须跳过。 */
    SELF,
    /** 服务端原版行为，没有插件参与。 */
    NONE;

    private static final String CMI_PACKAGE = "com.Zrips.CMI";
    private static final String MULTIVERSE_PACKAGE = "com.onarandombox.Multiverse";
    private static final String SELF_PACKAGE = "com.xrwarp.";
    /** 栈扫描工具自己的帧，必须跳过，否则任何调用都会被判成 SELF。 */
    private static final String SOURCE_CLASS = TeleportSource.class.getName();
    /** 监听器自己的帧一定在栈顶，不能把它当成“本插件在传送”。 */
    private static final String LISTENER_CLASS = TeleportAnimationService.class.getName();
    /** 只有事件处理入口需要跳过；同类里的 direct() 等方法是真的在发起传送，必须算 SELF。 */
    private static final String LISTENER_ENTRY = "onTeleport";
    /** 只走前 128 帧：CMI/MV 的调用帧一定在事件派发链里，更深的是无关库代码。 */
    private static final int MAX_STACK_FRAMES = 128;
    /** StackWalker 不可变、线程安全，复用实例避免每次传送重复创建。 */
    private static final StackWalker STACK_WALKER = StackWalker.getInstance();
    /** 服务端/事件总线/标准库的帧不参与“其他插件”判定。 */
    private static final String[] IGNORED_PREFIXES = {
            "org.bukkit.", "io.papermc.", "net.minecraft.", "org.spigotmc.",
            "com.destroystokyo.", "co.aikar.", "java.", "jdk.", "sun.",
            "com.google.", "org.apache.", "org.slf4j.", "com.mojang."
    };

    /**
     * 从当前线程的调用栈判定来源。使用 {@link StackWalker} 按需遍历，
     * 找到第一帧有效来源就停止，不生成完整栈数组。
     */
    public static TeleportSource classifyCurrentThread() {
        return STACK_WALKER.walk(frames -> {
            boolean other = false;
            Iterator<StackWalker.StackFrame> iterator = frames.iterator();
            for (int depth = 0; depth < MAX_STACK_FRAMES && iterator.hasNext(); depth++) {
                StackWalker.StackFrame frame = iterator.next();
                String name = frame.getClassName();
                if (name == null || SOURCE_CLASS.equals(name)) continue;
                if (name.startsWith(SELF_PACKAGE)) {
                    if (LISTENER_CLASS.equals(name) && LISTENER_ENTRY.equals(frame.getMethodName())) continue;
                    return SELF;
                }
                if (name.startsWith(CMI_PACKAGE)) return CMI;
                if (name.startsWith(MULTIVERSE_PACKAGE)) return MULTIVERSE;
                if (isIgnored(name)) continue;
                other = true;
            }
            return other ? OTHER : NONE;
        });
    }

    /**
     * 从给定的栈帧判定来源，供单元测试和已经拿到栈的调用方使用。
     * CMI/MV 优先于“其他插件”，本插件优先于一切：插件内部调用链里可能夹着别的库，
     * 先认出自己才不会自我拦截。
     */
    public static TeleportSource classify(StackTraceElement[] stack) {
        if (stack == null || stack.length == 0) return NONE;
        boolean other = false;
        for (StackTraceElement frame : stack) {
            if (frame == null) continue;
            String name = frame.getClassName();
            if (name == null || SOURCE_CLASS.equals(name)) continue;
            if (name.startsWith(SELF_PACKAGE)) {
                if (LISTENER_CLASS.equals(name) && LISTENER_ENTRY.equals(frame.getMethodName())) continue;
                return SELF;
            }
            if (name.startsWith(CMI_PACKAGE)) return CMI;
            if (name.startsWith(MULTIVERSE_PACKAGE)) return MULTIVERSE;
            if (isIgnored(name)) continue;
            other = true;
        }
        return other ? OTHER : NONE;
    }

    private static boolean isIgnored(String className) {
        for (String prefix : IGNORED_PREFIXES) {
            if (className.startsWith(prefix)) return true;
        }
        return false;
    }
}