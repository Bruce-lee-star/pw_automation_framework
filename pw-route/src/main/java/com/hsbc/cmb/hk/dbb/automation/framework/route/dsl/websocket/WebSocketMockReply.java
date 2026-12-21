package com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket;

import java.util.List;
import java.util.Objects;

/**
 * 业务 handler 对一帧的回复：一个有序动作列表。
 */
public final class WebSocketMockReply {

    private static final WebSocketMockReply EMPTY = new WebSocketMockReply(List.of());

    private final List<WebSocketAction> actions;

    /** 构造回复（内部不可变拷贝）。 */
    public WebSocketMockReply(List<WebSocketAction> actions) {
        Objects.requireNonNull(actions, "actions");
        this.actions = List.copyOf(actions);
    }

    /** 空回复（什么都不做）。 */
    public static WebSocketMockReply empty() {
        return EMPTY;
    }

    /** 由动作构造回复。 */
    public static WebSocketMockReply of(WebSocketAction... actions) {
        Objects.requireNonNull(actions, "actions");
        return new WebSocketMockReply(List.of(actions));
    }

    /** 有序动作列表（不可变）。 */
    public List<WebSocketAction> actions() {
        return actions;
    }
}
