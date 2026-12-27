package com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket;

/**
 * WebSocket 帧方向（用于 MONITOR 断言过滤）。
 */
public enum WebSocketDirection {

    /** 不限制方向。 */
    ANY,

    /** 页面 → 服务端。 */
    PAGE_TO_SERVER,

    /** 服务端 → 页面。 */
    SERVER_TO_PAGE;

    /**
     * 当前方向过滤是否包含实际帧方向。
     *
     * <p>package-private：仅框架内部匹配使用，不扩公共 API。</p>
     */
    boolean includes(WebSocketDirection actual) {
        return this == ANY || this == actual;
    }
}