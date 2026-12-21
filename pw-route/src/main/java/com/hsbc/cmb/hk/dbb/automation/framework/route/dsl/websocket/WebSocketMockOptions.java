package com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.function.Predicate;

/**
 * 静态 WebSocket mock 配置（框架自有类型，不暴露 Playwright 原生 options）。
 *
 * <p>连接建立后的动作顺序固定为：可选 {@code connectToServer} → 文本帧（声明顺序）→
 * 二进制帧（声明顺序）；{@code reject} 时只执行 {@code close(code, reason)}。
 * 文本帧与二进制帧构造为 {@link WebSocketAction} 列表，供运行时统一执行与证据记录。</p>
 */
public final class WebSocketMockOptions {

    /** 默认关闭码（语义等同 Playwright 默认正常关闭）。 */
    public static final int DEFAULT_CLOSE_CODE = 1000;

    private final boolean connectToServer;
    private final boolean reject;
    private final List<String> textFrames;
    private final List<WebSocketBinaryFrame> binaryFrames;
    private final List<WebSocketAction> startupActions;
    private static final Predicate<String> ALWAYS_ALLOW = url -> true;

    private final int closeCode;
    private final String closeReason;
    private final boolean captureEvidence;
    /** connectToServer 出站 URL 策略（默认放行；靶场可注入沙箱 origin 校验）。 */
    private final Predicate<String> connectPolicy;

    private WebSocketMockOptions(Builder builder) {
        this.connectToServer = builder.connectToServer;
        this.reject = builder.reject;
        if (this.connectToServer && this.reject) {
            throw new IllegalArgumentException(
                    "connectToServer and reject are mutually exclusive for WebSocket mock options");
        }
        this.textFrames = List.copyOf(builder.textFrames);
        this.binaryFrames = List.copyOf(builder.binaryFrames);
        this.closeCode = builder.closeCode;
        this.closeReason = builder.closeReason == null ? "" : builder.closeReason;
        this.captureEvidence = builder.captureEvidence;
        this.connectPolicy = builder.connectPolicy == null ? ALWAYS_ALLOW : builder.connectPolicy;

        List<WebSocketAction> actions = new ArrayList<>(this.textFrames.size() + this.binaryFrames.size());
        for (String text : this.textFrames) {
            actions.add(WebSocketAction.sendText(text));
        }
        for (WebSocketBinaryFrame frame : this.binaryFrames) {
            actions.add(WebSocketAction.sendBinary(frame));
        }
        this.startupActions = List.copyOf(actions);
    }

    /** 默认配置：不连服务端、不拒绝、无帧、记录证据。 */
    public static final WebSocketMockOptions DEFAULT = builder().build();

    /** 新建构建器。 */
    public static Builder builder() {
        return new Builder();
    }

    /** 是否连接真实服务端。 */
    public boolean connectToServer() {
        return connectToServer;
    }

    /** 是否在连接建立时直接拒绝（映射为 close(code, reason)）。 */
    public boolean reject() {
        return reject;
    }

    /** 文本帧快照（不可变）。 */
    public List<String> textFrames() {
        return textFrames;
    }

    /** 二进制帧快照（不可变；包装类已做防御性拷贝）。 */
    public List<WebSocketBinaryFrame> binaryFrames() {
        return binaryFrames;
    }

    /** 连接后按顺序执行的动作（文本帧在前、二进制帧在后）。 */
    public List<WebSocketAction> startupActions() {
        return startupActions;
    }

    /** 关闭码。 */
    public int closeCode() {
        return closeCode;
    }

    /** 关闭原因（非 null）。 */
    public String closeReason() {
        return closeReason;
    }

    /** 是否记录 WebSocket 证据。 */
    public boolean captureEvidence() {
        return captureEvidence;
    }

    /**
     * connectToServer 的出站 URL 策略（调用前校验目标 URL；拒绝时不连接服务端并关闭页面侧连接）。
     * 默认始终放行；需要与靶场沙箱策略对齐时由调用方注入（如 {@code RedirectValidationPolicy}）。
     */
    public Predicate<String> connectPolicy() {
        return connectPolicy;
    }

    /** 静态 mock 配置构建器。 */
    public static final class Builder {

        private boolean connectToServer;
        private boolean reject;
        private final List<String> textFrames = new ArrayList<>();
        private final List<WebSocketBinaryFrame> binaryFrames = new ArrayList<>();
        private int closeCode = DEFAULT_CLOSE_CODE;
        private String closeReason;
        private boolean captureEvidence = true;
        private Predicate<String> connectPolicy;

        private Builder() {
        }

        /** 连接建立后是否连接真实服务端（与 {@link #reject(boolean)} 互斥）。 */
        public Builder connectToServer(boolean value) {
            this.connectToServer = value;
            return this;
        }

        /** 是否拒绝连接（走 close(code, reason)，与 {@link #connectToServer(boolean)} 互斥）。 */
        public Builder reject(boolean value) {
            this.reject = value;
            return this;
        }

        /** 追加一个文本帧。 */
        public Builder textFrame(String text) {
            this.textFrames.add(Objects.requireNonNull(text, "text"));
            return this;
        }

        /** 追加多个文本帧（声明顺序即发送顺序）。 */
        public Builder textFrames(Collection<String> texts) {
            Objects.requireNonNull(texts, "texts");
            for (String text : texts) {
                textFrame(text);
            }
            return this;
        }

        /** 追加一个框架包装的二进制帧。 */
        public Builder binaryFrame(WebSocketBinaryFrame frame) {
            this.binaryFrames.add(Objects.requireNonNull(frame, "frame"));
            return this;
        }

        /** 追加多个框架包装的二进制帧。 */
        public Builder binaryFrames(Collection<WebSocketBinaryFrame> frames) {
            Objects.requireNonNull(frames, "frames");
            for (WebSocketBinaryFrame frame : frames) {
                binaryFrame(frame);
            }
            return this;
        }

        /** 追加一个 Base64 编码的二进制帧（框架内解码并包装）。 */
        public Builder binaryFrameBase64(String base64) {
            return binaryFrame(WebSocketBinaryFrame.fromBase64(base64));
        }

        /** 追加多个 Base64 编码的二进制帧。 */
        public Builder binaryFramesBase64(Collection<String> base64Frames) {
            Objects.requireNonNull(base64Frames, "base64Frames");
            for (String base64 : base64Frames) {
                binaryFrameBase64(base64);
            }
            return this;
        }

        /** 设置关闭码（reject / close 动作使用）。 */
        public Builder closeCode(int code) {
            this.closeCode = code;
            return this;
        }

        /** 设置关闭原因（reject / close 动作使用；null 归一为空串）。 */
        public Builder closeReason(String reason) {
            this.closeReason = reason;
            return this;
        }

        /** 是否记录证据（默认 true）。 */
        public Builder captureEvidence(boolean value) {
            this.captureEvidence = value;
            return this;
        }

        /**
         * 设置 connectToServer 的目标 URL 策略（null 表示恢复默认放行）。
         * 策略返回 false 或抛异常时拒绝连接服务端并关闭页面侧连接，同时计入 fail-open 可观测性。
         */
        public Builder connectPolicy(Predicate<String> value) {
            this.connectPolicy = value;
            return this;
        }

        /** 构建不可变配置（互斥校验在构造期内完成）。 */
        public WebSocketMockOptions build() {
            return new WebSocketMockOptions(this);
        }
    }
}
