package com.xrwarp.claim.provider;

/**
 * 反射层 fail-closed 测试：方法缺失返回 null，方法存在但执行失败必须抛异常，
 * 不能把“查询失败”伪装成“没有领地”。
 */
public final class ReflectStrictTest {

    private static int passed;
    private static int failed;

    public static void main(String[] args) {
        Target target = new Target();
        check("正常无参方法返回结果", "ok".equals(Reflect.invoke(target, "echo")));
        check("缺失方法返回 null", Reflect.invoke(target, "missing") == null);
        check("无参方法执行失败抛异常", throwsReflect(() -> Reflect.invoke(target, "boom")));
        check("单参方法执行失败抛异常", throwsReflect(() -> Reflect.callOneArg(target, "bad", "take")));
        check("三参方法执行失败抛异常", throwsReflect(() -> Reflect.callThreeArg(target, "bad", "y", "z", "take3")));
        check("单参正常方法返回结果", "x".equals(Reflect.callOneArg(target, "x", "take")));
        check("三参正常方法返回结果", "xyz".equals(Reflect.callThreeArg(target, "x", "y", "z", "take3")));
        check("无匹配参数类型不调用也不抛", Reflect.callOneArg(target, 1, "take") == null);
        check("方法存在性检查命中", Reflect.hasMethod(Target.class, "echo", 0));
        check("方法存在性检查缺失", !Reflect.hasMethod(Target.class, "missing", 0));

        System.out.println("通过 " + passed + " 项，失败 " + failed + " 项");
        if (failed > 0) System.exit(1);
    }

    private static boolean throwsReflect(Runnable action) {
        try {
            action.run();
            return false;
        } catch (Reflect.ReflectException expected) {
            return true;
        } catch (Throwable other) {
            return false;
        }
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

    public static final class Target {
        public String echo() {
            return "ok";
        }

        public String boom() {
            throw new IllegalStateException("boom");
        }

        public String take(String value) {
            if ("x".equals(value)) return "x";
            throw new IllegalStateException("take");
        }

        public String take3(String a, String b, String c) {
            if ("x".equals(a) && "y".equals(b) && "z".equals(c)) return a + b + c;
            throw new IllegalStateException("take3");
        }
    }
}
