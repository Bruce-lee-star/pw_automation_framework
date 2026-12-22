package com.hsbc.cmb.hk.dbb.automation.framework.web.route.core;

import com.hsbc.cmb.hk.dbb.automation.framework.common.route.ApiCaptureQuery;
import com.hsbc.cmb.hk.dbb.automation.framework.common.route.ApiCaptureQueryRegistry;
import com.hsbc.cmb.hk.dbb.automation.framework.common.route.CaptureStage;
import com.hsbc.cmb.hk.dbb.automation.framework.common.route.CapturedApiCallView;
import com.hsbc.cmb.hk.dbb.automation.framework.web.core.RuntimeProvider;
import com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.PlaywrightManager;
import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.TimeoutError;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * {@link ApiCaptureContext} 门面契约：查询与等待全部经 pw-core SPI，
 * 等待链路复用 route 采集序号与历史通道，不再注册 Playwright response 事件。
 *
 * <p><b>测试卫生</b>：{@link ApiCaptureQueryRegistry} 与 {@code PlaywrightManager} 的 provider 都是
 * <b>进程级静态</b>，故 {@code @Before/@After} 双双复位，避免污染同 JVM 其它用例。
 */
public class ApiCaptureContextTest {

    private BrowserContext context;
    private Page page;
    private final StubQuery stub = new StubQuery();

