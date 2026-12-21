package com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket;

import com.hsbc.cmb.hk.dbb.automation.framework.common.reporting.ReportingBridge;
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
 * WebSocket 证据队列（按 context 隔离，归属按 outcomeId 精确记录）。
 *
 * <p>事件线程只做<b>入队</b>：URL / 帧文本 / 关闭原因在入队前经 {@link SensitiveDataSanitizer} 脱敏，
 * 二进制只记长度、不记原始字节；报告桥只在 {@link #flush()} 中触碰（由测试主线程 / 场景收尾调用）。
 * 注册时捕获当前线程的 {@code outcomeId}，冲刷时走显式 id 重载，不依赖冲刷线程的 ThreadLocal，
 * 也不猜测"最近活动用例"。队列有界（{@link #MAX_ENTRIES}），防止事件风暴导致无界内存增长。</p>
 */
public final class WebSocketEvidenceRegistry {

    private static final Logger LOGGER = LoggerFactory.getLogger(WebSocketEvidenceRegistry.class);

    /** 单个 context 的待冲刷证据上限（超出丢弃最旧条目）。 */
    public static final int MAX_ENTRIES = 512;

    private static final Object LOCK = new Object();
    private static final IdentityHashMap<Object, WebSocketEvidenceRegistry> REGISTRIES = new IdentityHashMap<>();

    private final ConcurrentLinkedQueue<String> queue = new ConcurrentLinkedQueue<>();
    private final AtomicLong dropped = new AtomicLong(0L);
    private volatile String outcomeId;
    /** 关闭态由本实例锁保护；关闭后拒绝新证据入队，避免 flush 后产生无人认领的孤立条目。 */
    private boolean closed;

    private WebSocketEvidenceRegistry() {
    }

    /** 取 / 建指定 context 的证据队列，并捕获当前线程的 outcomeId。 */
    public static WebSocketEvidenceRegistry forContext(Object context) {
        return forContext(context, currentOutcomeId());
    }

    /** 取 / 建指定 context 的证据队列；显式 id 非空时更新归属（注册阶段在测试主线程调用）。 */
    public static WebSocketEvidenceRegistry forContext(Object context, String outcomeId) {
        Objects.requireNonNull(context, "context");
        synchronized (LOCK) {
            WebSocketEvidenceRegistry registry = REGISTRIES.computeIfAbsent(context, key -> new WebSocketEvidenceRegistry());
            if (outcomeId != null && !outcomeId.isBlank()) {
                registry.outcomeId = outcomeId;
            }
            return registry;
        }
    }

    /** 指定 context 的静态冲刷入口（无队列时 no-op）。 */
    public static void flush(Object context) {
        flush(context, null);
    }

    /** 指定 context 的冲刷入口；显式 id 优先于注册时捕获的 id。 */
    public static void flush(Object context, String outcomeId) {
        WebSocketEvidenceRegistry registry;
        synchronized (LOCK) {
            registry = REGISTRIES.get(context);
        }
        if (registry != null) {
            registry.flush(outcomeId);
        }
    }

    /** 关闭并冲刷指定 context 的队列：关闭后迟到回调不得再入队。 */
    public static void clearContext(Object context) {
        WebSocketEvidenceRegistry registry;
        synchronized (LOCK) {
            registry = REGISTRIES.remove(context);
        }
        if (registry != null) {
            registry.closeAndFlush();
        }
    }

    /** 记录连接建立事件（含页面请求的子协议快照）。 */
    public void recordConnected(WebSocketConnectionView connection, boolean connectToServer) {
        if (connection == null) {
            return;
        }
        enqueue("WS route url=" + sanitizeUrl(connection.url())
                + " protocols=" + sanitizeProtocols(connection.protocols())
                + " connectToServer=" + connectToServer);
    }

    /** 兼容旧调用：只传 URL 的连接建立事件。 */
    public void recordConnected(String url, boolean connectToServer) {
        recordConnected(WebSocketConnectionView.of(url, List.of()), connectToServer);
    }

    /** 记录一帧入站消息（文本经 body 脱敏，二进制只记长度）。 */
    public void recordFrame(String url, WebSocketFrameView frame) {
        recordFrame("WS frame", url, List.of(), frame);
    }

    /** 记录一帧 server → page 消息（含 server-side 连接 URL 与子协议）。 */
    public void recordServerFrame(WebSocketConnectionView connection, WebSocketFrameView frame) {
        if (connection == null) {
            return;
        }
        recordFrame("WS server frame", connection.url(), connection.protocols(), frame);
    }

    private void recordFrame(String title, String url, List<String> protocols, WebSocketFrameView frame) {
        if (frame == null) {
            return;
        }
        String prefix = title + " url=" + sanitizeUrl(url) + " protocols=" + sanitizeProtocols(protocols) + " ";
        if (frame.isBinary()) {
            byte[] bytes = frame.binary();
            enqueue(prefix + "binaryBytes=" + (bytes == null ? 0 : bytes.length));
        } else {
            enqueue(prefix + "text=" + SensitiveDataSanitizer.sanitizeBody(frame.text()));
        }
    }

    /** 记录一个已执行动作（文本 / 关闭原因脱敏，二进制只记长度，方向可见）。 */
    public void recordAction(String url, WebSocketAction action) {
        if (action == null) {
            return;
        }
        String prefix = "WS action url=" + sanitizeUrl(url) + " ";
        switch (action.kind()) {
            case SEND_TEXT -> enqueue(prefix + "sendText target=" + action.target()
                    + " value=" + SensitiveDataSanitizer.sanitizeBody(action.text()));
            case SEND_BINARY -> {
                byte[] bytes = action.binary();
                enqueue(prefix + "sendBinary target=" + action.target()
                        + " bytes=" + (bytes == null ? 0 : bytes.length));
            }
            case CLOSE -> enqueue(prefix + "close target=" + action.target()
                    + " code=" + action.closeCode()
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
     * 冲刷队列到报告桥（{@link ReportingBridge#attachEvidence(String, String)}）。
     *
     * <p>归属由注册时捕获，不依赖本线程 ThreadLocal；归属为空时<b>不挂任何用例</b>，
     * 也不回退到最近活动用例。报告桥异常 / 未装配报告均不得影响调用方；
     * 本方法吞掉异常并留 debug。</p>
     */
    public void flush(String explicitOutcomeId) {
        List<String> lines;
        synchronized (this) {
            if (closed) {
                return;
            }
            lines = drainLocked();
        }
        attach(lines, explicitOutcomeId);
    }

    /** 关闭后最后一次冲刷：与 enqueue 共享实例锁，关闭后的迟到帧一律拒绝。 */
    private void closeAndFlush() {
        List<String> lines;
        synchronized (this) {
            if (closed) {
                return;
            }
            closed = true;
            lines = drainLocked();
        }
        attach(lines, null);
    }

    private List<String> drainLocked() {
        List<String> lines = new ArrayList<>();
        String line;
        while ((line = queue.poll()) != null) {
            lines.add(line);
        }
        long droppedCount = dropped.getAndSet(0L);
        if (droppedCount > 0L) {
            lines.add("WS evidence dropped=" + droppedCount);
        }
        return lines;
    }

    private void attach(List<String> lines, String explicitOutcomeId) {
        if (lines.isEmpty()) {
            return;
        }
        String targetOutcome = explicitOutcomeId != null && !explicitOutcomeId.isBlank()
                ? explicitOutcomeId : outcomeId;
        if (targetOutcome == null || targetOutcome.isBlank()) {
            LOGGER.debug("[WebSocketRoute] evidence flush skipped: no outcomeId (text not attached)");
            return;
        }
        try {
            ReportingBridge bridge = ReportingBridgeRegistry.get();
            bridge.attachEvidence(targetOutcome, String.join("\n", lines));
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

    /** 仅供测试观察：注册时捕获的归属 id。 */
    public String outcomeIdForTest() {
        return outcomeId;
    }

    private void enqueue(String rawLine) {
        String line = SensitiveDataSanitizer.sanitizeLogMessage(rawLine);
        synchronized (this) {
            if (closed) {
                return;
            }
            if (queue.size() >= MAX_ENTRIES && queue.poll() != null) {
                dropped.incrementAndGet();
            }
            if (!queue.offer(line)) {
                dropped.incrementAndGet();
            }
        }
    }

    private static String currentOutcomeId() {
        try {
            return ReportingBridgeRegistry.get().currentOutcomeId();
        } catch (Throwable t) {
            LOGGER.debug("[WebSocketRoute] outcome capture skipped: {}", t.toString());
            return null;
        }
    }

    private static String sanitizeUrl(String url) {
        return SensitiveDataSanitizer.sanitizeUrl(url);
    }

    private static String sanitizeProtocols(List<String> protocols) {
        if (protocols == null || protocols.isEmpty()) {
            return "[]";
        }
        List<String> sanitized = protocols.stream()
                .map(value -> SensitiveDataSanitizer.sanitizeLine(value == null ? "" : value))
                .toList();
        return sanitized.toString();
    }

    /** 测试装配用：清空全部队列并复位关闭态（不影响已登记句柄）。 */
    static void clearAllForTest() {
        synchronized (LOCK) {
            for (WebSocketEvidenceRegistry registry : Collections.unmodifiableCollection(REGISTRIES.values())) {
                synchronized (registry) {
                    registry.queue.clear();
                    registry.dropped.set(0L);
                    registry.closed = false;
                }
            }
        }
    }
}
