package com.hsbc.cmb.hk.dbb.automation.framework.agent.governance;

import java.util.Map;

/**
 * 结构化审计事件：只记录摘要 / hash，不记录原始参数或结果正文。
 */
public record ToolCallAuditEvent(
        String eventId,
        long timestampMillis,
        String sessionId,
        String principal,
        String tool,
        String source,
        ToolRisk risk,
        GovernanceAction decision,
        String decisionReason,
        String approvalId,
        boolean succeeded,
        String failureReason,
        int argumentBytes,
        int resultBytes,
        long durationMillis,
        String requestFingerprint,
        String resultFingerprint,
        Map<String, String> metadata) {

    public ToolCallAuditEvent {
        risk = risk == null ? ToolRisk.CRITICAL : risk;
        decision = decision == null ? GovernanceAction.DENY : decision;
        metadata = metadata == null ? Map.of() : Map.copyOf(metadata);
        decisionReason = decisionReason == null ? "" : decisionReason;
        failureReason = failureReason == null ? "" : failureReason;
        approvalId = approvalId == null ? "" : approvalId;
        requestFingerprint = requestFingerprint == null ? "" : requestFingerprint;
        resultFingerprint = resultFingerprint == null ? "" : resultFingerprint;
    }
}
