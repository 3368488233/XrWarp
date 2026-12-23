package com.xrwarp.economy;

/**
 * 经济提供者可选的交易核验 SPI（默认关闭，必须在 config.yml 显式启用）。
 *
 * <p>实现类由 Vault Economy 提供者对象同时实现；返回值只接受：
 * {@link Boolean}、{@link WithdrawalVerification}，
 * 或严格等于 CHARGED / NOT_CHARGED / UNKNOWN（大小写无关）的字符串。
 * 其他类型或未知文本一律视为 UNKNOWN，由调用方保留未决记录等待人工核验。</p>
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