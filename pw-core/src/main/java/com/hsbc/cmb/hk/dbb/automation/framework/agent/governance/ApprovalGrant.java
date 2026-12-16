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
        int remainingUses,
        String signer) {

    /** 签核人标识上限（与 principal 同一档：写进审计与命令行输出，不接收任意长文本）。 */
    public static final int MAX_SIGNER_CHARS = 64;

    /** 兼容三参 consume 的显式签核人实参：只允许未声明签核人的旧授权。 */
    public static final String UNSIGNED_SIGNER = "";

    /** 兼容旧调用：未声明签核人时留空（消费方据 approvalId 归因）。 */
    public ApprovalGrant(String approvalId, String tool, String requestFingerprint,
                         long expiresAtMillis, int remainingUses) {
        this(approvalId, tool, requestFingerprint, expiresAtMillis, remainingUses,
                UNSIGNED_SIGNER);
    }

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
        signer = signer == null ? "" : signer.trim();
        if (signer.length() > MAX_SIGNER_CHARS) {
            throw new IllegalArgumentException("signer exceeds " + MAX_SIGNER_CHARS + " characters");
        }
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

    /**
     * 签核人是否匹配。空或缺失的期望签核人只匹配未签核的兼容授权，
     * 不能用来跳过带签核人授权的校验。
     */
    public boolean signerMatches(String expectedSigner) {
        if (expectedSigner == null || expectedSigner.isBlank()) {
            return signer.isEmpty();
        }
        return signer.equals(expectedSigner.trim());
    }

    /** 扣减一次使用后的授权副本。 */
    public ApprovalGrant consumeOnce() {
        if (remainingUses <= 1) {
            throw new IllegalStateException("approval grant is already exhausted");
        }
        return new ApprovalGrant(approvalId, tool, requestFingerprint, expiresAtMillis,
                remainingUses - 1, signer);
    }
}
