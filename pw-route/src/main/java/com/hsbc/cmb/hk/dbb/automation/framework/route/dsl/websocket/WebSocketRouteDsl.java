package com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket;

import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.Page;

import java.util.Objects;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * 框架级 WebSocketRoute 受控 DSL 入口（MOCK / MONITOR / MODIFY / DELAY）。
 *
 * <p>目标接受 {@code BrowserContext} 或 {@code Page}（公开签名刻意用 {@code Object}，不泄漏原生类型）。
 * 注册一律经 {@link WebSocketRouteRuntime} 归并到所属 {@code BrowserContext} 的唯一原生
 * {@code routeWebSocket} dispatcher（业务代码不能直接接触原生 {@code routeWebSocket}）；四种能力固定优先级
 * {@code MOCK > MODIFY > DELAY > MONITOR}，帧管线按 {@code MODIFY -> DELAY -> MONITOR -> 出口} 执行，
 * MOCK 作为最上游且其生成帧同样经过管线。MOCK / MODIFY / DELAY 同能力重叠 glob 在注册阶段 fail-fast；
 * MONITOR 可按注册顺序多个并存。String 匹配串默认按 URL path 匹配（如 {@code /ws/echo}，无需 {@code **}；
 * 含 {@code ://} 时按完整 URL glob，{@link Pattern} 按完整 URL 正则）。{@code Page} 目标当前规范化为其所属 {@code BrowserContext} 作用域，
 * 与 Context 级规则共用一个规则池。</p>
 *
 * <p>四类规则注册后返回对应的 {@link WebSocketRouteHandle}（{@link WebSocketMockHandle} /
 * {@link WebSocketMonitorHandle} / {@link WebSocketModifyHandle} / {@link WebSocketDelayHandle}）：
 * {@code close()} 只做逻辑注销且幂等，不调用 {@code unrouteAll()}；同 context 的全部句柄也可经
 * {@link #clearRules(Object)} / {@link #clearRulesAll()} 一次性清理。</p>
 */
public final class WebSocketRouteDsl {

    private static final Consumer<AutoCloseable> NOOP_SINK = handle -> { };

    private final BrowserContext context;
    private final Consumer<AutoCloseable> handleSink;

    private WebSocketRouteDsl(BrowserContext context, Consumer<AutoCloseable> handleSink) {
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
        return new WebSocketRouteDsl(context, handleSink);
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

    /** String glob + MONITOR 规则构建器（默认连接真实服务端，帧原样透传，只观察）。 */
    public WebSocketMonitorDsl monitor(String glob) {
        Objects.requireNonNull(glob, "glob");
        return new WebSocketMonitorDsl(this, glob);
    }

    /** Pattern + MONITOR 规则构建器（默认连接真实服务端，帧原样透传，只观察）。 */
    public WebSocketMonitorDsl monitor(Pattern glob) {
        Objects.requireNonNull(glob, "glob");
        return new WebSocketMonitorDsl(this, glob);
    }

    /** String glob + MODIFY 规则构建器（连接真实服务端，按方向改写/丢弃/透传帧）。 */
    public WebSocketModifyDsl modify(String glob) {
        Objects.requireNonNull(glob, "glob");
        return new WebSocketModifyDsl(this, glob);
    }

    /** Pattern + MODIFY 规则构建器（连接真实服务端，按方向改写/丢弃/透传帧）。 */
    public WebSocketModifyDsl modify(Pattern glob) {
        Objects.requireNonNull(glob, "glob");
        return new WebSocketModifyDsl(this, glob);
    }

    /** String glob + DELAY 规则构建器（连接真实服务端，按方向延迟转发帧）。 */
    public WebSocketDelayDsl delay(String glob) {
        Objects.requireNonNull(glob, "glob");
        return new WebSocketDelayDsl(this, glob);
    }

    /** Pattern + DELAY 规则构建器（连接真实服务端，按方向延迟转发帧）。 */
    public WebSocketDelayDsl delay(Pattern glob) {
        Objects.requireNonNull(glob, "glob");
        return new WebSocketDelayDsl(this, glob);
    }

    WebSocketMonitorHandle registerMonitor(Object glob, WebSocketMonitorDsl.Config config) {
        Objects.requireNonNull(glob, "glob");
        Objects.requireNonNull(config, "config");
        requireContextOpen();
        if (!(glob instanceof String) && !(glob instanceof Pattern)) {
            throw new IllegalArgumentException("glob must be String or Pattern, got: "
                    + glob.getClass().getName());
        }
        WebSocketUrlMatcher matcher = WebSocketUrlMatcher.compile(glob);
        WebSocketMonitorHandle handle = new WebSocketMonitorHandle(context, config,
                WebSocketEvidenceRegistry.forContext(context), glob);
        WebSocketRouteRuntime.forContext(context).register(handle, matcher);
        if (WebSocketContextGuard.isClosed(context)) {
            handle.close();
            throw new IllegalStateException("WebSocket monitor registration revoked: context closed during registration");
        }
        WebSocketMonitorHandleRegistry.register(context, handle);
        handleSink.accept(handle);
        return handle;
    }

    WebSocketModifyHandle registerModify(Object glob, WebSocketModifyDsl.Config config) {
        Objects.requireNonNull(glob, "glob");
        Objects.requireNonNull(config, "config");
        requireContextOpen();
        if (!(glob instanceof String) && !(glob instanceof Pattern)) {
            throw new IllegalArgumentException("glob must be String or Pattern, got: "
                    + glob.getClass().getName());
        }
        WebSocketUrlMatcher matcher = WebSocketUrlMatcher.compile(glob);
        WebSocketModifyHandle handle = new WebSocketModifyHandle(context, config,
                WebSocketEvidenceRegistry.forContext(context), glob);
        WebSocketRouteRuntime.forContext(context).register(handle, matcher);
        if (WebSocketContextGuard.isClosed(context)) {
            handle.close();
            throw new IllegalStateException("WebSocket modify registration revoked: context closed during registration");
        }
        WebSocketModifyHandleRegistry.register(context, handle);
        handleSink.accept(handle);
        return handle;
    }

    WebSocketDelayHandle registerDelay(Object glob, WebSocketDelayDsl.Config config) {
        Objects.requireNonNull(glob, "glob");
        Objects.requireNonNull(config, "config");
        requireContextOpen();
        if (!(glob instanceof String) && !(glob instanceof Pattern)) {
            throw new IllegalArgumentException("glob must be String or Pattern, got: "
                    + glob.getClass().getName());
        }
        WebSocketUrlMatcher matcher = WebSocketUrlMatcher.compile(glob);
        WebSocketDelayHandle handle = new WebSocketDelayHandle(context, config,
                WebSocketEvidenceRegistry.forContext(context), glob);
        WebSocketRouteRuntime.forContext(context).register(handle, matcher);
        if (WebSocketContextGuard.isClosed(context)) {
            handle.close();
            throw new IllegalStateException("WebSocket delay registration revoked: context closed during registration");
        }
        WebSocketDelayHandleRegistry.register(context, handle);
        handleSink.accept(handle);
        return handle;
    }

    private WebSocketMockHandle register(Object glob, WebSocketMockOptions options,
                                          WebSocketMockHandler handler) {
        Objects.requireNonNull(glob, "glob");
        requireContextOpen();
        WebSocketMockOptions effectiveOptions = Objects.requireNonNull(options, "options");
        if (!(glob instanceof String) && !(glob instanceof Pattern)) {
            throw new IllegalArgumentException("glob must be String or Pattern, got: "
                    + glob.getClass().getName());
        }
        WebSocketUrlMatcher matcher = WebSocketUrlMatcher.compile(glob);
        WebSocketMockHandle handle = new WebSocketMockHandle(context, effectiveOptions, handler,
                WebSocketEvidenceRegistry.forContext(context), glob);
        WebSocketRouteRuntime.forContext(context).register(handle, matcher);
        if (WebSocketContextGuard.isClosed(context)) {
            handle.close();
            throw new IllegalStateException("WebSocket mock registration revoked: context closed during registration");
        }
        WebSocketMockHandleRegistry.register(context, handle);
        handleSink.accept(handle);
        return handle;
    }

    private void requireContextOpen() {
        if (WebSocketContextGuard.isClosed(context)) {
            throw new IllegalStateException("WebSocket route registration rejected: BrowserContext is closing or closed");
        }
    }

    /**
     * 逻辑注销本上下文全部 WebSocket 规则（MOCK / MONITOR / MODIFY / DELAY），不影响 HTTP 规则，
     * 也不关闭 Context；返回本次关闭的句柄数（重复调用返回 0）。
     */
    public int clearRules() {
        return WebSocketRouteDsl.clearRules(context);
    }

    /**
     * 逻辑注销指定目标（BrowserContext / Page）所属上下文全部 WebSocket 规则，
     * <b>不影响 HTTP Route 规则</b>，也不关闭 Context；保留重新注册能力。
     *
     * @return 本次实际关闭的 WebSocket 句柄数（MOCK + MONITOR + MODIFY + DELAY）
     */
    public static int clearRules(Object target) {
        BrowserContext context = contextOf(target);
        return WebSocketMockHandleRegistry.clearContext(context)
                + WebSocketMonitorHandleRegistry.clearContext(context)
                + WebSocketModifyHandleRegistry.clearContext(context)
                + WebSocketDelayHandleRegistry.clearContext(context);
    }

    /** 逻辑注销全部上下文的所有 WebSocket 规则，不影响 HTTP 规则；返回本次实际关闭的句柄数。 */
    public static int clearRulesAll() {
        return WebSocketMockHandleRegistry.clearAll()
                + WebSocketMonitorHandleRegistry.clearAll()
                + WebSocketModifyHandleRegistry.clearAll()
                + WebSocketDelayHandleRegistry.clearAll();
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
