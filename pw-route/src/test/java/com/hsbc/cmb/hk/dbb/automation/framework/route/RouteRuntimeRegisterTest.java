package com.hsbc.cmb.hk.dbb.automation.framework.route;

import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.ApiSpec;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.RouteCapability;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.RouteDsl;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.RouteSession;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Request;
import com.microsoft.playwright.Route;
import org.junit.After;
import org.junit.Test;
import org.mockito.ArgumentCaptor;

import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 运行时全链路验证（mock BrowserContext，不依赖真实浏览器）：
 * <ul>
 *   <li>DSL 注册 → 驱动 route() 绑定（恰好一次 / 同 pattern 覆盖不重建绑定）；</li>
 *   <li>事件线程分发（MONITOR → resume，不抛异常）；</li>
 *   <li>句柄 close 幂等注销；</li>
 *   <li>context 关闭事件自动清理运行时。</li>
 * </ul>
 */
public class RouteRuntimeRegisterTest {

    private BrowserContext ctx;
    private Consumer<BrowserContext> closeHandler;

    private BrowserContext mockContext() {
        ctx = mock(BrowserContext.class);
        when(ctx.route(anyString(), any(), any())).thenReturn(mock(AutoCloseable.class));
        org.mockito.Mockito.doAnswer(inv -> {
            @SuppressWarnings("unchecked")
            Consumer<BrowserContext> handler = inv.getArgument(0);
            closeHandler = handler;
            return null;
        }).when(ctx).onClose(any());
        return ctx;
    }

    @After
    public void cleanup() {
        if (ctx != null) {
            RouteEngine.shutdown(ctx);
        }
    }

    private Route mockRoute(String url) {
        Route route = mock(Route.class);
        Request request = mock(Request.class);
        when(route.request()).thenReturn(request);
        when(request.url()).thenReturn(url);
        when(request.method()).thenReturn("GET");
        when(request.headers()).thenReturn(Map.of());
        when(request.postData()).thenReturn(null);
        when(request.resourceType()).thenReturn("xhr");
        when(request.isNavigationRequest()).thenReturn(false);
        com.microsoft.playwright.Frame frame = mock(com.microsoft.playwright.Frame.class);
        when(frame.parentFrame()).thenReturn(null);
        when(request.frame()).thenReturn(frame);
        return route;
    }

    @Test
    public void dslRegisterBindsOnceAndSamePatternOverwriteDoesNotRebind() {
        mockContext();
        RouteRuntime runtime = RouteEngine.runtimeOf(ctx);

        AutoCloseable h1 = RouteDsl.on(ctx)
                .api("/api/users/**").monitor().expectStatus(200).register();
        AutoCloseable h2 = RouteDsl.on(ctx)
                .api("/api/users/**").monitor().expectStatus(201).register(); // 同 pattern 覆盖

        verify(ctx, org.mockito.Mockito.times(1)).route(anyString(), any(), any());
        assertNotNull(h1);
        assertNotNull(h2);
        assertEquals("两次 merge 必须产生两代（原子递增）", (long) 2, (long) runtime.metrics().generation());
        // 覆盖后规则表只保留新规则（代际原子发布）
        assertEquals((long) 201L, (long) runtime.ruleSnapshot().specFor("/api/users/**").expectStatus());
    }

    @Test
    public void applyExpectationRegistersGeneratedExpectStatusAsMonitorAssertion() {
        mockContext();
        RouteRuntime runtime = RouteEngine.runtimeOf(ctx);

        AutoCloseable handle = RouteDsl.on(ctx).applyExpectation(Map.of(
                "pattern", "/api/orders/**",
                "method", "POST",
                "expectStatus", 400,
                "expectJsonPath", Map.of("$.code", "USERNAME_REQUIRED")));

        assertNotNull(handle);
        ApiSpec spec = runtime.ruleSnapshot().specFor("/api/orders/**");
        assertEquals(Integer.valueOf(400), spec.expectStatus());
        assertEquals("POST", spec.matchMethod());
        assertEquals("USERNAME_REQUIRED", spec.jsonPathAssertions().get("$.code"));
        assertEquals(RouteCapability.MONITOR, spec.capability());
    }

    @Test(expected = IllegalArgumentException.class)
    public void applyExpectationRejectsSpecWithoutAssertion() {
        mockContext();
        RouteDsl.on(ctx).applyExpectation(Map.of("pattern", "/api/orders/**"));
    }

