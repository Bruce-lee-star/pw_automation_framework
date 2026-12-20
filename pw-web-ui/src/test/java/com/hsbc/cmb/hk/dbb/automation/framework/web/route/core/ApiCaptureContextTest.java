package com.hsbc.cmb.hk.dbb.automation.framework.web.route.core;

import com.hsbc.cmb.hk.dbb.automation.framework.common.route.ApiCaptureQuery;
import com.hsbc.cmb.hk.dbb.automation.framework.common.route.ApiCaptureQueryRegistry;
import com.hsbc.cmb.hk.dbb.automation.framework.common.route.CaptureStage;
import com.hsbc.cmb.hk.dbb.automation.framework.common.route.CapturedApiCallView;
import com.hsbc.cmb.hk.dbb.automation.framework.common.route.RequestOriginView;
import com.hsbc.cmb.hk.dbb.automation.framework.web.core.RuntimeProvider;
import com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.PlaywrightManager;
import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.Request;
import com.microsoft.playwright.Response;
import com.microsoft.playwright.TimeoutError;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * {@link ApiCaptureContext} 门面契约：查询方法逐一转发给 pw-core 的 SPI，
 * {@link ApiCaptureContext#waitForApiResponse(String, Runnable, long)} 基于 Playwright
 * {@code Page.waitForResponse} 事件等待真实响应（非轮询采集历史）。
 *
 * <p><b>测试卫生</b>：{@link ApiCaptureQueryRegistry} 与 {@code PlaywrightManager} 的 provider 都是
 * <b>进程级静态</b>，故 {@code @Before/@After} 双双复位，避免污染同 JVM 其它用例。
 */
public class ApiCaptureContextTest {

    private BrowserContext context;
    private Page page;
    private Response response;
    private final StubQuery stub = new StubQuery();

    @Before
    public void setUp() {
        ApiCaptureQueryRegistry.clear();
        context = mock(BrowserContext.class);
        page = mock(Page.class);
        response = mock(Response.class);
        // 正式单测接缝（WEB-P0-2）：替换运行时对象源 ⇒ context()/getPage() 返回本用例 mock
        PlaywrightManager.setProvider(new StubProvider(context, page));
    }

    @After
    public void tearDown() {
        ApiCaptureQueryRegistry.clear();
        PlaywrightManager.resetProvider();
    }

    @Test
    public void everyQueryIsDelegatedWithTheCurrentThreadContext() {
        ApiCaptureQueryRegistry.register(stub);
        ApiCaptureContext facade = ApiCaptureContext.getCurrent();

        assertSame("getAllApiCalls 必须原样透传 SPI 返回", stub.sentinelAll, facade.getAllApiCalls());
        assertSame("每次转发都必须带当前线程 Context", context, stub.lastContext);
        assertSame("getAllLastApiCalls 必须原样透传 SPI 返回", stub.sentinelLast, facade.getAllLastApiCalls());
        assertSame(context, stub.lastContext);

        assertNull("getLastApiCall 必须透传 SPI 的 null", facade.getLastApiCall("/api/login"));
        assertSame(context, stub.lastContext);
        assertEquals("endpoint 必须原样传递", "/api/login", stub.lastArg);

        assertSame(stub.sentinelByArg, facade.getCallsByUrl("https://host/api/x"));
        assertEquals("url 必须原样传递", "https://host/api/x", stub.lastArg);
        assertSame(stub.sentinelByArg, facade.getCallsByChannel("MOCK"));
        assertEquals("channel 必须原样传递（大小写不做加工）", "MOCK", stub.lastArg);
        assertSame(context, stub.lastContext);
    }

    @Test
    public void facadeDegradesToEmptyResultsWhenNoSpiIsAvailable() {
        // 未注册实现：pw-route 不在 classpath ⇒ Registry.get() 为 null ⇒ 全部降级（且不得依赖 Context 可用）
        ApiCaptureQueryRegistry.clear();
        ApiCaptureContext facade = ApiCaptureContext.getCurrent();

        assertTrue("无 SPI 时不得抛错，返回空列表", facade.getAllApiCalls().isEmpty());
        assertTrue(facade.getAllLastApiCalls().isEmpty());
        assertNull(facade.getLastApiCall("/api/login"));
        assertNull(facade.getStoredResponse("/api/login"));
        assertTrue(facade.getCallsByUrl("https://host/api/x").isEmpty());
        assertTrue(facade.getCallsByChannel("MOCK").isEmpty());
        assertTrue(facade.getCallsByOwner("page-1").isEmpty());
    }

    @Test
    public void facadeIsAStatelessSingletonScopedByContext() {
        assertSame("门面为无状态单例（数据按 Context 维度存放）",
                ApiCaptureContext.getCurrent(), ApiCaptureContext.getCurrent());

        ApiCaptureQueryRegistry.register(stub);
        ApiCaptureContext.getCurrent().getAllApiCalls();
        assertSame("隔离维度必须是当前线程的 Context", context, stub.lastContext);
    }

    /** getStoredResponse：返回最近一次记录的 body，隔离维度与匹配口径与 getLastApiCall 一致。 */
    @Test
    public void getStoredResponse_returnsResponseBodyOfLastCall() {
        ApiCaptureQueryRegistry.register(stub);
        stub.lastView = viewWithBody("{\"ok\":true}");

        assertEquals("{\"ok\":true}", ApiCaptureContext.getCurrent().getStoredResponse("/api/login"));
        assertSame("必须按当前线程 Context 隔离", context, stub.lastContext);
        assertEquals("endpoint 必须原样传递", "/api/login", stub.lastArg);
    }

    /** 无记录 / 未采集 body / SPI 缺席三种降级都返回 null，绝不抛异常。 */
    @Test
    public void getStoredResponse_degradesToNullWithoutRecordBodyOrSpi() {
        ApiCaptureQueryRegistry.register(stub);
        assertNull("无采集记录", ApiCaptureContext.getCurrent().getStoredResponse("/api/login"));

        stub.lastView = viewWithBody(null);
        assertNull("记录存在但 body 未采集", ApiCaptureContext.getCurrent().getStoredResponse("/api/login"));

        ApiCaptureQueryRegistry.clear();
        assertNull("pw-route 缺席（SPI 未注册）", ApiCaptureContext.getCurrent().getStoredResponse("/api/login"));
    }

    /** 动作在 Playwright waitForResponse 内执行，返回真实响应 body 并按 endpoint 边界匹配 URL。 */
    @Test
    public void waitForApiResponse_waitsForRealPlaywrightResponseWithAction() {
        AtomicReference<Predicate<Response>> capturedPredicate = new AtomicReference<>();
        AtomicReference<Page.WaitForResponseOptions> capturedOptions = new AtomicReference<>();
        List<String> events = new ArrayList<>();
        when(page.waitForResponse(org.mockito.ArgumentMatchers.<Predicate<Response>>any(), any(Page.WaitForResponseOptions.class),
                any(Runnable.class))).thenAnswer(inv -> {
                    capturedPredicate.set(inv.getArgument(0));
                    capturedOptions.set(inv.getArgument(1));
                    events.add("wait-registered");
                    ((Runnable) inv.getArgument(2)).run();
                    return response;
                });
        when(response.finished()).thenReturn(null);
        when(response.text()).thenReturn("{\"ok\":true}");

        String body = ApiCaptureContext.getCurrent().waitForApiResponse(
                "/api/login", () -> events.add("action"), 1_500L);

        assertEquals("{\"ok\":true}", body);
        assertEquals("动作必须在 waitForResponse 注册之后执行",
                List.of("wait-registered", "action"), events);
        assertEquals("timeout 必须透传到 Playwright 选项", 1_500.0, capturedOptions.get().timeout, 0.0);
        verify(response).finished();
        verify(response).text();

        Predicate<Response> endpointPredicate = capturedPredicate.get();
        Response exactPath = mock(Response.class);
        when(exactPath.url()).thenReturn("https://host/api/login?next=1");
        assertTrue("路径端点应命中完整 URL", endpointPredicate.test(exactPath));

        Response fullUrl = mock(Response.class);
        when(fullUrl.url()).thenReturn("https://host/api/login");
        assertTrue("完整 URL 端点应命中", endpointPredicate.test(fullUrl));

        Response other = mock(Response.class);
        when(other.url()).thenReturn("https://host/api/login-history");
        assertFalse("边界必须为 / ? # 或结尾，不能误命中前缀相同的接口",
                endpointPredicate.test(other));
    }

    /** waitForApi(endpoint, action, timeout)：事件等待真实响应并返回完整只读快照。 */
    @Test
    public void waitForApi_returnsSnapshotBuiltFromRealResponse() {
        Request request = mock(Request.class);
        when(request.method()).thenReturn("POST");
        when(request.allHeaders()).thenReturn(Map.of("x-trace", "t-1"));
        when(response.request()).thenReturn(request);
        when(response.url()).thenReturn("https://host/api/login");
        when(response.status()).thenReturn(200);
        when(response.headers()).thenReturn(Map.of("content-type", "application/json"));
        when(response.headerValue("content-type")).thenReturn("application/json");
        when(response.finished()).thenReturn(null);
        when(response.text()).thenReturn("{\"ok\":true}");
        List<String> events = new ArrayList<>();
        when(page.waitForResponse(org.mockito.ArgumentMatchers.<Predicate<Response>>any(), any(Page.WaitForResponseOptions.class),
                any(Runnable.class))).thenAnswer(inv -> {
                    events.add("wait-registered");
                    ((Runnable) inv.getArgument(2)).run();
                    return response;
                });

        CapturedApiCallView view = ApiCaptureContext.getCurrent().waitForApi(
                "/api/login", () -> events.add("action"), 1_000L);

        assertTrue("动作必须在 waitForResponse 注册之后执行",
                events.equals(List.of("wait-registered", "action")));
        assertEquals("/api/login", view.pattern());
        assertEquals("POST", view.method());
        assertEquals("https://host/api/login", view.url());
        assertEquals("t-1", view.requestHeaders().get("x-trace"));
        assertEquals(Integer.valueOf(200), view.responseStatus());
        assertEquals("{\"ok\":true}", view.responseBody());
        assertEquals("application/json", view.contentType());
        assertTrue("响应体字节必须与文本一致",
                java.util.Arrays.equals("{\"ok\":true}".getBytes(java.nio.charset.StandardCharsets.UTF_8),
                        view.responseBodyBytes()));
        assertEquals(CaptureStage.BODY_MATERIALIZED, view.stage());
        assertEquals(RequestOriginView.UNKNOWN, view.origin());
        assertTrue("channels 为空（非路由采集快照）", view.channels().isEmpty());
    }

    /** waitForApi 超时 / 无 Page 与 waitForApiResponse 保持一致返回 null。 */
    @Test
    public void waitForApi_returnsNullOnTimeoutOrMissingPage() {
        when(page.waitForResponse(org.mockito.ArgumentMatchers.<Predicate<Response>>any(), any(Page.WaitForResponseOptions.class),
                any(Runnable.class))).thenThrow(new TimeoutError("Timeout 100ms exceeded"));
        assertNull(ApiCaptureContext.getCurrent().waitForApi("/api/login", () -> { }, 100L));

        PlaywrightManager.setProvider(new StubProvider(context, null));
        assertNull(ApiCaptureContext.getCurrent().waitForApi("/api/login", () -> { }, 100L));
    }

    /** 超时返回 null；动作仍会执行（由 Playwright 内部在等待注册后触发）。 */
    @Test
    public void waitForApiResponse_returnsNullOnTimeout() {
        AtomicBoolean ran = new AtomicBoolean(false);
        when(page.waitForResponse(org.mockito.ArgumentMatchers.<Predicate<Response>>any(), any(Page.WaitForResponseOptions.class),
                any(Runnable.class))).thenAnswer(inv -> {
                    ((Runnable) inv.getArgument(2)).run();
                    throw new TimeoutError("Timeout 100ms exceeded");
                });

        assertNull(ApiCaptureContext.getCurrent()
                .waitForApiResponse("/api/login", () -> ran.set(true), 100L));
        assertTrue("动作必须执行", ran.get());
    }

    /** 动作自身抛出的 TimeoutError 必须原样上抛，不能被等待响应超时的 catch 吞掉。 */
    @Test
    public void waitForApiResponse_rethrowsActionTimeoutError() {
        TimeoutError actionFailure = new TimeoutError("click action timeout");
        when(page.waitForResponse(org.mockito.ArgumentMatchers.<Predicate<Response>>any(), any(Page.WaitForResponseOptions.class),
                any(Runnable.class))).thenAnswer(inv -> {
                    Runnable action = inv.getArgument(2);
                    action.run();
                    return response;
                });

        try {
            ApiCaptureContext.getCurrent().waitForApiResponse(
                    "/api/login", () -> {
                        throw actionFailure;
                    }, 100L);
            fail("动作自身的 TimeoutError 不得被吞掉");
        } catch (TimeoutError actual) {
            assertSame(actionFailure, actual);
        }
    }

    /** 无 Page、响应体未完成、非法入参均安全返回 null。 */
    @Test
    public void waitForApiResponse_degradesSafely() {
        AtomicBoolean ran = new AtomicBoolean(false);

        assertNull("endpoint 为 null", ApiCaptureContext.getCurrent()
                .waitForApiResponse(null, () -> ran.set(true), 100L));
        assertNull("endpoint 为空白", ApiCaptureContext.getCurrent()
                .waitForApiResponse("  ", () -> ran.set(true), 100L));
        assertNull("action 为 null", ApiCaptureContext.getCurrent()
                .waitForApiResponse("/api/login", null, 100L));
        assertNull("timeout 非正数", ApiCaptureContext.getCurrent()
                .waitForApiResponse("/api/login", () -> ran.set(true), 0L));
        assertFalse("非法入参不得执行动作", ran.get());
        verifyNoInteractions(page);

        PlaywrightManager.setProvider(new StubProvider(context, null));
        assertNull("当前线程无 Page 时返回 null", ApiCaptureContext.getCurrent()
                .waitForApiResponse("/api/login", () -> ran.set(true), 100L));
        assertFalse("无 Page 时不得执行动作", ran.get());

        PlaywrightManager.setProvider(new StubProvider(context, page));
        when(page.waitForResponse(org.mockito.ArgumentMatchers.<Predicate<Response>>any(), any(Page.WaitForResponseOptions.class),
                any(Runnable.class))).thenReturn(response);
        when(response.finished()).thenReturn("net::ERR_FAILED");
        assertNull("响应未正常完成时返回 null", ApiCaptureContext.getCurrent()
                .waitForApiResponse("/api/login", () -> { }, 100L));
        verify(response, never()).text();
    }

    private static CapturedApiCallView viewWithBody(String body) {
        return new CapturedApiCallView("/api/login", "GET", "https://host/api/login",
                Map.of(), null, 200, Map.of(), body, false, 1L, false, 0L,
                Set.of(), "application/json", null, null);
    }

    /** 记录型 SPI 桩：断言门面是否把调用与参数原样转发（返回哨兵对象以验证透传）。 */
    private static final class StubQuery implements ApiCaptureQuery {

        private final List<CapturedApiCallView> sentinelAll = new ArrayList<>();
        private final List<CapturedApiCallView> sentinelLast = new ArrayList<>();
        private final List<CapturedApiCallView> sentinelByArg = new ArrayList<>();

        private Object lastContext;
        private String lastArg;
        private CapturedApiCallView lastView;

        @Override
        public List<CapturedApiCallView> getAllApiCalls(Object context) {
            this.lastContext = context;
            return sentinelAll;
        }

        @Override
        public List<CapturedApiCallView> getAllLastApiCalls(Object context) {
            this.lastContext = context;
            return sentinelLast;
        }

        @Override
        public CapturedApiCallView getLastApiCall(Object context, String endpoint) {
            this.lastContext = context;
            this.lastArg = endpoint;
            return lastView;
        }

        @Override
        public List<CapturedApiCallView> getCallsByUrl(Object context, String url) {
            this.lastContext = context;
            this.lastArg = url;
            return sentinelByArg;
        }

        @Override
        public List<CapturedApiCallView> getCallsByChannel(Object context, String channel) {
            this.lastContext = context;
            this.lastArg = channel;
            return sentinelByArg;
        }

        @Override
        public CapturedApiCallView waitForApi(Object context, Predicate<CapturedApiCallView> predicate,
                                              long timeoutMs) {
            this.lastContext = context;
            return null;
        }

        @Override
        public void resetCapturedApis(Object context) {
            this.lastContext = context;
        }
    }

    /** 运行时对象源替身：提供 Context 与 Page（其余获取路径本用例不触达）。 */
    private static final class StubProvider implements RuntimeProvider {

        private final BrowserContext context;
        private final Page page;

        private StubProvider(BrowserContext context, Page page) {
            this.context = context;
            this.page = page;
        }

        @Override
        public Playwright getPlaywright() {
            return null;
        }

        @Override
        public Browser getBrowser() {
            return null;
        }

        @Override
        public BrowserContext getContext() {
            return context;
        }

        @Override
        public Page getPage() {
            return page;
        }

        @Override
        public boolean isTestDouble() {
            return true;
        }
    }
}