package com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket;

import java.util.Objects;
import java.util.function.Predicate;

/** WebSocket MODIFY 单条帧规则（package-private）。 */
record WebSocketModifyRule(Predicate<WebSocketFrameView> matcher,
                           WebSocketModifyAction action,
                           String description) {

    WebSocketModifyRule {
        Objects.requireNonNull(matcher, "matcher");
        Objects.requireNonNull(action, "action");
        Objects.requireNonNull(description, "description");
    }
}