    @Test
    public void monitorDispatchResumesWithoutException() {
        mockContext();
        RouteRuntime runtime = RouteEngine.runtimeOf(ctx);

        // 捕获驱动 handler
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Consumer<Route>> handlerCaptor = ArgumentCaptor.forClass((Class) Consumer.class);
        RouteDsl.on(ctx).api("/api/users/**").monitor().expectStatus(200).register();
        org.mockito.Mockito.verify(ctx).route(anyString(), handlerCaptor.capture(), any());

        Route route = mockRoute("https://host/api/users/1");
        Consumer<Route> handler = handlerCaptor.getValue();
        handler.accept(route); // 模拟事件线程

        org.mockito.Mockito.verify(route).resume();
        assertEquals("MONITOR 立即终结，不应有残留 claim", (long) 0, (long) runtime.claims().size());
    }

    @Test
    public void handleCloseUnroutesAndIsIdempotent() throws Exception {
        mockContext();
        AtomicInteger unrouteCount = new AtomicInteger(0);
        when(ctx.route(anyString(), any(), any())).thenAnswer(inv -> {
            unrouteCount.incrementAndGet();
            return (AutoCloseable) unrouteCount::incrementAndGet;
        });

        AutoCloseable handle = RouteDsl.on(ctx)
                .api("/api/mock").mock().status(200).body("{}").register();
        assertEquals((long) 1, (long) unrouteCount.get());

        handle.close();
        assertEquals("route 绑定 + close 注销各一次", (long) 2, (long) unrouteCount.get());
        handle.close(); // 幂等
        assertEquals("重复 close 不得重复注销", (long) 2, (long) unrouteCount.get());
    }

    @Test
    public void contextCloseEventAutoCleansRuntime() {
        mockContext();
        RouteRuntime runtime = RouteEngine.runtimeOf(ctx);
        assertSame( "runtimeOf 必须幂等", runtime,  RouteEngine.runtimeOf(ctx));

        closeHandler.accept(ctx); // 模拟 context 关闭
        assertTrue(runtime.isClosed());
        assertEquals("context 关闭后运行时必须从注册表移除", (long) 0, (long) RouteEngine.activeRuntimes());
    }

    @Test
    public void pageBindingUsesPageContext() {
        BrowserContext pageCtx = mockContext();
        Page page = mock(Page.class);
        when(page.context()).thenReturn(pageCtx);
        // 直接验证 on(page) 落到同一 runtime
        RouteRuntime fromPage = RouteEngine.runtimeOf(page.context());
        RouteRuntime fromCtx = RouteEngine.runtimeOf(pageCtx);
        assertSame(fromPage, fromCtx);
    }

    @Test
    public void dslAllCapabilitiesBuild() throws Exception {
        mockContext();
        RouteDsl.on(ctx).api("/a").monitor().register();
        RouteDsl.on(ctx).api("/b").mock().status(200).body("{}").register();
        RouteDsl.on(ctx).api("/c").modifyRequest().setRequestHeader("X-Env", "mock").register();
        RouteDsl.on(ctx).api("/d").delay(1).done().register().close(); // 级联统一提交后可精确注销

        org.mockito.Mockito.verify(ctx, org.mockito.Mockito.times(4)).route(anyString(), any(), any());
    }

    @Test
    public void closedRuntimeRejectsNewRegistration() {
        mockContext();
        RouteRuntime runtime = RouteEngine.runtimeOf(ctx);
        closeHandler.accept(ctx);

        boolean threw = false;
        try {
            runtime.register(ApiSpec.builder("/api/x", RouteCapability.MONITOR).build());
        } catch (IllegalStateException expected) {
            threw = true;
        }
        assertTrue( "关闭后的运行时不得接受新注册", threw);
    }

    @Test
    public void unregisteredPatternDispatchesFailOpen() {
        mockContext();
        RouteRuntime runtime = RouteEngine.runtimeOf(ctx);
        // 无任何注册时，直接分发（防御路径）——不抛异常
        Route route = mockRoute("https://host/api/none");
        runtime.dispatch(route, "/api/none");
        org.mockito.Mockito.verify(route, org.mockito.Mockito.atLeastOnce()).fallback();
    }

    @Test
    public void ignoredHandleStillRegistersAndContextCloseCleansUp() {
        mockContext();
        // 业务层忽略 register() 返回值：规则仍应被绑定（driver route 被调用一次），且不会泄漏
        RouteDsl.on(ctx).api("/api/users/**").monitor().expectStatus(200).register();
        org.mockito.Mockito.verify(ctx, org.mockito.Mockito.times(1)).route(anyString(), any(), any());
        // context 关闭即兜底回收，无需业务层持有或关闭句柄
        closeHandler.accept(ctx);
        assertTrue("忽略返回值后 context 关闭必须干净回收", RouteEngine.activeRuntimes() == 0);
    }

