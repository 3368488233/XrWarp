package com.xrwarp.testsupport;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * 测试专用分配工具：通过反射调用运行时自带的 Unsafe 分配未构造对象。
 * 不在编译期引用 sun.misc.Unsafe，保证 JDK 17/21 的 -Xlint:all -Werror 干净通过。
 */
public final class UnsafeAllocator {
    private static final Object UNSAFE;
    private static final Method ALLOCATE_INSTANCE;
    private static final Method OBJECT_FIELD_OFFSET;
    private static final Method PUT_OBJECT;

    static {
        try {
            Class<?> type = Class.forName("sun.misc.Unsafe");
            Field field = type.getDeclaredField("theUnsafe");
            field.setAccessible(true);
            UNSAFE = field.get(null);
            ALLOCATE_INSTANCE = type.getMethod("allocateInstance", Class.class);
            OBJECT_FIELD_OFFSET = type.getMethod("objectFieldOffset", Field.class);
            PUT_OBJECT = type.getMethod("putObject", Object.class, long.class, Object.class);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private UnsafeAllocator() {
    }

    @SuppressWarnings("unchecked")
    public static <T> T allocate(Class<T> type) {
        try {
            return (T) ALLOCATE_INSTANCE.invoke(UNSAFE, type);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("无法分配测试实例：" + type.getName(), e);
        }
    }

    public static void putObject(Object target, Field field, Object value) {
        try {
            long offset = (Long) OBJECT_FIELD_OFFSET.invoke(UNSAFE, field);
            PUT_OBJECT.invoke(UNSAFE, target, offset, value);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("无法写入测试字段：" + field.getName(), e);
        }
    }
}
