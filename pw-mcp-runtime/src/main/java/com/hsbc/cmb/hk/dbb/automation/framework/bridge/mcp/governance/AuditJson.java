package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolCallAuditEvent;

import java.util.Map;

/**
 * 审计事件的唯一 JSON 序列化口径，文件与 stderr sink 共用。
 *
 * <p>字段名常量同时供写入方（{@link #toLine}）与读取方（{@link AuditSummary}）使用：
 * 汇总器按名字读 JSONL，若两边各写一份字面量，任何一侧改名都会让汇总<b>静默变成 0</b>
 * ——看起来"没有高危调用"，实际是读错了键。因此这里只保留一份。
 */
public final class AuditJson {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    static final String EVENT_ID = "eventId";
    static final String TIMESTAMP_MILLIS = "timestampMillis";
    static final String SESSION_ID = "sessionId";
    static final String PRINCIPAL = "principal";
    static final String TOOL = "tool";
    static final String SOURCE = "source";
    static final String RISK = "risk";
    static final String DECISION = "decision";
    static final String DECISION_REASON = "decisionReason";
    static final String APPROVAL_ID = "approvalId";
    static final String SUCCEEDED = "succeeded";
    static final String FAILURE_REASON = "failureReason";
    static final String ARGUMENT_BYTES = "argumentBytes";
    static final String RESULT_BYTES = "resultBytes";
    static final String DURATION_MILLIS = "durationMillis";
    static final String REQUEST_FINGERPRINT = "requestFingerprint";
    static final String RESULT_FINGERPRINT = "resultFingerprint";
    static final String METADATA = "metadata";
    /** 一次工具调用的 intent/result 配对键；写在 metadata 里，eventId 仍只标识单条事件。 */
    public static final String CALL_ID = "callid";
    public static final String AUDIT_PHASE = "auditphase";
    /** 被拒响应帧的种类：工具 result 或 JSON-RPC error。 */
    public static final String FRAME_KIND = "framekind";
    public static final String FRAME_KIND_RESULT = "result";
    public static final String FRAME_KIND_ERROR = "error";
    /** 交付证据行里的客户端请求 id；与 callid 二选一，可复用于对账。 */
    public static final String RPC_ID = "rpcid";
    /** 交付证据行的固定标记，供人工与测试筛选。 */
    public static final String OUTPUT_REJECTED_FLAG = "outputrejected";
    /** 限流汇总标记与被抑制事件数；键名保持小写，避免 key() 规范化后读写不一致。 */
    public static final String OUTPUT_REJECTION_SUMMARY = "outputrejectionsummary";
    public static final String SUPPRESSED = "suppressed";

    private AuditJson() {
    }

    static String toLine(ToolCallAuditEvent event) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put(EVENT_ID, event.eventId() == null ? "" : event.eventId());
        node.put(TIMESTAMP_MILLIS, event.timestampMillis());
        node.put(SESSION_ID, event.sessionId() == null ? "" : event.sessionId());
        node.put(PRINCIPAL, event.principal() == null ? "" : event.principal());
        node.put(TOOL, event.tool() == null ? "" : event.tool());
        node.put(SOURCE, event.source() == null ? "" : event.source());
        node.put(RISK, event.risk().name());
        node.put(DECISION, event.decision().name());
        node.put(DECISION_REASON, AuditRedactor.text(event.decisionReason()));
        node.put(APPROVAL_ID, event.approvalId() == null ? "" : event.approvalId());
        node.put(SUCCEEDED, event.succeeded());
        node.put(FAILURE_REASON, AuditRedactor.text(event.failureReason()));
        node.put(ARGUMENT_BYTES, event.argumentBytes());
        node.put(RESULT_BYTES, event.resultBytes());
        node.put(DURATION_MILLIS, event.durationMillis());
        node.put(REQUEST_FINGERPRINT, event.requestFingerprint() == null ? "" : event.requestFingerprint());
        node.put(RESULT_FINGERPRINT, event.resultFingerprint() == null ? "" : event.resultFingerprint());
        ObjectNode metadata = node.putObject(METADATA);
        for (Map.Entry<String, String> entry : event.metadata().entrySet()) {
            metadata.put(AuditRedactor.key(entry.getKey()), AuditRedactor.value(entry.getKey(), entry.getValue()));
        }
        try {
            return MAPPER.writeValueAsString(node);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("failed to serialize audit event", e);
        }
    }
}
