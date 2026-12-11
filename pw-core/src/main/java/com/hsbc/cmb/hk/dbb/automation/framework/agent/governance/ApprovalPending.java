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
        long expiresAtMillis,
        String summary,
        String principal) {

    /** 参数摘要上限：人要在终端一眼看完，长参数只保留开头。 */
    public static final int MAX_SUMMARY_CHARS = 200;

    /** 兼容旧调用：没有参数摘要时留空（人只能看到工具名 + 指纹）。 */
    public ApprovalPending(String approvalId, String tool, String requestFingerprint, long expiresAtMillis) {
        this(approvalId, tool, requestFingerprint, expiresAtMillis, "", "");
    }

    /** 兼容旧调用：pending 尚未携带 principal（旧审批文件按无绑定处理）。 */
    public ApprovalPending(String approvalId, String tool, String requestFingerprint, long expiresAtMillis,
                           String summary) {
        this(approvalId, tool, requestFingerprint, expiresAtMillis, summary, "");
    }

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
        summary = summary == null ? "" : summary.trim();
        if (summary.length() > MAX_SUMMARY_CHARS) {
            summary = summary.substring(0, MAX_SUMMARY_CHARS);
        }
        principal = principal == null ? "" : principal.trim();
        if (principal.length() > ApprovalGrant.MAX_SIGNER_CHARS) {
            principal = principal.substring(0, ApprovalGrant.MAX_SIGNER_CHARS);
        }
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
