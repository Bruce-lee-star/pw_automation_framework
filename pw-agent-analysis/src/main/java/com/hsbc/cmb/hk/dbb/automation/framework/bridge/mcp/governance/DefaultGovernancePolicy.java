package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance;

import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ApprovalPending;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ApprovalStore;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.GovernanceDecision;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolCallRequest;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolRisk;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.McpToolCatalog;

import java.util.Objects;
import java.util.UUID;

/**
 * 默认治理策略：文本工具按风险放行；浏览器写动作按配置 DENY / ASK / ALLOW；未知能力一律 DENY。
 */
public final class DefaultGovernancePolicy implements GovernancePolicy {

    private final McpGovernanceConfig config;
    private final ApprovalStore approvals;

    public DefaultGovernancePolicy(McpGovernanceConfig config, ApprovalStore approvals) {
        this.config = Objects.requireNonNull(config, "config");
        this.approvals = Objects.requireNonNull(approvals, "approvals");
    }

    @Override
    public GovernanceDecision decide(ToolCallRequest request, long nowMillis) {
        if (request == null || request.tool() == null) {
            return GovernanceDecision.deny("tool identity is missing");
        }
        if (!McpToolCatalog.isExposed(request.tool())) {
            return GovernanceDecision.deny("tool is not in the exposed whitelist: " + request.tool());
        }
        if (request.risk().atLeast(ToolRisk.CRITICAL)) {
            return GovernanceDecision.deny("tool risk exceeds the MCP boundary: " + request.risk());
        }
        if (argumentBytes(request) > config.budget().maxInputChars()) {
            return GovernanceDecision.deny("tool arguments exceed input budget");
        }
        if (request.risk() != ToolRisk.HIGH) {
            return GovernanceDecision.allow("tool risk " + request.risk() + " is within policy");
        }
        if ("unknown".equalsIgnoreCase(request.principal())) {
            return GovernanceDecision.deny("high-risk tool requires an identified principal");
        }
        return decideHighRisk(request, nowMillis);
    }

    private GovernanceDecision decideHighRisk(ToolCallRequest request, long nowMillis) {
        return switch (config.browserWritePolicy()) {
            case DENY -> GovernanceDecision.deny("browser write actions are disabled by policy");
            case ALLOW -> GovernanceDecision.allow("browser write actions are explicitly allowed by server policy");
            case ASK -> ask(request, nowMillis);
        };
    }

    private GovernanceDecision ask(ToolCallRequest request, long nowMillis) {
        String approvalId = UUID.randomUUID().toString();
        long expiresAt = nowMillis + config.approvalTtlMillis();
        //  桥只登记待签核事项；可消费授权必须由桥外的人类流程签发。
        approvals.putPending(new ApprovalPending(
                approvalId, request.tool(), request.fingerprint(), expiresAt));
        return GovernanceDecision.ask(
                "high-risk tool requires out-of-band approval", approvalId, expiresAt);
    }

    private static int argumentBytes(ToolCallRequest request) {
        String raw = request.attribute("argumentBytes");
        if (raw == null) {
            return 0;
        }
        try {
            return Math.max(0, Integer.parseInt(raw));
        } catch (NumberFormatException e) {
            return Integer.MAX_VALUE;
        }
    }
}
