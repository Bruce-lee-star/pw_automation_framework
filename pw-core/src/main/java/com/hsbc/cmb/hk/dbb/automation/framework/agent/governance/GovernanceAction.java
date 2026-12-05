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
    TIMEOUT;

    /** 是否允许进入实际工具执行。 */
    public boolean permitsExecution() {
        return this == ALLOW;
    }
}
