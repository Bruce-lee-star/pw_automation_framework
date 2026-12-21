package com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket;

import com.microsoft.playwright.WebSocketFrame;
import com.microsoft.playwright.WebSocketRoute;

import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * Playwright 原生 WebSocketRoute 的<b>包内唯一映射点</b>。
 *
 * <p>公开 DTO / handle / DSL 契约不出现任何 Playwright 类型；原生对象以 {@code Object} 形式在
 * framework-internal 边界内传递，只有本类做私有 cast 与动作映射。原 page-side route 与
 * {@code connectToServer()} 返回的 server-side route 都走这里，避免业务代码误判 send/close 方向。</p>
 */
final class WebSocketNativeSupport {

    private WebSocketNativeSupport() {
    }

    /** 取原生 route 的 URL（包内使用，不进入公开签名）。 */
    static String url(Object route) {
        return ((WebSocketRoute) route).url();
    }

    /** 取页面请求的子协议列表（不可变空列表兜底）。 */
    static List<String> protocols(Object route) {
        List<String> values = ((WebSocketRoute) route).protocols();
        return values == null ? List.of() : List.copyOf(values);
    }

    /** 物化连接快照（URL + 子协议），供 handler / 证据使用。 */
    static WebSocketConnectionView connectionView(Object route) {
        WebSocketRoute nativeRoute = (WebSocketRoute) route;
        return WebSocketConnectionView.of(nativeRoute.url(), nativeRoute.protocols());
    }

    /** 注册原生入站帧监听（page → server 方向；一旦注册，Playwright 自动转发停止）。 */
    static void onMessage(Object route, Consumer<WebSocketFrame> listener) {
        ((WebSocketRoute) route).onMessage(listener);
    }

    /** 注册 server-side 入站帧监听（server → page 方向；一旦注册，自动转发停止）。 */
    static void onServerMessage(Object serverRoute, Consumer<WebSocketFrame> listener) {
        ((WebSocketRoute) serverRoute).onMessage(listener);
    }

    /** 注册原生关闭监听。 */
    static void onClose(Object route, BiConsumer<Integer, String> listener) {
        ((WebSocketRoute) route).onClose(listener);
    }

    /**
     * 把原生帧物化为框架只读快照（Native 对象不逃逸到业务）。
     * 服务端帧用 server-side connection 的 URL，避免证据误标成 page-side URL。
     */
    static WebSocketFrameView toFrameView(WebSocketConnectionView connection, Object nativeFrame) {
        WebSocketFrame frame = (WebSocketFrame) nativeFrame;
        byte[] binary = frame.binary();
        if (binary != null) {
            return WebSocketFrameView.binary(connection.url(), binary);
        }
        return WebSocketFrameView.text(connection.url(), frame.text());
    }

    /** 兼容旧调用：仅按 URL 物化帧。 */
    static WebSocketFrameView toFrameView(String url, Object nativeFrame) {
        return toFrameView(WebSocketConnectionView.of(url, List.of()), nativeFrame);
    }

    /** 向给定方向发送文本帧（route 由调用方按 action target 选定）。 */
    static void sendText(Object route, String text) {
        ((WebSocketRoute) route).send(text);
    }

    /** 向给定方向发送二进制帧（route 由调用方按 action target 选定）。 */
    static void sendBinary(Object route, byte[] bytes) {
        ((WebSocketRoute) route).send(bytes);
    }

    /** 关闭给定方向（code/reason 经框架自有 close options 映射）。 */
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
