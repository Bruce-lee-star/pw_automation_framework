package com.hsbc.cmb.hk.dbb.automation.framework.agent.governance;

import java.util.Optional;

/**
 * 审批存储端口：pending 由桥登记、不可消费；grant 由桥外的人类流程签发、一次性消费。
 * 实现必须保证并发消费的原子性：同一授权不得被两个调用同时使用。
 */
public interface ApprovalStore {

    /**
     * 存储层不可用（IO、锁、权限等），与“授权不存在/已用尽/不匹配”必须严格区分。
     *
     * <p>调用方据此 fail-closed 保留重试语义，不能把磁盘故障写成“授权被篡改”。</p>
     */
    class UnavailableException extends IllegalStateException {
        private static final long serialVersionUID = 1L;

        public UnavailableException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** 登记一条服务端生成的授权（测试/进程内装配使用）；重复 ID 必须拒绝而不是覆盖。 */
    void put(ApprovalGrant grant);

    /** 登记一条待签核请求；pending 绝不能被 {@link #consume} 命中。 */
    void putPending(ApprovalPending pending);

    /** 按 ID 查询未过期 pending；过期 pending 应视为不存在。 */
    Optional<ApprovalPending> findPending(String approvalId, long nowMillis);

    /** 移除指定 pending；签核或过期清理时调用。 */
    void removePending(String approvalId);

    /** 按 ID 查询未过期授权；过期授权应视为不存在。 */
    Optional<ApprovalGrant> find(String approvalId, long nowMillis);

    /**
     * 兼容旧调用：只允许消费未声明签核人的授权；带签核人的授权必须走四参重载。
     */
    default boolean consume(String approvalId, ToolCallRequest request, long nowMillis) {
        return consume(approvalId, request, ApprovalGrant.UNSIGNED_SIGNER, nowMillis);
    }

    /**
     * 原子校验并消费一次授权：ID 存在、未过期、工具与请求指纹匹配、剩余次数大于零，
     * 且签核人与治理边界给出的 principal 一致。任一条件不满足返回 {@code false}。
     */
    boolean consume(String approvalId, ToolCallRequest request, String expectedSigner,
                    long nowMillis);
}
