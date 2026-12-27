package com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket;

import java.util.Objects;
import java.util.function.Predicate;

/** WebSocket DELAY 单条帧规则（package-private）。 */
record WebSocketDelayRule(Predicate<WebSocketFrameView> matcher,
                          long delayMs,
                          String description) {

    WebSocketDelayRule {
        Objects.requireNonNull(matcher, "matcher");
        Objects.requireNonNull(description, "description");
        if (delayMs < 0L) {
            throw new IllegalArgumentException("delayMs must be >= 0, got: " + delayMs);
        }
    }
}