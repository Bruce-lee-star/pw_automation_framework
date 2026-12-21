package com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket;

/**
 * 业务可实现的 WebSocket mock handler。
 *
 * <p>回调运行在 Playwright 事件线程，只做快速决策；异常由框架 fail-open 吞掉并留痕，
 * 绝不回抛到驱动线程。注册 page-side handler 后，Playwright 对 page → server 帧的自动转发即停止；
 * 注册 server-side handler 后，server → page 帧的自动转发也会停止，须由返回的 reply 明确驱动。</p>
 */
@FunctionalInterface
public interface WebSocketMockHandler {

    /** 收到 page → server 一帧后返回要执行的动作；返回 {@code null} 时框架按默认方向转发。 */
    WebSocketMockReply onMessage(WebSocketFrameView frame);

    /**
     * 收到 server → page 一帧后返回要执行的动作（可选实现；默认 {@code null} 由框架转发到页面）。
     *
     * <p>连接对象提供 URL 与子协议快照；业务不得依赖 Playwright 原生 route。
     * 返回空 reply 表示显式丢弃该帧（不再自动转发）。</p>
     */
    default WebSocketMockReply onServerMessage(WebSocketConnectionView connection, WebSocketFrameView frame) {
        return null;
    }

    /** 连接关闭通知（可选实现；默认 no-op）。 */
    default void onClose(int code, String reason) {
    }
}
