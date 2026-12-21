package com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket;

import java.util.Objects;

/**
 * 框架自有的 WebSocket 动作类型。
 *
 * <p>业务只声明"发什么 / 怎么关 / 是否连服务端"，不接触 {@code WebSocketRoute}、
 * {@code WebSocketRoute.CloseOptions} 等 Playwright 原生类型。所有映射由框架内部完成。</p>
 */
public final class WebSocketAction {

    /** 动作种类（框架自有枚举，不暴露原生类型）。 */
    public enum Kind {
        SEND_TEXT,
        SEND_BINARY,
        CLOSE,
        CONNECT_TO_SERVER
    }

    private final Kind kind;
    private final String text;
    private final byte[] binary;
    private final int closeCode;
    private final String closeReason;

    private WebSocketAction(Kind kind, String text, byte[] binary, int closeCode, String closeReason) {
        this.kind = kind;
        this.text = text;
        this.binary = binary;
        this.closeCode = closeCode;
        this.closeReason = closeReason;
    }

    /** 发送文本帧。 */
    public static WebSocketAction sendText(String text) {
        Objects.requireNonNull(text, "text");
        return new WebSocketAction(Kind.SEND_TEXT, text, null, 0, null);
    }

    /** 发送二进制帧（防御性拷贝）。 */
    public static WebSocketAction sendBinary(byte[] bytes) {
        Objects.requireNonNull(bytes, "bytes");
        return new WebSocketAction(Kind.SEND_BINARY, null, bytes.clone(), 0, null);
    }

    /** 发送框架包装的二进制帧（防御性拷贝）。 */
    public static WebSocketAction sendBinary(WebSocketBinaryFrame frame) {
        Objects.requireNonNull(frame, "frame");
        return sendBinary(frame.bytes());
    }

    /** 以默认关闭码关闭连接。 */
    public static WebSocketAction close(int code) {
        return close(code, null);
    }

    /** 以指定关闭码与原因关闭连接。 */
    public static WebSocketAction close(int code, String reason) {
        return new WebSocketAction(Kind.CLOSE, null, null, code, reason == null ? "" : reason);
    }

    /** 连接真实服务端（每条 WebSocket 连接最多调用一次，由运行时保证）。 */
    public static WebSocketAction connectToServer() {
        return new WebSocketAction(Kind.CONNECT_TO_SERVER, null, null, 0, null);
    }

    /** 动作种类。 */
    public Kind kind() {
        return kind;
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
