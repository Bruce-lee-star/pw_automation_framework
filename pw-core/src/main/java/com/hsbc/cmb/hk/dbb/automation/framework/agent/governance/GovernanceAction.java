package com.hsbc.cmb.hk.dbb.automation.framework.agent.governance;

/**
 * 治理决策动作。
 */
public enum GovernanceAction {

    /** 允许执行。 */
    ALLOW,
    /** 需要人工批准；在批准前不得执行。 */
    ASK,
    /** 明确拒绝执行。 */
    DENY,
    /**
     * 执行已提交但超过 deadline，<b>结果未知</b>。
     *
     * <p>单独成档而不是并进 {@link #DENY}：DENY 断言"动作没发生"，超时既不能断言发生、
     * 也不能断言没发生。并进 DENY 会让报表把"可能已生效"读成"已拦住"。</p>
     */
    TIMEOUT,
    /**
     * 客户端按 MCP 标准通知取消了在途调用：页面会话被关闭，但浏览器工具仍可用。
     *
     * <p>不与 TIMEOUT 合并：超时是"结果未知"，取消是"客户端主动中止"；也不与 RESET 合并：
     * 取消只放弃当前会话，下一次 open_page 可重建，不改变桥的能力集。</p>
     */
    CANCELLED,
    /**
     * 桥自身的状态变更：一次显式复位放弃了在途调用，并因此禁用了后续浏览器工具。
     *
     * <p>单独成档而不是并进 {@link #TIMEOUT}：超时是“某次调用没回来”，复位是“桥的能力集变了”。
     * 并进去会让报表把“能力被关闭”读成“一次调用超时”。</p>
     */
    RESET,
    /**
     * 服务端治理配置发生变更（例如 {@code browserWrite} 从 ASK 改成 ALLOW）。
     *
     * <p>这是控制面事件，不是工具调用；汇总器单列，不能混进“执行次数”或“未执行次数”。</p>
     */
    POLICY_CHANGE,
    /**
     * 工具已执行并产生结果，但结果帧未能交付客户端（例如 stdout 预算拒绝）。
     *
     * <p>这是控制面证据，不是一次新的工具决策；汇总单列，供审计解释“执行成功但客户端没收到”。</p>
     */
    OUTPUT_REJECTED;

    /** 是否允许进入实际工具执行。 */
    public boolean permitsExecution() {
        return this == ALLOW;
    }

    /** 是否为桥/客户端/服务端治理状态变更，而非一次工具调用决策。 */
    public boolean isControlPlane() {
        return this == CANCELLED || this == RESET || this == POLICY_CHANGE || this == OUTPUT_REJECTED;
    }
}
