package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance;

import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ApprovalPending;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ApprovalStore;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.GovernanceDecision;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolCallRequest;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolRisk;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.McpToolCatalog;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;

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
        if (argumentChars(request) > config.budget().maxInputChars()) {
            return GovernanceDecision.deny("tool arguments exceed input budget");
        }
        if (request.risk() != ToolRisk.HIGH) {
            return GovernanceDecision.allow("tool risk " + request.risk() + " is within policy");
        }
        String principal = request.principal();
        if (principal == null || principal.isBlank()
                || "unknown".equalsIgnoreCase(principal)) {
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
        String approvalId = pendingId(request);
        long expiresAt = nowMillis + config.approvalTtlMillis();
        //  桥只登记待签核事项；可消费授权必须由桥外的人类流程签发。
        approvals.putPending(new ApprovalPending(
                approvalId, request.tool(), request.fingerprint(), expiresAt,
                request.attribute("_argumentSummary"), request.principal()));
        return GovernanceDecision.ask(
                "high-risk tool requires out-of-band approval", approvalId, expiresAt);
    }

    /**
     * pending 与请求一一对应：{@code tool + 指纹} 相同即同一个 ID。
     *
     * <p>用随机 UUID 时，模型每重试一次就多一条待签项、多一次全量重写，人还要在一堆近似
     * 条目里挑一条签；确定性 ID 让重试变成"刷新同一条"。指纹包含会话与参数，不同的调用不会撞。</p>
     */
    static String pendingId(ToolCallRequest request) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest((request.tool() + "|" + request.fingerprint())
                    .getBytes(StandardCharsets.UTF_8));
            return "ap-" + HexFormat.of().formatHex(hash, 0, 8);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required by the approval boundary", e);
        }
    }

    /**
     * 入参字符数（不是字节数）。
     *
     * <p>预算字段叫 {@code maxInputChars}，就该拿字符去比：用字节比会让同一段中文在 1/3 长度处
     * 就被拒，而这种"偏严"很难被当成 bug 报出来。老请求没有 {@code argumentChars} 属性时按字节
     * 兜底——字节数恒 ≥ 字符数，兜底方向仍是保守的。</p>
     */
    private static int argumentChars(ToolCallRequest request) {
        String chars = request.attribute("argumentChars");
        if (chars == null) {
            return argumentBytes(request);
        }
        try {
            return Math.max(0, Integer.parseInt(chars));
        } catch (NumberFormatException e) {
            return Integer.MAX_VALUE;
        }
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
