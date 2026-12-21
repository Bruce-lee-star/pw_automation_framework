package com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket;

import java.util.Collection;
import java.util.List;
import java.util.Objects;

/**
 * WebSocket 连接的只读快照（框架自有类型，公开签名不含 Playwright 类型）。
 *
 * <p>把 Playwright 1.65 {@code WebSocketRoute.url()} 与 {@code protocols()} 一次性物化；
 * 业务 handler 只拿到不可变列表，不接触原生 route。URL 在证据入队时统一脱敏，本快照保留原值。</p>
 *
 * @param url       页面创建的 WebSocket URL
 * @param protocols 页面请求的子协议列表（不可变；无子协议时为空列表）
 */
public record WebSocketConnectionView(String url, List<String> protocols) {

    /** 构造快照；{@code protocols} 为 null 时归一为空列表并做防御性拷贝。 */
    public WebSocketConnectionView {
        Objects.requireNonNull(url, "url");
        protocols = protocols == null ? List.of() : List.copyOf(protocols);
    }

    /** 由 URL 与子协议集合构造快照。 */
    public static WebSocketConnectionView of(String url, Collection<String> protocols) {
        return new WebSocketConnectionView(url, protocols == null ? List.of() : List.of(protocols.toArray(String[]::new)));
    }
}
