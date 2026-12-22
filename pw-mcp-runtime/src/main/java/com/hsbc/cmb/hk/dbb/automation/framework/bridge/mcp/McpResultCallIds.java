package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolCallRequest;

import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 结果帧 → 唯一调用票据的登记表。
 *
 * <p>写出侧拿到结果帧后 {@link #registerFrame(JsonNode, ToolCallRequest)} 一次登记票据，
 * 交付侧 {@link #takeFrame(JsonNode)} 一次取走，用于把预算拒绝/交付失败与控制面审计配对。
 * 表条目按<b>对象身份</b>寻址：键持有的是帧的 {@link WeakReference}，哈希取自
 * {@link System#identityHashCode(Object)}，相等判断走 referent 的引用相等，绝不用 Jackson 的
 * 结构 {@code equals}（内容相同的两帧必须算两个身份）。帧被 GC 后由 {@link ReferenceQueue}
 * 回收条目并同步扣减 retainedBytes 账本，避免异常路径长期强引用整棵结果树。</p>
 *
 * <p><b>每实例一份</b>：注册表不再是进程级 static——组合根（真实运行入口）为每个桥创建并
 * 注入一个实例，与 {@link ProtocolLimiters} 一样，避免同一 JVM 两个桥共享滞留预算。
 * 静态 {@link #register}/{@link #take}/{@link #retainedBytes()} 仅作为无组合根的测试/工具路径
 * 委托到 {@link #shared()}，生产分发循环一律用注入的实例方法。</p>
 */
final class McpResultCallIds {

    static final int MAX_RESULT_CALL_IDS = 1024;
    static final long MAX_RESULT_RETAINED_BYTES = 32L * 1024 * 1024;

    /** 无组合根路径（单测/工具）的默认实例；生产每条桥各建一个。 */
    private static final McpResultCallIds SHARED = new McpResultCallIds();

    private final Registry registry = new Registry();

    /** 供旧的无组合根调用点委托；生产路径必须显式注入自己的实例。 */
    static McpResultCallIds shared() {
        return SHARED;
    }

    // ---- 静态委托：兼容没有组合根的调用点（遗留单测与工具入口） ----

    static void register(JsonNode frame, ToolCallRequest request) {
        SHARED.registerFrame(frame, request);
    }

    static String take(JsonNode frame) {
        return SHARED.takeFrame(frame);
    }

    static long retainedBytes() {
        return SHARED.retainedBytesOf();
    }

    // ---- 实例 API：组合根创建并注入，每个桥实例独立预算 ----

    /** 结果帧与唯一调用票据绑定；写出侧取走后即失效。 */
    void registerFrame(JsonNode frame, ToolCallRequest request) {
        String callId = request == null ? null : request.attribute("_callId");
        if (frame == null || callId == null || callId.isBlank()) {
            return;
        }
        long bytes = framePayloadBytes(frame);
        boolean overflowed = false;
        synchronized (registry) {
            registry.expungeStale();
            IdentityFrameKey key = new IdentityFrameKey(frame, registry.queue);
            //  同一帧若被重复登记，先退掉旧账本，避免 retainedBytes 越记越多。
            Ticket previous = registry.entries.get(key);
            if (previous != null) {
                registry.retainedBytes -= previous.bytes();
                registry.clampLedger();
            }
            //  正常路径每帧都会取走；这里只兜底防止异常路径长期累积——条数与字节两道闸都要守住。
            while (!registry.entries.isEmpty()
                    && (registry.entries.size() >= MAX_RESULT_CALL_IDS
                    || registry.retainedBytes + bytes > MAX_RESULT_RETAINED_BYTES)) {
                Iterator<Map.Entry<IdentityFrameKey, Ticket>> oldest = registry.entries.entrySet().iterator();
                Map.Entry<IdentityFrameKey, Ticket> evicted = oldest.next();
                registry.retainedBytes -= evicted.getValue().bytes();
                registry.clampLedger();
                oldest.remove();
                overflowed = true;
            }
            registry.entries.put(key, new Ticket(callId, bytes));
            registry.retainedBytes += bytes;
        }
        //  stderr 是阻塞式 I/O，不能持注册表锁写，否则会连带卡住其他帧的登记/取用。
        if (overflowed) {
            McpProtocol.diagWarn("result call-id registry overflowed; evicted the oldest ticket");
        }
    }

    /** 取走结果帧对应的调用票据；同一帧只返回一次。 */
    String takeFrame(JsonNode frame) {
        if (frame == null) {
            return null;
        }
        synchronized (registry) {
            registry.expungeStale();
            Ticket ticket = registry.entries.remove(new IdentityFrameKey(frame, registry.queue));
            if (ticket == null) {
                return null;
            }
            registry.retainedBytes -= ticket.bytes();
            registry.clampLedger();
            return ticket.callId();
        }
    }

    /** 当前登记表占用的估算字节；供单测断言"异常路径不会无限留帧"。 */
    long retainedBytesOf() {
        synchronized (registry) {
            registry.expungeStale();
            return registry.retainedBytes;
        }
    }

    /** 当前登记条目数（供账本契约测试）。 */
    int size() {
        synchronized (registry) {
            registry.expungeStale();
            return registry.entries.size();
        }
    }

    /** 已回收的弱引用条数（仅供测试断言过期条目确实被清理）。 */
    int expungedCount() {
        synchronized (registry) {
            return registry.expunged;
        }
    }

    /** 每实例状态：弱引用身份表 + 引用队列 + 字节账本；三者同锁维护。 */
    private static final class Registry {
        private final ReferenceQueue<JsonNode> queue = new ReferenceQueue<>();
        /** LinkedHashMap 只负责保留登记顺序；键本身才是身份判据。 */
        private final Map<IdentityFrameKey, Ticket> entries = new LinkedHashMap<>();
        private long retainedBytes;
        private int expunged;

        void expungeStale() {
            Reference<? extends JsonNode> stale;
            while ((stale = queue.poll()) != null) {
                Ticket removed = entries.remove(stale);
                if (removed != null) {
                    retainedBytes -= removed.bytes();
                    clampLedger();
                }
                expunged++;
            }
        }

        void clampLedger() {
            if (retainedBytes < 0) {
                //  账本与表同锁维护；出现负数说明有不配对的释放，归零而不是让后续淘汰算出负预算。
                retainedBytes = 0;
            }
        }
    }

    /**
     * 弱引用身份键：继承 {@link WeakReference} 以便进入 {@link ReferenceQueue} 被清理；
     * {@code hashCode} 用 {@link System#identityHashCode(Object)}，{@code equals} 用 referent 的
     * 引用相等。哈希碰撞不会让两帧共享身份，且两帧内容相同也不算同一身份。
     */
    private static final class IdentityFrameKey extends WeakReference<JsonNode> {
        private final int hash;

        private IdentityFrameKey(JsonNode frame, ReferenceQueue<JsonNode> queue) {
            super(frame, queue);
            this.hash = System.identityHashCode(frame);
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object other) {
            if (this == other) {
                return true;
            }
            if (!(other instanceof IdentityFrameKey key)) {
                return false;
            }
            JsonNode mine = get();
            //  引用相等；双方都已失效（null）时也不相等，避免两个过期键互相命中。
            return mine != null && mine == key.get();
        }
    }

    private record Ticket(String callId, long bytes) {
    }

    /** 结果帧的估算负载字节：数 {@code result.content[*].text} 与 {@code result.structuredContent} 里的全部文本。 */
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

    /** 递归累计节点里的文本 UTF-8 字节数；不为"量大小"把整棵子树序列化一遍。 */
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
