package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.AgentGovernanceHarness;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.GovernanceAction;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolCallAuditEvent;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolRisk;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.AuditJson;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.GovernanceContext;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * stdout 帧交付失败的控制面证据。
 *
 * <p>容量拒绝（{@code OUTPUT_REJECTED}）与普通 I/O 失败
 * （{@code OUTPUT_DELIVERY_FAILED}）是两类口径，分别限流、分别留证；
 * 限流窗口内被折叠的条数在窗口翻转或进程关闭时补一条汇总，不能静默丢失。</p>
 */
final class McpOutputAudit {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private McpOutputAudit() {
    }

    /**
     * 追加一条 OUTPUT_REJECTED 控制面审计：以唯一 {@code callId} 配对，
     * 只有拿不到调用票据时才退回客户端可复用的 {@code rpcid} 作为辅助线索。
     *
     * <p>这里只记录预算拒绝；普通 stdout I/O 失败走 {@link #auditOutputDeliveryFailed}，
     * 避免把“容量不足”与“管道断了”混成同一个决策。限流窗口由组合根注入（每个桥实例一份），
     * 必须与结转时传入的是同一实例。</p>
     */
    static void auditOutputRejected(AgentGovernanceHarness governance,
                                    GovernanceContext context, JsonNode frame,
                                    String callId, IOException cause,
                                    ProtocolLimiters limiters) {
        auditOutputFailure(governance, context, frame, callId, cause,
                GovernanceAction.OUTPUT_REJECTED, limiters);
    }

    /** 普通 stdout I/O 失败同样是可审计的交付证据，但不占用 OUTPUT_REJECTED 口径。 */
    static void auditOutputDeliveryFailed(AgentGovernanceHarness governance,
                                          GovernanceContext context, JsonNode frame,
                                          String callId, IOException cause,
                                          ProtocolLimiters limiters) {
        auditOutputFailure(governance, context, frame, callId, cause,
                GovernanceAction.OUTPUT_DELIVERY_FAILED, limiters);
    }

    /**
     * 交付证据共用一条按类别窗口限流的通道：正常逐条留证，抑制期只写一条汇总。
     * {@code Acquisition.summary()} 的含义是“有被折叠的条数要交代”，不是“本条就是汇总行”，
     * 窗口翻转时它可能与放行同时成立——此时必须先补一条结转汇总，再写本窗口第一条明细，
     * 否则上一窗口的折叠量会被这条明细静默覆盖。
     */
    private static void auditOutputFailure(AgentGovernanceHarness governance,
                                           GovernanceContext context, JsonNode frame,
                                           String callId, IOException cause,
                                           GovernanceAction action,
                                           ProtocolLimiters limiters) {
        String frameKind = auditableFrameKind(frame);
        if (governance == null || context == null || frameKind.isEmpty()) {
            return;
        }
        boolean budgetRejection = action == GovernanceAction.OUTPUT_REJECTED;
        String category = budgetRejection ? "output-rejected" : "output-delivery-failed";
        McpProtocol.AuditLimiter.Acquisition acquisition =
                Objects.requireNonNull(limiters, "limiters").outputFailure()
                        .acquire(category + ":" + frameKind);
        if (acquisition.summary()) {
            writeOutputFailureAudit(governance, context, frameKind, "", "",
                    0, acquisition.suppressed(), cause, action);
        }
        if (!acquisition.audited()) {
            return;
        }
        writeOutputFailureAudit(governance, context, frameKind, callId,
                frame.path("id").asText(""), rejectedFrameBytes(frame), 0L, cause, action);
    }

    /** 窗口已经关闭的交付证据抑制批次：由 runtime 的低频结转线程调用。 */
    static void drainExpiredSuppressions(AgentGovernanceHarness governance,
                                         GovernanceContext context,
                                         ProtocolLimiters limiters) {
        drainSuppressions(governance, context, true, limiters);
    }

    /** 进程关闭前的最后结转：尾部窗口未到点也必须留下计数。 */
    static void drainAllSuppressions(AgentGovernanceHarness governance,
                                     GovernanceContext context,
                                     ProtocolLimiters limiters) {
        drainSuppressions(governance, context, false, limiters);
    }

