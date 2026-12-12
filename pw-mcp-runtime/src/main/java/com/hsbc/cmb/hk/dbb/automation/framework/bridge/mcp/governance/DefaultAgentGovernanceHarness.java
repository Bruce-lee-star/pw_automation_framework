package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance;

import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.AgentGovernanceHarness;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ApprovalGrant;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ApprovalStore;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.GovernanceAction;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.GovernanceDecision;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolCallAuditEvent;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolCallRequest;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.McpProtocol;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

/** 默认治理器：组合策略、一次性审批与审计 sink；调用次数预算在决策前检查。 */
public final class DefaultAgentGovernanceHarness
        implements AgentGovernanceHarness, McpProtocol.IntentAuditCapable {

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
        //  预算只统计真正放行并进入执行的调用；ASK 重试与 DENY 不应消耗执行额度。
        int used = calls.get();
        if (used >= config.budget().maxCallsPerSession()) {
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
            //  先读 grant 校验签核人与请求绑定；真正消费推迟到意图审计落盘成功之后。
            //  否则磁盘满会让"没执行的调用"白白烧掉一次性授权。
            java.util.Optional<ApprovalGrant> grant = approvals.find(approvalId, now);
            String expectedSigner = config.principal();
            if (grant.isPresent() && expectedSigner != null && !expectedSigner.isBlank()
                    && !expectedSigner.equals(grant.get().signer())) {
                //  签名有效但签核人不是服务端 principal：不消费，也不把这次调用当成已批准。
                //  这道检查独立于 CLI，防止有人绕过 pw approve 直接用合法 HMAC 写入他人签核的 grant。
                return new GovernanceDecision(decision.action(),
                        "approval signer does not match the configured principal " + expectedSigner,
                        decision.approvalId(), decision.expiresAtMillis(), "");
            }
            if (grant.isPresent() && grant.get().matches(request)) {
                String signer = grant.get().signer();
                //  授权 ID 与签核人随决策带出供审计使用；consume 在 auditIntent 成功后进行。
                return new GovernanceDecision(GovernanceAction.ALLOW,
                        "approved by one-time grant " + approvalId
                                + (signer.isEmpty() ? "" : " (signer=" + signer + ")"),
                        approvalId, 0L, signer);
            }
        }
        return decision;
    }

    /** 兼容测试与最小宿主：没有 request/decision 时不消费审批，只验证审计与预算。 */
    public void auditIntent(ToolCallAuditEvent event) {
        auditIntent(null, null, event);
    }

    @Override
    public void auditIntent(ToolCallRequest request, GovernanceDecision decision,
                            ToolCallAuditEvent event) {
        //  一旦出现过丢事件，后续调用全部拒绝：审计缺口不能靠"这次可能会成功"糊过去。
        long lost = auditSink.lostEvents();
        long rejected = auditSink.rejectedWrites();
        if (lost + rejected > 0L) {
            throw new IllegalStateException("audit events were lost or rejected (lost=" + lost
                    + ", rejected=" + rejected + "); fail-closed until the bridge is restarted");
        }
        int used = calls.incrementAndGet();
        boolean claimed = false;
        try {
            if (used > config.budget().maxCallsPerSession()) {
                throw new IllegalStateException("session call budget exhausted: " + used);
            }
            try {
                auditSink.writeSync(event);
            } catch (IOException e) {
                throw new IllegalStateException("governance intent audit write failed; fail-closed", e);
            }
            //  审计已落盘才消费一次性授权：写失败时授权仍可用，且这次调用没占执行额度。
            if (decision != null && decision.approvalId() != null && !decision.approvalId().isBlank()
                    && !approvals.consume(decision.approvalId(), request, System.currentTimeMillis())) {
                //  意图已经落盘：这里若不写配对 result，正常重试留下的 intent 会被读侧判成 unknownOutcome。
                //  补一条 DENY result 说明授权已失效，审计结论与"没有执行副作用"保持一致。
                StringBuilder rejection = new StringBuilder(
                        "approval grant is no longer valid; fail-closed");
                try {
                    auditApprovalRejected(event, decision);
                } catch (IOException e) {
                    rejection.append("; auditCompensationFailed: ").append(e.getMessage());
                    throw new IllegalStateException(rejection.toString(), e);
                }
                throw new IllegalStateException(rejection.toString());
            }
            claimed = true;
        } finally {
            if (!claimed) {
                calls.decrementAndGet();
            }
        }
    }

    /** 意图已落盘但授权被并发消费时，补一条同 callId 的 DENY result，避免审计出现无结论意图。 */
    private void auditApprovalRejected(ToolCallAuditEvent intent, GovernanceDecision decision)
            throws IOException {
        Map<String, String> metadata = new LinkedHashMap<>(intent.metadata());
        metadata.put("auditphase", "result");
        metadata.put("approvalConsumed", "false");
        metadata.put("approvalRejected", "true");
        ToolCallAuditEvent result = new ToolCallAuditEvent(
                UUID.randomUUID().toString(), System.currentTimeMillis(),
                intent.sessionId(), intent.principal(), intent.tool(), intent.source(), intent.risk(),
                GovernanceAction.DENY, "approval grant is no longer valid; fail-closed",
                decision == null ? "" : decision.approvalId(), false,
                "approval grant is no longer valid", intent.argumentBytes(), 0, 0L,
                intent.requestFingerprint(), "", metadata);
        //  配对证据必须走同步通道：异步入队失败只会计入 lostEvents，且可能晚于下一次门禁检查。
        auditSink.writeSync(result);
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
