package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance;

import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.AgentGovernanceHarness;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ApprovalStore;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.GovernanceAction;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.GovernanceDecision;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolCallAuditEvent;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolCallRequest;

import java.io.IOException;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;

/** 默认治理器：组合策略、一次性审批与审计 sink；调用次数预算在决策前检查。 */
public final class DefaultAgentGovernanceHarness implements AgentGovernanceHarness {

    private final McpGovernanceConfig config;
    private final GovernancePolicy policy;
    private final ApprovalStore approvals;
    private final AuditSink auditSink;
    private final AtomicInteger calls = new AtomicInteger();

    public DefaultAgentGovernanceHarness(McpGovernanceConfig config,
                                         GovernancePolicy policy,
                                         ApprovalStore approvals,
                                         AuditSink auditSink) {
        this.config = Objects.requireNonNull(config, "config");
        this.policy = Objects.requireNonNull(policy, "policy");
        this.approvals = Objects.requireNonNull(approvals, "approvals");
        this.auditSink = Objects.requireNonNull(auditSink, "auditSink");
    }

    @Override
    public GovernanceDecision decide(ToolCallRequest request) {
        if (request == null) {
            return GovernanceDecision.deny("tool call request is missing");
        }
        int used = calls.incrementAndGet();
        if (used > config.budget().maxCallsPerSession()) {
            return GovernanceDecision.deny("session call budget exhausted: " + used);
        }
        long now = System.currentTimeMillis();
        GovernanceDecision decision = policy.decide(request, now);
        if (decision == null) {
            return GovernanceDecision.deny("policy returned no decision; fail-closed");
        }
        if (!decision.requiresApproval()) {
            return decision;
        }
        String approvalId = request.attribute("_approvalId");
        if (approvalId != null && approvals.consume(approvalId, request, now)) {
            // 把被消费的审批 ID 留在决策上：审计据此区分"策略直接放行"与"审批后放行"，
            // 否则只能靠匹配 reason 文本推断，改名即失准。
            return new GovernanceDecision(GovernanceAction.ALLOW,
                    "approved by one-time grant " + approvalId, approvalId, 0L);
        }
        return decision;
    }

    @Override
    public void audit(ToolCallAuditEvent event) {
        try {
            auditSink.write(event);
        } catch (IOException e) {
            throw new IllegalStateException("governance audit write failed; fail-closed", e);
        }
    }

    @Override
    public void close() {
        try {
            auditSink.close();
        } catch (IOException e) {
            throw new IllegalStateException("governance audit close failed", e);
        }
    }
}
