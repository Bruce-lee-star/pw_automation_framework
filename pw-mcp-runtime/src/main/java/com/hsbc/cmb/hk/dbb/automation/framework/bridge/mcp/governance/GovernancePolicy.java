package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance;

import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.GovernanceDecision;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolCallRequest;

/** 可注入治理策略端口；实现必须返回明确决策，不得返回 {@code null}。 */
public interface GovernancePolicy {

    GovernanceDecision decide(ToolCallRequest request, long nowMillis);
}
