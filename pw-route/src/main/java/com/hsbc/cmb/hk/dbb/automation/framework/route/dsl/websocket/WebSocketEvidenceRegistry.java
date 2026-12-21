package com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket;

import com.hsbc.cmb.hk.dbb.automation.framework.common.reporting.ReportingBridgeRegistry;
import com.hsbc.cmb.hk.dbb.automation.framework.common.security.SensitiveDataSanitizer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLong;

/**
 * WebSocket 证据队列（按 context 隔离）。
 *
 * <p>事件线程只做<b>入队</b>：URL / 帧文本 / 关闭原因在入队前经 {@link SensitiveDataSanitizer} 脱敏，
 * 二进制只记长度、不记原始字节；报告桥只在 {@link #flush()} 中触碰（由测试主线程 / 场景收尾调用）。
 * 队列有界（{@link #MAX_ENTRIES}），防止事件风暴导致无界内存增长。</p>
 */
public final class WebSocketEvidenceRegistry {

    private static final Logger LOGGER = LoggerFactory.getLogger(WebSocketEvidenceRegistry.class);

    /** 单个 context 的待冲刷证据上限（超出丢弃最旧条目）。 */
    public static final int MAX_ENTRIES = 512;

    private static final Object LOCK = new Object();
    private static final IdentityHashMap<Object, WebSocketEvidenceRegistry> REGISTRIES = new IdentityHashMap<>();

    private final ConcurrentLinkedQueue<String> queue = new ConcurrentLinkedQueue<>();
    private final AtomicLong dropped = new AtomicLong(0L);

    private WebSocketEvidenceRegistry() {
    }

    /** 取 / 建指定 context 的证据队列。 */
    public static WebSocketEvidenceRegistry forContext(Object context) {
        Objects.requireNonNull(context, "context");
        synchronized (LOCK) {
            return REGISTRIES.computeIfAbsent(context, key -> new WebSocketEvidenceRegistry());
        }
    }

    /** 指定 context 的静态冲刷入口（无队列时 no-op）。 */
    public static void flush(Object context) {
        WebSocketEvidenceRegistry registry;
        synchronized (LOCK) {
            registry = REGISTRIES.get(context);
        }
        if (registry != null) {
            registry.flush();
        }
    }

    /** 移除指定 context 的队列（不冲刷；context 收尾时先 flush 再 clear）。 */
    public static void clearContext(Object context) {
        synchronized (LOCK) {
            REGISTRIES.remove(context);
        }
    }

    /** 记录连接建立事件。 */
    public void recordConnected(String url, boolean connectToServer) {
        enqueue("WS route url=" + sanitizeUrl(url) + " connectToServer=" + connectToServer);
    }

    /** 记录一帧入站消息（文本经 body 脱敏，二进制只记长度）。 */
    public void recordFrame(String url, WebSocketFrameView frame) {
        if (frame == null) {
            return;
        }
        String prefix = "WS frame url=" + sanitizeUrl(url) + " ";
        if (frame.isBinary()) {
            byte[] bytes = frame.binary();
            enqueue(prefix + "binaryBytes=" + (bytes == null ? 0 : bytes.length));
        } else {
            enqueue(prefix + "text=" + SensitiveDataSanitizer.sanitizeBody(frame.text()));
        }
    }

    /** 记录一个已执行动作（文本 / 关闭原因脱敏，二进制只记长度）。 */
    public void recordAction(String url, WebSocketAction action) {
        if (action == null) {
            return;
        }
        String prefix = "WS action url=" + sanitizeUrl(url) + " ";
        switch (action.kind()) {
            case SEND_TEXT -> enqueue(prefix + "sendText=" + SensitiveDataSanitizer.sanitizeBody(action.text()));
            case SEND_BINARY -> {
                byte[] bytes = action.binary();
                enqueue(prefix + "sendBinaryBytes=" + (bytes == null ? 0 : bytes.length));
            }
            case CLOSE -> enqueue(prefix + "close code=" + action.closeCode()
                    + " reason=" + SensitiveDataSanitizer.sanitizeBody(action.closeReason()));
            case CONNECT_TO_SERVER -> enqueue(prefix + "connectToServer");
            default -> enqueue(prefix + action.kind());
        }
    }

    /** 记录关闭事件（原因脱敏）。 */
    public void recordClose(String url, int code, String reason) {
        enqueue("WS close url=" + sanitizeUrl(url) + " code=" + code
                + " reason=" + SensitiveDataSanitizer.sanitizeBody(reason));
    }

    /** 记录业务 handler 异常（仅单行摘要，脱敏后入队）。 */
    public void recordIssue(String url, Throwable error) {
        String detail = error == null ? "unknown" : error.toString();
        enqueue("WS issue url=" + sanitizeUrl(url) + " " + SensitiveDataSanitizer.sanitizeLine(detail));
    }

    /**
     * 冲刷队列到报告桥（{@link com.hsbc.cmb.hk.dbb.automation.framework.common.reporting.ReportingBridge#attachEvidence(String)}）。
     *
     * <p>报告桥异常 / 未装配报告均不得影响调用方；本方法吞掉异常并留 debug。</p>
     */
    public void flush() {
        List<String> lines = new ArrayList<>();
        String line;
        while ((line = queue.poll()) != null) {
            lines.add(line);
        }
        long droppedCount = dropped.getAndSet(0L);
        if (droppedCount > 0L) {
            lines.add("WS evidence dropped=" + droppedCount);
        }
        if (lines.isEmpty()) {
            return;
        }
        try {
            ReportingBridgeRegistry.get().attachEvidence(String.join("\n", lines));
        } catch (Throwable t) {
            LOGGER.debug("[WebSocketRoute] evidence flush skipped: {}", t.toString());
        }
    }

    /** 仅供测试观察：当前待冲刷条数。 */
    public int pendingCountForTest() {
        return queue.size();
    }

    /** 仅供测试观察：已丢弃条数。 */
    public long droppedCountForTest() {
        return dropped.get();
    }

    private void enqueue(String rawLine) {
        String line = SensitiveDataSanitizer.sanitizeLogMessage(rawLine);
        if (queue.size() >= MAX_ENTRIES && queue.poll() != null) {
            dropped.incrementAndGet();
        }
        if (!queue.offer(line)) {
            dropped.incrementAndGet();
        }
    }

    private static String sanitizeUrl(String url) {
        return SensitiveDataSanitizer.sanitizeUrl(url);
    }

    /** 测试装配用：清空全部队列（不影响已登记句柄）。 */
    static void clearAllForTest() {
        synchronized (LOCK) {
            for (WebSocketEvidenceRegistry registry : Collections.unmodifiableCollection(REGISTRIES.values())) {
                registry.queue.clear();
                registry.dropped.set(0L);
            }
        }
    }
}
