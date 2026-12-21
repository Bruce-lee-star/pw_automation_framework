package com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket;

/**
 * 业务可实现的 WebSocket mock handler。
 *
 * <p>回调运行在 Playwright 事件线程，只做快速决策；异常由框架 fail-open 吞掉并留痕，
 * 绝不回抛到驱动线程。注册本 handler 后，Playwright 对入站帧的自动转发即停止（期望语义）。</p>
 */
@FunctionalInterface
public interface WebSocketMockHandler {

    /** 收到一帧后返回要执行的动作；返回 {@code null} 按空回复处理。 */
    WebSocketMockReply onMessage(WebSocketFrameView frame);

    /** 连接关闭通知（可选实现；默认 no-op）。 */
    default void onClose(int code, String reason) {
    }
}