    /** 从 mock context 的第 n 次 route 调用中取出 RouteOptions（n 从 0 起）。 */
    private BrowserContext.RouteOptions routeOptionsAt(int index) {
        @SuppressWarnings("unchecked")
        ArgumentCaptor<BrowserContext.RouteOptions> captor = ArgumentCaptor.forClass(BrowserContext.RouteOptions.class);
        org.mockito.Mockito.verify(ctx, org.mockito.Mockito.atLeastOnce())
                .route(anyString(), any(), captor.capture());
        return captor.getAllValues().get(index);
    }

    @Test
    public void apiSpecTimesHasThreeExplicitStates() {
        ApiSpec unset = ApiSpec.builder("/api/x", RouteCapability.MONITOR).build();
        ApiSpec unlimited = ApiSpec.builder("/api/x", RouteCapability.MONITOR).times(0).build();
        ApiSpec limited = ApiSpec.builder("/api/x", RouteCapability.MONITOR).times(2).build();

        assertEquals(ApiSpec.TimesMode.UNSET, unset.timesMode());
        assertEquals(ApiSpec.TimesMode.UNLIMITED, unlimited.timesMode());
        assertEquals(ApiSpec.TimesMode.LIMITED, limited.timesMode());
        assertNull("UNSET 不向驱动传 times", unset.nativeTimes());
        assertNull("UNLIMITED 不向驱动传 times", unlimited.nativeTimes());
        assertEquals(Integer.valueOf(2), limited.nativeTimes());
        assertEquals("UNSET 不得被当作显式不限次数合并", ApiSpec.TimesMode.UNSET,
                unset.merge(unset).timesMode());
        assertEquals("times(0) 合并后必须仍为显式不限次数", ApiSpec.TimesMode.UNLIMITED,
                limited.merge(unlimited).timesMode());
    }

    @Test
    public void apiSpecCaptureMergeResolvesExplicitOffOverMonitorDefault() {
        ApiSpec monitorDefault = ApiSpec.builder("/api/x", RouteCapability.MONITOR)
                .captureByMonitorDefault().captureBody(true).build();
        ApiSpec explicitOn = ApiSpec.builder("/api/x", RouteCapability.MOCK).capture(true).build();
        ApiSpec explicitOff = ApiSpec.builder("/api/x", RouteCapability.MONITOR)
                .capture(false).captureBody(false).build();

        ApiSpec merged = monitorDefault.merge(explicitOff);
        assertFalse("显式关闭必须压过 MONITOR 默认开启", merged.captureEnabled());
        assertFalse("显式关闭后 captureActive 也不得为真", merged.captureActive());
        assertTrue("显式关闭标记保留", merged.captureExplicitlyOff());
        assertFalse("显式关闭后 captureImplicit 为假", merged.captureImplicit());
        assertFalse("显式关闭响应体保留", merged.captureBodyEnabled());
        assertTrue("显式关闭响应体标记保留", merged.captureBodyExplicitlyOff());

        ApiSpec mergedOn = merged.merge(explicitOn);
        assertFalse("同 pattern 任一段显式关闭，合并结果仍为关闭", mergedOn.captureEnabled());
        assertTrue("反向合并显式开启同样不得覆盖显式关闭",
                monitorDefault.merge(explicitOn.merge(explicitOff)).captureExplicitlyOff());
        assertFalse("合并后 captureActive 与 captureEnabled 一致为关",
                monitorDefault.merge(explicitOn.merge(explicitOff)).captureActive());

        ApiSpec monitorAndOn = monitorDefault.merge(explicitOn);
        assertTrue("MONITOR 默认 + 显式开启 → 开启", monitorAndOn.captureEnabled());
        assertFalse("任一侧显式开启 ⇒ 不随 MONITOR 停止失效", monitorAndOn.captureImplicit());
        assertTrue("显式开启活跃", monitorAndOn.captureActive());
    }

    @Test
    public void samePatternTimesChangeRebindsNativeRoute() {
        mockContext();
        RouteDsl.on(ctx).api("/api/orders").mock().status(500).body("{}").times(1).register();
        RouteDsl.on(ctx).api("/api/orders").mock().status(500).body("{}").times(3).register();

        org.mockito.Mockito.verify(ctx, org.mockito.Mockito.times(2)).route(anyString(), any(), any());
        assertEquals("首次绑定 times=1", Integer.valueOf(1), routeOptionsAt(0).times);
        assertEquals("同 pattern 覆盖必须把新 times 同步到驱动", Integer.valueOf(3), routeOptionsAt(1).times);
    }