    @Before
    public void setUp() {
        ApiCaptureQueryRegistry.clear();
        context = mock(BrowserContext.class);
        page = mock(Page.class);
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

    @Test
    public void getStoredResponse_returnsResponseBodyOfLastCall() {
        ApiCaptureQueryRegistry.register(stub);
        stub.lastView = viewWithBody("{\"ok\":true}");

        assertEquals("{\"ok\":true}", ApiCaptureContext.getCurrent().getStoredResponse("/api/login"));
        assertSame("必须按当前线程 Context 隔离", context, stub.lastContext);
        assertEquals("endpoint 必须原样传递", "/api/login", stub.lastArg);
    }

    /** 已定案但 body 不可读的记录仍须通过业务门面可见；body 本身为 null。 */
    @Test
    public void getLastApiCall_seesUnmaterializedRecordWithBodyUnavailableReason() {
        ApiCaptureQueryRegistry.register(stub);
        stub.lastView = new CapturedApiCallView("/api/login", "GET", "https://host/api/login",
                Map.of(), null, 302, Map.of("location", "/next"), null, false, 1L, false, 0L,
                Set.of("MONITOR"), "text/html", null, null,
                CaptureStage.ARRIVED, "redirect response body not available");

        CapturedApiCallView view = ApiCaptureContext.getCurrent().getLastApiCall("/api/login");

        assertNotNull("未物化终态必须在业务查询结果中", view);
        assertEquals(CaptureStage.ARRIVED, view.stage());
        assertEquals("redirect response body not available", view.bodyUnavailableReason());
        assertEquals(Integer.valueOf(302), view.responseStatus());
        assertEquals("/next", view.responseHeaders().get("location"));
        assertNull(view.responseBody());
    }

    @Test
    public void getStoredResponse_degradesToNullWithoutRecordBodyOrSpi() {
        ApiCaptureQueryRegistry.register(stub);
        assertNull("无采集记录", ApiCaptureContext.getCurrent().getStoredResponse("/api/login"));

        stub.lastView = viewWithBody(null);
        assertNull("记录存在但 body 未采集", ApiCaptureContext.getCurrent().getStoredResponse("/api/login"));

        ApiCaptureQueryRegistry.clear();
        assertNull("pw-route 缺席（SPI 未注册）", ApiCaptureContext.getCurrent().getStoredResponse("/api/login"));
    }

    /** 等待完全走 SPI 快照；动作在等待注册后执行，endpoint 谓词按 URL 边界匹配。 */
    @Test
    public void waitForApiResponse_returnsCapturedSnapshotBody() {
        ApiCaptureQueryRegistry.register(stub);
        stub.sequence = 7L;
        stub.waitResult = viewWithBody("{\"ok\":true}");
        List<String> events = new ArrayList<>();

        String body = ApiCaptureContext.getCurrent().waitForApiResponse(
                "/api/login", () -> events.add("action"), 1_500L);

        assertEquals("{\"ok\":true}", body);
        assertEquals(List.of("action"), events);
        assertEquals("等待必须发生在动作之后", 1, stub.waitCalls);
        assertEquals("timeout 必须透传给 SPI", 1_500L, stub.lastTimeoutMs);

        Predicate<CapturedApiCallView> endpointPredicate = stub.lastPredicate;
        assertTrue("路径端点应命中完整 URL", endpointPredicate.test(viewWithUrl("https://host/api/login?next=1")));
        assertTrue("完整 URL 端点应命中", endpointPredicate.test(viewWithUrl("https://host/api/login")));
        assertFalse("边界必须为 / ? # 或结尾，不能误命中前缀相同的接口",
                endpointPredicate.test(viewWithUrl("https://host/api/login-history")));
    }

    /** 不得重新注册 response 事件订阅；page 对象应完全未被触碰。 */
    @Test
    public void waitForApiResponse_doesNotRegisterResponseEventListener() {
        ApiCaptureQueryRegistry.register(stub);
        stub.waitResult = viewWithBody("ok");

        assertEquals("ok", ApiCaptureContext.getCurrent().waitForApiResponse(
                "/api/login", () -> { }, 1_000L));

        verifyNoInteractions(page);
    }

    /** 动作前取采集序号，动作后的等待只接受 sequence+1 起的记录，避免过期命中。 */
    @Test
    public void waitForApiResponse_usesCaptureSequenceToAvoidStaleHit() {
        ApiCaptureQueryRegistry.register(stub);
        stub.sequence = 41L;
        stub.waitResult = viewWithBody("fresh");

        assertEquals("fresh", ApiCaptureContext.getCurrent().waitForApiResponse(
                "/api/login", () -> { }, 1_000L));
        assertEquals("门槛必须是动作前序号 +1", 42L, stub.lastMinCaptureSeq);
        assertSame(context, stub.lastContext);
    }

    /** waitForApi 返回 SPI 提供的已物化快照，不自行构造 Playwright Response 视图。 */
    @Test
    public void waitForApi_returnsCapturedSnapshot() {
        ApiCaptureQueryRegistry.register(stub);
        CapturedApiCallView captured = viewWithBody("{\"ok\":true}");
        stub.waitResult = captured;

        CapturedApiCallView view = ApiCaptureContext.getCurrent().waitForApi(
                "/api/login", () -> { }, 1_000L);

        assertSame("必须原样返回 route 采集快照", captured, view);
        assertEquals(CaptureStage.BODY_MATERIALIZED, view.stage());
        assertSame(context, stub.lastContext);
    }

    @Test
    public void waitForApi_returnsNullOnTimeoutOrMissingSpi() {
        ApiCaptureQueryRegistry.register(stub);
        stub.waitResult = null;
        assertNull(ApiCaptureContext.getCurrent().waitForApi("/api/login", () -> { }, 100L));

        ApiCaptureQueryRegistry.clear();
        assertNull("SPI 缺席时安全降级", ApiCaptureContext.getCurrent().waitForApi("/api/login", () -> { }, 100L));
    }

    @Test
    public void waitForApiResponse_returnsNullOnTimeout() {
        ApiCaptureQueryRegistry.register(stub);
        AtomicBoolean ran = new AtomicBoolean(false);

        assertNull(ApiCaptureContext.getCurrent()
                .waitForApiResponse("/api/login", () -> ran.set(true), 100L));
        assertTrue("动作必须执行", ran.get());
    }

    @Test
    public void waitForApiResponse_rethrowsActionTimeoutError() {
        ApiCaptureQueryRegistry.register(stub);
        TimeoutError actionFailure = new TimeoutError("click action timeout");

        try {
            ApiCaptureContext.getCurrent().waitForApiResponse(
                    "/api/login", () -> {
                        throw actionFailure;
                    }, 100L);
            fail("动作自身的 TimeoutError 不得被吞掉");
        } catch (TimeoutError actual) {
            assertSame(actionFailure, actual);
        }
        assertEquals("动作失败后不得发起等待", 0, stub.waitCalls);
    }

    @Test
    public void waitForApiResponse_degradesSafely() {
        ApiCaptureQueryRegistry.register(stub);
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
        assertEquals(0, stub.waitCalls);
        verifyNoInteractions(page);
    }

    private static CapturedApiCallView viewWithBody(String body) {
        return new CapturedApiCallView("/api/login", "GET", "https://host/api/login",
                Map.of(), null, 200, Map.of(), body, false, 1L, false, 0L,
                Set.of(), "application/json", null, null);
    }

    private static CapturedApiCallView viewWithUrl(String url) {
        return new CapturedApiCallView("/api/login", "GET", url,
                Map.of(), null, 200, Map.of(), "ok", false, 1L, false, 0L,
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
        private CapturedApiCallView waitResult;
        private long sequence = -1L;
        private long lastMinCaptureSeq;
        private long lastTimeoutMs;
        private int waitCalls;
        private Predicate<CapturedApiCallView> lastPredicate;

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
        public long capturedApiSequence(Object context) {
            this.lastContext = context;
            return sequence;
        }

        @Override
        public CapturedApiCallView waitForApi(Object context, Predicate<CapturedApiCallView> predicate,
                                              long timeoutMs) {
            return waitForApi(context, predicate, timeoutMs, 0L);
        }

        @Override
        public CapturedApiCallView waitForApi(Object context, Predicate<CapturedApiCallView> predicate,
                                              long timeoutMs, long minCaptureSeq) {
            this.lastContext = context;
            this.lastPredicate = predicate;
            this.lastTimeoutMs = timeoutMs;
            this.lastMinCaptureSeq = minCaptureSeq;
            this.waitCalls++;
            return waitResult;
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
