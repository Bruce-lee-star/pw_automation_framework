package com.hsbc.cmb.hk.dbb.automation.framework.route.monitor;

import com.hsbc.cmb.hk.dbb.automation.framework.common.route.CaptureStage;
import com.hsbc.cmb.hk.dbb.automation.framework.common.route.CapturedApiCallView;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.ApiSpec;
import com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.RouteCapability;
import com.microsoft.playwright.Request;
import com.microsoft.playwright.Response;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * route captured body 状态分层契约（MATCHED → ARRIVED → BODY_MATERIALIZED）。
 *
 * <p>锁定四条：① 请求命中/响应到达两阶段（仍在等待物化的非终态）业务完全不可见；
 * ② body 在业务线程物化后进入业务只读查询，且跨模块视图携带 {@link CaptureStage}；
 * ③ 已定案但 body 不可读的终态（3xx / 读取失败 / 超时）同样进入业务查询，
 *    responseBody=null、bodyUnavailableReason 非空，供业务凭 status/headers/timing 判断；
 * ④ 规则显式 {@code .captureBody(false)} 属"按配置完成"，业务可见但 body 为 null。
 *
 * <p>全部基于 Mockito 替身，不启动真实浏览器；body() 只在业务线程物化入口被调用。
 */
public class CaptureStageLifecycleTest {

    private static final String PATTERN = "/api/users/**";
    private static final String URL = "https://host/api/users/1";
    private static final String BODY = "{\"ok\":true}";

    private static ApiSpec spec(boolean captureBody) {
        return ApiSpec.builder(PATTERN, RouteCapability.MONITOR)
                .capture(true)
                .captureBody(captureBody)
                .build();
    }

    private static Request mockRequest() {
        Request request = mock(Request.class);
        when(request.method()).thenReturn("GET");
        when(request.url()).thenReturn(URL);
        when(request.headers()).thenReturn(Map.of());
        when(request.postData()).thenReturn(null);
        return request;
    }

    private static Response mockResponse(int status, String contentType, byte[] body) {
        Response response = mock(Response.class);
        when(response.url()).thenReturn(URL);
        when(response.status()).thenReturn(status);
        Map<String, String> headers = new HashMap<>();
        headers.put("content-type", contentType);
        when(response.headers()).thenReturn(headers);
        if (body != null) {
            when(response.body()).thenReturn(body);
        }
        return response;
    }

    private static CaptureSink newSink(long timeoutMs) {
        return new CaptureSink(100, timeoutMs);
    }

    private static void assertCount(CaptureSink sink, CaptureStage stage, int expected) {
        EnumMap<CaptureStage, Integer> counts = sink.stageCounts();
        assertEquals("stage=" + stage, Integer.valueOf(expected), counts.get(stage));
    }

    /**
     * 已定案但 body 不可读的终态必须在每个业务只读入口可见，且保留阶段、
     * bodyUnavailableReason 与 status/headers；消费式诊断通道仍返回同一条记录。
     */
    private static void assertUnmaterializedTerminalVisible(CaptureSink sink, CaptureStage expectedStage,
                                                            Integer expectedStatus) {
        List<CapturedApiCall> calls = sink.peek(); // peek 会先扫描超时并定案
        assertEquals("业务查询必须看到未物化终态", 1, calls.size());
        CapturedApiCall call = calls.get(0);
        assertEquals(expectedStage, call.stage());
        assertNotNull("必须说明 body 为何未物化", call.bodyUnavailableReason());
        assertFalse(call.bodyUnavailableReason().isEmpty());
        assertNull("未物化终态不得伪造响应体", call.responseBody());
        assertEquals(expectedStatus, call.responseStatus());

        assertEquals(1, sink.peek().size());
        assertNotNull(sink.lastOf(PATTERN));
        assertEquals(1, sink.byUrl(URL).size());
        assertEquals(1, sink.byChannel("MONITOR").size());
        assertNotNull(sink.waitFor(c -> true, 20L));
        assertCount(sink, expectedStage, 1);
        assertCount(sink, CaptureStage.BODY_MATERIALIZED, 0);

        CapturedApiCallView view = CaptureSink.toView(call);
        assertEquals(expectedStage, view.stage());
        assertFalse("未物化终态不应被标记为 body 已物化", view.isBodyMaterialized());
        assertEquals(call.bodyUnavailableReason(), view.bodyUnavailableReason());
        assertNull(view.responseBody());
        assertEquals(expectedStatus, view.responseStatus());

        List<CapturedApiCall> diagnostics = sink.dump();
        assertEquals("消费式诊断通道必须保留未物化终态", 1, diagnostics.size());
    }

