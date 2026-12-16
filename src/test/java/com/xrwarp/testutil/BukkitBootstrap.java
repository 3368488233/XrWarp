package com.xrwarp.testutil;

import org.bukkit.Bukkit;
import org.bukkit.Keyed;
import org.bukkit.Registry;
import org.bukkit.Server;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 无服务端单测的 Bukkit 引导桩。
 *
 * <p>为什么需要它：JDK 17 构建 profile 使用 Java 17 类文件的 Paper 1.20.2/1.20.4 API，
 * 其 {@code Registry} 静态初始化会调用 {@code Bukkit.getRegistry(...)}，而单测没有
 * 服务端实例。首次动态代理 World/Player/Server 接口会触发 Registry 及若干
 * Structure/GameEvent 类初始化，这些类会向 Registry 取枚举对象；没有桩就会在
 * {@code Bukkit.server == null} 上抛 NPE，并把 Registry 永久标记为初始化失败。</p>
 *
 * <p>这里用 ASM 生成最小 Server/Registry 实现：getRegistry(Class) 返回绑定该类型的
 * Registry 桩，get(key) 返回目标类型的占位实例（枚举取首项，抽象/接口用生成子类）。
 * 测试随后可照常安装并恢复自己的假 Server。桩只在 test classpath，不进入插件 jar。</p>
 */
public final class BukkitBootstrap {

    private static final String GENERATED_PREFIX = "com/xrwarp/testutil/generated/";
    private static final String SERVER_IMPL = GENERATED_PREFIX + "BootstrapServer";
    private static final String REGISTRY_IMPL = GENERATED_PREFIX + "BootstrapRegistry";
    private static final AtomicInteger STUB_IDS = new AtomicInteger();
    private static final ClassValue<Class<?>> STUB_TYPES = new ClassValue<>() {
        @Override
        protected Class<?> computeValue(Class<?> type) {
            return generateStub(type);
        }
    };
    private static volatile boolean installed;
    private static volatile ClassLoader generatedLoader;

    private BukkitBootstrap() {
    }

    /** 幂等安装：已有服务端时不覆盖；否则安装引导 Server 并强制初始化 Registry。 */
    public static synchronized void install() {
        if (installed) return;
        // Paper 1.20.6+ 的 Registry 走 RegistryAccess 服务提供者，不访问 Bukkit.server；
        // 只有 Java 17 类文件的旧 API（1.20.2/1.20.4）才需要引导桩。
        try {
            Class.forName("io.papermc.paper.registry.RegistryAccess", false,
                    BukkitBootstrap.class.getClassLoader());
            installed = true;
            return;
        } catch (ClassNotFoundException ignored) {
            // 继续安装旧 API 引导桩
        }
        try {
            Field serverField = Bukkit.class.getDeclaredField("server");
            serverField.setAccessible(true);
            if (serverField.get(null) == null) {
                generatedLoader = new ClassLoader(BukkitBootstrap.class.getClassLoader()) {
                    Class<?> define(String name, byte[] bytes) {
                        return defineClass(name, bytes, 0, bytes.length);
                    }
                };
                Class<?> registryClass = defineImpl(generatedLoader, REGISTRY_IMPL, Registry.class, true);
                Class<?> serverClass = defineImpl(generatedLoader, SERVER_IMPL, Server.class, false);
                Object server = serverClass.getDeclaredConstructor().newInstance();
                serverField.set(null, server);
                // 仅存类型引用，避免被 Unused 警告；Registry 实现构造时使用该 Class。
                if (registryClass == null) throw new IllegalStateException("registry stub missing");
            }
            // 触发 Registry 初始化；此后 World/Player/Server 动态代理可安全生成。
            Class.forName(Registry.class.getName(), true, Bukkit.class.getClassLoader());
            installed = true;
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    /** Registry 桩的 get(key) 目标：返回非空的 Keyed 占位实例，兼容各类静态常量初始化。 */
    public static Object stubKeyed(Class<?> type) {
        try {
            if (type.isEnum()) {
                Object[] constants = type.getEnumConstants();
                if (constants != null && constants.length > 0) return constants[0];
            }
            if (!type.isInterface() && !Modifier.isAbstract(type.getModifiers())) {
                return unsafe().allocateInstance(type);
            }
            return unsafe().allocateInstance(STUB_TYPES.get(type));
        } catch (Throwable t) {
            throw new IllegalStateException("无法生成 Registry 占位对象：" + type.getName(), t);
        }
    }

    private static Class<?> defineImpl(ClassLoader loader, String internalName, Class<?> iface,
                                       boolean registryCtor) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL, internalName, null,
                "java/lang/Object", new String[]{Type.getInternalName(iface)});
        if (registryCtor) {
            cw.visitField(Opcodes.ACC_PRIVATE | Opcodes.ACC_FINAL, "type", "Ljava/lang/Class;", null, null)
                    .visitEnd();
            MethodVisitor ctor = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>",
                    "(Ljava/lang/Class;)V", null, null);
            ctor.visitCode();
            ctor.visitVarInsn(Opcodes.ALOAD, 0);
            ctor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
            ctor.visitVarInsn(Opcodes.ALOAD, 0);
            ctor.visitVarInsn(Opcodes.ALOAD, 1);
            ctor.visitFieldInsn(Opcodes.PUTFIELD, internalName, "type", "Ljava/lang/Class;");
            ctor.visitInsn(Opcodes.RETURN);
            ctor.visitMaxs(2, 2);
            ctor.visitEnd();
        } else {
            MethodVisitor ctor = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
            ctor.visitCode();
            ctor.visitVarInsn(Opcodes.ALOAD, 0);
            ctor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
            ctor.visitInsn(Opcodes.RETURN);
            ctor.visitMaxs(1, 1);
            ctor.visitEnd();
        }

