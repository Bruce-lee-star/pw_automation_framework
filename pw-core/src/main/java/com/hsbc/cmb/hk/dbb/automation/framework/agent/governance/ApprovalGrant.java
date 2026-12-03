package com.hsbc.cmb.hk.dbb.automation.framework.agent.governance;

import java.util.Objects;

/**
 * 服务端持有的一次性审批授权；不得由 MCP client 自签发。
 *
 * <p>授权同时绑定工具名和请求指纹；过期或次数耗尽后必须拒绝。批准动作必须在 MCP 桥之外完成
 * （运维配置、IDE 安全确认或受控测试注入），避免被同一 Agent 自行批准。</p>
 */
public record ApprovalGrant(
        String approvalId,
        String tool,
        String requestFingerprint,
        long expiresAtMillis,
        int remainingUses) {

    public ApprovalGrant {
        if (approvalId == null || approvalId.isBlank()) {
            throw new IllegalArgumentException("approvalId is required");
        }
        if (tool == null || tool.isBlank()) {
            throw new IllegalArgumentException("tool is required");
        }
        if (requestFingerprint == null || requestFingerprint.isBlank()) {
            throw new IllegalArgumentException("requestFingerprint is required");
        }
        if (expiresAtMillis <= 0L) {
            throw new IllegalArgumentException("expiry must be in the future");
        }
        if (remainingUses <= 0) {
            throw new IllegalArgumentException("remainingUses must be positive");
        }
        approvalId = approvalId.trim();
        tool = tool.trim();
        requestFingerprint = requestFingerprint.trim();
    }

    /** 当前时间是否已经过期。 */
    public boolean isExpired(long nowMillis) {
        return nowMillis >= expiresAtMillis;
    }

    /** 授权是否精确匹配本次请求。 */
    public boolean matches(ToolCallRequest request) {
        Objects.requireNonNull(request, "request");
        return tool.equals(request.tool()) && requestFingerprint.equals(request.fingerprint());
    }

    /** 扣减一次使用后的授权副本。 */
    public ApprovalGrant consumeOnce() {
        if (remainingUses <= 1) {
            throw new IllegalStateException("approval grant is already exhausted");
        }
        return new ApprovalGrant(approvalId, tool, requestFingerprint, expiresAtMillis, remainingUses - 1);
    }
}