    @Test
    public void matchedStageIsInvisibleToBusinessReads() {
        CaptureSink sink = newSink(30_000L);
        assertTrue(sink.recordRequest(mockRequest(), spec(true)));

        assertCount(sink, CaptureStage.MATCHED, 1);
        assertCount(sink, CaptureStage.ARRIVED, 0);
        assertCount(sink, CaptureStage.BODY_MATERIALIZED, 0);
        assertTrue(sink.all().isEmpty());
        assertTrue(sink.peek().isEmpty());
        assertNull(sink.lastOf(PATTERN));
        assertNull(sink.waitFor(call -> true, 20L));
    }

    @Test
    public void arrivedStageHoldsHandleWithoutReadingBody() {
        CaptureSink sink = newSink(30_000L);
        ApiSpec spec = spec(true);
        Request request = mockRequest();
        sink.recordRequest(request, spec);
        Response response = mockResponse(200, "application/json",
                BODY.getBytes(StandardCharsets.UTF_8));
        sink.onResponseForSpec(spec, request, response);

        assertCount(sink, CaptureStage.MATCHED, 0);
        assertCount(sink, CaptureStage.ARRIVED, 1);
        assertCount(sink, CaptureStage.BODY_MATERIALIZED, 0);
        verify(response, never()).body(); // 响应到达路径零协议调用
    }

    @Test
    public void bodyMaterializedIsTheOnlyBusinessVisibleStage() {
        CaptureSink sink = newSink(30_000L);
        ApiSpec spec = spec(true);
        Request request = mockRequest();
        sink.recordRequest(request, spec);
        Response response = mockResponse(200, "application/json",
                BODY.getBytes(StandardCharsets.UTF_8));
        sink.onResponseForSpec(spec, request, response);

        sink.materializeArrivedBodies();

        assertCount(sink, CaptureStage.MATCHED, 0);
        assertCount(sink, CaptureStage.ARRIVED, 0);
        assertCount(sink, CaptureStage.BODY_MATERIALIZED, 1);
        verify(response).body();

        List<CapturedApiCall> calls = sink.all();
        assertEquals(1, calls.size());
        CapturedApiCall call = calls.get(0);
        assertEquals(CaptureStage.BODY_MATERIALIZED, call.stage());
        assertNull(call.bodyUnavailableReason());

        CapturedApiCallView view = CaptureSink.toView(call);
        assertEquals(CaptureStage.BODY_MATERIALIZED, view.stage());
        assertTrue(view.isBodyMaterialized());
        assertEquals(BODY, view.responseBody());
    }

    @Test
    public void captureBodyOffStillMaterializesByConfiguration() {
        CaptureSink sink = newSink(30_000L);
        ApiSpec spec = spec(false);
        Request request = mockRequest();
        sink.recordRequest(request, spec);
        Response response = mockResponse(200, "application/json",
                BODY.getBytes(StandardCharsets.UTF_8));
        sink.onResponseForSpec(spec, request, response);

        sink.materializeArrivedBodies();

        assertCount(sink, CaptureStage.BODY_MATERIALIZED, 1);
        List<CapturedApiCall> calls = sink.all();
        assertEquals("显式关闭读体不等于不采集，记录仍须对业务可见", 1, calls.size());
        assertEquals(CaptureStage.BODY_MATERIALIZED, calls.get(0).stage());
        assertNull(calls.get(0).responseBody());
        verify(response, never()).body();
    }