        Set<String> emitted = new HashSet<>();
        for (Method method : allAbstractMethods(iface)) {
            String key = method.getName() + Type.getMethodDescriptor(method);
            if (!emitted.add(key)) continue;
            emitMethod(cw, internalName, method, registryCtor);
        }
        cw.visitEnd();
        return define(loader, internalName.replace('/', '.'), cw.toByteArray());
    }

    private static void emitMethod(ClassWriter cw, String internalName, Method method,
                                   boolean registryImpl) {
        String desc = Type.getMethodDescriptor(method);
        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, method.getName(), desc, null, null);
        mv.visitCode();
        if (registryImpl && "get".equals(method.getName()) && method.getParameterCount() == 1
                && method.getParameterTypes()[0].getName().equals("org.bukkit.NamespacedKey")
                && method.getReturnType() == Keyed.class) {
            mv.visitVarInsn(Opcodes.ALOAD, 0);
            mv.visitFieldInsn(Opcodes.GETFIELD, internalName, "type", "Ljava/lang/Class;");
            mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "com/xrwarp/testutil/BukkitBootstrap", "stubKeyed",
                    "(Ljava/lang/Class;)Ljava/lang/Object;", false);
            mv.visitTypeInsn(Opcodes.CHECKCAST, "org/bukkit/Keyed");
            mv.visitInsn(Opcodes.ARETURN);
        } else if (!registryImpl && "getRegistry".equals(method.getName())
                && method.getReturnType() == Registry.class) {
            mv.visitTypeInsn(Opcodes.NEW, REGISTRY_IMPL);
            mv.visitInsn(Opcodes.DUP);
            mv.visitVarInsn(Opcodes.ALOAD, 1);
            mv.visitMethodInsn(Opcodes.INVOKESPECIAL, REGISTRY_IMPL, "<init>",
                    "(Ljava/lang/Class;)V", false);
            mv.visitInsn(Opcodes.ARETURN);
        } else {
            emitDefaultReturn(mv, method.getReturnType());
        }
        mv.visitMaxs(0, 0);
        mv.visitEnd();
    }

    private static Set<Method> allAbstractMethods(Class<?> type) {
        Set<Method> result = new HashSet<>();
        collectAbstract(type, result);
        return result;
    }

    private static void collectAbstract(Class<?> type, Set<Method> out) {
        if (type == null || type == Object.class) return;
        for (Method m : type.getDeclaredMethods()) {
            if (Modifier.isAbstract(m.getModifiers()) && !m.isSynthetic()) out.add(m);
        }
        collectAbstract(type.getSuperclass(), out);
        for (Class<?> itf : type.getInterfaces()) collectAbstract(itf, out);
    }

    private static Class<?> generateStub(Class<?> type) {
        ClassLoader loader = generatedLoader != null ? generatedLoader : BukkitBootstrap.class.getClassLoader();
        String name = GENERATED_PREFIX + "Stub" + STUB_IDS.incrementAndGet();
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS);
        if (type.isInterface()) {
            cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL, name, null,
                    "java/lang/Object", new String[]{Type.getInternalName(type)});
            MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
            mv.visitCode();
            mv.visitVarInsn(Opcodes.ALOAD, 0);
            mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
            mv.visitInsn(Opcodes.RETURN);
            mv.visitMaxs(1, 1);
            mv.visitEnd();
        } else {
            cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, name, null,
                    Type.getInternalName(type), null);
        }
        Set<String> emitted = new HashSet<>();
        for (Method method : allAbstractMethods(type)) {
            if (!Modifier.isPublic(method.getModifiers()) && !Modifier.isProtected(method.getModifiers())) {
                continue;
            }
            String key = method.getName() + Type.getMethodDescriptor(method);
            if (!emitted.add(key)) continue;
            MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, method.getName(),
                    Type.getMethodDescriptor(method), null, null);
            mv.visitCode();
            emitDefaultReturn(mv, method.getReturnType());
            mv.visitMaxs(0, 0);
            mv.visitEnd();
        }
        cw.visitEnd();
        return define(loader, name.replace('/', '.'), cw.toByteArray());
    }

    private static Class<?> define(ClassLoader loader, String name, byte[] bytes) {
        try {
            Method define = loader.getClass().getDeclaredMethod("define", String.class, byte[].class);
            define.setAccessible(true);
            return (Class<?>) define.invoke(loader, name, bytes);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    private static sun.misc.Unsafe unsafe() {
        try {
            Field field = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
            field.setAccessible(true);
            return (sun.misc.Unsafe) field.get(null);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void emitDefaultReturn(MethodVisitor mv, Class<?> type) {
        if (type == void.class) {
            mv.visitInsn(Opcodes.RETURN);
        } else if (type == boolean.class || type == byte.class || type == char.class
                || type == short.class || type == int.class) {
            mv.visitInsn(Opcodes.ICONST_0);
            mv.visitInsn(Opcodes.IRETURN);
        } else if (type == long.class) {
            mv.visitInsn(Opcodes.LCONST_0);
            mv.visitInsn(Opcodes.LRETURN);
        } else if (type == float.class) {
            mv.visitInsn(Opcodes.FCONST_0);
            mv.visitInsn(Opcodes.FRETURN);
        } else if (type == double.class) {
            mv.visitInsn(Opcodes.DCONST_0);
            mv.visitInsn(Opcodes.DRETURN);
        } else {
            mv.visitInsn(Opcodes.ACONST_NULL);
            mv.visitInsn(Opcodes.ARETURN);
        }
    }
}
