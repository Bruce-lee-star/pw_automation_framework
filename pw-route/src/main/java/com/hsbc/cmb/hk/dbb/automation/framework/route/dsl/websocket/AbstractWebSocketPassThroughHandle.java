package com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket;

import com.hsbc.cmb.hk.dbb.automation.framework.common.security.SensitiveDataSanitizer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * WebSocket 透明透传句柄基类：连接真实服务端、双向帧默认透传、关闭事件转发、fail-open 记录与逻辑注销。
 *
 * <p>MONITOR / MODIFY / DELAY 共用同一条连接生命周期，只通过 {@link #onFrame} 与
 * {@link #decideFrame} 两个钩子区分“观察”“改写”与“延迟”；子类不接触 Playwright 原生类型。</p>
 *
 * <p>DELAY 的延迟队列属于本句柄：每个连接一个队列，单线程调度器保证同一连接内任务按到期时间顺序发送；
 * 逻辑关闭或连接关闭时取消全部/该连接的待发送帧，任务执行前再次检查 active 与连接 closed，避免迟到写入。</p>
 */
abstract class AbstractWebSocketPassThroughHandle implements WebSocketRouteHandle {

    protected final Logger logger = LoggerFactory.getLogger(getClass());
    protected static final int MAX_FAILURE_SNAPSHOTS = 64;

    protected final Object context;
    protected final WebSocketPassThroughOptions options;
    protected final WebSocketEvidenceRegistry evidence;
    protected final String globKey;
    protected final String globDisplay;

    private final AtomicBoolean active = new AtomicBoolean(true);
    private final AtomicInteger failureCount = new AtomicInteger(0);
    private final List<String> failures = new CopyOnWriteArrayList<>();
    /** 每条连接的原生 route / server route 强引用；连接关闭时移除。 */
    private final Set<RouteState> states = Collections.newSetFromMap(new IdentityHashMap<>());

    private final Object pendingLock = new Object();
    private final IdentityHashMap<RouteState, List<PendingDelay>> pendingByConnection = new IdentityHashMap<>();
    private ScheduledExecutorService delayScheduler;

    AbstractWebSocketPassThroughHandle(Object context, WebSocketPassThroughOptions options,
                                       WebSocketEvidenceRegistry evidence, Object glob) {
        this.context = Objects.requireNonNull(context, "context");
        this.options = Objects.requireNonNull(options, "options");
        this.evidence = Objects.requireNonNull(evidence, "evidence");
        Objects.requireNonNull(glob, "glob");
        this.globKey = glob instanceof java.util.regex.Pattern p ? p.pattern() : String.valueOf(glob);
        this.globDisplay = SensitiveDataSanitizer.sanitizeLine(globKey);
    }

    /** 句柄是否仍处于观察/改写/延迟态。 */
    public boolean isActive() {
        return active.get();
    }

    /** 本句柄累计 fail-open 次数；close 后仍可查询。 */
    public int failureCount() {
        return failureCount.get();
    }

    /** 最近失败摘要（已脱敏、最多 64 条）；不可变快照。 */
    public List<String> failures() {
        return List.copyOf(failures);
    }

    /** 断言没有发生任何 fail-open。 */
    public void assertNoFailures() {
        if (failureCount.get() <= 0) {
            return;
        }
        throw new AssertionError("WebSocket route handle failed open " + failureCount.get() + " time(s): "
                + String.join("; ", failures));
    }

    /**
     * 逻辑注销（幂等）。不 unroute；关闭延迟调度并取消所有待发送帧；后续帧恢复原样透传。
     */
    @Override
    public void close() {
        if (!active.compareAndSet(true, false)) {
            return;
        }
        WebSocketRouteRuntime.unregister(this);
        cancelAllPending();
        shutdownDelayScheduler();
        onLogicalClose();
        logger.debug("[WebSocketRoute] handle closed (logical unregister; forwarding continues)");
    }

    /** 当前尚未发送的延迟帧数（含正在等待调度的；close/连接关闭后归零）。 */
    public final int pendingDelayedFrames() {
        synchronized (pendingLock) {
            return pendingCountLocked();
        }
    }

    /** 由 GuardedDriverCall 回调入口调用（framework-internal；参数为原生 route）。 */
    final void onRoute(Object nativeRoute) {
        if (nativeRoute == null) {
            return;
        }
        WebSocketConnectionView connection;
        try {
            connection = WebSocketNativeSupport.connectionView(nativeRoute);
        } catch (Throwable t) {
            failOpen("unknown", t);
            return;
        }
        RouteState state = new RouteState(nativeRoute, connection);
        synchronized (states) {
            states.add(state);
        }
        boolean observing = active.get();
        try {
            if (observing) {
                if (options.captureEvidence()) {
                    evidence.recordConnected(connection, true);
                }
                onConnected(connection);
            }
            boolean allowed;
            try {
                allowed = options.connectPolicy().test(connection.url());
            } catch (Throwable policyFailure) {
                failOpen(connection.url(), policyFailure);
                closeNative(state.route, 1008, "connectPolicy rejected", connection.url());
                return;
            }
            if (!allowed) {
                failOpen(connection.url(), new SecurityException("connectToServer rejected by connectPolicy"));
                closeNative(state.route, 1008, "connectPolicy rejected", connection.url());
                return;
            }
            Object serverRoute = WebSocketNativeSupport.connectToServer(nativeRoute);
            if (serverRoute == null) {
                failOpen(connection.url(), new IllegalStateException("connectToServer returned null"));
                return;
            }
            state.serverRoute = serverRoute;
            state.serverConnection = WebSocketNativeSupport.connectionView(serverRoute);
            WebSocketNativeSupport.onMessage(nativeRoute, frame -> handleFrame(state, frame,
                    WebSocketDirection.PAGE_TO_SERVER));
            WebSocketNativeSupport.onMessage(serverRoute, frame -> handleFrame(state, frame,
                    WebSocketDirection.SERVER_TO_PAGE));
            WebSocketNativeSupport.onClose(nativeRoute,
                    (code, reason) -> onPageClose(state, code, reason));
            WebSocketNativeSupport.onClose(serverRoute,
                    (code, reason) -> onServerClose(state, code, reason));
        } catch (Throwable t) {
            failOpen(connection.url(), t);
        }
    }

    private void handleFrame(RouteState state, Object nativeFrame, WebSocketDirection direction) {
        if (nativeFrame == null) {
            return;
        }
        WebSocketConnectionView connection = direction == WebSocketDirection.SERVER_TO_PAGE
                && state.serverConnection != null ? state.serverConnection : state.connection;
        WebSocketFrameView view;
        try {
            view = WebSocketNativeSupport.toFrameView(connection, nativeFrame);
        } catch (Throwable t) {
            failOpen(connection.url(), t);
            return;
        }
        boolean observing = active.get();
        if (observing) {
            if (options.captureEvidence()) {
                if (direction == WebSocketDirection.SERVER_TO_PAGE) {
                    evidence.recordServerFrame(connection, view);
                } else {
                    evidence.recordFrame(connection.url(), view);
                }
            }
            try {
                onFrame(view, direction);
            } catch (Throwable t) {
                failOpen(view.url(), t);
            }
        }
        WebSocketFrameDecision decision = WebSocketFrameDecision.FORWARD;
        if (observing) {
            try {
                WebSocketFrameDecision candidate = decideFrame(view, direction);
                if (candidate != null) {
                    decision = candidate;
                }
            } catch (Throwable t) {
                failOpen(view.url(), t);
            }
        }
        applyDecision(state, view, direction, decision);
        if (observing) {
            try {
                afterFrame(view, direction, decision);
            } catch (Throwable t) {
                failOpen(view.url(), t);
            }
        }
    }

    private void applyDecision(RouteState state, WebSocketFrameView original,
                               WebSocketDirection direction, WebSocketFrameDecision decision) {
        if (decision.kind() == WebSocketFrameDecision.Kind.DROP) {
            return;
        }
        if (decision.kind() == WebSocketFrameDecision.Kind.DELAY) {
            scheduleDelayed(state, direction, decision.frame(), decision.delayMs(), original.url());
            return;
        }
        WebSocketFrameView outgoing = decision.kind() == WebSocketFrameDecision.Kind.REPLACE
                ? decision.replacement() : original;
        sendFrame(state, direction, outgoing, original.url());
    }

    private void scheduleDelayed(RouteState state, WebSocketDirection direction,
                                 WebSocketFrameView outgoing, long delayMs, String errorUrl) {
        if (delayMs <= 0L) {
            sendFrame(state, direction, outgoing, errorUrl);
            return;
        }
        if (!active.get() || state.closed.get()) {
            return;
        }
        boolean overflow = false;
        synchronized (pendingLock) {
            if (!active.get() || state.closed.get()) {
                return;
            }
            if (pendingCountLocked() >= options.maxPendingFrames()) {
                overflow = true;
            } else {
                PendingDelay pending = new PendingDelay();
                pendingByConnection.computeIfAbsent(state, key -> new ArrayList<>()).add(pending);
                if (delayScheduler == null) {
                    delayScheduler = newDelayScheduler();
                }
                pending.future = delayScheduler.schedule(
                        () -> runDelayed(state, direction, outgoing, pending, errorUrl),
                        delayMs, TimeUnit.MILLISECONDS);
                return;
            }
        }
        if (overflow) {
            failOpen(errorUrl, new IllegalStateException("WebSocket delay queue full (maxPendingFrames="
                    + options.maxPendingFrames() + ")"));
            sendFrame(state, direction, outgoing, errorUrl);
        }
    }

    private void runDelayed(RouteState state, WebSocketDirection direction, WebSocketFrameView outgoing,
                            PendingDelay pending, String errorUrl) {
        synchronized (pendingLock) {
            removePendingLocked(state, pending);
        }
        if (!active.get() || state.closed.get()) {
            return;
        }
        sendFrame(state, direction, outgoing, errorUrl);
    }

    private void sendFrame(RouteState state, WebSocketDirection direction,
                           WebSocketFrameView outgoing, String errorUrl) {
        WebSocketAction.Target target = direction == WebSocketDirection.PAGE_TO_SERVER
                ? WebSocketAction.Target.SERVER : WebSocketAction.Target.PAGE;
        Object route = target == WebSocketAction.Target.SERVER ? state.serverRoute : state.route;
        if (route == null) {
            if (active.get()) {
                failOpen(errorUrl, new IllegalStateException("target route unavailable: " + target));
            }
            return;
        }
        try {
            if (outgoing.isBinary()) {
                byte[] bytes = outgoing.binary();
                WebSocketNativeSupport.sendBinary(route, bytes == null ? new byte[0] : bytes);
            } else {
                WebSocketNativeSupport.sendText(route, outgoing.text() == null ? "" : outgoing.text());
            }
        } catch (Throwable t) {
            failOpen(errorUrl, t);
        }
    }

    private void onPageClose(RouteState state, Integer code, String reason) {
        if (!state.closed.compareAndSet(false, true)) {
            return;
        }
        cancelPendingForConnection(state);
        int closeCode = code == null ? 0 : code;
        boolean observing = active.get();
        if (observing && options.captureEvidence()) {
            evidence.recordClose(state.connection.url(), closeCode, reason);
        }
        if (observing) {
            onClosed(state.connection, closeCode, reason);
        }
        if (state.pageCloseForwarded.compareAndSet(false, true)) {
            state.serverCloseForwarded.set(true);
            if (state.serverRoute != null) {
                WebSocketConnectionView serverConnection = state.serverConnection == null
                        ? state.connection : state.serverConnection;
                closeNative(state.serverRoute, closeCode, reason, serverConnection.url());
            }
        }
        removeState(state);
    }

    private void onServerClose(RouteState state, Integer code, String reason) {
        if (!state.closed.compareAndSet(false, true)) {
            return;
        }
        cancelPendingForConnection(state);
        int closeCode = code == null ? 0 : code;
        WebSocketConnectionView connection = state.serverConnection == null
                ? state.connection : state.serverConnection;
        boolean observing = active.get();
        if (observing && options.captureEvidence()) {
            evidence.recordClose(connection.url(), closeCode, reason);
        }
        if (observing) {
            onClosed(connection, closeCode, reason);
        }
        if (state.serverCloseForwarded.compareAndSet(false, true)) {
            state.pageCloseForwarded.set(true);
            closeNative(state.route, closeCode, reason, connection.url());
        }
        removeState(state);
    }

    private ScheduledExecutorService newDelayScheduler() {
        ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(1, runnable -> {
            Thread thread = new Thread(runnable,
                    "ws-route-delay-" + Integer.toHexString(System.identityHashCode(this)));
            thread.setDaemon(true);
            return thread;
        });
        executor.setRemoveOnCancelPolicy(true);
        return executor;
    }

    private int pendingCountLocked() {
        int count = 0;
        for (List<PendingDelay> list : pendingByConnection.values()) {
            count += list.size();
        }
        return count;
    }

    private void cancelAllPending() {
        List<PendingDelay> snapshot = new ArrayList<>();
        synchronized (pendingLock) {
            for (List<PendingDelay> list : pendingByConnection.values()) {
                snapshot.addAll(list);
            }
            pendingByConnection.clear();
        }
        cancelPending(snapshot);
    }

    private void cancelPendingForConnection(RouteState state) {
        List<PendingDelay> snapshot;
        synchronized (pendingLock) {
            snapshot = pendingByConnection.remove(state);
        }
        if (snapshot != null) {
            cancelPending(snapshot);
        }
    }

    private void cancelPending(List<PendingDelay> pending) {
        for (PendingDelay item : pending) {
            ScheduledFuture<?> future = item.future;
            if (future != null) {
                future.cancel(false);
            }
        }
    }

    private void removePendingLocked(RouteState state, PendingDelay pending) {
        List<PendingDelay> list = pendingByConnection.get(state);
        if (list == null) {
            return;
        }
        list.remove(pending);
        if (list.isEmpty()) {
            pendingByConnection.remove(state);
        }
    }

    private void shutdownDelayScheduler() {
        ScheduledExecutorService scheduler;
        synchronized (pendingLock) {
            scheduler = delayScheduler;
            delayScheduler = null;
        }
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
    }

    private void closeNative(Object route, int code, String reason, String url) {
        try {
            WebSocketNativeSupport.close(route, code, reason);
        } catch (Throwable t) {
            failOpen(url, t);
        }
    }

    private void removeState(RouteState state) {
        synchronized (states) {
            states.remove(state);
        }
    }

    protected final void failOpen(String url, Throwable error) {
        String safeUrl = SensitiveDataSanitizer.sanitizeUrl(url);
        String safeDetail = SensitiveDataSanitizer.sanitizeLine(error == null ? "unknown" : error.toString());
        failureCount.incrementAndGet();
        if (failures.size() < MAX_FAILURE_SNAPSHOTS) {
            failures.add("url=" + safeUrl + " " + safeDetail);
        }
        logger.debug("[WebSocketRoute] handle failed open for url={}: {}", safeUrl, safeDetail);
        if (options.captureEvidence()) {
            evidence.recordIssue(url, error);
        }
    }

    /** 子类逻辑注销时清理自身注册表/唤醒等待者；基类已保证 close() 幂等。 */
    protected void onLogicalClose() {
    }

    /** 连接已建立且句柄仍处于观察态。 */
    protected void onConnected(WebSocketConnectionView connection) {
    }

    /** 收到入站帧且句柄仍处于观察态（已记录证据，尚未转发）。 */
    protected void onFrame(WebSocketFrameView frame, WebSocketDirection direction) {
    }

    /** 返回本帧处理决策；默认原样透传。 */
    protected WebSocketFrameDecision decideFrame(WebSocketFrameView frame, WebSocketDirection direction) {
        return WebSocketFrameDecision.FORWARD;
    }

    /** 帧转发/丢弃/调度完成后的钩子（MONITOR 用于 autoStop；异常已由基类 fail-open 捕获）。 */
    protected void afterFrame(WebSocketFrameView frame, WebSocketDirection direction,
                              WebSocketFrameDecision decision) {
    }

    /** 连接关闭（已记录证据，关闭事件尚未转发）。 */
    protected void onClosed(WebSocketConnectionView connection, int code, String reason) {
    }

    /** 构造延迟决策的便捷入口（package-private 决策类型不暴露给 DSL）。 */
    protected final WebSocketFrameDecision delay(long delayMs, WebSocketFrameView frame) {
        return WebSocketFrameDecision.delay(delayMs, frame);
    }

    /** 每条 WebSocket 连接的私有状态。 */
    private static final class RouteState {

        private final Object route;
        private final WebSocketConnectionView connection;
        private volatile Object serverRoute;
        private volatile WebSocketConnectionView serverConnection;
        private final AtomicBoolean pageCloseForwarded = new AtomicBoolean(false);
        private final AtomicBoolean serverCloseForwarded = new AtomicBoolean(false);
        private final AtomicBoolean closed = new AtomicBoolean(false);

        private RouteState(Object route, WebSocketConnectionView connection) {
            this.route = route;
            this.connection = Objects.requireNonNull(connection, "connection");
        }
    }

    /** 待发送的延迟帧任务。 */
    private static final class PendingDelay {

        private volatile ScheduledFuture<?> future;
    }
}