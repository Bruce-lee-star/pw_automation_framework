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
    DENY;

    /** 是否允许进入实际工具执行。 */
    public boolean permitsExecution() {
        return this == ALLOW;
    }
}
