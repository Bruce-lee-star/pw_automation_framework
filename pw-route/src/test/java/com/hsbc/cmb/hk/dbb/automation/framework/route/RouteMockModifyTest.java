package com.hsbc.cmb.hk.dbb.automation.framework.route;

import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.RouteDsl;
import com.microsoft.playwright.APIRequestContext;
import com.microsoft.playwright.APIResponse;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.Frame;
import com.microsoft.playwright.Request;
import com.microsoft.playwright.Route;
import org.junit.After;
import org.junit.Test;
import org.mockito.ArgumentCaptor;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.function.Consumer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 第二批能力 dispatch 级验证（mock BrowserContext）：
 * <ul>
 *   <li>MOCK 静态体 + 字段替换（**就地**替换后 fulfill 替换后 body）；</li>
 *   <li>MOCK intercept + 字段替换（快照 + context.request() 取真实响应 → 替换 → fulfill）；</li>
 *   <li>MODIFY body 级修改（**就地**改 postData → resume 携带新 body）；</li>
 *   <li>mockBodyFromFile（classpath 资源读取）。</li>
 *   <li><b>线程契约（O1/O1b）</b>：MODIFY 就地执行、且 MODIFY+MOCK 组合下取真实响应也在调用线程
 *       —— 二者共同保证"我们这一侧不新增驱动线程"（见 {@code RouteDispatcher} 的 O1/O1b 说明）。</li>
 * </ul>
 */
public class RouteMockModifyTest {

    private BrowserContext ctx;

    /** runtime 所属 Context 的 APIRequestContext（intercept 取响应用），供用例 stub。 */
    private APIRequestContext lastApiCtx;

    private BrowserContext mockContext() {
        ctx = mock(BrowserContext.class);
        when(ctx.route(anyString(), any(), any())).thenReturn(mock(AutoCloseable.class));
        org.mockito.Mockito.doAnswer(inv -> null).when(ctx).onClose(any());
        // 方案 A：intercept 取响应走 runtime.request()（= context.request()），这里把 context 的 APIRequestContext 接上
        lastApiCtx = mock(APIRequestContext.class);
        when(ctx.request()).thenReturn(lastApiCtx);
        return ctx;
    }

    @After
    public void cleanup() {
        if (ctx != null) {
            RouteEngine.shutdown(ctx);
        }
    }

    private Request mockRequestWithBody(String url, String method, String postData, String contentType) {
        Request request = mock(Request.class);
        when(request.url()).thenReturn(url);
        when(request.method()).thenReturn(method);
        when(request.headers()).thenReturn(contentType == null ? Map.of() : Map.of("content-type", contentType));
        when(request.postData()).thenReturn(postData);
        when(request.resourceType()).thenReturn("xhr");
        when(request.isNavigationRequest()).thenReturn(false);
        Frame frame = mock(Frame.class);
        when(frame.parentFrame()).thenReturn(null);
        when(request.frame()).thenReturn(frame);
        return request;
    }

    private Route mockRoute(Request request) {
        Route route = mock(Route.class);
        when(route.request()).thenReturn(request);
        return route;
    }

    /** 注册规则并取出驱动 handler。 */
    private Consumer<Route> captureHandler() {
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Consumer<Route>> captor = ArgumentCaptor.forClass((Class) Consumer.class);
        verify(ctx).route(anyString(), captor.capture(), any());
        return captor.getValue();
    }

    @Test
    public void mockStaticBodyWithReplacementFulfillsReplacedBody() throws Exception {
        mockContext();
        RouteEngine.runtimeOf(ctx);

        RouteDsl.on(ctx)
                .api("/api/user")
                .mock().status(200).contentType("application/json")
                .body("{\"code\":0,\"name\":\"old\"}")
                .replaceField("$.code", 1)
                .register();
        Consumer<Route> handler = captureHandler();

        Route route = mockRoute(mockRequestWithBody("https://host/api/user", "GET", null, null));
        handler.accept(route);
         // 等待 IO 替换任务落定

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Route.FulfillOptions> captor = ArgumentCaptor.forClass((Class) Route.FulfillOptions.class);
        verify(route).fulfill(captor.capture());
        assertEquals("静态体必须被字段替换", (Object) "{\"code\":1,\"name\":\"old\"}", (Object) captor.getValue().body);
        assertEquals((long) 200L, (long) captor.getValue().status);
    }

