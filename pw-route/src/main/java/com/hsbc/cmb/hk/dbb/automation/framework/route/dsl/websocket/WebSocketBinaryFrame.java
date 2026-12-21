package com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket;

import java.util.Base64;
import java.util.Objects;

/**
 * 框架自有的二进制帧包装：避免业务直接持有可变 {@code byte[]}，也避免把 Base64 当作业务契约。
 *
 * <p>公开签名仅含框架 / JDK 类型；构造与读取均做防御性拷贝。</p>
 */
public final class WebSocketBinaryFrame {

    private final byte[] bytes;

    private WebSocketBinaryFrame(byte[] bytes) {
        this.bytes = bytes.clone();
    }

    /** 用原始字节创建二进制帧（防御性拷贝）。 */
    public static WebSocketBinaryFrame of(byte[] bytes) {
        Objects.requireNonNull(bytes, "bytes");
        return new WebSocketBinaryFrame(bytes);
    }

    /** 用 Base64 文本创建二进制帧（兼容只能传字符串的夹具配置）。 */
    public static WebSocketBinaryFrame fromBase64(String base64) {
        Objects.requireNonNull(base64, "base64");
        return new WebSocketBinaryFrame(Base64.getDecoder().decode(base64));
    }

    /** 字节内容的防御性拷贝。 */
    public byte[] bytes() {
        return bytes.clone();
    }

    /** 字节数（证据只记录长度，不记录原始字节，避免敏感数据出域）。 */
    public int length() {
        return bytes.length;
    }
}
