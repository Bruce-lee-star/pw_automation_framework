package com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket;

import java.util.Objects;

/** 单帧处理决策（package-private）：透传、丢弃、替换后发送或延迟发送。 */
final class WebSocketFrameDecision {

    enum Kind {
        FORWARD,
        DROP,
        REPLACE,
        DELAY
    }

    static final WebSocketFrameDecision FORWARD = new WebSocketFrameDecision(Kind.FORWARD, null, 0L);
    static final WebSocketFrameDecision DROP = new WebSocketFrameDecision(Kind.DROP, null, 0L);

    private final Kind kind;
    private final WebSocketFrameView frame;
    private final long delayMs;

    private WebSocketFrameDecision(Kind kind, WebSocketFrameView frame, long delayMs) {
        this.kind = kind;
        this.frame = frame;
        this.delayMs = delayMs;
    }

    static WebSocketFrameDecision replace(WebSocketFrameView replacement) {
        return new WebSocketFrameDecision(Kind.REPLACE, Objects.requireNonNull(replacement, "replacement"), 0L);
    }

    static WebSocketFrameDecision delay(long delayMs, WebSocketFrameView frame) {
        if (delayMs < 0L) {
            throw new IllegalArgumentException("delayMs must be >= 0, got: " + delayMs);
        }
        return new WebSocketFrameDecision(Kind.DELAY, Objects.requireNonNull(frame, "frame"), delayMs);
    }

    Kind kind() {
        return kind;
    }

    WebSocketFrameView replacement() {
        return frame;
    }

    WebSocketFrameView frame() {
        return frame;
    }

    long delayMs() {
        return delayMs;
    }
}