    @Test
    public void mockInterceptWithReplacementFetchesThenReplaces() throws Exception {
        mockContext();
        RouteEngine.runtimeOf(ctx);

        APIResponse apiResponse = mock(APIResponse.class);
        when(apiResponse.status()).thenReturn(200);
        when(apiResponse.headers()).thenReturn(Map.of("content-type", "application/json"));
        when(apiResponse.body()).thenReturn("{\"code\":0,\"name\":\"real\"}".getBytes(StandardCharsets.UTF_8));

        RouteDsl.on(ctx)
                .api("/api/profile")
                .mock().interceptResponse().mockReplaceField("$.code", 1)
                .register();
        Consumer<Route> handler = captureHandler();

        Request request = mockRequestWithBody("https://host/api/profile", "GET", null, null);
        Route route = mockRoute(request);
        // 方案 A：真实响应由 runtime 所属 Context 的 APIRequestContext 取（不再走 route.fetch）
        when(lastApiCtx.fetch(anyString(), any())).thenReturn(apiResponse);
        handler.accept(route);
        

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Route.FulfillOptions> captor = ArgumentCaptor.forClass((Class) Route.FulfillOptions.class);
        verify(route).fulfill(captor.capture());
        assertEquals("真实响应必须被字段替换", (Object) "{\"code\":1,\"name\":\"real\"}", (Object) captor.getValue().body);
        assertEquals((long) 200L, (long) captor.getValue().status);
        //  内容类型嗅探 + 字段替换共用同一次 body() 快照，不再重复发起协议调用。
        verify(apiResponse, times(1)).body();
    }

    @Test
    public void mockInterceptRealArraySupportsSetAddRemoveAndFluentConditions() throws Exception {
        mockContext();
        RouteEngine.runtimeOf(ctx);

        APIResponse apiResponse = mock(APIResponse.class);
        when(apiResponse.status()).thenReturn(200);
        when(apiResponse.headers()).thenReturn(Map.of("content-type", "application/json"));
        when(apiResponse.body()).thenReturn(
                "[{\"id\":1,\"status\":\"ACTIVE\"},{\"id\":2,\"status\":\"LOCKED\"}]"
                        .getBytes(StandardCharsets.UTF_8));

        RouteDsl.on(ctx).api("/api/array")
                .mock().interceptResponse()
                .addField("$", Map.of("id", 3))
                .when("$[0].status").is("ACTIVE").thenSet("$[0].status", "DONE")
                .when("$[1].status").isNot("LOCKED").thenRemove("$[1]")
                .when("$[1].status").notContains("ACTIVE").thenRemove("$[1]")
                .register();
        Consumer<Route> handler = captureHandler();

        Route route = mockRoute(mockRequestWithBody("https://host/api/array", "GET", null, null));
        when(lastApiCtx.fetch(anyString(), any())).thenReturn(apiResponse);
        handler.accept(route);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Route.FulfillOptions> captor = ArgumentCaptor.forClass((Class) Route.FulfillOptions.class);
        verify(route).fulfill(captor.capture());
        assertEquals("真实数组响应必须支持条件修改/删除与追加",
                (Object) "[{\"id\":1,\"status\":\"DONE\"},{\"id\":3}]", (Object) captor.getValue().body);
    }

    /**
     * 修复回归：真实响应头的键大小写不固定（{@code Content-Type} vs {@code content-type}），
     * 原实现直接 {@code headers().get("content-type")} ⇒ 取不到 ⇒ 字段替换静默失效。
     */
    @Test
    public void interceptWithMixedCaseContentTypeHeaderStillReplacesFields() throws Exception {
        mockContext();
        RouteEngine.runtimeOf(ctx);

        APIResponse apiResponse = mock(APIResponse.class);
        when(apiResponse.status()).thenReturn(200);
        when(apiResponse.headers()).thenReturn(Map.of("Content-Type", "application/json"));
        when(apiResponse.body()).thenReturn("{\"code\":0,\"name\":\"real\"}".getBytes(StandardCharsets.UTF_8));

        RouteDsl.on(ctx).api("/api/case")
                .mock().interceptResponse().mockReplaceField("$.code", 7)
                .register();
        Consumer<Route> handler = captureHandler();

        Route route = mockRoute(mockRequestWithBody("https://host/api/case", "GET", null, null));
        when(lastApiCtx.fetch(anyString(), any())).thenReturn(apiResponse);
        handler.accept(route);
        

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Route.FulfillOptions> captor = ArgumentCaptor.forClass((Class) Route.FulfillOptions.class);
        verify(route).fulfill(captor.capture());
        assertEquals("大小写不同的 content-type 头也必须让字段替换生效",
                (Object) "{\"code\":7,\"name\":\"real\"}", (Object) captor.getValue().body);
    }

