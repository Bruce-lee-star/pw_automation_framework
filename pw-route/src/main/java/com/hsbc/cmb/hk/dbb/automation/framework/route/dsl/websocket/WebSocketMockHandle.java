package com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket;

import com.hsbc.cmb.hk.dbb.automation.framework.common.security.SensitiveDataSanitizer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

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
public final class WebSocketMockHandle implements AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger(WebSocketMockHandle.class);

    private final Object context;
    private final WebSocketMockOptions options;
    private final WebSocketMockHandler handler;
    private final WebSocketEvidenceRegistry evidence;
    private final AtomicBoolean active = new AtomicBoolean(true);
    /** 持有每条连接的原生 route / server route 强引用，直到 handle close，避免 native object collected。 */
    private final Set<RouteState> states = Collections.newSetFromMap(new IdentityHashMap<>());

    WebSocketMockHandle(Object context, WebSocketMockOptions options,
                        WebSocketMockHandler handler, WebSocketEvidenceRegistry evidence) {
        this.context = Objects.requireNonNull(context, "context");
        this.options = Objects.requireNonNull(options, "options");
        this.handler = handler;
        this.evidence = Objects.requireNonNull(evidence, "evidence");
    }

    /** 句柄是否仍在生效。 */
    public boolean isActive() {
        return active.get();
    }

    /**
     * 逻辑注销（幂等）。不 unroute、不关闭 WebSocket；只让过期 handler 变 no-op 并释放强引用。
     */
    @Override
    public void close() {
        if (!active.compareAndSet(true, false)) {
            return;
        }
        synchronized (states) {
            for (RouteState state : states) {
                state.releaseNativeReferences();
            }
            states.clear();
        }
        WebSocketMockHandleRegistry.remove(context, this);
        LOGGER.debug("[WebSocketRoute] mock handle closed (logical unregister; native routes intentionally kept)");
    }

    /** 由 GuardedDriverCall 回调入口调用（framework-internal；参数为原生 route，公开签名仍是 Object）。 */
    void onRoute(Object nativeRoute) {
        if (!active.get() || nativeRoute == null) {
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
        if (!active.get() || handler == null) {
            return;
        }
        WebSocketFrameView view;
        try {
            view = WebSocketNativeSupport.toFrameView(state.connection, nativeFrame);
        } catch (Throwable t) {
            failOpen(state.connection.url(), t);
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
        if (!active.get() || handler == null) {
            return;
        }
        WebSocketConnectionView connection = state.serverConnection == null
                ? state.connection : state.serverConnection;
        WebSocketFrameView view;
        try {
            view = WebSocketNativeSupport.toFrameView(connection, nativeFrame);
        } catch (Throwable t) {
            failOpen(connection.url(), t);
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

    /** 关闭回调：业务 onClose 可选且异常 fail-open。 */
    private void onClose(RouteState state, Integer code, String reason) {
        if (!active.get() || handler == null) {
            return;
        }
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
        LOGGER.debug("[WebSocketRoute] handler failed open for url={}: {}",
                SensitiveDataSanitizer.sanitizeUrl(url),
                SensitiveDataSanitizer.sanitizeLine(error == null ? "unknown" : error.toString()));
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
