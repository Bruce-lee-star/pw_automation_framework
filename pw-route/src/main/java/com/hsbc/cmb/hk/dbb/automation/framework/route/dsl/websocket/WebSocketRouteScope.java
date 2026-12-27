package com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket;

import java.util.Objects;
import java.util.regex.Pattern;

/**
 * 已绑定 WebSocket URL glob 的规则入口：让链式写法与 HTTP {@code api(pattern).monitor()} 对齐。
 *
 * <pre>{@code
 * RouteDsl.on(ctx).websocket(glob)
 *         .monitor()
 *         .expectTextContains("hello")
 *         .register();
 * }</pre>
 *
 * <p>等价于 {@code RouteDsl.on(ctx).websocket().monitor(glob)...}；
 * 所有能力方法直接委托给 {@link WebSocketRouteDsl}。</p>
 */
public final class WebSocketRouteScope {

    private final WebSocketRouteDsl owner;
    private final String stringGlob;
    private final Pattern patternGlob;

    /** 绑定 String URL glob。 */
    public WebSocketRouteScope(WebSocketRouteDsl owner, String glob) {
        this.owner = Objects.requireNonNull(owner, "owner");
        this.stringGlob = Objects.requireNonNull(glob, "glob");
        this.patternGlob = null;
    }

    /** 绑定 Pattern URL 正则。 */
    public WebSocketRouteScope(WebSocketRouteDsl owner, Pattern glob) {
        this.owner = Objects.requireNonNull(owner, "owner");
        this.stringGlob = null;
        this.patternGlob = Objects.requireNonNull(glob, "glob");
    }

    /** 注册本 glob 的 MONITOR 规则。 */
    public WebSocketMonitorDsl monitor() {
        return patternGlob != null ? owner.monitor(patternGlob) : owner.monitor(stringGlob);
    }

    /** 注册本 glob 的 MODIFY 规则。 */
    public WebSocketModifyDsl modify() {
        return patternGlob != null ? owner.modify(patternGlob) : owner.modify(stringGlob);
    }

    /** 注册本 glob 的 DELAY 规则。 */
    public WebSocketDelayDsl delay() {
        return patternGlob != null ? owner.delay(patternGlob) : owner.delay(stringGlob);
    }

    /** 注册本 glob 的静态 MOCK。 */
    public WebSocketMockHandle mock(WebSocketMockOptions options) {
        return patternGlob != null ? owner.mock(patternGlob, options) : owner.mock(stringGlob, options);
    }

    /** 注册本 glob 的动态 MOCK（默认证据配置）。 */
    public WebSocketMockHandle mock(WebSocketMockHandler handler) {
        return patternGlob != null ? owner.mock(patternGlob, handler) : owner.mock(stringGlob, handler);
    }

    /** 注册本 glob 的动态 MOCK（显式配置）。 */
    public WebSocketMockHandle mock(WebSocketMockHandler handler, WebSocketMockOptions options) {
        return patternGlob != null
                ? owner.mock(patternGlob, handler, options)
                : owner.mock(stringGlob, handler, options);
    }
}