    @Test
    public void redirectRemainsArrivedAndIsBusinessVisibleWithUnavailableBody() {
        CaptureSink sink = newSink(30_000L);
        ApiSpec spec = spec(true);
        Request request = mockRequest();
        sink.recordRequest(request, spec);
        sink.onResponseForSpec(spec, request,
                mockResponse(302, "text/html", "<html></html>".getBytes(StandardCharsets.UTF_8)));

        assertUnmaterializedTerminalVisible(sink, CaptureStage.ARRIVED, Integer.valueOf(302));
    }

    @Test
    public void unreadableBodyTerminalRecordExposesStatusHeadersAndReason() {
        CaptureSink sink = newSink(30_000L);
        ApiSpec spec = spec(true);
        Request request = mockRequest();
        Response response = mockResponse(503, "application/json", null);
        when(response.body()).thenThrow(new RuntimeException("driver handle gone"));

        sink.recordRequest(request, spec);
        sink.onResponseForSpec(spec, request, response);

        List<CapturedApiCall> calls = sink.peek();
        assertEquals(1, calls.size());
        CapturedApiCall call = calls.get(0);
        assertEquals(CaptureStage.ARRIVED, call.stage());
        assertEquals(Integer.valueOf(503), call.responseStatus());
        assertEquals("application/json", call.responseHeaders().get("content-type"));
        assertNull(call.responseBody());
        assertNotNull(call.bodyUnavailableReason());
        assertFalse(call.bodyUnavailableReason().isEmpty());
        assertEquals(1L, sink.bodyReadFailureCount());
    }

    @Test
    public void bodyReadFailureRemainsArrivedAndIsBusinessVisibleWithUnavailableBody() {
        CaptureSink sink = newSink(30_000L);
        ApiSpec spec = spec(true);
        Request request = mockRequest();
        Response response = mockResponse(200, "application/json", null);
        when(response.body()).thenThrow(new RuntimeException("driver handle gone"));
        sink.recordRequest(request, spec);
        sink.onResponseForSpec(spec, request, response);

        assertUnmaterializedTerminalVisible(sink, CaptureStage.ARRIVED, Integer.valueOf(200));
        assertEquals(1L, sink.bodyReadFailureCount());
    }

    @Test
    public void timeoutRemainsMatchedAndIsBusinessVisibleWithUnavailableBody() {
        CaptureSink sink = newSink(-1L); // 负窗口：下一次扫描必定超时定案
        sink.recordRequest(mockRequest(), spec(true));

        assertUnmaterializedTerminalVisible(sink, CaptureStage.MATCHED, null);
        assertEquals(1L, sink.timedOutCount());
    }

    /** 超时记录保留请求侧快照，但不得伪造任何响应字段。 */
    @Test
    public void timedOutRecordExposesRequestSnapshotButNoResponse() {
        CaptureSink sink = newSink(-1L);
        Request request = mockRequest();
        when(request.headers()).thenReturn(Map.of("x-request-id", "r-1"));
        when(request.postData()).thenReturn("payload");
        sink.recordRequest(request, spec(true));

        List<CapturedApiCall> calls = sink.peek(); // 超时扫描只在 peek/dump 入口触发
        assertEquals(1, calls.size());
        CapturedApiCall call = calls.get(0);
        assertEquals(CaptureStage.MATCHED, call.stage());
        assertTrue(call.timedOut());
        assertEquals("r-1", call.requestHeaders().get("x-request-id"));
        assertEquals("payload", call.requestBodyPreview());
        assertNull(call.responseStatus());
        assertTrue(call.responseHeaders().isEmpty());
        assertNull(call.responseBody());
        assertNotNull(call.bodyUnavailableReason());
        assertFalse(call.bodyUnavailableReason().isEmpty());
    }
}