    private static void drainSuppressions(AgentGovernanceHarness governance,
                                          GovernanceContext context,
                                          boolean expiredOnly,
                                          ProtocolLimiters limiters) {
        if (governance == null || context == null) {
            return;
        }
        McpProtocol.AuditLimiter outputFailure =
                Objects.requireNonNull(limiters, "limiters").outputFailure();
        List<McpProtocol.AuditLimiter.Suppression> drained = expiredOnly
                ? outputFailure.drainExpired()
                : outputFailure.drainAll();
        for (McpProtocol.AuditLimiter.Suppression suppression : drained) {
            String category = suppression.category();
            int separator = category.lastIndexOf(':');
            if (separator <= 0 || separator == category.length() - 1) {
                McpProtocol.diagWarn("unrecognized output audit limiter category: " + category);
                continue;
            }
            String actionKind = category.substring(0, separator);
            String frameKind = category.substring(separator + 1);
            GovernanceAction action = "output-rejected".equals(actionKind)
                    ? GovernanceAction.OUTPUT_REJECTED
                    : GovernanceAction.OUTPUT_DELIVERY_FAILED;
            writeOutputFailureAudit(governance, context, frameKind, "", "", 0,
                    suppression.count(), null, action);
        }
    }

    /**
     * 落一条交付证据。{@code suppressed > 0} 表示这是限流汇总行：不带 callid/rpcid，
     * 只交代“这个类别在这个窗口里还有多少条没逐条落盘”，避免把 N 次丢失挂到某一个调用上。
     */
    private static void writeOutputFailureAudit(AgentGovernanceHarness governance,
                                                GovernanceContext context,
                                                String frameKind, String callId, String rpcId,
                                                int frameBytes, long suppressed,
                                                IOException cause, GovernanceAction action) {
        boolean summary = suppressed > 0L;
        boolean budgetRejection = action == GovernanceAction.OUTPUT_REJECTED;
        Map<String, String> metadata = new LinkedHashMap<>();
        metadata.put(AuditJson.AUDIT_PHASE,
                budgetRejection ? "output-rejected" : "output-delivery-failed");
        if (budgetRejection) {
            metadata.put(AuditJson.OUTPUT_REJECTED_FLAG, "true");
        }
        metadata.put(AuditJson.FRAME_KIND, frameKind);
        if (summary) {
            metadata.put(AuditJson.OUTPUT_REJECTION_SUMMARY, "true");
            metadata.put(AuditJson.SUPPRESSED, Long.toString(suppressed));
        } else {
            if (callId != null && !callId.isBlank()) {
                metadata.put(AuditJson.CALL_ID, callId);
            }
            if (rpcId != null && !rpcId.isBlank()) {
                metadata.put(AuditJson.RPC_ID, rpcId);
            }
        }
        ToolCallAuditEvent event = new ToolCallAuditEvent(
                UUID.randomUUID().toString(),
                System.currentTimeMillis(),
                context.sessionId(),
                context.principal(),
                "protocol",
                "output",
                ToolRisk.LOW,
                action,
                summary
                        ? (budgetRejection
                                ? "output rejection delivery audit suppressed by limiter"
                                : "output delivery failure audit suppressed by limiter")
                        : cause.getMessage(),
                "",
                false,
                summary
                        ? suppressed + (budgetRejection
                                ? " response frames were rejected by stdout budget;"
                                : " response frames failed stdout delivery;")
                                + " only a summary is audited"
                        : (budgetRejection
                                ? "response frame was rejected by stdout budget"
                                : "response frame could not be delivered through stdout"),
                0,
                frameBytes,
                0L,
                "",
                "",
                metadata);
        try {
            governance.audit(event);
        } catch (RuntimeException e) {
            McpProtocol.diagWarn("output delivery audit failed: " + e);
        }
    }

    /** 被拒帧本应写出的字节数；序列化失败时退回节点文本，口径保持“这条响应有多长”。 */
    private static int rejectedFrameBytes(JsonNode frame) {
        try {
            return MAPPER.writeValueAsString(frame).getBytes(StandardCharsets.UTF_8).length;
        } catch (JsonProcessingException e) {
            return frame.toString().getBytes(StandardCharsets.UTF_8).length;
        }
    }

    /** 只有能代表一次请求交付结果的帧才留证：工具结果或 JSON-RPC error。 */
    private static String auditableFrameKind(JsonNode frame) {
        if (frame == null) {
            return "";
        }
        if (frame.has("error")) {
            return AuditJson.FRAME_KIND_ERROR;
        }
        if (frame.has("result") && frame.path("result").has("structuredContent")) {
            return AuditJson.FRAME_KIND_RESULT;
        }
        return "";
    }
}
