package com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket;

import com.microsoft.playwright.WebSocketFrame;
import com.microsoft.playwright.WebSocketRoute;

import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * Playwright 原生 WebSocketRoute 的<b>包内唯一映射点</b>。
 *
 * <p>公开 DTO / handle / DSL 契约不出现任何 Playwright 类型；原生对象以 {@code Object} 形式在
 * framework-internal 边界内传递，只有本类做私有 cast 与动作映射。</p>
 */
final class WebSocketNativeSupport {

    private WebSocketNativeSupport() {
    }

    /** 取原生 route 的 URL（包内使用，不进入公开签名）。 */
    static String url(Object route) {
        return ((WebSocketRoute) route).url();
    }

    /** 注册原生入站帧监听：一旦注册，Playwright 自动转发停止（期望语义）。 */
    static void onMessage(Object route, Consumer<WebSocketFrame> listener) {
        ((WebSocketRoute) route).onMessage(listener);
    }

    /** 注册原生关闭监听。 */
    static void onClose(Object route, BiConsumer<Integer, String> listener) {
        ((WebSocketRoute) route).onClose(listener);
    }

    /** 把原生帧物化为框架只读快照（Native 对象不逃逸到业务）。 */
    static WebSocketFrameView toFrameView(String url, Object nativeFrame) {
        WebSocketFrame frame = (WebSocketFrame) nativeFrame;
        byte[] binary = frame.binary();
        if (binary != null) {
            return WebSocketFrameView.binary(url, binary);
        }
        return WebSocketFrameView.text(url, frame.text());
    }

    /** 发送文本帧。 */
    static void sendText(Object route, String text) {
        ((WebSocketRoute) route).send(text);
    }

    /** 发送二进制帧。 */
    static void sendBinary(Object route, byte[] bytes) {
        ((WebSocketRoute) route).send(bytes);
    }

    /** 关闭连接（code/reason 经框架自有 close options 映射）。 */
    static void close(Object route, int code, String reason) {
        WebSocketRoute.CloseOptions options = new WebSocketRoute.CloseOptions()
                .setCode(code)
                .setReason(reason == null ? "" : reason);
        ((WebSocketRoute) route).close(options);
    }

    /** 连接真实服务端；返回的对象同样由 handle 强引用持有，避免 GC 后 send/close 异常。 */
    static Object connectToServer(Object route) {
        return ((WebSocketRoute) route).connectToServer();
    }
}
