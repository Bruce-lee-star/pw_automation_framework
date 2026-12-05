package com.hsbc.cmb.hk.dbb.automation.framework.agent.governance;

/**
 * 治理边界的决策结果。{@code ASK} 必须携带审批 ID 与过期时间；未批准时不得执行。
 */
public record GovernanceDecision(
        GovernanceAction action,
        String reason,
        String approvalId,
        long expiresAtMillis,
        String approver) {

    /** 兼容旧调用：没有签核人时留空。 */
    public GovernanceDecision(GovernanceAction action, String reason, String approvalId,
                              long expiresAtMillis) {
        this(action, reason, approvalId, expiresAtMillis, "");
    }

    public GovernanceDecision {
        if (action == null) {
            throw new IllegalArgumentException("action is required");
        }
        if (reason == null || reason.isBlank()) {
            throw new IllegalArgumentException("reason is required");
        }
        reason = reason.trim();
        approvalId = approvalId == null || approvalId.isBlank() ? null : approvalId.trim();
        approver = approver == null ? "" : approver.trim();
        if (action == GovernanceAction.ASK
                && (approvalId == null || expiresAtMillis <= 0L)) {
            throw new IllegalArgumentException("ASK decision requires approvalId and future expiry");
        }
    }

    /** 允许决策。 */
    public static GovernanceDecision allow(String reason) {
        return new GovernanceDecision(GovernanceAction.ALLOW, reason, null, 0L);
    }

    /** 拒绝决策。 */
    public static GovernanceDecision deny(String reason) {
        return new GovernanceDecision(GovernanceAction.DENY, reason, null, 0L);
    }

    /** 需要审批的决策。 */
    public static GovernanceDecision ask(String reason, String approvalId, long expiresAtMillis) {
        return new GovernanceDecision(GovernanceAction.ASK, reason, approvalId, expiresAtMillis);
    }

    /** 是否允许进入实际工具执行。 */
    public boolean permitsExecution() {
        return action.permitsExecution();
    }

    /** 是否处于等待审批状态。 */
    public boolean requiresApproval() {
        return action == GovernanceAction.ASK;
    }
}
