package com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket;

/**
 * 同作用域 WebSocket 同能力规则冲突异常。
 *
 * <p>MOCK / MODIFY / DELAY 重叠 glob 不允许后注册规则静默接管先注册规则；冲突在注册阶段直接 fail-fast。
 * MONITOR 为只读能力，多个句柄可按注册顺序并存。</p>
 */
public final class WebSocketRouteConflictException extends IllegalStateException {

    private static final long serialVersionUID = 1L;

    public WebSocketRouteConflictException(String message) {
        super(message);
    }
}