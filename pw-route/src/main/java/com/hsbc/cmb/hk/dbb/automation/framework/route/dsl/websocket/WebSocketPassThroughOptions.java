package com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket;

import java.util.Objects;
import java.util.function.Predicate;

/** WebSocket 透传/MONITOR/MODIFY/DELAY 共用配置（package-private）。 */
record WebSocketPassThroughOptions(boolean captureEvidence, Predicate<String> connectPolicy, int maxPendingFrames) {

    WebSocketPassThroughOptions {
        Objects.requireNonNull(connectPolicy, "connectPolicy");
        if (maxPendingFrames < 1) {
            throw new IllegalArgumentException("maxPendingFrames must be >= 1, got: " + maxPendingFrames);
        }
    }

    WebSocketPassThroughOptions(boolean captureEvidence, Predicate<String> connectPolicy) {
        this(captureEvidence, connectPolicy, 256);
    }
}