package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.browser.BrowserToolHost;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.BrowserCommandChannel;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.Command;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.CommandResult;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.LocatorSpec;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.Snapshot;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.SnapshotVerificationResult;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.StepPlan;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.StepVerificationResult;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.observation.ObservedElement;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.observation.PageObservation;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.observation.PageObservationProvider;
import com.hsbc.cmb.hk.dbb.automation.framework.common.assertion.AssertionFailure;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * 浏览器工具面的契约测试：不启动浏览器，只验证装配可见性、白名单与参数门禁。
 */
public class BrowserMcpContractTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    public void browserToolsAreHiddenWhenHostIsNotConfigured() throws Exception {
        JsonNode frame = call(1, "tools/list", null, BrowserToolAdapter.unavailable());
        List<String> names = names(frame);
        assertEquals(5, names.size());
        assertFalse("未装配宿主时不得列出浏览器工具", names.contains("open_page"));
        assertFalse(names.contains("run_plan"));
    }

    @Test
    public void browserToolsAreListedWhenHostIsConfigured() throws Exception {
        JsonNode frame = call(1, "tools/list", null, new BrowserToolAdapter(new NoopHost()));
        List<String> names = names(frame);
        assertTrue(names.contains("open_page"));
        assertTrue(names.contains("snapshot"));
        assertTrue(names.contains("locate_element"));
        assertTrue(names.contains("perform_action"));
        assertTrue(names.contains("close_page"));
        assertTrue(names.contains("run_plan"));

        JsonNode locate = tool(frame, "locate_element");
        assertEquals("text", locate.at("/inputSchema/required/0").asText());
        assertTrue(locate.at("/inputSchema/properties/roles").isObject());

        JsonNode perform = tool(frame, "perform_action");
        assertEquals(2, perform.at("/inputSchema/required").size());
        assertTrue(perform.at("/inputSchema/properties/value").isObject());

        JsonNode snapshot = tool(frame, "snapshot");
        assertEquals("integer", snapshot.at("/inputSchema/properties/maxElements/type").asText());
        assertEquals(McpBoundaries.MAX_SNAPSHOT_ELEMENTS,
                snapshot.at("/inputSchema/properties/maxElements/maximum").asInt());
        assertEquals(0, snapshot.at("/inputSchema/properties/offset/minimum").asInt());
    }

    @Test
    public void callingBrowserToolWithoutHostFailsClosed() throws Exception {
        JsonNode frame = call(1, "tools/call", arguments("open_page", MAPPER.createObjectNode()
                .put("url", "https://example.test")), BrowserToolAdapter.unavailable());
        assertEquals(McpProtocol.METHOD_NOT_FOUND, frame.at("/error/code").asInt());
    }

    @Test
    public void openPageRequiresUrl() throws Exception {
        JsonNode frame = call(1, "tools/call", arguments("open_page", MAPPER.createObjectNode()),
                new BrowserToolAdapter(new NoopHost()));
        assertEquals(McpProtocol.INVALID_PARAMS, frame.at("/error/code").asInt());
        assertTrue(frame.at("/error/message").asText().contains("url"));
    }

    @Test
    public void unsupportedActionIsRejectedBeforeTouchingBrowser() throws Exception {
        JsonNode frame = call(1, "tools/call", arguments("perform_action",
                        MAPPER.createObjectNode().put("action", "EVAL")
                                .put("target", "role=button;name=Submit")),
                new BrowserToolAdapter(new NoopHost()));
        assertEquals(McpProtocol.INVALID_PARAMS, frame.at("/error/code").asInt());
        assertTrue(frame.at("/error/message").asText().contains("unsupported action"));
    }

    @Test
    public void extraArgumentIsRejectedByWhitelist() throws Exception {
        JsonNode frame = call(1, "tools/call", arguments("snapshot",
                        MAPPER.createObjectNode().put("out", "C:/tmp")),
                new BrowserToolAdapter(new NoopHost()));
        assertEquals(McpProtocol.INVALID_PARAMS, frame.at("/error/code").asInt());
    }

    @Test
    public void runPlanExposesPerStepFailureDetails() throws Exception {
        String planJson = """
                {"schemaVersion":1,"planId":"detail-plan",
                 "scope":{"url":{"allow":["file:///fixture.html"]}},
                 "steps":[
                  {"action":"NAVIGATE","params":{"url":"file:///fixture.html"},"scope":{}},
                  {"action":"FILL","target":"role=textbox;name=Account","params":{"value":"top-secret-value"},
                   "scope":{"value":{"allow":["top-secret-value"]}}},
                  {"action":"CLICK","target":"role=button;name=Submit","params":{},"scope":{}}
                ]}
                """;
        StepVerificationResult result = new StepVerificationResult(List.of(
                SnapshotVerificationResult.pass(1),
                new SnapshotVerificationResult(false, List.of(
                        new AssertionFailure("value mismatch", "masked-expected", "***"),
                        new AssertionFailure("element not visible", "visible", "hidden")),
                        2, 0, "digest-step-1"),
                SnapshotVerificationResult.pass(0)));

        JsonNode frame = call(1, "tools/call", arguments("run_plan", MAPPER.createObjectNode()
                .put("planJson", planJson).put("targetUrl", "file:///fixture.html")),
                new BrowserToolAdapter(new FixedHost(result)));
        assertTrue(frame.at("/result/isError").asBoolean());
        JsonNode payload = payload(frame);

        assertFalse(payload.path("allPassed").asBoolean());
        assertEquals(1, payload.path("failedStepCount").asInt());
        assertEquals(2, payload.path("failureCount").asInt());
        assertFalse(payload.path("detailsTruncated").asBoolean());

        JsonNode step = payload.at("/failedSteps/0");
        assertEquals(1, step.path("index").asInt());
        assertEquals("FILL", step.path("action").asText());
        assertEquals("role=textbox;name=Account", step.path("target").asText());
        assertEquals(2, step.path("checkedExpectations").asInt());
        assertEquals(0, step.path("passedExpectations").asInt());
        assertEquals(2, step.path("failureCount").asInt());
        assertEquals("digest-step-1", step.path("digest").asText());

        JsonNode firstFailure = payload.at("/failures/0");
        assertEquals(1, firstFailure.path("step").asInt());
        assertEquals("FILL", firstFailure.path("action").asText());
        assertEquals("role=textbox;name=Account", firstFailure.path("target").asText());
        assertEquals("value mismatch", firstFailure.path("message").asText());
        assertEquals("masked-expected", firstFailure.path("expected").asText());
        assertEquals("***", firstFailure.path("actual").asText());

        assertFalse("run_plan 不得回显 FILL 的输入值（可能含口令/账号）",
                payload.toString().contains("top-secret-value"));
    }

    @Test
    public void runPlanDetailListsAreBoundedWhileCountsStayExact() throws Exception {
        List<AssertionFailure> many = new ArrayList<>();
        for (int i = 0; i < 60; i++) {
            many.add(new AssertionFailure("fail-" + i, "expected-" + i, "actual-" + i));
        }
        StepVerificationResult result = new StepVerificationResult(List.of(
                new SnapshotVerificationResult(false, many, 60, 0)));
        String planJson = """
                {"schemaVersion":1,"planId":"bounded-plan","steps":[
                  {"action":"CLICK","target":"role=button;name=Submit","params":{},"scope":{}}
                ]}
                """;

        JsonNode frame = call(1, "tools/call", arguments("run_plan", MAPPER.createObjectNode()
                .put("planJson", planJson).put("targetUrl", "file:///fixture.html")),
                new BrowserToolAdapter(new FixedHost(result)));
        JsonNode payload = payload(frame);

        assertEquals(60, payload.path("failureCount").asInt());
        assertEquals(1, payload.path("failedStepCount").asInt());
        assertTrue("被裁剪时必须显式标记", payload.path("detailsTruncated").asBoolean());
        assertEquals(50, payload.path("failures").size());
        assertEquals(1, payload.path("failedSteps").size());
        assertEquals("fail-0", payload.at("/failures/0/message").asText());
    }

    @Test
    public void snapshotKeepsDuplicateRoleNameWithIndexedRefsAndContext() throws Exception {
        Snapshot.ElementState overlayContinue = new Snapshot.ElementState(
                "role=button;name=Continue;nth=1", "button", "Continue",
                true, true, "Continue", 2, "main", List.of(), false, null);
        Snapshot snapshot = new Snapshot("file:///fixture.html", List.of(
                new Snapshot.ElementState("role=button;name=Continue", "button", "Continue",
                        true, true, "Continue"),
                new Snapshot.ElementState("role=dialog;name=Confirm", "dialog", "Confirm",
                        true, true, "", 1, "main", List.of(overlayContinue), false, null),
                // 无名称元素不参与重复统计，仍按 role + nth 列出
                new Snapshot.ElementState("role=generic", "generic", "", true, true, ""),
                new Snapshot.ElementState("role=generic;nth=1", "generic", "", true, true, "")));
        List<ObservedElement> observed = List.of(
                new ObservedElement("button", "Continue", "Continue", true, true,
                        List.of(LocatorSpec.role("button", "Continue", 0)), Map.of(), null, true),
                new ObservedElement("button", "Continue", "Continue", true, true,
                        List.of(LocatorSpec.role("button", "Continue", 1)), Map.of(), null, false));
        BrowserToolAdapter adapter = new BrowserToolAdapter(
                new SnapshotHost(snapshot, observed, List.of("Pending", "Reference: REF-42")));

        payload(call(1, "tools/call", arguments("open_page",
                MAPPER.createObjectNode().put("url", "file:///fixture.html")), adapter));
        JsonNode payload = payload(call(2, "tools/call", arguments("snapshot",
                MAPPER.createObjectNode()), adapter));

        assertEquals("Pending\nReference: REF-42", payload.path("textSummary").asText());
        assertFalse(payload.path("textSummaryTruncated").asBoolean());
        assertTrue(payload.path("textSummaryBytes").asInt() > 0);
        assertEquals(5, payload.path("total").asInt());
        assertEquals(5, payload.path("returned").asInt());
        assertEquals(5, payload.path("elements").size());
        assertFalse(payload.path("truncatedForMcp").asBoolean());

        JsonNode group = payload.at("/duplicateGroups/0");
        assertEquals("button", group.path("role").asText());
        assertEquals("Continue", group.path("name").asText());
        assertEquals(2, group.path("count").asInt());
        assertEquals(2, payload.path("duplicated").asInt());

        JsonNode pageButton = payload.at("/elements/0");
        assertEquals("role=button;name=Continue;nth=0", pageButton.path("ref").asText());
        assertEquals("", pageButton.path("context").asText());
        assertTrue("被遮罩拦住的按钮必须标记 occluded", pageButton.path("occluded").asBoolean());
        JsonNode overlayButton = payload.at("/elements/2");
        assertEquals("role=button;name=Continue;nth=1", overlayButton.path("ref").asText());
        assertEquals("dialog \"Confirm\"", overlayButton.path("context").asText());
        assertFalse("遮罩上的按钮不应标记为被遮挡", overlayButton.path("occluded").asBoolean());
        assertFalse("未提供遮挡判定的元素不得伪造 occluded 字段",
                payload.at("/elements/1").has("occluded"));
    }

    @Test
    public void snapshotTextSummaryIsByteBoundedAndNeverSplitsCharacter() throws Exception {
        String chinese = "账".repeat(400); // 400 字符 × 3 字节 = 1200 字节
        List<String> lines = List.of(chinese, "下".repeat(400)); // 累计 2400 > 2048
        Snapshot snapshot = new Snapshot("file:///fixture.html", List.of());
        BrowserToolAdapter adapter = new BrowserToolAdapter(new SnapshotHost(snapshot, List.of(), lines));

        payload(call(1, "tools/call", arguments("open_page",
                MAPPER.createObjectNode().put("url", "file:///fixture.html")), adapter));
        JsonNode payload = payload(call(2, "tools/call", arguments("snapshot",
                MAPPER.createObjectNode()), adapter));

        assertEquals(chinese, payload.path("textSummary").asText());
        assertEquals(1200, payload.path("textSummaryBytes").asInt());
        assertTrue(payload.path("textSummaryTruncated").asBoolean());
    }

    @Test
    public void snapshotPagesWithOffsetAndMaxElements() throws Exception {
        Snapshot snapshot = new Snapshot("file:///fixture.html", List.of(
                new Snapshot.ElementState("role=button;name=A", "button", "A", true, true, "A"),
                new Snapshot.ElementState("role=button;name=B", "button", "B", true, true, "B"),
                new Snapshot.ElementState("role=button;name=C", "button", "C", true, true, "C")));
        BrowserToolAdapter adapter = new BrowserToolAdapter(new SnapshotHost(snapshot));
        payload(call(1, "tools/call", arguments("open_page",
                MAPPER.createObjectNode().put("url", "file:///fixture.html")), adapter));

        JsonNode first = snapshotPayload(adapter, MAPPER.createObjectNode().put("maxElements", 1));
        assertEquals(3, first.path("total").asInt());
        assertEquals(0, first.path("offset").asInt());
        assertEquals(1, first.path("returned").asInt());
        assertEquals("A", first.at("/elements/0/name").asText());
        assertTrue("窗口之后仍有元素时必须标记截断", first.path("truncatedForMcp").asBoolean());

        JsonNode second = snapshotPayload(adapter, MAPPER.createObjectNode()
                .put("offset", 1).put("maxElements", 1));
        assertEquals("B", second.at("/elements/0/name").asText());
        assertTrue(second.path("truncatedForMcp").asBoolean());

        // 客户端把数字写成字符串也接受（schema 声明 integer，但 JSON 里常见 "2"）
        JsonNode last = snapshotPayload(adapter, MAPPER.createObjectNode()
                .put("offset", "2").put("maxElements", "5"));
        assertEquals(2, last.path("offset").asInt());
        assertEquals(1, last.path("returned").asInt());
        assertEquals("C", last.at("/elements/0/name").asText());
        assertFalse("窗口已到末尾不得再报截断", last.path("truncatedForMcp").asBoolean());
    }

    @Test
    public void snapshotRejectsOutOfRangeWindow() throws Exception {
        Snapshot snapshot = new Snapshot("file:///fixture.html", List.of(
                new Snapshot.ElementState("role=button;name=A", "button", "A", true, true, "A")));
        BrowserToolAdapter adapter = new BrowserToolAdapter(new SnapshotHost(snapshot));
        payload(call(1, "tools/call", arguments("open_page",
                MAPPER.createObjectNode().put("url", "file:///fixture.html")), adapter));

        JsonNode tooSmall = call(2, "tools/call", arguments("snapshot",
                MAPPER.createObjectNode().put("maxElements", 0)), adapter);
        assertEquals(McpProtocol.INVALID_PARAMS, tooSmall.at("/error/code").asInt());
        assertTrue(tooSmall.at("/error/message").asText().contains("maxElements"));

        JsonNode negative = call(3, "tools/call", arguments("snapshot",
                MAPPER.createObjectNode().put("offset", -1)), adapter);
        assertEquals(McpProtocol.INVALID_PARAMS, negative.at("/error/code").asInt());

        JsonNode notNumber = call(4, "tools/call", arguments("snapshot",
                MAPPER.createObjectNode().put("offset", "first")), adapter);
        assertEquals(McpProtocol.INVALID_PARAMS, notNumber.at("/error/code").asInt());
    }

    private static JsonNode payload(JsonNode frame) throws Exception {
        JsonNode text = frame.at("/result/content/0/text");
        assertTrue("工具结果必须是单帧 JSON 文本", text.isTextual());
        return MAPPER.readTree(text.asText());
    }

    private static JsonNode snapshotPayload(BrowserToolAdapter adapter, JsonNode args) throws Exception {
        return payload(call(2, "tools/call", arguments("snapshot", args), adapter));
    }

    private static JsonNode call(int id, String method, JsonNode params,
                                 BrowserToolAdapter browser) throws Exception {
        var request = MAPPER.createObjectNode();
        request.put("jsonrpc", "2.0");
        request.put("id", id);
        request.put("method", method);
        if (params != null) {
            request.set("params", params);
        }
        JsonNode frame = McpProtocol.handle(request, new SkeletonToolAdapter(), browser,
                GovernanceTestSupport.allowAll(GovernanceTestSupport.auditSink()),
                GovernanceTestSupport.context());
        assertNotNull(frame);
        return frame;
    }

    private static JsonNode arguments(String name, JsonNode args) {
        var params = MAPPER.createObjectNode();
        params.put("name", name);
        params.set("arguments", args);
        return params;
    }

    private static List<String> names(JsonNode frame) {
        List<String> names = new ArrayList<>();
        frame.at("/result/tools").forEach(tool -> names.add(tool.path("name").asText()));
        return names;
    }

    private static JsonNode tool(JsonNode frame, String name) {
        for (JsonNode tool : frame.at("/result/tools")) {
            if (name.equals(tool.path("name").asText())) {
                return tool;
            }
        }
        throw new AssertionError("tool not found: " + name);
    }

    /** 只验证装配与参数门禁：任何浏览器调用都会显式失败，防止测试误触真实浏览器。 */
    private static final class NoopHost implements BrowserToolHost {
        @Override
        public BrowserCommandChannel open(String url) {
            throw new UnsupportedOperationException("no browser in contract test");
        }

        @Override
        public void close(BrowserCommandChannel channel) {
        }

        @Override
        public PageObservationProvider observationProvider() {
            throw new UnsupportedOperationException("no browser in contract test");
        }

        @Override
        public StepVerificationResult runPlan(StepPlan plan, String targetUrl) {
            throw new UnsupportedOperationException("no browser in contract test");
        }

        @Override
        public void closeAll() {
        }
    }

    /** 返回固定验证结果，用于确定性校验 run_plan 响应构造（不触达浏览器）。 */
    private static final class FixedHost implements BrowserToolHost {
        private final StepVerificationResult result;

        FixedHost(StepVerificationResult result) {
            this.result = result;
        }

        @Override
        public BrowserCommandChannel open(String url) {
            throw new UnsupportedOperationException("no browser in contract test");
        }

        @Override
        public void close(BrowserCommandChannel channel) {
        }

        @Override
        public PageObservationProvider observationProvider() {
            throw new UnsupportedOperationException("no browser in contract test");
        }

        @Override
        public StepVerificationResult runPlan(StepPlan plan, String targetUrl) {
            return result;
        }

        @Override
        public void closeAll() {
        }
    }

    /** 返回固定快照 / 观测 / 文本行，确定性校验 snapshot 展示规则（不触达浏览器）。 */
    private static final class SnapshotHost implements BrowserToolHost {
        private final Snapshot snapshot;
        private final List<ObservedElement> observed;
        private final List<String> textLines;

        SnapshotHost(Snapshot snapshot) {
            this(snapshot, List.of(), List.of());
        }

        SnapshotHost(Snapshot snapshot, List<ObservedElement> observed, List<String> textLines) {
            this.snapshot = snapshot;
            this.observed = observed;
            this.textLines = textLines;
        }

        @Override
        public BrowserCommandChannel open(String url) {
            return new SnapshotChannel(snapshot, textLines);
        }

        @Override
        public void close(BrowserCommandChannel channel) {
        }

        @Override
        public PageObservationProvider observationProvider() {
            return url -> new PageObservation(url, url, observed, "stub");
        }

        @Override
        public StepVerificationResult runPlan(StepPlan plan, String targetUrl) {
            throw new UnsupportedOperationException("no browser in contract test");
        }

        @Override
        public void closeAll() {
        }
    }

    private static final class SnapshotChannel implements BrowserCommandChannel {
        private final Snapshot snapshot;
        private final List<String> textLines;

        SnapshotChannel(Snapshot snapshot, List<String> textLines) {
            this.snapshot = snapshot;
            this.textLines = textLines;
        }

        @Override
        public Snapshot snapshot() {
            return snapshot;
        }

        @Override
        public List<String> ariaTextLines() {
            return textLines;
        }

        @Override
        public CommandResult execute(Command command) {
            throw new UnsupportedOperationException("no browser in contract test");
        }
    }
}