    /**
     * 修复回归（E2E 实测场景）：拦截到的真实响应<b>没有 content-type</b> 时，
     * 必须按体嗅探 JSON 让替换生效 —— 原实现会判"非文本"并<b>静默保留原体</b>。
     */
    @Test
    public void interceptWithoutContentTypeSniffsJsonAndStillReplacesFields() throws Exception {
        mockContext();
        RouteEngine.runtimeOf(ctx);

        APIResponse apiResponse = mock(APIResponse.class);
        when(apiResponse.status()).thenReturn(200);
        when(apiResponse.headers()).thenReturn(Map.of());
        when(apiResponse.body()).thenReturn("{\"enablePaymentPP\":\"Y\"}".getBytes(StandardCharsets.UTF_8));

        RouteDsl.on(ctx).api("/api/leftmenu")
                .mock().interceptResponse().mockReplaceField("$.enablePaymentPP", "X")
                .register();
        Consumer<Route> handler = captureHandler();

        Route route = mockRoute(mockRequestWithBody("https://host/api/leftmenu", "GET", null, null));
        when(lastApiCtx.fetch(anyString(), any())).thenReturn(apiResponse);
        handler.accept(route);
        

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Route.FulfillOptions> captor = ArgumentCaptor.forClass((Class) Route.FulfillOptions.class);
        verify(route).fulfill(captor.capture());
        assertEquals("响应头无 content-type 时必须按体嗅探 JSON 让替换生效（不得静默保留原体）",
                (Object) "{\"enablePaymentPP\":\"X\"}", (Object) captor.getValue().body);
    }

    /**
     * <b>设计约束</b>：{@code interceptResponse()} 与静态 {@code status/body/headers} 互斥 ——
     * 拦截语义是"只改真实响应的字段"，不应同时接管状态/头/体（否则"到底发哪个"有歧义）。
     * 该组合必须在 {@code build()} 期 fail-fast（E2E 里曾误用 {@code interceptResponse().header(...)}）。
     */
    @Test
    public void interceptResponseRejectsStaticHeadersAtBuildTime() {
        mockContext();
        IllegalStateException expected = null;
        try {
            RouteDsl.on(ctx).api("/api/hdr")
                    .mock().interceptResponse()
                    .header("x-route-e2e", "pri")
                    .mockReplaceField("$.code", 9)
                    .register();
        } catch (IllegalArgumentException e) {
            expected = new IllegalStateException(e.getMessage());
        }
        assertNotNull("interceptResponse + static header 必须 fail-fast（不得静默接受）", expected);
        assertTrue("错误信息必须点明冲突原因，实际: " + expected.getMessage(),
                expected.getMessage().contains("interceptResponse"));
    }

    @Test
    public void modifyBodyResumesWithPostData() throws Exception {
        mockContext();
        RouteEngine.runtimeOf(ctx);

        RouteDsl.on(ctx)
                .api("/api/login")
                .modifyRequest()
                .setRequestHeader("X-Env", "mock")
                .modifyRequestBody("$.password", "changed")
                .register();
        Consumer<Route> handler = captureHandler();

        Route route = mockRoute(mockRequestWithBody("https://host/api/login", "POST",
                "{\"user\":\"u\",\"password\":\"old\"}", "application/json"));
        handler.accept(route);
         // 等待 body 修改任务落定

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Route.ResumeOptions> captor = ArgumentCaptor.forClass((Class) Route.ResumeOptions.class);
        verify(route).resume(captor.capture());
        Route.ResumeOptions options = captor.getValue();
        assertEquals("请求体必须被修改", (Object) "{\"user\":\"u\",\"password\":\"changed\"}", (Object) options.postData);
        assertEquals("header 修改必须同时生效", (Object) "mock", (Object) options.headers.get("X-Env"));
    }