    @Test
    public void samePatternTimesUnchangedDoesNotRebind() {
        mockContext();
        RouteDsl.on(ctx).api("/api/orders").monitor().times(2).register();
        RouteDsl.on(ctx).api("/api/orders").monitor().times(2).register();

        org.mockito.Mockito.verify(ctx, org.mockito.Mockito.times(1)).route(anyString(), any(), any());
    }

    @Test
    public void exhaustedTimesPatternRebindsOnReRegister() {
        mockContext();
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Consumer<Route>> handlerCaptor = ArgumentCaptor.forClass((Class) Consumer.class);
        RouteDsl.on(ctx).api("/api/orders").mock().status(500).body("{}").times(1).register();
        org.mockito.Mockito.verify(ctx).route(anyString(), handlerCaptor.capture(), any());
        // 第一次命中：驱动原生 times 配额耗尽并自行摘除 handler
        handlerCaptor.getValue().accept(mockRoute("https://host/api/orders"));
        // clearRules 只清内存规则表、保留 binder；随后同 pattern 以相同 times 重新注册必须重绑原生路由
        RouteDsl.clearRules(ctx);
        RouteDsl.on(ctx).api("/api/orders").modifyRequest()
                .setRequestHeader("X-T", "1").times(1).register();
        org.mockito.Mockito.verify(ctx, org.mockito.Mockito.times(2)).route(anyString(), any(), any());
        assertEquals("耗尽后重绑必须重新下发 times", Integer.valueOf(1), routeOptionsAt(1).times);
    }

    @Test
    public void timesZeroRestoresUnlimitedOnSamePattern() {
        mockContext();
        RouteDsl.on(ctx).api("/api/orders").mock().status(500).body("{}").times(2).register();
        RouteDsl.on(ctx).api("/api/orders").mock().status(500).body("{}").times(0).register();

        org.mockito.Mockito.verify(ctx, org.mockito.Mockito.times(2)).route(anyString(), any(), any());
        assertEquals(Integer.valueOf(2), routeOptionsAt(0).times);
        assertNull("times(0) 必须撤销原生次数限制", routeOptionsAt(1));
    }

    @Test
    public void unsetTimesFromOtherCapabilityDoesNotClobberLimited() {
        mockContext();
        // MOCK 显式 times(2)，MONITOR 未设置 times（UNSET 合并不覆盖）
        RouteDsl.on(ctx).api("/api/orders").mock().status(500).body("{}").times(2).register();
        RouteDsl.on(ctx).api("/api/orders").monitor().expectStatus(500).register();
        org.mockito.Mockito.verify(ctx, org.mockito.Mockito.times(1)).route(anyString(), any(), any());

        // MONITOR 显式 times(0) 恢复不限次数 → merged view 变为 UNLIMITED，必须重绑
        RouteDsl.on(ctx).api("/api/orders").monitor().expectStatus(500).times(0).register();
        org.mockito.Mockito.verify(ctx, org.mockito.Mockito.times(2)).route(anyString(), any(), any());
        assertNull("显式恢复不限次数必须撤销原生 times", routeOptionsAt(1));
    }

    @Test
    public void routeSessionTracksAndClosesItsOwnBatchOnly() throws Exception {
        mockContext();
        RouteRuntime runtime = RouteEngine.runtimeOf(ctx);

        // 会话外另注册的独立规则（不应被会话 close 影响）
        RouteDsl.on(ctx).api("/api/outside").mock().status(200).body("{}").register();

        try (RouteSession session = RouteDsl.session(ctx)) {
            session.on().api("/api/a").monitor().expectStatus(200).register();
            session.on().api("/api/b").mock().status(200).body("{}").register();
            session.on().api("/api/c").delay(1).done().start();
            org.mockito.Mockito.verify(ctx, org.mockito.Mockito.times(4)).route(anyString(), any(), any());
            assertNotNull("会话内规则应已注册", runtime.ruleSnapshot().specFor("/api/a"));
            assertNotNull("会话内规则应已注册", runtime.ruleSnapshot().specFor("/api/b"));
        }
        // 会话 close 后，本会话的 /api/a /api/b /api/c 应被精准注销（规则表清空）
        assertEquals("会话关闭应清空其注册的整批规则", (long) 1, (long) runtime.ruleSnapshot().rules().size());
        // 会话外的 /api/outside 必须保留
        assertNotNull("会话外规则不得被会话 close 误清", runtime.ruleSnapshot().specFor("/api/outside"));
    }
}
