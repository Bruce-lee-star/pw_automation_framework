package com.hsbc.cmb.hk.dbb.automation.framework.agent.governance;

/** fail-closed 默认治理器：不注入配置时任何工具调用都不会执行。 */
final class DenyAllAgentGovernanceHarness implements AgentGovernanceHarness {

    static final DenyAllAgentGovernanceHarness INSTANCE = new DenyAllAgentGovernanceHarness();

    private DenyAllAgentGovernanceHarness() {
    }

    @Override
    public GovernanceDecision decide(ToolCallRequest request) {
        return GovernanceDecision.deny("agent governance is not configured; fail-closed");
    }
}
