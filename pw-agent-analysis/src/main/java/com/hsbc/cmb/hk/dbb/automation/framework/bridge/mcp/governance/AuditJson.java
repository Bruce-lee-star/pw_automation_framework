package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolCallAuditEvent;

import java.util.Map;

/** 审计事件的唯一 JSON 序列化口径，文件与 stderr sink 共用。 */
final class AuditJson {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private AuditJson() {
    }

    static String toLine(ToolCallAuditEvent event) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("eventId", event.eventId() == null ? "" : event.eventId());
        node.put("timestampMillis", event.timestampMillis());
        node.put("sessionId", event.sessionId() == null ? "" : event.sessionId());
        node.put("principal", event.principal() == null ? "" : event.principal());
        node.put("tool", event.tool() == null ? "" : event.tool());
        node.put("source", event.source() == null ? "" : event.source());
        node.put("risk", event.risk().name());
        node.put("decision", event.decision().name());
        node.put("decisionReason", AuditRedactor.text(event.decisionReason()));
        node.put("approvalId", event.approvalId() == null ? "" : event.approvalId());
        node.put("succeeded", event.succeeded());
        node.put("failureReason", AuditRedactor.text(event.failureReason()));
        node.put("argumentBytes", event.argumentBytes());
        node.put("resultBytes", event.resultBytes());
        node.put("durationMillis", event.durationMillis());
        node.put("requestFingerprint", event.requestFingerprint() == null ? "" : event.requestFingerprint());
        node.put("resultFingerprint", event.resultFingerprint() == null ? "" : event.resultFingerprint());
        ObjectNode metadata = node.putObject("metadata");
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
