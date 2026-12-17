package com.xrwarp.testutil;

import org.bukkit.Bukkit;
import org.bukkit.Keyed;
import org.bukkit.NamespacedKey;
import org.bukkit.Registry;
import org.bukkit.Server;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.net.URL;
import java.net.URLConnection;
import java.net.URLStreamHandler;
import java.util.Collections;
import java.util.Enumeration;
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
        boolean hasRegistryAccess;
        try {
            Class.forName("io.papermc.paper.registry.RegistryAccess", false,
                    BukkitBootstrap.class.getClassLoader());
            hasRegistryAccess = true;
        } catch (ClassNotFoundException ignored) {
            hasRegistryAccess = false;
        }
        try {
            Field serverField = Bukkit.class.getDeclaredField("server");
            serverField.setAccessible(true);
            if (generatedLoader == null) {
                generatedLoader = new ClassLoader(BukkitBootstrap.class.getClassLoader()) {
                    Class<?> define(String name, byte[] bytes) {
                        return defineClass(name, bytes, 0, bytes.length);
                    }
                };
            }
            if (serverField.get(null) == null) {
                Class<?> registryClass = defineImpl(generatedLoader, REGISTRY_IMPL, Registry.class, true);
                Class<?> serverClass = defineImpl(generatedLoader, SERVER_IMPL, Server.class, false);
                Object server = serverClass.getDeclaredConstructor().newInstance();
                serverField.set(null, server);
                if (registryClass == null) throw new IllegalStateException("registry stub missing");
            }
            if (hasRegistryAccess) {
                installRegistryAccessService();
            } else {
                // 旧 API（1.20.2/1.20.4）的 Registry 直接访问 Bukkit.server，这里强制触发初始化。
                Class.forName(Registry.class.getName(), true, Bukkit.class.getClassLoader());
            }
            installed = true;
        } catch (ReflectiveOperationException | IOException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    /**
     * Paper 1.20.6+ 的 Registry 通过 ServiceLoader 获取 RegistryAccess。
     * 测试环境没有服务端实现，这里生成一个只返回桩 Registry 的提供者，并通过临时
     * TCCL 暴露 META-INF/services 资源；RegistryAccessHolder 初始化后会缓存 Optional，
     * 之后即可恢复原 TCCL。
     */
    private static void installRegistryAccessService() throws ReflectiveOperationException, IOException {
        String implInternal = "com/xrwarp/testutil/generated/RegistryAccessImpl";
        String implName = implInternal.replace('/', '.');
        String serviceName = "META-INF/services/io.papermc.paper.registry.RegistryAccess";
        byte[] serviceBytes = (implName + "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8);
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS);
        cw.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL, implInternal, null,
                "java/lang/Object", new String[]{"io/papermc/paper/registry/RegistryAccess"});
        MethodVisitor ctor = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        ctor.visitCode();
        ctor.visitVarInsn(Opcodes.ALOAD, 0);
        ctor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        ctor.visitInsn(Opcodes.RETURN);
        ctor.visitMaxs(1, 1);
        ctor.visitEnd();
        for (String desc : new String[]{
                "(Ljava/lang/Class;)Lorg/bukkit/Registry;",
                "(Lio/papermc/paper/registry/RegistryKey;)Lorg/bukkit/Registry;"}) {
            MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "getRegistry", desc, null, null);
            mv.visitCode();
            mv.visitVarInsn(Opcodes.ALOAD, 1);
            mv.visitMethodInsn(Opcodes.INVOKESTATIC, "com/xrwarp/testutil/BukkitBootstrap", "registryStub",
                    "(Ljava/lang/Object;)Lorg/bukkit/Registry;", false);
            mv.visitInsn(Opcodes.ARETURN);
            mv.visitMaxs(1, 2);
            mv.visitEnd();
        }
        cw.visitEnd();
        byte[] implBytes = cw.toByteArray();
        ClassLoader serviceLoader = new ClassLoader(generatedLoader) {
            Class<?> define(String name, byte[] bytes) {
                return defineClass(name, bytes, 0, bytes.length);
            }

            @Override
            public URL getResource(String name) {
                if (serviceName.equals(name)) return resourceUrl(name, serviceBytes);
                return super.getResource(name);
            }

            @Override
            public Enumeration<URL> getResources(String name) throws IOException {
                if (serviceName.equals(name)) {
                    return Collections.enumeration(java.util.List.of(resourceUrl(name, serviceBytes)));
                }
                return super.getResources(name);
            }
        };
        Class<?> implClass = (Class<?>) define(serviceLoader, implName, implBytes);
        if (implClass == null) throw new IllegalStateException("registry access stub missing");
        Thread thread = Thread.currentThread();
        ClassLoader previous = thread.getContextClassLoader();
        try {
            thread.setContextClassLoader(serviceLoader);
            Class.forName("org.bukkit.Registry", true, BukkitBootstrap.class.getClassLoader());
        } finally {
            thread.setContextClassLoader(previous);
        }
    }

    private static URL resourceUrl(String name, byte[] bytes) {
        try {
            return new URL(null, "xrwarp-test:///" + name, new URLStreamHandler() {
                @Override
                protected URLConnection openConnection(URL url) {
                    return new URLConnection(url) {
                        @Override
                        public void connect() {
                        }

                        @Override
                        public InputStream getInputStream() {
                            return new ByteArrayInputStream(bytes);
                        }
                    };
                }
            });
        } catch (java.net.MalformedURLException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 为 RegistryAccess 桩返回按类型生成的 Registry 实现。 */
    @SuppressWarnings("rawtypes")
    public static Registry registryStub(Object keyOrClass) {
        Class<?> type = Object.class;
        if (keyOrClass instanceof Class<?> clazz) {
            type = clazz;
        } else if (keyOrClass != null) {
            // 不能在 Registry.<clinit> 期间加载 BlockType（它自身也可能触碰 Registry），
            // 这里先保持 Object.class，真正 get(key) 时再按需生成 BlockType 代理。
            type = Object.class;
        }
        try {
            Class<?> impl = Class.forName(REGISTRY_IMPL.replace('/', '.'), true, generatedLoader);
            return (Registry) impl.getDeclaredConstructor(Class.class).newInstance(type);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 1.20.6+ BlockType 代理：根据材质名回答 isAir/isSolid，避免测试依赖真实服务端注册表。 */
    private static Keyed blockTypeStub(Class<?> type, NamespacedKey key) {
        String name = key.getKey();
        boolean air = name.equals("air") || name.equals("cave_air") || name.equals("void_air");
        Set<String> nonSolid = Set.of("air", "cave_air", "void_air", "water", "lava",
                "short_grass", "tall_grass", "fern", "large_fern", "snow", "fire", "soul_fire",
                "dead_bush", "seagrass", "cobweb");
        return (Keyed) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
                (proxy, method, args) -> switch (method.getName()) {
                    case "isAir" -> air;
                    case "isSolid" -> !nonSolid.contains(name);
                    case "getKey" -> key;
                    case "translationKey" -> "block.minecraft." + name;
                    case "toString" -> "BlockType[" + name + "]";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> defaultReturn(method.getReturnType());
                });
    }

    private static Object defaultReturn(Class<?> type) {
        if (type == boolean.class) return false;
        if (type == byte.class) return (byte) 0;
        if (type == char.class) return (char) 0;
        if (type == short.class) return (short) 0;
        if (type == int.class) return 0;
        if (type == long.class) return 0L;
        if (type == float.class) return 0f;
        if (type == double.class) return 0d;
        return null;
    }

    /** Registry 桩的 get(key) 目标：返回非空的 Keyed 占位实例，兼容各类静态常量初始化。 */
    public static Object stubKeyed(Class<?> type, NamespacedKey key) {
        if (key != null && (type == Object.class || "org.bukkit.block.BlockType".equals(type.getName()))) {
            try {
                Class<?> blockType = Class.forName("org.bukkit.block.BlockType", false,
                        BukkitBootstrap.class.getClassLoader());
                return blockTypeStub(blockType, key);
            } catch (ClassNotFoundException ignored) {
                // 旧 API 没有 BlockType，走普通占位对象
            }
        }
        return stubKeyed(type);
    }

    public static Object stubKeyed(Class<?> type) {
        try {
            if (type.isEnum()) {
                Object[] constants = type.getEnumConstants();
                if (constants != null && constants.length > 0) return constants[0];
            }
            if (!type.isInterface() && !Modifier.isAbstract(type.getModifiers())) {
                return allocateInstance(type);
            }
            return allocateInstance(STUB_TYPES.get(type));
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
            mv.visitVarInsn(Opcodes.ALOAD, 1);
            mv.visitMethodInsn(Opcodes.INVOKESTATIC,
                    "com/xrwarp/testutil/BukkitBootstrap", "stubKeyed",
                    "(Ljava/lang/Class;Lorg/bukkit/NamespacedKey;)Ljava/lang/Object;", false);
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

    /** 通过反射调用测试期占位对象的分配，避免源码直接引用 sun.misc.Unsafe 触发编译告警。 */
    private static Object allocateInstance(Class<?> type) throws ReflectiveOperationException {
        Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
        Field field = unsafeClass.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        Object unsafe = field.get(null);
        Method allocate = unsafeClass.getMethod("allocateInstance", Class.class);
        return allocate.invoke(unsafe, type);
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
