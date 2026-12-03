package com.hsbc.cmb.hk.dbb.automation.framework.agent.governance;

import java.util.Optional;

/**
 * 一次性审批授权存储端口。实现必须保证并发消费的原子性：同一授权不得被两个调用同时使用。
 */
public interface ApprovalStore {

    /** 登记一条服务端生成的授权；重复 ID 必须拒绝而不是覆盖。 */
    void put(ApprovalGrant grant);

    /** 按 ID 查询未过期授权；过期授权应视为不存在。 */
    Optional<ApprovalGrant> find(String approvalId, long nowMillis);

    /**
     * 原子校验并消费一次授权：ID 存在、未过期、工具与请求指纹匹配、剩余次数大于零。
     * 任一条件不满足返回 {@code false}，调用方必须按拒绝处理。
     */
    boolean consume(String approvalId, ToolCallRequest request, long nowMillis);
}