    @Test
    public void modifyBodyOnNonJsonRequestFailsOpenWithOriginalBody() throws Exception {
        mockContext();
        RouteEngine.runtimeOf(ctx);

        RouteDsl.on(ctx)
                .api("/api/bin")
                .modifyRequest().modifyRequestBody("$.a", "1")
                .register();
        Consumer<Route> handler = captureHandler();

        // 未知 content-type：明确拒绝修改，fail-open 原样 resume
        Route route = mockRoute(mockRequestWithBody("https://host/api/bin", "POST",
                "binary-data", "application/octet-stream"));
        handler.accept(route);
        

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Route.ResumeOptions> captor = ArgumentCaptor.forClass((Class) Route.ResumeOptions.class);
        verify(route).resume(captor.capture());
        assertEquals("非适用类型必须原样 resume", (Object) "binary-data", (Object) captor.getValue().postData);
    }

    @Test
    public void mockBodyFromFileLoadsClasspathResource() throws Exception {
        mockContext();
        RouteEngine.runtimeOf(ctx);

        RouteDsl.on(ctx)
                .api("/api/fromfile")
                .mock().mockBodyFromFile("mocks/login-template.json")
                .replaceField("$.token", "replaced")
                .status(200).contentType("application/json")
                .register();
        Consumer<Route> handler = captureHandler();

        Route route = mockRoute(mockRequestWithBody("https://host/api/fromfile", "GET", null, null));
        handler.accept(route);
        

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Route.FulfillOptions> captor = ArgumentCaptor.forClass((Class) Route.FulfillOptions.class);
        verify(route).fulfill(captor.capture());
        String body = captor.getValue().body;
        assertTrue( "文件模板必须被字段替换", body.contains("replaced"));
        assertTrue( "文件内容必须被加载（未替换字段保留）", body.contains("\"user\":\"u\""));
    }

    @Test
    public void interceptConflictsWithStaticBodyAtBuildTime() {
        mockContext();
        boolean threw = false;
        try {
            RouteDsl.on(ctx)
                    .api("/api/x")
                    .mock().interceptResponse().body("{}")
                    .register();
        } catch (IllegalArgumentException expected) {
            threw = true;
        }
        assertTrue( "interceptResponse 与静态 body 必须互斥", threw);
    }

    /**
     * <b>空白路径 fail-fast</b>（2026-10-22 用户要求：避免静默失效）：
     * {@code null} / {@code ""} / {@code "   "} 必须在 DSL 声明处就抛
     * {@link IllegalArgumentException}，而不是等 {@code getResourceAsStream("")}
     * 返回 null 后只报一句看不出原因的 "resource not found"。
     */
    @Test
    public void mockBodyFromFileRejectsBlankPathFailFast() {
        String[] blanks = {null, "", "   ", "\t\n"};
        for (String blank : blanks) {
            mockContext();
            boolean threw = false;
            try {
                RouteDsl.on(ctx)
                        .api("/api/blank")
                        .mock().mockBodyFromFile(blank)
                        .register();
            } catch (IllegalArgumentException expected) {
                threw = true;
                assertTrue( "报讯必须点明是空白路径",
                        expected.getMessage().contains("must not be null/blank"));
            }
            assertTrue("空白 classpath 路径必须 fail-fast: [" + blank + "]", threw);
        }
    }

    @Test
    public void mockBodyFromFileStillFailsFastOnMissingResource() {
        mockContext();
        boolean threw = false;
        try {
            RouteDsl.on(ctx)
                    .api("/api/missing")
                    .mock().mockBodyFromFile("mocks/definitely-not-here.json")
                    .register();
        } catch (IllegalArgumentException expected) {
            threw = true;
            assertTrue("非空但不存在仍按 not found 报",
                    expected.getMessage().contains("classpath resource not found"));
        }
        assertTrue("不存在的资源必须 fail-fast", threw);
    }

