package com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket;

import com.hsbc.cmb.hk.dbb.automation.framework.common.security.SensitiveDataSanitizer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * WebSocket mock 注册句柄（框架自有类型，公开签名不含 Playwright 类型）。
 *
 * <p>Playwright 1.65 没有单条 WebSocket route 注销 API，故 {@link #close()} 是<b>逻辑注销</b>：
 * 幂等置 {@code active=false}、从 {@link WebSocketMockHandleRegistry} 摘除、释放原生 route 强引用；
 * <b>绝不调用 {@code unrouteAll()}</b>，也不关闭 HTTP route。close 之后所有残留回调一律 no-op。</p>
 *
 * <p>方向语义：page-side route 的 send/close 作用于页面，server-side route 的 send/close 作用于真实服务端；
 * {@link WebSocketAction.Target} 由动作显式声明，框架只经 {@link WebSocketNativeSupport} 映射。</p>
 */
public final class WebSocketMockHandle implements WebSocketRouteHandle {

    private static final Logger LOGGER = LoggerFactory.getLogger(WebSocketMockHandle.class);
    private static final int MAX_FAILURE_SNAPSHOTS = 64;

    private final Object context;
    private final WebSocketMockOptions options;
    private final WebSocketMockHandler handler;
    private final WebSocketEvidenceRegistry evidence;
    private final String globKey;
    private final String globDisplay;
    private final AtomicBoolean active = new AtomicBoolean(true);
    /** fail-open 次数（回调异常 / 目标 route 不可用 / connectToServer 失败等），close 后仍保留供断言。 */
    private final AtomicInteger failureCount = new AtomicInteger(0);
    private final List<String> failures = new CopyOnWriteArrayList<>();
    /** 持有每条连接的原生 route / server route 强引用，直到 handle close，避免 native object collected。 */
    private final Set<RouteState> states = Collections.newSetFromMap(new IdentityHashMap<>());

    WebSocketMockHandle(Object context, WebSocketMockOptions options,
                        WebSocketMockHandler handler, WebSocketEvidenceRegistry evidence, Object glob) {
        this.context = Objects.requireNonNull(context, "context");
        this.options = Objects.requireNonNull(options, "options");
        this.handler = handler;
        this.evidence = Objects.requireNonNull(evidence, "evidence");
        Objects.requireNonNull(glob, "glob");
        this.globKey = glob instanceof java.util.regex.Pattern p ? p.pattern() : String.valueOf(glob);
        this.globDisplay = SensitiveDataSanitizer.sanitizeLine(globKey);
    }

    /** 注册用 glob 的原始键（String glob 或 Pattern.pattern()；供冲突诊断）。 */
    String globKey() {
        return globKey;
    }

    /** 是否配置了动态业务 handler（没有 handler 时 mock server 首帧直接透传给页面）。 */
    boolean hasHandler() {
        return handler != null;
    }

    /** 脱敏后的 glob 展示字符串。 */
    String globDisplay() {
        return globDisplay;
    }

    /** 句柄是否仍在生效。 */
    public boolean isActive() {
        return active.get();
    }

    /** 本句柄累计 fail-open 次数；close 后仍可查询，避免 try-with-resources 关闭后才断言拿不到数据。 */
    public int failureCount() {
        return failureCount.get();
    }

    /** 最近失败摘要（已脱敏、最多保留 64 条）；不可变快照。 */
    public List<String> failures() {
        return List.copyOf(failures);
    }

    /**
     * 断言本句柄没有发生任何 fail-open。
     *
     * <p>WebSocket 回调在 Playwright 事件线程执行，框架默认 fail-open 避免驱动线程被业务异常打断；
     * 测试在收尾/关键步骤后调用本方法可防止“mock 没生效但用例假通过”。</p>
     */
    public void assertNoFailures() {
        if (failureCount.get() <= 0) {
            return;
        }
        throw new AssertionError("WebSocket mock failed open " + failureCount.get() + " time(s): "
                + String.join("; ", failures));
    }

    /**
 * 逻辑注销（幂等）。不 unroute、不关闭已有 WebSocket；只让本句柄不再执行 mock 能力：
 * 同 Context 唯一原生 dispatcher 新建连接不再选中本句柄并退化为透明透传；已建立且连接过真实服务端的
 * handler 连接改为双向透传。无 handler 的静态 mock 连接释放原生强引用。
 */
    @Override
    public void close() {
        if (!active.compareAndSet(true, false)) {
            return;
        }
        WebSocketRouteRuntime.unregister(this);
        if (handler == null) {
            synchronized (states) {
                for (RouteState state : states) {
                    state.releaseNativeReferences();
                }
                states.clear();
            }
        }
        WebSocketMockHandleRegistry.remove(context, this);
        LOGGER.debug("[WebSocketRoute] mock handle closed (logical unregister; native routes intentionally kept)");
    }

    /** 由 GuardedDriverCall 回调入口调用（framework-internal；参数为原生 route，公开签名仍是 Object）。 */
    void onRoute(Object nativeRoute) {
        if (nativeRoute == null) {
            return;
        }
        if (!active.get()) {
            passThroughClosed(nativeRoute);
            return;
        }
        WebSocketConnectionView connection = WebSocketNativeSupport.connectionView(nativeRoute);
        RouteState state = new RouteState(nativeRoute, connection);
        synchronized (states) {
            if (!active.get()) {
                return;
            }
            states.add(state);
        }
        try {
            if (captureEvidence()) {
                evidence.recordConnected(connection, options.connectToServer());
            }
            if (options.reject()) {
                performClose(state, options.closeCode(), options.closeReason(), WebSocketAction.Target.PAGE);
                return;
            }
            if (options.connectToServer()) {
                connectToServer(state);
            }
            for (WebSocketAction action : options.startupActions()) {
                if (!active.get()) {
                    return;
                }
                perform(state, action);
            }
            if (handler != null) {
                WebSocketNativeSupport.onMessage(state.route, frame -> onPageMessage(state, frame));
                WebSocketNativeSupport.onClose(state.route, (code, reason) -> onClose(state, code, reason));
            }
        } catch (Throwable t) {
            failOpen(state.connection.url(), t);
        }
    }

    /** page → server 帧回调：业务 handler 异常 fail-open；只做快照 + 快速动作，绝不回抛到事件线程。 */
    private void onPageMessage(RouteState state, Object nativeFrame) {
        if (handler == null) {
            return;
        }
        WebSocketFrameView view;
        try {
            view = WebSocketNativeSupport.toFrameView(state.connection, nativeFrame);
        } catch (Throwable t) {
            if (active.get()) {
                failOpen(state.connection.url(), t);
            }
            return;
        }
        if (!active.get()) {
            forwardClosed(state, view, WebSocketAction.Target.SERVER);
            return;
        }
        if (captureEvidence()) {
            evidence.recordFrame(state.connection.url(), view);
        }
        WebSocketMockReply reply;
        try {
            reply = handler.onMessage(view);
        } catch (Throwable t) {
            failOpen(state.connection.url(), t);
            return;
        }
        if (reply == null) {
            // 注册 onMessage 后 Playwright 停止自动转发；默认语义由框架补回归服务端。
            forward(state, view, WebSocketAction.Target.SERVER);
            return;
        }
        performReply(state, reply);
    }

    /** server → page 帧回调：默认转发到页面；业务 reply 可改写 / 丢弃 / 定向发送。 */
    private void onServerMessage(RouteState state, Object nativeFrame) {
        if (handler == null) {
            return;
        }
        WebSocketConnectionView connection = state.serverConnection == null
                ? state.connection : state.serverConnection;
        WebSocketFrameView view;
        try {
            view = WebSocketNativeSupport.toFrameView(connection, nativeFrame);
        } catch (Throwable t) {
            if (active.get()) {
                failOpen(connection.url(), t);
            }
            return;
        }
        if (!active.get()) {
            forwardClosed(state, view, WebSocketAction.Target.PAGE);
            return;
        }
        if (captureEvidence()) {
            evidence.recordServerFrame(connection, view);
        }
        WebSocketMockReply reply;
        try {
            reply = handler.onServerMessage(connection, view);
        } catch (Throwable t) {
            failOpen(connection.url(), t);
            return;
        }
        if (reply == null) {
            // 注册 server-side onMessage 后自动转发停止；默认语义由框架补回归页面。
            forward(state, view, WebSocketAction.Target.PAGE);
            return;
        }
        performReply(state, reply);
    }

    private void performReply(RouteState state, WebSocketMockReply reply) {
        for (WebSocketAction action : reply.actions()) {
            if (!active.get()) {
                return;
            }
            try {
                perform(state, action);
            } catch (Throwable t) {
                failOpen(state.connection.url(), t);
                return;
            }
        }
    }

    /** 未显式回复时按帧内容补做默认转发（目标路由不存在则 no-op）。 */
    private void forward(RouteState state, WebSocketFrameView view, WebSocketAction.Target target) {
        if (view == null) {
            return;
        }
        WebSocketAction action;
        if (view.isBinary()) {
            byte[] bytes = view.binary();
            action = target == WebSocketAction.Target.SERVER
                    ? WebSocketAction.sendBinaryToServer(bytes == null ? new byte[0] : bytes)
                    : WebSocketAction.sendBinaryToPage(bytes == null ? new byte[0] : bytes);
        } else {
            String text = view.text() == null ? "" : view.text();
            action = target == WebSocketAction.Target.SERVER
                    ? WebSocketAction.sendTextToServer(text)
                    : WebSocketAction.sendTextToPage(text);
        }
        try {
            perform(state, action);
        } catch (Throwable t) {
            failOpen(state.connection.url(), t);
        }
    }

    /** 逻辑关闭后的透明透传：不受 active 闸门限制，也不累计失败计数。 */
    private void forwardClosed(RouteState state, WebSocketFrameView view, WebSocketAction.Target target) {
        if (view == null) {
            return;
        }
        Object route = routeFor(state, target);
        if (route == null) {
            return;
        }
        try {
            if (view.isBinary()) {
                byte[] bytes = view.binary();
                WebSocketNativeSupport.sendBinary(route, bytes == null ? new byte[0] : bytes);
            } else {
                WebSocketNativeSupport.sendText(route, view.text() == null ? "" : view.text());
            }
        } catch (Throwable t) {
            LOGGER.trace("[WebSocketRoute] closed mock fallback forward ignored: {}", t.toString());
        }
    }

    /** 已关闭 handle 的残留原生 handler：新连接直接连接真实服务端并双向透传。 */
    private void passThroughClosed(Object nativeRoute) {
        WebSocketConnectionView connection;
        Object serverRoute;
        WebSocketConnectionView serverConnection;
        try {
            connection = WebSocketNativeSupport.connectionView(nativeRoute);
            serverRoute = WebSocketNativeSupport.connectToServer(nativeRoute);
            if (serverRoute == null) {
                return;
            }
            serverConnection = WebSocketNativeSupport.connectionView(serverRoute);
        } catch (Throwable t) {
            LOGGER.trace("[WebSocketRoute] closed mock pass-through setup ignored: {}", t.toString());
            return;
        }
        try {
            WebSocketNativeSupport.onMessage(nativeRoute, frame -> forwardClosed(
                    connection, frame, serverRoute));
            WebSocketNativeSupport.onMessage(serverRoute, frame -> forwardClosed(
                    serverConnection, frame, nativeRoute));
            WebSocketNativeSupport.onClose(nativeRoute,
                    (code, reason) -> closeClosed(serverRoute, code, reason));
            WebSocketNativeSupport.onClose(serverRoute,
                    (code, reason) -> closeClosed(nativeRoute, code, reason));
        } catch (Throwable t) {
            LOGGER.trace("[WebSocketRoute] closed mock pass-through wiring ignored: {}", t.toString());
        }
    }

    private static void forwardClosed(WebSocketConnectionView connection, Object nativeFrame, Object route) {
        try {
            WebSocketFrameView view = WebSocketNativeSupport.toFrameView(connection, nativeFrame);
            if (view.isBinary()) {
                byte[] bytes = view.binary();
                WebSocketNativeSupport.sendBinary(route, bytes == null ? new byte[0] : bytes);
            } else {
                WebSocketNativeSupport.sendText(route, view.text() == null ? "" : view.text());
            }
        } catch (Throwable t) {
            LOGGER.trace("[WebSocketRoute] closed mock pass-through frame ignored: {}", t.toString());
        }
    }

    private static void closeClosed(Object route, Integer code, String reason) {
        try {
            WebSocketNativeSupport.close(route, code == null ? 1000 : code, reason == null ? "" : reason);
        } catch (Throwable t) {
            LOGGER.trace("[WebSocketRoute] closed mock pass-through close ignored: {}", t.toString());
        }
    }

    /** 关闭回调：业务 onClose 可选且异常 fail-open；关闭后清理连接状态并转发关闭到对端。 */
    private void onClose(RouteState state, Integer code, String reason) {
        if (!state.closed.compareAndSet(false, true)) {
            return;
        }
        boolean wasActive = active.get();
        if (wasActive && handler != null) {
            int closeCode = code == null ? 0 : code;
            if (captureEvidence()) {
                evidence.recordClose(state.connection.url(), closeCode, reason);
            }
            try {
                handler.onClose(closeCode, reason);
            } catch (Throwable t) {
                failOpen(state.connection.url(), t);
            }
        }
        synchronized (states) {
            states.remove(state);
        }
        if (!wasActive) {
            Object serverRoute = state.serverRoute;
            state.releaseNativeReferences();
            if (serverRoute != null) {
                closeClosed(serverRoute, code, reason);
            }
        }
    }

    /** 动作映射：所有原生调用都在这里完成，业务只看到框架动作。 */
    private void perform(RouteState state, WebSocketAction action) {
        if (!active.get() || action == null) {
            return;
        }
        switch (action.kind()) {
            case SEND_TEXT -> send(state, action, action.text(), null);
            case SEND_BINARY -> send(state, action, null, action.binary());
            case CLOSE -> performClose(state, action.closeCode(), action.closeReason(), action.target());
            case CONNECT_TO_SERVER -> connectToServer(state);
            default -> LOGGER.debug("[WebSocketRoute] unknown action kind ignored: {}", action.kind());
        }
    }

    /** 按动作方向选择 page-side / server-side route；未连接服务端时 fail-open，不外抛。 */
    private void send(RouteState state, WebSocketAction action, String text, byte[] binary) {
        WebSocketAction.Target target = action.target();
        Object route = routeFor(state, target);
        if (route == null) {
            failOpen(state.connection.url(), new IllegalStateException("target route unavailable: " + target));
            return;
        }
        if (text != null) {
            WebSocketNativeSupport.sendText(route, text);
        } else {
            WebSocketNativeSupport.sendBinary(route, binary == null ? new byte[0] : binary);
        }
        recordAction(state.connection.url(), action);
    }

    /** connectToServer 每条连接最多一次（静态配置 + 动态动作共用同一 CAS 闸门）。 */
    private void connectToServer(RouteState state) {
        if (!active.get() || !state.connected.compareAndSet(false, true)) {
            return;
        }
        String targetUrl = state.connection.url();
        boolean allowed;
        try {
            allowed = options.connectPolicy().test(targetUrl);
        } catch (Throwable policyFailure) {
            failOpen(targetUrl, policyFailure);
            performClose(state, options.closeCode(), options.closeReason(), WebSocketAction.Target.PAGE);
            return;
        }
        if (!allowed) {
            failOpen(targetUrl, new SecurityException("connectToServer rejected by connectPolicy"));
            performClose(state, options.closeCode(), options.closeReason(), WebSocketAction.Target.PAGE);
            return;
        }
        Object route = state.route;
        if (route == null) {
            return;
        }
        Object serverRoute;
        try {
            serverRoute = WebSocketNativeSupport.connectToServer(route);
        } catch (Throwable t) {
            failOpen(state.connection.url(), t);
            return;
        }
        if (serverRoute == null) {
            failOpen(state.connection.url(), new IllegalStateException("connectToServer returned null"));
            return;
        }
        state.serverRoute = serverRoute;
        state.serverConnection = WebSocketNativeSupport.connectionView(serverRoute);
        if (handler != null) {
            WebSocketNativeSupport.onServerMessage(serverRoute, frame -> onServerMessage(state, frame));
        }
        recordAction(state.connection.url(), WebSocketAction.connectToServer());
    }

    /** close 每条连接 / 每个方向最多一次（reject + 动态动作共用同一 CAS 闸门）。 */
    private void performClose(RouteState state, int code, String reason, WebSocketAction.Target target) {
        if (!active.get()) {
            return;
        }
        AtomicBoolean gate = target == WebSocketAction.Target.SERVER ? state.serverCloseSent : state.closeSent;
        if (!gate.compareAndSet(false, true)) {
            return;
        }
        Object route = routeFor(state, target);
        if (route == null) {
            failOpen(state.connection.url(), new IllegalStateException("target route unavailable: " + target));
            return;
        }
        WebSocketNativeSupport.close(route, code, reason);
        recordAction(state.connection.url(), WebSocketAction.close(code, reason, target));
    }

    private static Object routeFor(RouteState state, WebSocketAction.Target target) {
        return target == WebSocketAction.Target.SERVER ? state.serverRoute : state.route;
    }

    private boolean captureEvidence() {
        return options.captureEvidence();
    }

    private void recordAction(String url, WebSocketAction action) {
        if (captureEvidence()) {
            evidence.recordAction(url, action);
        }
    }

    private void failOpen(String url, Throwable error) {
        String safeUrl = SensitiveDataSanitizer.sanitizeUrl(url);
        String safeDetail = SensitiveDataSanitizer.sanitizeLine(error == null ? "unknown" : error.toString());
        failureCount.incrementAndGet();
        if (failures.size() < MAX_FAILURE_SNAPSHOTS) {
            failures.add("url=" + safeUrl + " " + safeDetail);
        }
        LOGGER.debug("[WebSocketRoute] handler failed open for url={}: {}", safeUrl, safeDetail);
        if (captureEvidence()) {
            evidence.recordIssue(url, error);
        }
    }

    /** 每条 WebSocket 连接的私有状态；强引用随 handle close 一起释放。 */
    private static final class RouteState {

        private volatile Object route;
        private volatile Object serverRoute;
        private final WebSocketConnectionView connection;
        private volatile WebSocketConnectionView serverConnection;
        private final AtomicBoolean connected = new AtomicBoolean(false);
        private final AtomicBoolean closeSent = new AtomicBoolean(false);
        private final AtomicBoolean serverCloseSent = new AtomicBoolean(false);
        private final AtomicBoolean closed = new AtomicBoolean(false);

        private RouteState(Object route, WebSocketConnectionView connection) {
            this.route = route;
            this.connection = Objects.requireNonNull(connection, "connection");
        }

        private void releaseNativeReferences() {
            this.route = null;
            this.serverRoute = null;
        }
    }
}
