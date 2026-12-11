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
        if (approvalId != null) {
            //  先读 grant 拿到签核人，再消费；消费失败（已被别的进程用掉/不匹配）就保持原决策。
            java.util.Optional<com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ApprovalGrant>
                    grant = approvals.find(approvalId, now);
            String expectedSigner = config.principal();
            if (grant.isPresent() && expectedSigner != null && !expectedSigner.isBlank()
                    && !expectedSigner.equals(grant.get().signer())) {
                //  签名有效但签核人不是服务端 principal：不消费，也不把这次调用当成已批准。
                //  这道检查独立于 CLI，防止有人绕过 pw approve 直接用合法 HMAC 写入他人签核的 grant。
                return new GovernanceDecision(decision.action(),
                        "approval signer does not match the configured principal " + expectedSigner,
                        decision.approvalId(), decision.expiresAtMillis(), "");
            }
            if (grant.isPresent() && approvals.consume(approvalId, request, now)) {
                String signer = grant.get().signer();
                // 把被消费的审批 ID 与签核人留在决策上：审计据此区分"策略直接放行"与"谁批的"。
                return new GovernanceDecision(GovernanceAction.ALLOW,
                        "approved by one-time grant " + approvalId
                                + (signer.isEmpty() ? "" : " (signer=" + signer + ")"),
                        approvalId, 0L, signer);
            }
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
