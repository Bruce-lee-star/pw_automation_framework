package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.browser.BrowserToolHost;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.BrowserCommandChannel;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.Command;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.CommandResult;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.Snapshot;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.StepPlan;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.StepVerificationResult;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.WebMcpCallResult;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.WebMcpListing;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.WebMcpTool;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.WebMcpToolHints;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolCallAuditEvent;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolRisk;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.observation.PageObservation;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.observation.PageObservationProvider;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * WebMCP 工具面的契约测试：不启动浏览器，只验证"固定工具身份 + 名单白名单 + 不可信标记 + 治理"。
 *
 * <p>核心不变量：页面工具<b>永远</b>不出现在 {@code tools/list}；{@code call_webmcp_tool} 不列举即拒、
 * 不在名单即拒；页面自述内容一律带 {@code trusted=false} / {@code source=page}。</p>
 */
public class WebMcpMcpContractTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String PAGE_TOOL = "page_transfer_status";
    private static final String FRAME_TOOL = "embedded_status";
    private static final String FILE_URL = "file:///fixture.html";

    @Test
    public void webMcpToolsAreListedOnlyWhenHostIsConfigured() throws Exception {
        JsonNode withoutHost = call(1, "tools/list", null, BrowserToolAdapter.unavailable(),
                GovernanceTestSupport.allowAll(GovernanceTestSupport.auditSink()));
        List<String> hidden = names(withoutHost);
        assertFalse(hidden.contains(McpToolCatalog.LIST_WEBMCP_TOOLS));
        assertFalse(hidden.contains(McpToolCatalog.CALL_WEBMCP_TOOL));

        JsonNode withHost = call(2, "tools/list", null,
                new BrowserToolAdapter(new WebMcpHost(StubChannel.supported())),
                GovernanceTestSupport.allowAll(GovernanceTestSupport.auditSink()));
        List<String> listed = names(withHost);
        assertTrue(listed.contains(McpToolCatalog.LIST_WEBMCP_TOOLS));
        assertTrue(listed.contains(McpToolCatalog.CALL_WEBMCP_TOOL));
    }

    @Test
    public void pageProvidedToolsAreNeverRegisteredInToolsList() throws Exception {
        StubChannel channel = StubChannel.supported();
        BrowserToolAdapter adapter = new BrowserToolAdapter(new WebMcpHost(channel));
        openPage(adapter);

        JsonNode beforeListing = call(1, "tools/list", null, adapter,
                GovernanceTestSupport.allowAll(GovernanceTestSupport.auditSink()));
        assertFalse("页面工具名不得进入 tools/list", names(beforeListing).contains(PAGE_TOOL));

        payload(call(2, "tools/call", arguments(McpToolCatalog.LIST_WEBMCP_TOOLS, MAPPER.createObjectNode()),
                adapter, GovernanceTestSupport.allowAll(GovernanceTestSupport.auditSink())));

        JsonNode afterListing = call(3, "tools/list", null, adapter,
                GovernanceTestSupport.allowAll(GovernanceTestSupport.auditSink()));
        assertFalse("列出页面工具后也不得注册进 tools/list", names(afterListing).contains(PAGE_TOOL));
    }

    @Test
    public void callWithoutListingIsRejected() throws Exception {
        StubChannel channel = StubChannel.supported();
        BrowserToolAdapter adapter = new BrowserToolAdapter(new WebMcpHost(channel));
        openPage(adapter);

        JsonNode frame = call(2, "tools/call", arguments(McpToolCatalog.CALL_WEBMCP_TOOL,
                MAPPER.createObjectNode().put("tool", PAGE_TOOL)), adapter,
                GovernanceTestSupport.allowAll(GovernanceTestSupport.auditSink()));

        assertTrue(frame.at("/result/isError").asBoolean());
        JsonNode payload = payload(frame);
        assertFalse(payload.path("listed").asBoolean());
        assertTrue(payload.path("reason").asText().contains(McpToolCatalog.LIST_WEBMCP_TOOLS));
        assertEquals("未列举时不得调用页面工具", 0, channel.toolCalls);
    }

    @Test
    public void callWithToolOutsideLatestListingIsRejected() throws Exception {
        StubChannel channel = StubChannel.supported();
        BrowserToolAdapter adapter = new BrowserToolAdapter(new WebMcpHost(channel));
        openPage(adapter);
        allowAllList(adapter, 2);

        JsonNode frame = call(3, "tools/call", arguments(McpToolCatalog.CALL_WEBMCP_TOOL,
                MAPPER.createObjectNode().put("tool", "forged_tool")), adapter,
                GovernanceTestSupport.allowAll(GovernanceTestSupport.auditSink()));

        assertTrue(frame.at("/result/isError").asBoolean());
        JsonNode payload = payload(frame);
        assertFalse(payload.path("listed").asBoolean());
        assertTrue(payload.path("reason").asText().contains("forged_tool"));
        assertEquals("名单外的工具不得触达浏览器", 0, channel.toolCalls);
    }

    @Test
    public void listedToolIsCalledAndMarkedUntrusted() throws Exception {
        StubChannel channel = StubChannel.supported();
        BrowserToolAdapter adapter = new BrowserToolAdapter(new WebMcpHost(channel));
        openPage(adapter);

        JsonNode listing = payload(call(2, "tools/call",
                arguments(McpToolCatalog.LIST_WEBMCP_TOOLS, MAPPER.createObjectNode()), adapter,
                GovernanceTestSupport.allowAll(GovernanceTestSupport.auditSink())));
        assertTrue(listing.path("supported").asBoolean());
        assertEquals(1, listing.path("count").asInt());
        assertEquals("page", listing.path("source").asText());
        assertFalse(listing.path("trusted").asBoolean());
        JsonNode tool = listing.at("/tools/0");
        assertEquals(PAGE_TOOL, tool.path("name").asText());
        assertFalse(tool.path("trusted").asBoolean());
        assertTrue("页面自述只读声明必须带 page 前缀", tool.path("pageReadOnlyHint").asBoolean());
        assertFalse("未声明的提示不得伪造", tool.has("pageConsequentialHint"));

        JsonNode frame = call(3, "tools/call", arguments(McpToolCatalog.CALL_WEBMCP_TOOL,
                MAPPER.createObjectNode().put("tool", PAGE_TOOL)
                        .put("inputJson", "{\"suffix\":\"-ok\"}")), adapter,
                GovernanceTestSupport.allowAll(GovernanceTestSupport.auditSink()));

        assertFalse("页面工具正常返回不得标记 isError", frame.at("/result/isError").asBoolean());
        JsonNode payload = payload(frame);
        assertEquals(PAGE_TOOL, payload.path("tool").asText());
        assertEquals("page", payload.path("source").asText());
        assertFalse(payload.path("trusted").asBoolean());
        assertTrue(payload.path("result").asText().contains("Pending-ok"));
        assertEquals(1, channel.toolCalls);
        assertEquals(PAGE_TOOL, channel.lastName);
        assertEquals("-ok", channel.lastInput.get("suffix"));
    }

    @Test
    public void pageReportedErrorIsPassedThroughAsFailure() throws Exception {
        StubChannel channel = StubChannel.supported();
        channel.callResult = WebMcpCallResult.failed("{\"isError\":true,\"content\":[{\"type\":\"text\",\"text\":\"denied\"}]}");
        BrowserToolAdapter adapter = new BrowserToolAdapter(new WebMcpHost(channel));
        openPage(adapter);
        allowAllList(adapter, 2);

        JsonNode frame = call(3, "tools/call", arguments(McpToolCatalog.CALL_WEBMCP_TOOL,
                MAPPER.createObjectNode().put("tool", PAGE_TOOL)), adapter,
                GovernanceTestSupport.allowAll(GovernanceTestSupport.auditSink()));

        assertTrue("页面 isError=true 必须透传为工具失败", frame.at("/result/isError").asBoolean());
        assertTrue(payload(frame).path("isError").asBoolean());
    }

    @Test
    public void unsupportedWebMcpReportsUnavailableInsteadOfEmptyList() throws Exception {
        BrowserToolAdapter adapter = new BrowserToolAdapter(new WebMcpHost(StubChannel.unsupported()));
        openPage(adapter);

        JsonNode frame = call(2, "tools/call", arguments(McpToolCatalog.LIST_WEBMCP_TOOLS,
                MAPPER.createObjectNode()), adapter,
                GovernanceTestSupport.allowAll(GovernanceTestSupport.auditSink()));

        assertTrue(frame.at("/result/isError").asBoolean());
        JsonNode payload = payload(frame);
        assertFalse(payload.path("supported").asBoolean());
        assertFalse("原因不得为空", payload.path("reason").asText().isBlank());
        assertEquals(0, payload.path("count").asInt());
    }

    @Test
    public void callAfterUnsupportedListingReportsUnavailabilityNotUnknownTool() throws Exception {
        BrowserToolAdapter adapter = new BrowserToolAdapter(new WebMcpHost(StubChannel.unsupported()));
        openPage(adapter);

        JsonNode listing = payload(call(2, "tools/call", arguments(McpToolCatalog.LIST_WEBMCP_TOOLS,
                MAPPER.createObjectNode()), adapter,
                GovernanceTestSupport.allowAll(GovernanceTestSupport.auditSink())));
        assertFalse(listing.path("supported").asBoolean());

        JsonNode frame = call(3, "tools/call", arguments(McpToolCatalog.CALL_WEBMCP_TOOL,
                MAPPER.createObjectNode().put("tool", PAGE_TOOL)), adapter,
                GovernanceTestSupport.allowAll(GovernanceTestSupport.auditSink()));

        assertTrue(frame.at("/result/isError").asBoolean());
        String reason = payload(frame).path("reason").asText();
        assertTrue("必须报告 WebMCP 不可用而不是「名字不在名单」: " + reason, reason.contains("unavailable"));
        assertTrue("原因必须带通道给出的细节: " + reason, reason.contains("without WebMCP"));
    }

    @Test
    public void invalidInputJsonIsRejectedBeforeBrowser() throws Exception {
        StubChannel channel = StubChannel.supported();
        BrowserToolAdapter adapter = new BrowserToolAdapter(new WebMcpHost(channel));
        openPage(adapter);
        allowAllList(adapter, 2);

        JsonNode arrayInput = call(3, "tools/call", arguments(McpToolCatalog.CALL_WEBMCP_TOOL,
                MAPPER.createObjectNode().put("tool", PAGE_TOOL).put("inputJson", "[1,2]")), adapter,
                GovernanceTestSupport.allowAll(GovernanceTestSupport.auditSink()));
        assertEquals(McpProtocol.INVALID_PARAMS, arrayInput.at("/error/code").asInt());
        assertTrue(arrayInput.at("/error/message").asText().contains("JSON object"));

        JsonNode broken = call(4, "tools/call", arguments(McpToolCatalog.CALL_WEBMCP_TOOL,
                MAPPER.createObjectNode().put("tool", PAGE_TOOL).put("inputJson", "{oops")), adapter,
                GovernanceTestSupport.allowAll(GovernanceTestSupport.auditSink()));
        assertEquals(McpProtocol.INVALID_PARAMS, broken.at("/error/code").asInt());
        assertEquals("非法输入不得触达浏览器", 0, channel.toolCalls);
    }

    @Test
    public void extraArgumentIsRejectedByWhitelist() throws Exception {
        BrowserToolAdapter adapter = new BrowserToolAdapter(new WebMcpHost(StubChannel.supported()));
        openPage(adapter);

        JsonNode frame = call(2, "tools/call", arguments(McpToolCatalog.CALL_WEBMCP_TOOL,
                MAPPER.createObjectNode().put("tool", PAGE_TOOL).put("eval", "1+1")), adapter,
                GovernanceTestSupport.allowAll(GovernanceTestSupport.auditSink()));

        assertEquals(McpProtocol.INVALID_PARAMS, frame.at("/error/code").asInt());
        assertTrue(frame.at("/error/message").asText().contains("eval"));
    }

    @Test
    public void toolWithoutHostFailsClosed() throws Exception {
        JsonNode frame = call(1, "tools/call", arguments(McpToolCatalog.LIST_WEBMCP_TOOLS,
                MAPPER.createObjectNode()), BrowserToolAdapter.unavailable(),
                GovernanceTestSupport.allowAll(GovernanceTestSupport.auditSink()));
        assertEquals(McpProtocol.METHOD_NOT_FOUND, frame.at("/error/code").asInt());
    }

    @Test
    public void callIsGovernedAsHighRiskPageSource() throws Exception {
        StubChannel channel = StubChannel.supported();
        BrowserToolAdapter adapter = new BrowserToolAdapter(new WebMcpHost(channel));
        openPage(adapter);

        GovernanceTestSupport.ListAuditSink sink = GovernanceTestSupport.auditSink();
        allowAllList(adapter, 2);

        JsonNode frame = call(3, "tools/call", arguments(McpToolCatalog.CALL_WEBMCP_TOOL,
                MAPPER.createObjectNode().put("tool", PAGE_TOOL)), adapter,
                GovernanceTestSupport.ask(sink));

        assertFalse("等待签核不是工具故障", frame.at("/result/isError").asBoolean());
        JsonNode payload = payload(frame);
        assertEquals("ASK", payload.path("decision").asText());
        assertTrue(payload.path("approvalRequired").asBoolean());
        assertEquals("未批准不得调用页面工具", 0, channel.toolCalls);

        List<ToolCallAuditEvent> events = sink.events();
        ToolCallAuditEvent call = events.stream()
                .filter(event -> McpToolCatalog.CALL_WEBMCP_TOOL.equals(event.tool()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("call_webmcp_tool 必须被审计"));
        assertEquals("page", call.source());
        assertEquals(ToolRisk.HIGH, call.risk());
        assertFalse(call.succeeded());
        assertNotNull(call.requestFingerprint());
    }

    @Test
    public void subFrameToolsAreListedWithFrameIdentity() throws Exception {
        StubChannel channel = subFrameChannel();
        BrowserToolAdapter adapter = new BrowserToolAdapter(new WebMcpHost(channel));
        openPage(adapter);

        JsonNode listing = payload(call(2, "tools/call",
                arguments(McpToolCatalog.LIST_WEBMCP_TOOLS, MAPPER.createObjectNode()), adapter,
                GovernanceTestSupport.allowAll(GovernanceTestSupport.auditSink())));

        assertEquals(2, listing.path("frames").asInt());
        assertEquals(1, listing.path("framesScanned").asInt());
        assertEquals("子 frame 读取失败必须如实计数，不能当成没有工具", 1,
                listing.path("framesFailed").asInt());
        JsonNode child = null;
        for (JsonNode tool : listing.path("tools")) {
            if ("frame-1".equals(tool.path("frame").asText())) {
                child = tool;
            }
        }
        assertNotNull("子 frame 的工具必须列出并带 frame 归属: " + listing, child);
        assertEquals(FRAME_TOOL, child.path("name").asText());
        assertEquals("https://example.test/embedded", child.path("frameUrl").asText());

        JsonNode called = payload(call(3, "tools/call", arguments(McpToolCatalog.CALL_WEBMCP_TOOL,
                MAPPER.createObjectNode().put("tool", FRAME_TOOL)), adapter,
                GovernanceTestSupport.allowAll(GovernanceTestSupport.auditSink())));
        assertEquals("frame-1", called.path("frame").asText());
        assertEquals("frame-1", channel.lastFrame);
    }

    @Test
    public void ambiguousToolNameAcrossFramesRequiresExplicitFrame() throws Exception {
        StubChannel channel = new StubChannel(WebMcpListing.of(List.of(
                mainTool(), WebMcpTool.of(PAGE_TOOL, "frame copy", "", WebMcpToolHints.unknown(),
                        "frame-1", "https://example.test/embedded")), false, 2, 0));
        BrowserToolAdapter adapter = new BrowserToolAdapter(new WebMcpHost(channel));
        openPage(adapter);
        allowAllList(adapter, 2);

        JsonNode ambiguous = call(3, "tools/call", arguments(McpToolCatalog.CALL_WEBMCP_TOOL,
                MAPPER.createObjectNode().put("tool", PAGE_TOOL)), adapter,
                GovernanceTestSupport.allowAll(GovernanceTestSupport.auditSink()));
        assertTrue(ambiguous.at("/result/isError").asBoolean());
        JsonNode payload = payload(ambiguous);
        assertTrue("同名跨 frame 必须标记歧义", payload.path("ambiguous").asBoolean());
        assertEquals(2, payload.path("frames").size());
        assertEquals("歧义时不得触达任何 frame", 0, channel.toolCalls);

        JsonNode resolved = payload(call(4, "tools/call", arguments(McpToolCatalog.CALL_WEBMCP_TOOL,
                MAPPER.createObjectNode().put("tool", PAGE_TOOL).put("frame", "frame-1")), adapter,
                GovernanceTestSupport.allowAll(GovernanceTestSupport.auditSink())));
        assertEquals("frame-1", resolved.path("frame").asText());
        assertEquals("frame-1", channel.lastFrame);
    }

    @Test
    public void unknownFrameIsRejectedWithoutTouchingBrowser() throws Exception {
        StubChannel channel = subFrameChannel();
        BrowserToolAdapter adapter = new BrowserToolAdapter(new WebMcpHost(channel));
        openPage(adapter);
        allowAllList(adapter, 2);

        JsonNode frame = call(3, "tools/call", arguments(McpToolCatalog.CALL_WEBMCP_TOOL,
                MAPPER.createObjectNode().put("tool", FRAME_TOOL).put("frame", "frame-9")), adapter,
                GovernanceTestSupport.allowAll(GovernanceTestSupport.auditSink()));

        assertTrue(frame.at("/result/isError").asBoolean());
        assertTrue(payload(frame).path("reason").asText().contains("frame-9"));
        assertEquals(0, channel.toolCalls);
    }

    @Test
    public void deregisteredToolIsRejectedBeforeExecution() throws Exception {
        StubChannel channel = StubChannel.supported();
        BrowserToolAdapter adapter = new BrowserToolAdapter(new WebMcpHost(channel));
        openPage(adapter);
        allowAllList(adapter, 2);

        // 页面在列举之后注销了工具：调用前的重新校验必须发现并驱逐
        channel.listing = WebMcpListing.of(List.of(), false);

        JsonNode frame = call(3, "tools/call", arguments(McpToolCatalog.CALL_WEBMCP_TOOL,
                MAPPER.createObjectNode().put("tool", PAGE_TOOL)), adapter,
                GovernanceTestSupport.allowAll(GovernanceTestSupport.auditSink()));

        assertTrue(frame.at("/result/isError").asBoolean());
        assertTrue("必须明确要求重新列举: " + frame,
                payload(frame).path("reason").asText().contains("no longer registered"));
        assertEquals("注销后不得触达页面工具", 0, channel.toolCalls);

        JsonNode again = call(4, "tools/call", arguments(McpToolCatalog.CALL_WEBMCP_TOOL,
                MAPPER.createObjectNode().put("tool", PAGE_TOOL)), adapter,
                GovernanceTestSupport.allowAll(GovernanceTestSupport.auditSink()));
        assertTrue("驱逐后必须回到名单门禁: " + again,
                payload(again).path("reason").asText().contains("not in the latest"));
    }

    @Test
    public void frameIdentityChangeAfterListingIsRejected() throws Exception {
        StubChannel channel = StubChannel.supported();
        BrowserToolAdapter adapter = new BrowserToolAdapter(new WebMcpHost(channel));
        openPage(adapter);
        allowAllList(adapter, 2);

        // 同索引 frame 被换成另一个地址：不能把调用打到新页面上下文里
        channel.listing = WebMcpListing.of(List.of(WebMcpTool.of(PAGE_TOOL,
                "Return the page status", "{\"type\":\"object\"}",
                WebMcpToolHints.unknown(), WebMcpTool.MAIN_FRAME, "https://example.test/other")), false);

        JsonNode frame = call(3, "tools/call", arguments(McpToolCatalog.CALL_WEBMCP_TOOL,
                MAPPER.createObjectNode().put("tool", PAGE_TOOL)), adapter,
                GovernanceTestSupport.allowAll(GovernanceTestSupport.auditSink()));

        assertTrue(frame.at("/result/isError").asBoolean());
        assertTrue(payload(frame).path("reason").asText().contains("identity changed"));
        assertEquals(0, channel.toolCalls);
    }

    private static WebMcpTool mainTool() {
        return WebMcpTool.of(PAGE_TOOL, "Return the page status", "{\"type\":\"object\"}",
                new WebMcpToolHints(true, null, null));
    }

    private static StubChannel subFrameChannel() {
        return new StubChannel(WebMcpListing.of(List.of(
                mainTool(),
                WebMcpTool.of(FRAME_TOOL, "Embedded frame status", "", WebMcpToolHints.unknown(),
                        "frame-1", "https://example.test/embedded")), false, 2, 1));
    }

    private static void allowAllList(BrowserToolAdapter adapter, int id) throws Exception {
        JsonNode frame = call(id, "tools/call",
                arguments(McpToolCatalog.LIST_WEBMCP_TOOLS, MAPPER.createObjectNode()), adapter,
                GovernanceTestSupport.allowAll(GovernanceTestSupport.auditSink()));
        assertFalse("列举失败会掩盖后置断言: " + frame, frame.at("/result/isError").asBoolean());
    }

    private static void openPage(BrowserToolAdapter adapter) throws Exception {
        JsonNode frame = call(1, "tools/call", arguments(McpToolCatalog.OPEN_PAGE,
                MAPPER.createObjectNode().put("url", FILE_URL)), adapter,
                GovernanceTestSupport.allowAll(GovernanceTestSupport.auditSink()));
        assertFalse("open_page 前置失败: " + frame, frame.at("/result/isError").asBoolean());
    }

    private static JsonNode payload(JsonNode frame) throws Exception {
        assertFalse("JSON-RPC 不得返回 error: " + frame, frame.has("error"));
        JsonNode text = frame.at("/result/content/0/text");
        assertTrue("工具结果必须是单帧 JSON 文本", text.isTextual());
        return MAPPER.readTree(text.asText());
    }

    private static JsonNode call(int id, String method, JsonNode params,
                                 BrowserToolAdapter browser,
                                 com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.AgentGovernanceHarness
                                         governance) throws Exception {
        ObjectNode request = MAPPER.createObjectNode();
        request.put("jsonrpc", "2.0");
        request.put("id", id);
        request.put("method", method);
        if (params != null) {
            request.set("params", params);
        }
        JsonNode frame = McpProtocol.handle(request, new SkeletonToolAdapter(), browser,
                governance, GovernanceTestSupport.context());
        assertNotNull(frame);
        return frame;
    }

    private static JsonNode arguments(String name, JsonNode args) {
        ObjectNode params = MAPPER.createObjectNode();
        params.put("name", name);
        params.set("arguments", args);
        return params;
    }

    private static List<String> names(JsonNode frame) {
        List<String> names = new ArrayList<>();
        frame.at("/result/tools").forEach(tool -> names.add(tool.path("name").asText()));
        return names;
    }

    /** 只提供 WebMCP 能力的宿主；快照/观测为空，避免任何真实浏览器依赖。 */
    private static final class WebMcpHost implements BrowserToolHost {
        private final StubChannel channel;

        WebMcpHost(StubChannel channel) {
            this.channel = channel;
        }

        @Override
        public BrowserCommandChannel open(String url) {
            return channel;
        }

        @Override
        public void close(BrowserCommandChannel ignored) {
        }

        @Override
        public PageObservationProvider observationProvider() {
            return url -> new PageObservation(url, url, List.of(), "stub");
        }

        @Override
        public StepVerificationResult runPlan(StepPlan plan, String targetUrl) {
            throw new UnsupportedOperationException("no browser in contract test");
        }

        @Override
        public void closeAll() {
        }
    }

    /** 可注入列举/调用结果的通道桩：记录调用次数与入参，验证"拒绝发生在触达浏览器之前"。 */
    private static final class StubChannel implements BrowserCommandChannel {
        /** 列举结果可替换：用于模拟"页面注销工具 / frame 重建"后名单过期。 */
        private WebMcpListing listing;
        /** 固定返回；{@code null} 表示回显入参 suffix（验证调用确实带上了页面入参）。 */
        private WebMcpCallResult callResult;
        private int toolCalls;
        private String lastName;
        private String lastFrame;
        private Map<String, Object> lastInput = Map.of();

        private StubChannel(WebMcpListing listing) {
            this.listing = listing;
        }

        static StubChannel supported() {
            return new StubChannel(WebMcpListing.of(List.of(WebMcpTool.of(PAGE_TOOL,
                    "Return the page status", "{\"type\":\"object\"}",
                    new WebMcpToolHints(true, null, null))), false));
        }

        static StubChannel unsupported() {
            return new StubChannel(WebMcpListing.unsupported("chromium was launched without WebMCP"));
        }

        @Override
        public Snapshot snapshot() {
            return new Snapshot(FILE_URL, List.of());
        }

        @Override
        public CommandResult execute(Command command) {
            throw new UnsupportedOperationException("no browser in contract test");
        }

        @Override
        public WebMcpListing webMcpTools(long timeoutMillis) {
            return listing;
        }

        @Override
        public WebMcpCallResult callWebMcpTool(String name, Map<String, Object> input, long timeoutMillis) {
            return callWebMcpTool(WebMcpTool.MAIN_FRAME, name, input, timeoutMillis);
        }

        @Override
        public WebMcpCallResult callWebMcpTool(String frame, String name, Map<String, Object> input,
                                               long timeoutMillis) {
            toolCalls++;
            lastName = name;
            lastFrame = frame;
            lastInput = input == null ? Map.of() : Map.copyOf(input);
            if (callResult != null) {
                return callResult;
            }
            String suffix = String.valueOf(lastInput.getOrDefault("suffix", ""));
            return WebMcpCallResult.ok(
                    "{\"content\":[{\"type\":\"text\",\"text\":\"Pending" + suffix + "\"}]}");
        }
    }
}
