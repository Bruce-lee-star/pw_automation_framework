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
        RouteState state = new RouteState(nativeRoute, safeUrl(nativeRoute));
        synchronized (states) {
            if (!active.get()) {
                return;
            }
            states.add(state);
        }
        try {
            if (captureEvidence()) {
                evidence.recordConnected(state.url, options.connectToServer());
            }
            if (options.reject()) {
                performClose(state, options.closeCode(), options.closeReason());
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
                WebSocketNativeSupport.onMessage(state.route, frame -> onMessage(state, frame));
                WebSocketNativeSupport.onClose(state.route,
                        (code, reason) -> onClose(state, code, reason));
            }
        } catch (Throwable t) {
            failOpen(state.url, t);
        }
    }

    /** 入站帧回调：业务 handler 异常 fail-open；只做快照 + 快速动作，绝不回抛到事件线程。 */
    private void onMessage(RouteState state, Object nativeFrame) {
        if (!active.get() || handler == null) {
            return;
        }
        WebSocketFrameView view;
        try {
            view = WebSocketNativeSupport.toFrameView(state.url, nativeFrame);
        } catch (Throwable t) {
            failOpen(state.url, t);
            return;
        }
        if (captureEvidence()) {
            evidence.recordFrame(state.url, view);
        }
        WebSocketMockReply reply;
        try {
            reply = handler.onMessage(view);
        } catch (Throwable t) {
            failOpen(state.url, t);
            return;
        }
        if (reply == null) {
            return;
        }
        for (WebSocketAction action : reply.actions()) {
            if (!active.get()) {
                return;
            }
            try {
                perform(state, action);
            } catch (Throwable t) {
                failOpen(state.url, t);
                return;
            }
        }
    }

    /** 关闭回调：业务 onClose 可选且异常 fail-open。 */
    private void onClose(RouteState state, Integer code, String reason) {
        if (!active.get() || handler == null) {
            return;
        }
        int closeCode = code == null ? 0 : code;
        if (captureEvidence()) {
            evidence.recordClose(state.url, closeCode, reason);
        }
        try {
            handler.onClose(closeCode, reason);
        } catch (Throwable t) {
            failOpen(state.url, t);
        }
    }

    /** 动作映射：所有原生调用都在这里完成，业务只看到框架动作。 */
    private void perform(RouteState state, WebSocketAction action) {
        if (!active.get() || action == null) {
            return;
        }
        switch (action.kind()) {
            case SEND_TEXT -> {
                Object route = state.route;
                if (route != null) {
                    WebSocketNativeSupport.sendText(route, action.text());
                    recordAction(state.url, action);
                }
            }
            case SEND_BINARY -> {
                Object route = state.route;
                if (route != null) {
                    WebSocketNativeSupport.sendBinary(route, action.binary());
                    recordAction(state.url, action);
                }
            }
            case CLOSE -> performClose(state, action.closeCode(), action.closeReason());
            case CONNECT_TO_SERVER -> connectToServer(state);
            default -> LOGGER.debug("[WebSocketRoute] unknown action kind ignored: {}", action.kind());
        }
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
        Object serverRoute = WebSocketNativeSupport.connectToServer(route);
        state.serverRoute = serverRoute;
        recordAction(state.url, WebSocketAction.connectToServer());
    }

    /** close 每条连接最多一次（reject + 动态动作共用同一 CAS 闸门）。 */
    private void performClose(RouteState state, int code, String reason) {
        if (!active.get() || !state.closeSent.compareAndSet(false, true)) {
            return;
        }
        Object route = state.route;
        if (route != null) {
            WebSocketNativeSupport.close(route, code, reason);
            recordAction(state.url, WebSocketAction.close(code, reason));
        }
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

    private static String safeUrl(Object nativeRoute) {
        try {
            return WebSocketNativeSupport.url(nativeRoute);
        } catch (Throwable t) {
            return "unknown";
        }
    }

    /** 每条 WebSocket 连接的私有状态；强引用随 handle close 一起释放。 */
    private static final class RouteState {

        private volatile Object route;
        private volatile Object serverRoute;
        private final String url;
        private final AtomicBoolean connected = new AtomicBoolean(false);
        private final AtomicBoolean closeSent = new AtomicBoolean(false);

        private RouteState(Object route, String url) {
            this.route = route;
            this.url = url;
        }

        private void releaseNativeReferences() {
            this.route = null;
            this.serverRoute = null;
        }
    }
}
