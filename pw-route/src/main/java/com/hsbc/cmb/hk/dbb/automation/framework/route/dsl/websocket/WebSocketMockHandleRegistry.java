package com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Objects;
import java.util.Set;

/**
 * 按 {@code BrowserContext} 管理框架持有的 WebSocket mock 句柄。
 *
 * <p>Playwright 1.65 没有"按单条 routeWebSocket 注销"的驱动 API，因此这里只做<b>框架层逻辑注销</b>：
 * 关闭句柄 → 置 {@code active=false} → 摘除注册表 → 释放原生 route 强引用。
 * <b>绝不调用 {@code unrouteAll()}</b>，也绝不触碰 HTTP route 规则。</p>
 */
public final class WebSocketMockHandleRegistry {

    private static final Logger LOGGER = LoggerFactory.getLogger(WebSocketMockHandleRegistry.class);
    private static final Object LOCK = new Object();
    /** 以 context 对象身份为键，避免不同连接因 equals 实现意外合并。 */
    private static final IdentityHashMap<Object, Set<WebSocketMockHandle>> HANDLES = new IdentityHashMap<>();

    private WebSocketMockHandleRegistry() {
    }

    /** 登记句柄（由 DSL 在注册成功后调用）。 */
    public static void register(Object context, WebSocketMockHandle handle) {
        Objects.requireNonNull(context, "context");
        Objects.requireNonNull(handle, "handle");
        synchronized (LOCK) {
            HANDLES.computeIfAbsent(context, key -> Collections.newSetFromMap(new IdentityHashMap<>()))
                    .add(handle);
        }
    }

    /** 单个句柄关闭时摘除自身（幂等）。 */
    public static void remove(Object context, WebSocketMockHandle handle) {
        if (context == null || handle == null) {
            return;
        }
        synchronized (LOCK) {
            Set<WebSocketMockHandle> handles = HANDLES.get(context);
            if (handles != null) {
                handles.remove(handle);
                if (handles.isEmpty()) {
                    HANDLES.remove(context);
                }
            }
        }
    }

    /**
     * 幂等清理指定 context 的全部 WebSocket mock 句柄（仅逻辑注销，不 unroute）。
     *
     * @return 本次实际关闭的句柄数（重复调用返回 0）
     */
    public static int clearContext(Object context) {
        if (context == null) {
            return 0;
        }
        Set<WebSocketMockHandle> snapshot;
        synchronized (LOCK) {
            Set<WebSocketMockHandle> handles = HANDLES.remove(context);
            if (handles == null || handles.isEmpty()) {
                return 0;
            }
            snapshot = Set.copyOf(handles);
        }
        int closed = 0;
        for (WebSocketMockHandle handle : snapshot) {
            try {
                handle.close();
                closed++;
            } catch (RuntimeException e) {
                LOGGER.debug("[WebSocketRoute] handle close during clearContext failed: {}", e.toString());
            }
        }
        return closed;
    }

    /** 仅供测试观察：指定 context 当前登记的句柄数。 */
    public static int sizeForTest(Object context) {
        synchronized (LOCK) {
            Set<WebSocketMockHandle> handles = HANDLES.get(context);
            return handles == null ? 0 : handles.size();
        }
    }
}
