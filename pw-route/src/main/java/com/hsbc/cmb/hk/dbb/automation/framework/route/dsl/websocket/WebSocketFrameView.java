package com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket;

import java.util.Objects;

/**
 * WebSocket 帧的只读快照。
 *
 * <p>公开签名仅含框架 / JDK 类型；{@link #binary()} 始终返回防御性拷贝，调用方无法修改快照内部状态。
 * 快照在 Playwright 事件线程内一次性物化，业务 handler 不接触任何原生帧对象。</p>
 */
public final class WebSocketFrameView {

    private final String url;
    private final String text;
    private final byte[] binary;
    private final boolean binaryFrame;

    /**
     * 构造快照。
     *
     * @param url         WebSocket URL（尚未脱敏，脱敏在证据入队时统一完成）
     * @param text        文本帧内容；二进制帧为 {@code null}
     * @param binary      二进制帧字节；文本帧为 {@code null}（内部防御性拷贝）
     * @param binaryFrame 是否二进制帧
     */
    public WebSocketFrameView(String url, String text, byte[] binary, boolean binaryFrame) {
        this.url = Objects.requireNonNull(url, "url");
        this.text = text;
        this.binary = binary == null ? null : binary.clone();
        this.binaryFrame = binaryFrame;
    }

    /** 文本帧快照（text 可为 null）。 */
    public static WebSocketFrameView text(String url, String text) {
        return new WebSocketFrameView(url, text, null, false);
    }

    /** 二进制帧快照（内部防御性拷贝）。 */
    public static WebSocketFrameView binary(String url, byte[] bytes) {
        return new WebSocketFrameView(url, null, bytes, true);
    }

    /** WebSocket URL。 */
    public String url() {
        return url;
    }

    /** 文本帧内容；二进制帧返回 {@code null}。 */
    public String text() {
        return text;
    }

    /** 二进制帧字节的防御性拷贝；文本帧返回 {@code null}。 */
    public byte[] binary() {
        return binary == null ? null : binary.clone();
    }

    /** 是否二进制帧。 */
    public boolean isBinary() {
        return binaryFrame;
    }
}
