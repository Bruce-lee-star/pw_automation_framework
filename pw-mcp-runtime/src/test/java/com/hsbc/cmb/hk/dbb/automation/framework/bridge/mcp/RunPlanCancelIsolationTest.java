package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.browser.BrowserToolHost;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.BrowserCommandChannel;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.Command;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.CommandResult;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.Snapshot;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.StepPlan;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.StepVerificationResult;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.observation.PageObservation;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.observation.PageObservationProvider;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * run_plan 取消隔离契约：run_plan 跑在独立靶场上，取消/落点拒绝只收口 plan 会话，
 * 绝不连带关掉交互 harness.lastPage（那会让随后 open_page 之后的 snapshot/locate 全部落空）。
 */
public class RunPlanCancelIsolationTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private String previousSchemes;
    private String previousFileRoots;

    @Before
    public void allowFileFixtures() {
        previousSchemes = System.getProperty(McpConfig.OUTBOUND_SCHEMES_PROPERTY);
        previousFileRoots = System.getProperty(McpConfig.OUTBOUND_FILE_ROOTS_PROPERTY);
        System.setProperty(McpConfig.OUTBOUND_SCHEMES_PROPERTY, "http,https,file");
        System.setProperty(McpConfig.OUTBOUND_FILE_ROOTS_PROPERTY, "/fixture.html");
    }

    @After
    public void restoreProperties() {
        restore(McpConfig.OUTBOUND_SCHEMES_PROPERTY, previousSchemes);
        restore(McpConfig.OUTBOUND_FILE_ROOTS_PROPERTY, previousFileRoots);
    }

    private static void restore(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }

    private static final String PLAN_JSON = """
            {"schemaVersion":1,"planId":"isolation-plan",
             "scope":{"url":{"allow":["file:///fixture.html"]}},
             "steps":[{"action":"NAVIGATE","params":{"url":"file:///fixture.html"},"scope":{}}]}
            """;

    /** 记录两类取消各自被调了几次的宿主：交互取消与 plan 取消必须可分。 */
    private static final class TrackingHost implements BrowserToolHost {
        final AtomicInteger interactiveCancels = new AtomicInteger();
        final AtomicInteger planCancels = new AtomicInteger();
        final AtomicInteger closes = new AtomicInteger();
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final CountDownLatch planCancelled = new CountDownLatch(1);
        volatile boolean blockRunPlan;
        /** 非 null 时作为 run_plan 的最终落点返回，用来触发落点拒绝分支。 */
        volatile String landingUrl;

        @Override
        public BrowserCommandChannel open(String url) {
            return new BrowserCommandChannel() {
                @Override
                public Snapshot snapshot() {
                    return new Snapshot(url, List.of());
                }

                @Override
                public CommandResult execute(Command command) {
                    throw new UnsupportedOperationException("not used");
                }
            };
        }

        @Override
        public void close(BrowserCommandChannel channel) {
            closes.incrementAndGet();
        }

        @Override
        public PageObservationProvider observationProvider() {
            return url -> new PageObservation(url, url, List.of(), "stub");
        }

        @Override
        public StepVerificationResult runPlan(StepPlan plan, String targetUrl) {
            entered.countDown();
            if (blockRunPlan) {
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return new StepVerificationResult(List.of(), landingUrl);
        }

        @Override
        public void cancelCurrentSession() {
            interactiveCancels.incrementAndGet();
        }

        @Override
        public void cancelPlanSession() {
            planCancels.incrementAndGet();
            planCancelled.countDown();
        }

        @Override
        public void closeAll() {
        }
    }

    private static JsonNode runPlanRequest(int id) throws Exception {
        var request = MAPPER.createObjectNode();
        request.put("jsonrpc", "2.0");
        request.put("id", id);
        request.put("method", "tools/call");
        var params = request.putObject("params");
        params.put("name", McpToolCatalog.RUN_PLAN);
        var args = params.putObject("arguments");
        args.put("planJson", PLAN_JSON);
        args.put("targetUrl", "file:///fixture.html");
        return request;
    }

    private static JsonNode handle(JsonNode request, BrowserToolAdapter browser) {
        return McpProtocol.handle(request, new SkeletonToolAdapter(), browser,
                ApiToolAdapter.unavailable(), GovernanceTestSupport.allowAll(GovernanceTestSupport.auditSink()),
                GovernanceTestSupport.context(), null, new ProtocolLimiters());
    }

    /** 适配器级：plan 定向取消只碰宿主 cancelPlanSession，绝不走交互会话取消。 */
    @Test
    public void cancelRunPlanDoesNotCloseInteractiveSession() {
        TrackingHost host = new TrackingHost();
        BrowserToolAdapter adapter = new BrowserToolAdapter(host);

        adapter.cancelPlanSessionOnly();

        assertEquals("plan 定向取消必须调用宿主 cancelPlanSession", 1, host.planCancels.get());
        assertEquals("plan 定向取消不得关闭交互页面会话", 0, host.interactiveCancels.get());
        assertEquals("不得走 host.close() 连带释放 Playwright", 0, host.closes.get());
    }

    /** 端到端：worker finally 在 run_plan 被放弃时只发 plan 定向取消，不碰交互 harness。 */
    @Test
    public void cancelRunPlanInvokesPlanHarnessCancelOnly() throws Exception {
        TrackingHost host = new TrackingHost();
        host.blockRunPlan = true;
        String call = MAPPER.writeValueAsString(runPlanRequest(1));
        String cancel = "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\","
                + "\"params\":{\"requestId\":1}}";
        String list = "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}";
        String input = String.join("\n", call, cancel, list) + "\n";
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        McpStdioServer.run(new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)),
                new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                new SkeletonToolAdapter(), new BrowserToolAdapter(host),
                GovernanceTestSupport.allowAll(GovernanceTestSupport.auditSink()),
                GovernanceTestSupport.context(), 5_000L);
        host.release.countDown();
        assertTrue("放弃 run_plan 的 worker 必须在返回时收口 plan 会话",
                host.planCancelled.await(10, TimeUnit.SECONDS));

        assertEquals("放弃 run_plan 必须收口 plan 会话", 1, host.planCancels.get());
        assertEquals("放弃 run_plan 绝不能关闭交互 harness.lastPage", 0, host.interactiveCancels.get());
        boolean cancelledSeen = out.toString(StandardCharsets.UTF_8).lines()
                .map(line -> {
                    try {
                        return MAPPER.readTree(line);
                    } catch (Exception e) {
                        return MAPPER.createObjectNode();
                    }
                })
                .anyMatch(frame -> frame.path("id").asInt() == 1
                        && frame.path("result").path("isError").asBoolean());
        assertTrue("客户端必须收到取消结果帧", cancelledSeen);
    }

    /** run_plan 落点被拒时只收口 plan 会话，绝不误伤交互页面。 */
    @Test
    public void runPlanLandingRejectionDoesNotCloseInteractiveSession() throws Exception {
        TrackingHost host = new TrackingHost();
        //  localhost 默认被出站策略拒绝（未开启 loopback 测试开关），用来触发落点拒绝。
        host.landingUrl = "http://localhost/landing";
        BrowserToolAdapter adapter = new BrowserToolAdapter(host);

        JsonNode frame = handle(runPlanRequest(3), adapter);
        assertNotNull(frame);
        JsonNode payload;
        try {
            payload = MAPPER.readTree(frame.at("/result/content/0/text").asText());
        } catch (Exception e) {
            throw new AssertionError("落点拒绝必须回结构化结果", e);
        }
        assertTrue("落点必须被拦", payload.path("blocked").asBoolean());
        assertEquals("落点拒绝标注为 landing", "landing", payload.path("blockedOn").asText());
        assertEquals("落点拒绝只收口 plan 会话", 1, host.planCancels.get());
        assertEquals("落点拒绝不得关闭交互页面会话", 0, host.interactiveCancels.get());
        assertEquals("不得释放整个 Playwright", 0, host.closes.get());
    }
}
