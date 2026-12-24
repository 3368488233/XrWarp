package com.xrwarp.economy;

/**
 * 经济提供者可选的交易核验 SPI（默认关闭，必须在 config.yml 显式启用）。
 *
 * <p>实现类由 Vault Economy 提供者对象同时实现；返回值只接受：
 * {@link Boolean}、{@link WithdrawalVerification}，
 * 或严格等于 CHARGED / NOT_CHARGED / UNKNOWN（大小写无关）的字符串。
 * Boolean 必须在配置中显式声明 {@code economy.withdrawal-query.boolean-means: charged}
 * 才会被解释（true=CHARGED、false=NOT_CHARGED）；未声明或为 unknown 时 Boolean 一律按
 * UNKNOWN 处理。其他类型或未知文本一律视为 UNKNOWN，由调用方保留未决记录等待人工核验。</p>
 *
 * <p>类加载器与依赖要求：第三方 Vault 经济提供者必须让自身的 PluginClassLoader 能看见
 * XrWarp 定义的这个接口（在其 plugin.yml 声明 {@code depend: [XrWarp]} 或
 * {@code softdepend: [XrWarp]}）。编译期以 provided 依赖引用公共 JitPack 坐标
 * {@code com.github.3368488233:XrWarp:2.3.5-r19}（版本需与运行中插件一致；若 JitPack
 * 不可用可改用 Release 资产 JAR 本地 {@code install-file}，详见 README）。若提供者声明
 * {@code depend: [XrWarp]}，它会在 XrWarp 之后启用并注册
 * Vault 经济服务；XrWarp 会监听 {@code ServiceRegisterEvent} 并在启动完成时重试定位，
 * 自动识别该提供者，无需手工 reload。不要把接口复制到提供者自身 JAR 中——同名不同
 * 类加载器的接口无法通过 {@code instanceof}，核验将恒为 UNKNOWN 并保留未决，不会自动
 * 退款或终结。</p>
 */
@FunctionalInterface
public interface WithdrawalQuery {

    /**
     * 查询扣费前写入 WAL 的冻结凭据（形如 {@code freeze:<operationId>}）是否已实际扣款。
     *
     * @param credential 冻结凭据；不得为空
     * @return Boolean、WithdrawalVerification、白名单字符串或其他值（其他值按 UNKNOWN 处理）
     */
    Object queryWithdrawal(String credential);
}