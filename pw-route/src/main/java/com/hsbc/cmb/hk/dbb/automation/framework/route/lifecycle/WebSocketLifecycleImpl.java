package com.hsbc.cmb.hk.dbb.automation.framework.route.lifecycle;

import com.hsbc.cmb.hk.dbb.automation.framework.common.route.WebSocketLifecycle;
import com.hsbc.cmb.hk.dbb.automation.framework.common.route.WebSocketLifecycleRegistry;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket.WebSocketEvidenceRegistry;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket.WebSocketMockHandleRegistry;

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
        WebSocketMockHandleRegistry.clearContext(context);
        WebSocketEvidenceRegistry.flush(context);
        WebSocketEvidenceRegistry.clearContext(context);
    }
}