    /**
     * <b>O1b 契约：MODIFY 阶段必须在调用线程就地执行</b>（同步驱动，不派发到其它线程）。
     *
     * <p>判据手法：<b>不等待任何异步执行</b>，直接在 {@code handler.accept(route)}
     * 之后断言 resume 已发生，并记录调用线程名必须等于测试线程名 —— 若派发到其它线程，两处都会失败。</p>
     *
     * <p>为什么必须就地：该阶段链尾可能落到 MOCK intercept 的取真实响应（同步驱动调用），而 Playwright
     * 的连接由"等待者线程"分发消息、其对象/回调表非线程安全，多一个线程驱动同一连接就会重新引入竞态。</p>
     */
    @Test
    public void modifyRunsOnTheCallingThreadInPlace() throws Exception {
        mockContext();
        RouteEngine.runtimeOf(ctx);

        RouteDsl.on(ctx)
                .api("/api/thread")
                .modifyRequest()
                .modifyRequestBody("$.password", "changed")
                .register();
        Consumer<Route> handler = captureHandler();

        String callingThread = Thread.currentThread().getName();
        java.util.concurrent.atomic.AtomicReference<String> resumeThread =
                new java.util.concurrent.atomic.AtomicReference<>();
        Route route = mockRoute(mockRequestWithBody("https://host/api/thread", "POST",
                "{\"user\":\"u\",\"password\":\"old\"}", "application/json"));
        org.mockito.Mockito.doAnswer(inv -> {
            resumeThread.set(Thread.currentThread().getName());
            return null;
        }).when(route).resume(any());

        handler.accept(route);   // 刻意不等待异步执行：就地执行则此刻已 resume

        assertEquals("MODIFY 必须在调用线程就地执行（O1b：同步驱动，不派发其它线程）",
                callingThread, resumeThread.get());
            // 收尾（不影响上方断言：断言发生在等待之前）
    }

    /**
     * <b>O1 契约：MOCK intercept 的取真实响应必须在调用线程就地发生</b>（同步驱动，不派发其它线程）。
     *
     * <p>判据手法：<b>不等待任何异步执行</b>，直接在 {@code handler.accept(route)}
     * 之后断言 fetch 已在<b>测试线程</b>上发生 —— 若派发到其它线程，fetch 线程名必然不等于调用线程名。</p>
     *
     * <p>与上一条 MODIFY 契约共同保证：我们这一侧的驱动调用（MODIFY 的本地读 + MOCK intercept 的 fetch）
     * 都发生在"持有连接约束的那条线程"上 ⇒ 不新增驱动线程、不破坏 Playwright 连接的单线程使用契约。</p>
     *
     * <p>（MODIFY + MOCK 同 pattern 的组合在集成层由 E2E 的 {@code login-priority} 覆盖：MODIFY/MOCK/MONITOR
     * 三条同 pattern 规则并存、执行序 MODIFY → MOCK。）</p>
     */
    @Test
    public void interceptFetchHappensOnTheCallingThread() throws Exception {
        mockContext();
        RouteEngine.runtimeOf(ctx);

        APIResponse apiResponse = mock(APIResponse.class);
        when(apiResponse.status()).thenReturn(200);
        when(apiResponse.headers()).thenReturn(Map.of("content-type", "application/json"));
        when(apiResponse.body()).thenReturn("{\"code\":0}".getBytes(StandardCharsets.UTF_8));

        RouteDsl.on(ctx).api("/api/inplace")
                .mock().interceptResponse().mockReplaceField("$.code", 5)
                .register();
        Consumer<Route> handler = captureHandler();

        String callingThread = Thread.currentThread().getName();
        java.util.concurrent.atomic.AtomicReference<String> fetchThread =
                new java.util.concurrent.atomic.AtomicReference<>();
        when(lastApiCtx.fetch(anyString(), any())).thenAnswer(inv -> {
            fetchThread.set(Thread.currentThread().getName());
            return apiResponse;
        });

        Route route = mockRoute(mockRequestWithBody("https://host/api/inplace", "GET", null, null));
        handler.accept(route);   // 刻意不等待异步执行：就地执行则此刻 fetch 已完成

        assertEquals("intercept 取真实响应必须在调用线程就地发生（O1：同步驱动，不派发其它线程）",
                callingThread, fetchThread.get());
        
    }
}
