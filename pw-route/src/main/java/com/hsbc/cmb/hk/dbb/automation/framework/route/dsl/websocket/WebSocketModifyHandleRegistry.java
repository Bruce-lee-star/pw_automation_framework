package com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * 按 {@code BrowserContext} 管理框架持有的 WebSocket MODIFY 句柄。
 *
 * <p>与 MONITOR / MOCK 注册表同口径：Playwright 没有单条 {@code unrouteWebSocket}，
 * 这里只做框架层逻辑注销；{@code clearContext} 幂等，绝不触碰 HTTP route 或调用 {@code unrouteAll()}。</p>
 */
public final class WebSocketModifyHandleRegistry {

    private static final Object LOCK = new Object();
    private static final IdentityHashMap<Object, Set<WebSocketModifyHandle>> HANDLES = new IdentityHashMap<>();

    private WebSocketModifyHandleRegistry() {
    }

    /** 标记 Context 已进入关闭清理；后续 WebSocket 注册会被拒绝，防止关闭后登记“幽灵规则”。 */
    public static void markContextClosed(Object context) {
        WebSocketContextGuard.markClosed(context);
    }

    /** 登记句柄（由 DSL 在注册成功后调用）。 */
    public static void register(Object context, WebSocketModifyHandle handle) {
        Objects.requireNonNull(context, "context");
        Objects.requireNonNull(handle, "handle");
        synchronized (LOCK) {
            HANDLES.computeIfAbsent(context, key -> Collections.newSetFromMap(new IdentityHashMap<>()))
                    .add(handle);
        }
    }

    /** 单个句柄关闭时摘除自身（幂等）。 */
    public static void remove(Object context, WebSocketModifyHandle handle) {
        if (context == null || handle == null) {
            return;
        }
        synchronized (LOCK) {
            Set<WebSocketModifyHandle> handles = HANDLES.get(context);
            if (handles != null) {
                handles.remove(handle);
                if (handles.isEmpty()) {
                    HANDLES.remove(context);
                }
            }
        }
    }

    /** 幂等清理指定 context 的全部 MODIFY 句柄；返回本次实际关闭数量。 */
    public static int clearContext(Object context) {
        if (context == null) {
            return 0;
        }
        Set<WebSocketModifyHandle> snapshot;
        synchronized (LOCK) {
            Set<WebSocketModifyHandle> handles = HANDLES.remove(context);
            if (handles == null || handles.isEmpty()) {
                return 0;
            }
            snapshot = Set.copyOf(handles);
        }
        int closed = 0;
        for (WebSocketModifyHandle handle : snapshot) {
            handle.close();
            closed++;
        }
        return closed;
    }

    /** 幂等清理全部 context 的 MODIFY 句柄；返回本次实际关闭数量。 */
    public static int clearAll() {
        List<WebSocketModifyHandle> snapshot = new ArrayList<>();
        synchronized (LOCK) {
            for (Set<WebSocketModifyHandle> handles : HANDLES.values()) {
                if (handles != null) {
                    snapshot.addAll(handles);
                }
            }
            HANDLES.clear();
        }
        for (WebSocketModifyHandle handle : snapshot) {
            handle.close();
        }
        return snapshot.size();
    }

    /** 仅供测试观察：指定 context 当前登记的句柄数。 */
    public static int sizeForTest(Object context) {
        synchronized (LOCK) {
            Set<WebSocketModifyHandle> handles = HANDLES.get(context);
            return handles == null ? 0 : handles.size();
        }
    }
}