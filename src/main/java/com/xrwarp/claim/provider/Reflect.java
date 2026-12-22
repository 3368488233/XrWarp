package com.xrwarp.claim.provider;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 反射调用小工具：方法/字段查找带缓存。
 * 方法不存在时返回 null；方法存在但执行失败时抛 ReflectException，
 * 由 ClaimRegistry 统一失败关闭，避免把 API 故障误判成“无领地”。
 */
final class Reflect {

    /** 反射已找到方法但调用失败：调用方必须按“无法确认”处理，不能当成“没有结果”。 */
    static final class ReflectException extends RuntimeException {
        private static final long serialVersionUID = 1L;
        ReflectException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private Reflect() {}

    private record MethodKey(Class<?> type, String name, int arity) {}
    private record FieldKey(Class<?> type, String name) {}

    private static final Map<MethodKey, Optional<Method>> METHOD_CACHE = new ConcurrentHashMap<>();
    private static final Map<MethodKey, List<Method>> METHOD_LIST_CACHE = new ConcurrentHashMap<>();
    private static final Map<FieldKey, Optional<Field>> FIELD_CACHE = new ConcurrentHashMap<>();

    private static Optional<Method> lookupMethod(Class<?> cls, String name, int arity) {
        // 无参方法优先精确查找：getMethod 只解析目标方法签名，
        // 不会像 getMethods 那样因同类的其它方法引用缺失的软依赖（如 WorldEdit）而触发 LinkageError。
        if (arity == 0) {
            try {
                return Optional.of(cls.getMethod(name));
            } catch (NoSuchMethodException ignored) {
                // 继续按忽略大小写扫描，兼容历史行为。
            } catch (LinkageError ignored) {
                return Optional.empty();
            }
        }
        try {
            for (Method m : cls.getMethods()) {
                if (m.getName().equalsIgnoreCase(name) && (arity < 0 || m.getParameterCount() == arity)) {
                    return Optional.of(m);
                }
            }
        } catch (LinkageError ignored) {
            // 目标插件的软依赖类不在线：视为该方法不可用，由 provider 按 API 不兼容失败关闭。
        }
        return Optional.empty();
    }

    private static Method method(Class<?> cls, String name, int arity) {
        return METHOD_CACHE.computeIfAbsent(new MethodKey(cls, name, arity), k -> lookupMethod(cls, name, arity))
                .orElse(null);
    }

    /** 指定 arity 的公开方法是否存在；用于把“API 版本不兼容”从“没有领地”中区分出来。 */
    static boolean hasMethod(Class<?> cls, String name, int arity) {
        return cls != null && method(cls, name, arity) != null;
    }

    static Method findMethod(Class<?> cls, String... names) {
        for (String name : names) {
            // invoke(...) 只做无参调用；显式按 arity=0 查找，避免同名重载选中带参版本
            Method m = method(cls, name, 0);
            if (m != null) return m;
        }
        return null;
    }

    static Object invoke(Object target, String... names) {
        if (target == null) return null;
        Method m = findMethod(target.getClass(), names);
        if (m == null) return null;
        try {
            return m.invoke(target);
        } catch (InvocationTargetException e) {
            throw new ReflectException("反射调用失败：" + m.getName(), e.getCause());
        } catch (Throwable t) {
            throw new ReflectException("反射调用失败：" + m.getName(), t);
        }
    }

    static Object invokeStatic(Class<?> cls, String... names) {
        if (cls == null) return null;
        Method m = findMethod(cls, names);
        if (m == null) return null;
        try {
            return m.invoke(null);
        } catch (InvocationTargetException e) {
            throw new ReflectException("反射调用失败：" + m.getName(), e.getCause());
        } catch (Throwable t) {
            throw new ReflectException("反射调用失败：" + m.getName(), t);
        }
    }

    static Object field(Object target, String... names) {
        if (target == null) return null;
        for (String name : names) {
            Field f = FIELD_CACHE.computeIfAbsent(new FieldKey(target.getClass(), name),
                    k -> lookupField(k.type(), k.name())).orElse(null);
            if (f != null) {
                try {
                    return f.get(target);
                } catch (Throwable suppressedError) {
                    com.xrwarp.util.CatchLog.suppressed("Reflect", "可选兼容或清理路径", suppressedError);
                }
            }
        }
        return null;
    }

