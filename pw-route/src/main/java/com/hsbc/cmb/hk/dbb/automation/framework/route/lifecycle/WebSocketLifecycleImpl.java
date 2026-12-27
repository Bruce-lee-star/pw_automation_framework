package com.hsbc.cmb.hk.dbb.automation.framework.route.lifecycle;

import com.hsbc.cmb.hk.dbb.automation.framework.common.route.WebSocketLifecycle;
import com.hsbc.cmb.hk.dbb.automation.framework.common.route.WebSocketLifecycleRegistry;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket.WebSocketDelayHandleRegistry;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket.WebSocketEvidenceRegistry;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket.WebSocketMockHandleRegistry;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket.WebSocketModifyHandleRegistry;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket.WebSocketMonitorHandleRegistry;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket.WebSocketRouteRuntime;

/**
 * 路由层 WebSocket 生命周期实现：由核心层注册表懒加载触发静态自注册。
 */
public final class WebSocketLifecycleImpl implements WebSocketLifecycle {

    static {
        WebSocketLifecycleRegistry.register(new WebSocketLifecycleImpl());
    }

    @Override
    public void flushContext(Object context) {
        if (context != null) {
            WebSocketEvidenceRegistry.flush(context);
        }
    }

    @Override
    public void clearContext(Object context) {
        if (context == null) {
            return;
        }
        // 先关闸再清理：并发中的 WebSocket 注册会在注册前后检查该标记，避免关闭后留下幽灵规则。
        WebSocketMockHandleRegistry.markContextClosed(context);
        WebSocketMonitorHandleRegistry.markContextClosed(context);
        WebSocketModifyHandleRegistry.markContextClosed(context);
        WebSocketDelayHandleRegistry.markContextClosed(context);
        WebSocketMockHandleRegistry.clearContext(context);
        WebSocketMonitorHandleRegistry.clearContext(context);
        WebSocketModifyHandleRegistry.clearContext(context);
        WebSocketDelayHandleRegistry.clearContext(context);
        WebSocketRouteRuntime.clearContext(context);
        //  closeAndFlush 与 enqueue 共享实例锁：先逻辑注销 handle，再关闭并冲刷证据队列。
        WebSocketEvidenceRegistry.clearContext(context);
    }
}
