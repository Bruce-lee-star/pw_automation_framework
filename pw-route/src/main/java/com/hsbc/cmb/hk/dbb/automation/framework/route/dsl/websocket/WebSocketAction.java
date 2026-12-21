package com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket;

import java.util.Objects;

/**
 * 框架自有的 WebSocket 动作类型。
 *
 * <p>业务只声明"发什么 / 发给哪一侧 / 怎么关 / 是否连服务端"，不接触 {@code WebSocketRoute}、
 * {@code WebSocketRoute.CloseOptions} 等 Playwright 原生类型。所有映射由框架内部完成。</p>
 *
 * <p>方向语义对齐 Playwright 1.65：page-side route 的 {@code send} 发给页面，
 * {@code connectToServer()} 返回的 server-side route 的 {@code send} 发给服务端。</p>
 */
public final class WebSocketAction {

    /** 动作种类（框架自有枚举，不暴露原生类型）。 */
    public enum Kind {
        SEND_TEXT,
        SEND_BINARY,
        CLOSE,
        CONNECT_TO_SERVER
    }

    /** 动作作用方向（框架自有枚举，不暴露原生 route）。 */
    public enum Target {
        /** page-side route：发给页面。 */
        PAGE,
        /** server-side route：发给真实服务端（须先 connectToServer）。 */
        SERVER
    }

    private final Kind kind;
    private final Target target;
    private final String text;
    private final byte[] binary;
    private final int closeCode;
    private final String closeReason;

    private WebSocketAction(Kind kind, Target target, String text, byte[] binary,
                            int closeCode, String closeReason) {
        this.kind = kind;
        this.target = Objects.requireNonNull(target, "target");
        this.text = text;
        this.binary = binary;
        this.closeCode = closeCode;
        this.closeReason = closeReason;
    }

    /** 发送文本帧到页面（兼容历史默认方向）。 */
    public static WebSocketAction sendText(String text) {
        return sendTextToPage(text);
    }

    /** 发送文本帧到页面。 */
    public static WebSocketAction sendTextToPage(String text) {
        Objects.requireNonNull(text, "text");
        return new WebSocketAction(Kind.SEND_TEXT, Target.PAGE, text, null, 0, null);
    }

    /** 发送文本帧到服务端（须先 connectToServer；未连接时框架 fail-open）。 */
    public static WebSocketAction sendTextToServer(String text) {
        Objects.requireNonNull(text, "text");
        return new WebSocketAction(Kind.SEND_TEXT, Target.SERVER, text, null, 0, null);
    }

    /** 发送二进制帧到页面（兼容历史默认方向；防御性拷贝）。 */
    public static WebSocketAction sendBinary(byte[] bytes) {
        return sendBinaryToPage(bytes);
    }

    /** 发送二进制帧到页面（防御性拷贝）。 */
    public static WebSocketAction sendBinaryToPage(byte[] bytes) {
        Objects.requireNonNull(bytes, "bytes");
        return new WebSocketAction(Kind.SEND_BINARY, Target.PAGE, null, bytes.clone(), 0, null);
    }

    /** 发送二进制帧到服务端（须先 connectToServer；防御性拷贝）。 */
    public static WebSocketAction sendBinaryToServer(byte[] bytes) {
        Objects.requireNonNull(bytes, "bytes");
        return new WebSocketAction(Kind.SEND_BINARY, Target.SERVER, null, bytes.clone(), 0, null);
    }

    /** 发送框架包装的二进制帧到页面（防御性拷贝）。 */
    public static WebSocketAction sendBinary(WebSocketBinaryFrame frame) {
        return sendBinaryToPage(frame);
    }

    /** 发送框架包装的二进制帧到页面（防御性拷贝）。 */
    public static WebSocketAction sendBinaryToPage(WebSocketBinaryFrame frame) {
        Objects.requireNonNull(frame, "frame");
        return sendBinaryToPage(frame.bytes());
    }

    /** 发送框架包装的二进制帧到服务端（防御性拷贝）。 */
    public static WebSocketAction sendBinaryToServer(WebSocketBinaryFrame frame) {
        Objects.requireNonNull(frame, "frame");
        return sendBinaryToServer(frame.bytes());
    }

    /** 以默认关闭码关闭页面侧连接。 */
    public static WebSocketAction close(int code) {
        return close(code, null);
    }

    /** 以指定关闭码与原因关闭页面侧连接。 */
    public static WebSocketAction close(int code, String reason) {
        return close(code, reason, Target.PAGE);
    }

    /** 以指定关闭码与原因关闭服务端侧连接（须先 connectToServer）。 */
    public static WebSocketAction closeToServer(int code, String reason) {
        return close(code, reason, Target.SERVER);
    }

    static WebSocketAction close(int code, String reason, Target target) {
        return new WebSocketAction(Kind.CLOSE, target, null, null, code, reason == null ? "" : reason);
    }

    /** 连接真实服务端（每条 WebSocket 连接最多调用一次，由运行时保证）。 */
    public static WebSocketAction connectToServer() {
        return new WebSocketAction(Kind.CONNECT_TO_SERVER, Target.PAGE, null, null, 0, null);
    }

    /** 动作种类。 */
    public Kind kind() {
        return kind;
    }

    /** 作用方向（PAGE / SERVER）。 */
    public Target target() {
        return target;
    }

    /** 文本载荷；非文本动作返回 {@code null}。 */
    public String text() {
        return text;
    }

    /** 二进制载荷的防御性拷贝；非二进制动作返回 {@code null}。 */
    public byte[] binary() {
        return binary == null ? null : binary.clone();
    }

    /** 关闭码；非 CLOSE 动作返回 {@code 0}。 */
    public int closeCode() {
        return closeCode;
    }

    /** 关闭原因；非 CLOSE 动作返回 {@code null}。 */
    public String closeReason() {
        return closeReason;
    }
}
