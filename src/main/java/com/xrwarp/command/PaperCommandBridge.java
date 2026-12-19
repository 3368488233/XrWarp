package com.xrwarp.command;

import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.plugin.java.JavaPlugin;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Collection;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * Paper 新版 Brigadier 命令注册桥。
 *
 * <p>Paper 26.4 起，{@code plugin.yml} 里的传统 Bukkit 命令会被序列化成
 * {@code string()} 参数；新版 {@code ClientboundCommandsPacket} 不再接受这种参数，
 * 玩家客户端会完全看不到插件命令（控制台/Rcon 仍能执行）。这里用 Paper 的
 * {@code Commands#register(String, String, Collection, BasicCommand)} 注册无参数节点，
 * 由 {@code BasicCommand} 自己解析原始参数，既兼容 26.4，也不影响旧版 Paper/Spigot。</p>
 *
 * <p>为什么整条桥接都走反射而不是直接 import：工程同时要求 Java 17 字节码与
 * Paper 1.20.6+ 兼容，而 Paper 1.20.5+ 的 API jar 已经编译为 Java 21 类文件，
 * JDK 17 构建机无法直接读取这些类型。反射只在本类真正被加载（服务端主版本 26+）
 * 时执行，旧版本和 JDK 17 构建都不会触碰这些新 API，行为与直接调用完全一致。</p>
 */
public final class PaperCommandBridge {

    private static final String LIFECYCLE_EVENTS = "io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents";
    private static final String LIFECYCLE_EVENT_TYPE =
            "io.papermc.paper.plugin.lifecycle.event.types.LifecycleEventType";
    private static final String LIFECYCLE_EVENT_HANDLER =
            "io.papermc.paper.plugin.lifecycle.event.handler.LifecycleEventHandler";
    private static final String LIFECYCLE_EVENT_MANAGER =
            "io.papermc.paper.plugin.lifecycle.event.LifecycleEventManager";
    private static final String REGISTRAR_EVENT =
            "io.papermc.paper.plugin.lifecycle.event.registrar.RegistrarEvent";
    private static final String COMMANDS = "io.papermc.paper.command.brigadier.Commands";
    private static final String BASIC_COMMAND = "io.papermc.paper.command.brigadier.BasicCommand";
    private static final String COMMAND_SOURCE_STACK =
            "io.papermc.paper.command.brigadier.CommandSourceStack";

    private PaperCommandBridge() {
    }

    /**
     * 注册玩家命令和管理命令。必须在插件启用阶段调用；Paper 会把它并入服务端命令树。
     *
     * @param plugin 主插件，提供 lifecycle manager
     * @param player 玩家命令执行器
     * @param admin  管理命令执行器
     */
    public static void register(JavaPlugin plugin, XrWarpCommand player, AdminCommand admin) {
        register(plugin, player, player, admin, admin);
    }

    /**
     * 稳定的动态 TabCompleter：Paper 26.x 的现代命令桥在 onEnable 阶段就捕获本对象，
     * 启动 IO 未完成（ready=false）或真实命令尚未装配时返回空列表；ready 后每次补全
     * 动态读取真实 {@link TabCompleter}，保证权限过滤、子命令、世界/玩家参数建议与传统
     * PluginCommand 路径完全一致，绝不再捕获永久返回空列表的旧占位器。
     */
    public static TabCompleter dynamicTabCompleter(BooleanSupplier ready,
                                                   Supplier<? extends TabCompleter> delegate) {
        return (sender, command, alias, args) -> {
            if (ready == null || !ready.getAsBoolean() || delegate == null) return List.of();
            TabCompleter target = delegate.get();
            if (target == null) return List.of();
            try {
                List<String> result = target.onTabComplete(sender, command, alias, args);
                return result == null ? List.of() : result;
            } catch (RuntimeException | LinkageError failure) {
                // 命令补全不应因第三方/运行时异常向客户端刷错误；执行路径仍有完整错误反馈。
                return List.of();
            }
        };
    }

    /**
     * 以通用 Bukkit 命令执行器/补全器注册 Paper 26+ 命令。主插件在 onEnable 阶段先注册
     * 延迟转发器（启动 IO 未完成时提示等待，完成后动态转发到真实执行器），从而保证
     * Paper 生命周期命令事件一定在插件启用阶段被捕获。
     */
    public static void register(JavaPlugin plugin, CommandExecutor player, TabCompleter playerTab,
                                CommandExecutor admin, TabCompleter adminTab) {
        try {
            ClassLoader loader = plugin.getClass().getClassLoader();
            Class<?> eventTypeClass = Class.forName(LIFECYCLE_EVENT_TYPE, false, loader);
            Class<?> handlerClass = Class.forName(LIFECYCLE_EVENT_HANDLER, false, loader);
            Class<?> commandsClass = Class.forName(COMMANDS, false, loader);
            Class<?> basicCommandClass = Class.forName(BASIC_COMMAND, false, loader);
            Class<?> sourceStackClass = Class.forName(COMMAND_SOURCE_STACK, false, loader);
            Class<?> registrarEventClass = Class.forName(REGISTRAR_EVENT, false, loader);

            Object commandsEventType = Class.forName(LIFECYCLE_EVENTS, false, loader)
                    .getField("COMMANDS").get(null);
            Method registrarMethod = registrarEventClass.getMethod("registrar");
            Method registerCommand = commandsClass.getMethod("register", String.class,
                    String.class, Collection.class, basicCommandClass);
            Method getSender = sourceStackClass.getMethod("getSender");
            Method getLifecycleManager = JavaPlugin.class.getMethod("getLifecycleManager");

            Object manager = getLifecycleManager.invoke(plugin);
            if (manager == null) throw new IllegalStateException("lifecycle manager 不可用");

            InvocationHandler handler = (proxy, method, args) -> {
                if ("run".equals(method.getName()) && args != null && args.length == 1) {
                    Object commands = registrarMethod.invoke(args[0]);
                    // Paper 26.x 的 registerIntoDispatcher 会自动移除同名 BukkitCommandNode 旧节点，
                    // 再挂载这里注册的现代节点；因此不要先手动删命令，否则注册失败时连旧命令回退都没了。
                    registerCommand.invoke(commands, "xrwarp", "随机传送到安全落点", List.of("xw"),
                            basicCommand(basicCommandClass, sourceStackClass, getSender,
                                    player, playerTab, "xrwarp"));
                    registerCommand.invoke(commands, "xrwarpadmin", "XrWarp 管理命令", List.of(),
                            basicCommand(basicCommandClass, sourceStackClass, getSender,
                                    admin, adminTab, "xrwarpadmin"));
                    return null;
                }
                return objectMethod(proxy, method, args);
            };
            Object eventHandler = Proxy.newProxyInstance(handlerClass.getClassLoader(),
                    new Class<?>[]{handlerClass}, handler);

            Method registerHandler = Class.forName(LIFECYCLE_EVENT_MANAGER, false, loader)
                    .getMethod("registerEventHandler", eventTypeClass, handlerClass);
            registerHandler.invoke(manager, commandsEventType, eventHandler);
        } catch (ReflectiveOperationException | RuntimeException e) {
            throw new IllegalStateException("Paper Brigadier 命令注册失败：" + e.getMessage(), e);
        }
    }

    private static Object basicCommand(Class<?> basicCommandClass, Class<?> sourceStackClass,
                                       Method getSender, CommandExecutor executor,
                                       TabCompleter completer, String commandName) {
        InvocationHandler handler = (proxy, method, args) -> switch (method.getName()) {
            case "execute" -> {
                CommandSender sender = sender(sourceStackClass, getSender, args);
                String[] commandArgs = args != null && args.length > 1 && args[1] instanceof String[] a
                        ? a : new String[0];
                executor.onCommand(sender, null, commandName, commandArgs);
                yield null;
            }
            case "suggest" -> {
                CommandSender sender = sender(sourceStackClass, getSender, args);
                String[] commandArgs = args != null && args.length > 1 && args[1] instanceof String[] a
                        ? a : new String[0];
                Object result = completer.onTabComplete(sender, null, commandName, commandArgs);
                // BasicCommand#suggest 返回 Collection<String>，null 会被 Brigadier/Paper 当异常数据。
                yield result instanceof java.util.Collection<?> ? result : List.of();
            }
            // BasicCommand 默认 canUse 返回 true、permission 返回 null。动态代理不会执行接口
            // 默认方法，必须显式补上；否则 Paper 异步命令构建器调用 canUse 时拆箱 null 直接 NPE，
            // 客户端仍然看不到任何插件命令。
            case "canUse" -> true;
            case "permission" -> null;
            default -> objectMethod(proxy, method, args);
        };
        return Proxy.newProxyInstance(basicCommandClass.getClassLoader(),
                new Class<?>[]{basicCommandClass}, handler);
    }

    private static CommandSender sender(Class<?> sourceStackClass, Method getSender, Object[] args) {
        if (args == null || args.length == 0 || args[0] == null) {
            throw new IllegalStateException("命令来源为空");
        }
        try {
            if (!sourceStackClass.isInstance(args[0])) {
                throw new IllegalStateException("命令来源类型不匹配：" + args[0].getClass().getName());
            }
            Object sender = getSender.invoke(args[0]);
            if (sender instanceof CommandSender commandSender) return commandSender;
            throw new IllegalStateException("命令来源不是 CommandSender");
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("读取命令发送者失败", e);
        }
    }

    private static Object objectMethod(Object proxy, Method method, Object[] args) {
        return switch (method.getName()) {
            case "toString" -> "XrWarpBasicCommand@" + Integer.toHexString(System.identityHashCode(proxy));
            case "hashCode" -> System.identityHashCode(proxy);
            case "equals" -> proxy == (args == null || args.length == 0 ? null : args[0]);
            default -> defaultValue(method.getReturnType());
        };
    }

    /** 代理方法可能被接口默认方法/框架拆箱调用，基元返回类型不能返回 null。 */
    private static Object defaultValue(Class<?> type) {
        if (!type.isPrimitive()) return null;
        if (type == boolean.class) return false;
        if (type == char.class) return '\0';
        if (type == byte.class) return (byte) 0;
        if (type == short.class) return (short) 0;
        if (type == int.class) return 0;
        if (type == long.class) return 0L;
        if (type == float.class) return 0f;
        if (type == double.class) return 0d;
        if (type == void.class) return null;
        return null;
    }
}
