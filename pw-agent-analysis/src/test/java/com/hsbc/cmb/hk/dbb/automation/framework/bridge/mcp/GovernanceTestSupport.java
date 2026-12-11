package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp;

import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.AgentGovernanceHarness;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.GovernanceBudget;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolCallAuditEvent;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.AuditSink;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.DefaultAgentGovernanceHarness;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.DefaultGovernancePolicy;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.GovernanceContext;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.InMemoryApprovalStore;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.McpGovernanceConfig;

import java.util.ArrayList;
import java.util.List;

/** 治理测试装配：显式策略、内存审计，不触碰生产配置。 */
public final class GovernanceTestSupport {

    private GovernanceTestSupport() {
    }

    public static GovernanceContext context() {
        return new GovernanceContext("test-session", "test-user");
    }

    public static ListAuditSink auditSink() {
        return new ListAuditSink();
    }

    public static AgentGovernanceHarness allowAll(ListAuditSink sink) {
        return allowAll((AuditSink) sink);
    }

    public static AgentGovernanceHarness allowAll(AuditSink sink) {
        return harness(McpGovernanceConfig.BrowserWritePolicy.ALLOW, sink, GovernanceBudget.unlimited());
    }

    public static AgentGovernanceHarness ask(ListAuditSink sink) {
        return harness(McpGovernanceConfig.BrowserWritePolicy.ASK, sink, GovernanceBudget.unlimited());
    }

    public static AgentGovernanceHarness deny(ListAuditSink sink) {
        return harness(McpGovernanceConfig.BrowserWritePolicy.DENY, sink, GovernanceBudget.unlimited());
    }

    public static AgentGovernanceHarness withBudget(ListAuditSink sink, GovernanceBudget budget) {
        return harness(McpGovernanceConfig.BrowserWritePolicy.ALLOW, sink, budget);
    }

    private static AgentGovernanceHarness harness(McpGovernanceConfig.BrowserWritePolicy policy,
                                                  AuditSink sink,
                                                  GovernanceBudget budget) {
        McpGovernanceConfig config = new McpGovernanceConfig(
                "test-session", "test-user", budget, policy, 120_000, null);
        InMemoryApprovalStore approvals = new InMemoryApprovalStore();
        return new DefaultAgentGovernanceHarness(
                config, new DefaultGovernancePolicy(config, approvals), approvals, sink);
    }

    /** 内存审计 sink，便于断言决策、脱敏与调用次数。 */
    public static final class ListAuditSink implements AuditSink {
        private final List<ToolCallAuditEvent> events = new ArrayList<>();

        @Override
        public synchronized void write(ToolCallAuditEvent event) {
            events.add(event);
        }

        public synchronized List<ToolCallAuditEvent> events() {
            return List.copyOf(events);
        }
    }
}
