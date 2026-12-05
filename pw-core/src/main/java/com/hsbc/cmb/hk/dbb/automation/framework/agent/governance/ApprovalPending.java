package com.hsbc.cmb.hk.dbb.automation.framework.agent.governance;

import java.util.Objects;

/**
 * 桥在 ASK 时登记的待签核请求。
 *
 * <p>pending 只描述“有一件事等人类批准”，<b>不可消费</b>；它和 {@link ApprovalGrant}
 * 分开存放，避免桥自己写完 pending 后又被当成已授权 grant 直接兑换。</p>
 */
public record ApprovalPending(
        String approvalId,
        String tool,
        String requestFingerprint,
        long expiresAtMillis) {

    public ApprovalPending {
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
        approvalId = approvalId.trim();
        tool = tool.trim();
        requestFingerprint = requestFingerprint.trim();
    }

    /** 当前时间是否已经过期。 */
    public boolean isExpired(long nowMillis) {
        return nowMillis >= expiresAtMillis;
    }

    /** pending 是否与请求一致；签核前必须重新核对，防止 ID 串用。 */
    public boolean matches(ToolCallRequest request) {
        Objects.requireNonNull(request, "request");
        return tool.equals(request.tool()) && requestFingerprint.equals(request.fingerprint());
    }
}
