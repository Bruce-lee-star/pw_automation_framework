package com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket;

import java.util.WeakHashMap;

/**
 * WebSocket 路由注册的 Context 关闭闸门。
 *
 * <p>Playwright 没有单条 {@code unrouteWebSocket}，而 {@code context.close()} 与路由注册可能并发：
 * 若关闭清理完成后又成功登记新句柄，该句柄会变成无人清理的“幽灵规则”。本闸门在 context 关闭清理开始时
 * 标记 closed，注册前后各检查一次；命中即拒绝/撤销，避免跨场景遗留。</p>
 *
 * <p>使用弱键保存关闭标记，不阻止旧 Context 被 GC；同 Context 仅“规则清空”（{@code clearRules}）不会标记关闭。</p>
 */
final class WebSocketContextGuard {

    private static final Object LOCK = new Object();
    private static final WeakHashMap<Object, Boolean> CLOSED_CONTEXTS = new WeakHashMap<>();

    private WebSocketContextGuard() {
    }

    static void markClosed(Object context) {
        if (context == null) {
            return;
        }
        synchronized (LOCK) {
            CLOSED_CONTEXTS.put(context, Boolean.TRUE);
        }
    }

    static boolean isClosed(Object context) {
        if (context == null) {
            return false;
        }
        synchronized (LOCK) {
            return CLOSED_CONTEXTS.containsKey(context);
        }
    }
}