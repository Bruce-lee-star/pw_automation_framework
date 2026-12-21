package com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket;

import com.hsbc.cmb.hk.dbb.automation.framework.route.binding.GuardedDriverCall;
import com.hsbc.cmb.hk.dbb.automation.framework.route.binding.GuardedDriverCallRegistry;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.Page;

import java.util.Objects;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * 框架级 WebSocketRoute 受控 mock DSL。
 *
 * <p>目标接受 {@code BrowserContext} 或 {@code Page}（公开签名刻意用 {@code Object}，不泄漏原生类型），
 * 并对 String glob / {@link Pattern} 分别提供重载。注册一律走 {@link GuardedDriverCall#routeWebSocket}，
 * 业务代码不能直接接触原生 {@code routeWebSocket}。</p>
 *
 * <p>返回的 {@link WebSocketMockHandle} 是框架自有句柄：{@code close()} 只做逻辑注销，
 * 不调用 {@code unrouteAll()}；同 context 的全部句柄也可经
 * {@link WebSocketMockHandleRegistry#clearContext(Object)} 幂等清理。</p>
 */
public final class WebSocketRouteDsl {

    private static final Consumer<AutoCloseable> NOOP_SINK = handle -> { };

    private final Object target;
    private final BrowserContext context;
    private final Consumer<AutoCloseable> handleSink;

    private WebSocketRouteDsl(Object target, BrowserContext context, Consumer<AutoCloseable> handleSink) {
        this.target = target;
        this.context = context;
        this.handleSink = handleSink == null ? NOOP_SINK : handleSink;
    }

    /** 绑定 BrowserContext 或 Page（其它类型 fail-fast）。 */
    public static WebSocketRouteDsl on(Object target) {
        return on(target, NOOP_SINK);
    }

    /**
     * 绑定目标并收集每条注册返回的 {@link WebSocketMockHandle}。
     *
     * <p>供 {@code RouteSession} 等会话级入口汇总清理；业务通常直接使用 {@link #on(Object)} 或
     * {@code RouteSession#websocket()}。</p>
     */
    public static WebSocketRouteDsl on(Object target, Consumer<AutoCloseable> handleSink) {
        BrowserContext context = contextOf(target);
        return new WebSocketRouteDsl(target, context, handleSink);
    }

    /** BrowserContext / Page + String glob 的静态注册（静态帧）。 */
    public static WebSocketMockHandle mock(Object target, String glob, WebSocketMockOptions options) {
        return on(target).mock(glob, options);
    }

    /** BrowserContext / Page + Pattern 的静态注册（静态帧）。 */
    public static WebSocketMockHandle mock(Object target, Pattern glob, WebSocketMockOptions options) {
        return on(target).mock(glob, options);
    }

    /** BrowserContext / Page + String glob 的动态注册（默认证据配置）。 */
    public static WebSocketMockHandle mock(Object target, String glob, WebSocketMockHandler handler) {
        return on(target).mock(glob, handler);
    }

    /** BrowserContext / Page + Pattern 的动态注册（默认证据配置）。 */
    public static WebSocketMockHandle mock(Object target, Pattern glob, WebSocketMockHandler handler) {
        return on(target).mock(glob, handler);
    }

    /** BrowserContext / Page + String glob 的动态注册（显式配置）。 */
    public static WebSocketMockHandle mock(Object target, String glob,
                                            WebSocketMockHandler handler, WebSocketMockOptions options) {
        return on(target).mock(glob, handler, options);
    }

    /** BrowserContext / Page + Pattern 的动态注册（显式配置）。 */
    public static WebSocketMockHandle mock(Object target, Pattern glob,
                                            WebSocketMockHandler handler, WebSocketMockOptions options) {
        return on(target).mock(glob, handler, options);
    }

    /** String glob + 静态帧注册。 */
    public WebSocketMockHandle mock(String glob, WebSocketMockOptions options) {
        return register(glob, options, null);
    }

    /** Pattern + 静态帧注册。 */
    public WebSocketMockHandle mock(Pattern glob, WebSocketMockOptions options) {
        return register(glob, options, null);
    }

    /** String glob + 动态 handler 注册（默认证据配置）。 */
    public WebSocketMockHandle mock(String glob, WebSocketMockHandler handler) {
        return register(glob, WebSocketMockOptions.DEFAULT, handler);
    }

    /** Pattern + 动态 handler 注册（默认证据配置）。 */
    public WebSocketMockHandle mock(Pattern glob, WebSocketMockHandler handler) {
        return register(glob, WebSocketMockOptions.DEFAULT, handler);
    }

    /** String glob + 动态 handler 注册（显式配置）。 */
    public WebSocketMockHandle mock(String glob, WebSocketMockHandler handler, WebSocketMockOptions options) {
        return register(glob, options, handler);
    }

    /** Pattern + 动态 handler 注册（显式配置）。 */
    public WebSocketMockHandle mock(Pattern glob, WebSocketMockHandler handler, WebSocketMockOptions options) {
        return register(glob, options, handler);
    }

    private WebSocketMockHandle register(Object glob, WebSocketMockOptions options,
                                          WebSocketMockHandler handler) {
        Objects.requireNonNull(glob, "glob");
        WebSocketMockOptions effectiveOptions = Objects.requireNonNull(options, "options");
        if (!(glob instanceof String) && !(glob instanceof Pattern)) {
            throw new IllegalArgumentException("glob must be String or Pattern, got: "
                    + glob.getClass().getName());
        }
        WebSocketMockHandle handle = new WebSocketMockHandle(context, effectiveOptions, handler,
                WebSocketEvidenceRegistry.forContext(context), glob);
        GuardedDriverCall guard = GuardedDriverCallRegistry.channelFor(context);
        if (glob instanceof Pattern pattern) {
            guard.routeWebSocket(target, pattern, handle::onRoute);
        } else {
            guard.routeWebSocket(target, (String) glob, handle::onRoute);
        }
        WebSocketMockHandleRegistry.register(context, handle);
        handleSink.accept(handle);
        return handle;
    }

    /** 只接受 BrowserContext / Page；Page 自动解析为其 context。 */
    private static BrowserContext contextOf(Object target) {
        if (target instanceof BrowserContext context) {
            return context;
        }
        if (target instanceof Page page) {
            return page.context();
        }
        throw new IllegalArgumentException("WebSocketRouteDsl target must be BrowserContext or Page, got: "
                + (target == null ? "null" : target.getClass().getName()));
    }
}
