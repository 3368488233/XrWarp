package com.xrwarp;

/**
 * XrWarp 尚未完成异步启动时的明确 fail-closed 异常。
 *
 * <p>公共 getter 在 {@link XrWarpPlugin#isReady()} 为 false 时抛出本异常，而不是返回空壳配置或 null。
 * 第三方插件应先检查 {@code isReady()}，或通过 {@code whenReady()} 获取启动完成后的实例。
 * 本类继承 {@link IllegalStateException}，兼容传统“未初始化”检测方式。</p>
 */
public final class PluginNotReadyException extends IllegalStateException {

    private static final long serialVersionUID = 1L;

    private final String pluginName;
    private final String operation;
    private final String state;

    public PluginNotReadyException(String pluginName, String operation, String state) {
        super((pluginName == null ? "XrWarp" : pluginName) + " 尚未就绪（state="
                + (state == null ? "NEW" : state) + "），无法调用 " + operation
                + "()；请先检查 isReady() 或等待 whenReady()");
        this.pluginName = pluginName == null ? "XrWarp" : pluginName;
        this.operation = operation == null ? "unknown" : operation;
        this.state = state == null ? "NEW" : state;
    }

    public String pluginName() {
        return pluginName;
    }

    public String operation() {
        return operation;
    }

    public String state() {
        return state;
    }
}
