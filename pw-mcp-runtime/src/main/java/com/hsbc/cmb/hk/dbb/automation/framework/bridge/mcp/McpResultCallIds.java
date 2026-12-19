package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolCallRequest;

import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 结果帧 → 唯一调用票据的登记表。
 *
 * <p>写出侧拿到结果帧后 {@link #take(JsonNode)} 一次取走票据，用于把
 * 预算拒绝/交付失败与控制面审计配对。表条目按对象身份寻址，并用条数与估算字节两道闸
 * 兜底异常路径的长期累积；账本与表同锁维护，避免淘汰时算出负预算。</p>
 */
final class McpResultCallIds {

    static final int MAX_RESULT_CALL_IDS = 1024;
    static final long MAX_RESULT_RETAINED_BYTES = 32L * 1024 * 1024;

    private static final Map<IdentityFrameKey, Ticket> REGISTRY = new LinkedHashMap<>();
    private static long retainedBytes;

    private McpResultCallIds() {
    }

    /** 只按对象身份比较的键；{@link LinkedHashMap} 仅负责保留登记顺序。 */
    private static final class IdentityFrameKey {
        private final JsonNode frame;

        private IdentityFrameKey(JsonNode frame) {
            this.frame = frame;
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof IdentityFrameKey key && key.frame == frame;
        }

        @Override
        public int hashCode() {
            return System.identityHashCode(frame);
        }
    }

    private record Ticket(String callId, long bytes) {
    }

    /** 结果帧与唯一调用票据绑定；写出侧取走后即失效。 */
    static void register(JsonNode frame, ToolCallRequest request) {
        String callId = request == null ? null : request.attribute("_callId");
        if (frame == null || callId == null || callId.isBlank()) {
            return;
        }
        long bytes = framePayloadBytes(frame);
        boolean overflowed = false;
        synchronized (REGISTRY) {
            // 正常路径每帧都会取走；这里只兜底防止异常路径长期累积——条数与字节两道闸都要守住。
            while (!REGISTRY.isEmpty()
                    && (REGISTRY.size() >= MAX_RESULT_CALL_IDS
                    || retainedBytes + bytes > MAX_RESULT_RETAINED_BYTES)) {
                Iterator<Map.Entry<IdentityFrameKey, Ticket>> oldest = REGISTRY.entrySet().iterator();
                Map.Entry<IdentityFrameKey, Ticket> evicted = oldest.next();
                retainedBytes -= evicted.getValue().bytes();
                oldest.remove();
                overflowed = true;
            }
            REGISTRY.put(new IdentityFrameKey(frame), new Ticket(callId, bytes));
            retainedBytes += bytes;
        }
        //  stderr 是阻塞式 I/O，不能持注册表锁写，否则会连带卡住其他帧的登记/取用。
        if (overflowed) {
            McpProtocol.diagWarn("result call-id registry overflowed; evicted the oldest ticket");
        }
    }

    /** 取走结果帧对应的调用票据；同一帧只返回一次。 */
    static String take(JsonNode frame) {
        if (frame == null) {
            return null;
        }
        synchronized (REGISTRY) {
            Ticket ticket = REGISTRY.remove(new IdentityFrameKey(frame));
            if (ticket == null) {
                return null;
            }
            retainedBytes -= ticket.bytes();
            if (retainedBytes < 0) {
                //  账本与表同锁维护；出现负数说明有不配对的释放，归零而不是让后续淘汰算出负预算。
                retainedBytes = 0;
            }
            return ticket.callId();
        }
    }

    /** 当前登记表占用的估算字节；供单测断言"异常路径不会无限留帧"。 */
    static long retainedBytes() {
        synchronized (REGISTRY) {
            return retainedBytes;
        }
    }

    /**
     * 结果帧的估算负载字节：数 {@code result.content[*].text} 与 {@code result.structuredContent}
     * 里的全部文本，不为量大小而序列化整个节点。
     *
     * <p>只数 {@code content} 会低估：快照类结果的主要体积在 {@code structuredContent} 里，
     * 漏算等于给字节闸留了个后门。</p>
     */
    private static long framePayloadBytes(JsonNode frame) {
        JsonNode result = frame.path("result");
        long total = 0;
        JsonNode content = result.path("content");
        if (content.isArray()) {
            for (JsonNode item : content) {
                total += textBytes(item.get("text"));
            }
        }
        return total + textBytes(result.get("structuredContent"));
    }

    /**
     * 递归累计节点里的文本 <b>UTF-8 字节数</b>；不为"量大小"把整棵子树序列化一遍。
     *
     * <p>{@code String.length()} 数的是 UTF-16 码元：中文 1 个码元占 3 字节，emoji 代理对 2 个码元占
     * 4 字节。按码元累计会让 32MB 字节闸在中文结果下实际放到约 96MB。</p>
     */
    private static long textBytes(JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return 0;
        }
        if (node.isTextual()) {
            return node.asText().getBytes(StandardCharsets.UTF_8).length;
        }
        if (node.isContainerNode()) {
            long total = 0;
            for (JsonNode child : node) {
                total += textBytes(child);
            }
            return total;
        }
        return node.asText("").getBytes(StandardCharsets.UTF_8).length;
    }
}