    private static Optional<Field> lookupField(Class<?> cls, String name) {
        Field found = findField(cls, name);
        if (found == null) return Optional.empty();
        try {
            found.setAccessible(true);
        } catch (Throwable suppressedError) {
            com.xrwarp.util.CatchLog.suppressed("Reflect", "可选兼容或清理路径", suppressedError);
            // 后续 get() 会按访问失败处理，与旧行为一致。
        }
        return Optional.of(found);
    }

    private static Field findField(Class<?> cls, String name) {
        Class<?> cur = cls;
        while (cur != null) {
            try {
                return cur.getDeclaredField(name);
            } catch (NoSuchFieldException e) {
                cur = cur.getSuperclass();
            }
        }
        return null;
    }

    static List<Object> asList(Object iterable) {
        List<Object> out = new ArrayList<>();
        if (iterable == null) return out;
        if (iterable instanceof Iterable<?> it) {
            for (Object o : it) out.add(o);
        } else if (iterable instanceof Object[] arr) {
            for (Object o : arr) out.add(o);
        }
        return out;
    }

    static Object callOneArg(Object target, Object arg, String... names) {
        if (target == null) return null;
        Throwable lastFailure = null;
        for (String name : names) {
            for (Method m : methods(target.getClass(), name, 1)) {
                Class<?> param = m.getParameterTypes()[0];
                if (!accepts(param, arg)) continue;
                try {
                    Object result = m.invoke(target, arg);
                    if (result != null) return result;
                } catch (InvocationTargetException e) {
                    lastFailure = e.getCause() == null ? e : e.getCause();
                } catch (Throwable t) {
                    lastFailure = t;
                }
            }
        }
        if (lastFailure != null) {
            throw new ReflectException("反射调用失败：" + String.join("/", names), lastFailure);
        }
        return null;
    }

    private static List<Method> methods(Class<?> cls, String name, int arity) {
        return METHOD_LIST_CACHE.computeIfAbsent(new MethodKey(cls, name, arity), k -> {
            List<Method> out = new ArrayList<>();
            try {
                for (Method m : cls.getMethods()) {
                    if (m.getName().equalsIgnoreCase(name) && (arity < 0 || m.getParameterCount() == arity)) {
                        out.add(m);
                    }
                }
            } catch (LinkageError ignored) {
                // 软依赖缺失时无法枚举该类全部方法：返回空列表，由调用方走 API 不兼容失败关闭。
                return List.of();
            }
            return List.copyOf(out);
        });
    }

    static Object callThreeArg(Object target, Object a, Object b, Object c, String... names) {
        if (target == null) return null;
        Throwable lastFailure = null;
        for (String name : names) {
            for (Method m : methods(target.getClass(), name, 3)) {
                Class<?>[] types = m.getParameterTypes();
                if (!accepts(types[0], a) || !accepts(types[1], b) || !accepts(types[2], c)) continue;
                try {
                    Object result = m.invoke(target, a, b, c);
                    if (result != null) return result;
                } catch (InvocationTargetException e) {
                    lastFailure = e.getCause() == null ? e : e.getCause();
                } catch (Throwable t) {
                    lastFailure = t;
                }
            }
        }
        if (lastFailure != null) {
            throw new ReflectException("反射调用失败：" + String.join("/", names), lastFailure);
        }
        return null;
    }

    private static boolean accepts(Class<?> type, Object value) {
        if (value == null) return !type.isPrimitive();
        if (!type.isPrimitive()) return type.isInstance(value);
        return (type == boolean.class && value instanceof Boolean)
                || (type == byte.class && value instanceof Byte)
                || (type == short.class && value instanceof Short)
                || (type == int.class && value instanceof Integer)
                || (type == long.class && value instanceof Long)
                || (type == float.class && value instanceof Float)
                || (type == double.class && value instanceof Double)
                || (type == char.class && value instanceof Character);
    }

    static UUID toUuid(Object raw) {
        if (raw == null) return null;
        if (raw instanceof UUID uuid) return uuid;
        String s = String.valueOf(raw);
        try {
            return UUID.fromString(s);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
