package com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.codegen.binding;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.AgentGovernanceHarness;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ApprovalGrant;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.GovernanceBudget;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.BrowserToolAdapter;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.McpConfig;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.McpStdioServer;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.SkeletonToolAdapter;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.DefaultAgentGovernanceHarness;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.DefaultGovernancePolicy;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.GovernanceContext;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.InMemoryApprovalStore;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.McpGovernanceConfig;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.StderrAuditSink;
import com.hsbc.cmb.hk.dbb.automation.framework.web.agent.PlaywrightBrowserToolHost;
import com.hsbc.cmb.hk.dbb.automation.framework.web.agent.WebMcpLaunchOptions;
import com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.bootstrap.PlaywrightInitializer;
import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.Playwright;
import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * WebMCP 真实浏览器 E2E：页面注册工具 → MCP 列举 → MCP 调用，并验证治理与"不注册页面工具"。
 *
 * <p>前置条件：本地 Chrome/Edge 且显式开启 {@code -Dpw.agent.webmcp.enabled=true}（本测试在
 * {@code @Before} 中设置）。浏览器没有 WebMCP 能力时<b>显式 skip</b>（消息含原因），
 * 绝不把"能力缺失"伪装成通过。fixture 走 {@code file://}，不依赖网络。</p>
 */
public class WebMcpE2ETest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String PAGE_TOOL = "page_status";
    private static final String FRAME_TOOL = "embedded_status";

    private static final String FIXTURE_ROOT_KEY = "pw.agent.testbed.fixtureRoot";

    private PlaywrightBrowserToolHost host;
    private Path fixture;
    private Path frameFixture;
    private String previousEnabledProperty;
    private String previousFixtureRoot;
    private String previousSchemes;
    private String previousFileRoots;
    private String previousAllowLoopback;
    private InMemoryApprovalStore approvals;

    @Before
    public void setUp() throws Exception {
        previousEnabledProperty = System.getProperty(WebMcpLaunchOptions.ENABLED_PROPERTY);
        System.setProperty(WebMcpLaunchOptions.ENABLED_PROPERTY, "true");
        PlaywrightInitializer.initializePlaywrightPaths();
        BrowserType.LaunchOptions options = WebMcpLaunchOptions.apply(localLaunchOptions());
        assumeBrowserAvailable(options);
        Path dir = Files.createTempDirectory("pw-webmcp-e2e-");
        //  靶场 fail-closed：file:// 只允许 fixtureRoot 下的真实普通文件。
        //  E2E 必须自己声明根目录，不能为了让用例过而放宽生产侧守卫。
        previousFixtureRoot = System.getProperty(FIXTURE_ROOT_KEY);
        System.setProperty(FIXTURE_ROOT_KEY, dir.toAbsolutePath().toString());
        previousSchemes = System.getProperty(McpConfig.OUTBOUND_SCHEMES_PROPERTY);
        previousFileRoots = System.getProperty(McpConfig.OUTBOUND_FILE_ROOTS_PROPERTY);
        previousAllowLoopback = System.getProperty(McpConfig.OUTBOUND_TEST_ALLOW_LOOPBACK_PROPERTY);
        System.setProperty(McpConfig.OUTBOUND_SCHEMES_PROPERTY, "http,https,file");
        System.setProperty(McpConfig.OUTBOUND_FILE_ROOTS_PROPERTY, dir.toAbsolutePath().toString());
        System.setProperty(McpConfig.OUTBOUND_TEST_ALLOW_LOOPBACK_PROPERTY, "true");
        fixture = dir.resolve("index.html");
        frameFixture = dir.resolve("child.html");
        Files.writeString(fixture, pageFixture(), StandardCharsets.UTF_8);
        Files.writeString(frameFixture, frameFixture(), StandardCharsets.UTF_8);
        host = new PlaywrightBrowserToolHost(null, options);
    }

    @After
    public void tearDown() throws Exception {
        if (host != null) {
            host.closeAll();
        }
        if (fixture != null) {
            Files.deleteIfExists(fixture);
        }
        if (frameFixture != null) {
            Files.deleteIfExists(frameFixture);
        }
        if (fixture != null) {
            Path parent = fixture.getParent();
            if (parent != null) {
                Files.deleteIfExists(parent);
            }
        }
        if (previousFixtureRoot == null) {
            System.clearProperty(FIXTURE_ROOT_KEY);
        } else {
            System.setProperty(FIXTURE_ROOT_KEY, previousFixtureRoot);
        }
        restoreProperty(McpConfig.OUTBOUND_SCHEMES_PROPERTY, previousSchemes);
        restoreProperty(McpConfig.OUTBOUND_FILE_ROOTS_PROPERTY, previousFileRoots);
        restoreProperty(McpConfig.OUTBOUND_TEST_ALLOW_LOOPBACK_PROPERTY, previousAllowLoopback);
        if (previousEnabledProperty == null) {
            System.clearProperty(WebMcpLaunchOptions.ENABLED_PROPERTY);
        } else {
            System.setProperty(WebMcpLaunchOptions.ENABLED_PROPERTY, previousEnabledProperty);
        }
    }

    private static void restoreProperty(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }

    @Test
    public void pageRegisteredToolIsListedAndCalledButNeverRegistered() throws Exception {
        String fileUrl = fixture.toUri().toString();
        List<JsonNode> responses = runFrames(List.of(
                request(1, "initialize", null),
                request(2, "tools/list", null),
                call(3, "open_page", MAPPER.createObjectNode().put("url", fileUrl)),
                call(4, "list_webmcp_tools", MAPPER.createObjectNode()),
                call(5, "call_webmcp_tool", MAPPER.createObjectNode()
                        .put("tool", PAGE_TOOL).put("inputJson", "{\"suffix\":\"-ok\"}")),
                call(6, "close_page", MAPPER.createObjectNode())), allowAllGovernance(), 6);

        List<String> toolNames = new ArrayList<>();
        responses.get(1).at("/result/tools").forEach(tool -> toolNames.add(tool.path("name").asText()));
        assertTrue(toolNames.contains("list_webmcp_tools"));
        assertTrue(toolNames.contains("call_webmcp_tool"));
        assertFalse("页面工具名绝不能进入 tools/list", toolNames.contains(PAGE_TOOL));

        JsonNode listing = payload(responses.get(3));
        Assume.assumeTrue("当前浏览器未启用 WebMCP，跳过真实页面工具 E2E: "
                + listing.path("reason").asText(), listing.path("supported").asBoolean());
        Assume.assumeTrue("页面没有注册任何 WebMCP 工具，跳过: " + listing, listing.path("count").asInt() > 0);

        assertFalse("列举结果必须标记不可信", listing.path("trusted").asBoolean());
        assertEquals("page", listing.path("source").asText());
        JsonNode tool = findTool(listing, PAGE_TOOL);
        assertNotNull("必须列出页面注册的工具: " + listing, tool);
        assertFalse("页面自述元数据不可信", tool.path("trusted").asBoolean());
        assertEquals("Return the current page status text; optionally append a suffix.",
                tool.path("description").asText());
        assertTrue("inputSchema 必须透出（页面自述）", tool.path("inputSchema").asText().contains("suffix"));

        JsonNode called = payload(responses.get(4));
        assertEquals(PAGE_TOOL, called.path("tool").asText());
        assertFalse("页面工具正常返回不得标记失败: " + called, called.path("isError").asBoolean());
        assertFalse(called.path("trusted").asBoolean());
        assertTrue("调用必须把入参交给页面: " + called,
                called.path("result").asText().contains("Pending-ok"));

        assertTrue(payload(responses.get(5)).path("closed").asBoolean());
    }

    @Test
    public void webMcpCallRequiresApprovalUnderAskPolicy() throws Exception {
        String fileUrl = fixture.toUri().toString();
        ByteArrayOutputStream diagnosticsBuffer = new ByteArrayOutputStream();
        PrintStream diagnostics = new PrintStream(diagnosticsBuffer, true, StandardCharsets.UTF_8);
        AgentGovernanceHarness governance = askGovernance(diagnostics);
        GovernanceContext context = e2eContext();
        BrowserToolAdapter browser = new BrowserToolAdapter(host);

        List<JsonNode> first = runFrames(List.of(
                request(1, "initialize", null),
                call(2, "open_page", MAPPER.createObjectNode().put("url", fileUrl)),
                call(3, "list_webmcp_tools", MAPPER.createObjectNode()),
                call(4, "call_webmcp_tool", MAPPER.createObjectNode().put("tool", PAGE_TOOL))),
                browser, governance, context, 4);

        JsonNode listing = payload(first.get(2));
        Assume.assumeTrue("当前浏览器未启用 WebMCP，跳过审批 E2E: "
                + listing.path("reason").asText(), listing.path("supported").asBoolean());
        Assume.assumeTrue("页面没有注册任何 WebMCP 工具，跳过: " + listing, listing.path("count").asInt() > 0);

        assertFalse("等待签核不是工具故障",
                first.get(3).path("result").path("isError").asBoolean());
        JsonNode denied = rawPayload(first.get(3));
        assertEquals("ASK", denied.path("decision").asText());
        assertTrue(denied.path("approvalRequired").asBoolean());
        String approvalId = denied.path("approvalId").asText();
        // 模拟人类 CLI：用 ASK 返回的指纹登记一次性 grant；桥不会自签。
        approvals.grant(new ApprovalGrant(approvalId, "call_webmcp_tool",
                denied.path("requestFingerprint").asText(),
                denied.path("expiresAtMillis").asLong(), 1, "e2e-user"));

        List<JsonNode> second = runFrames(List.of(
                call(5, "list_webmcp_tools", MAPPER.createObjectNode()),
                callWithApproval(6, "call_webmcp_tool",
                        MAPPER.createObjectNode().put("tool", PAGE_TOOL), approvalId),
                call(7, "close_page", MAPPER.createObjectNode())),
                browser, governance, context, 3);

        JsonNode approved = payload(second.get(1));
        assertTrue("携带一次性审批 ID 后必须执行成功: " + approved,
                !approved.path("isError").asBoolean());
        assertTrue(approved.path("result").asText().contains("Pending"));
    }

    /**
     * 子 frame 工具：列举必须带 frame 归属，调用必须点到子 frame；浏览器不支持子 frame 时显式 skip。
     */
    @Test
    public void childFrameToolIsListedWithFrameAndCallable() throws Exception {
        String fileUrl = fixture.toUri().toString();
        BrowserToolAdapter browser = new BrowserToolAdapter(host);
        AgentGovernanceHarness governance = allowAllGovernance();
        GovernanceContext context = e2eContext();

        List<JsonNode> first = runFrames(List.of(
                request(1, "initialize", null),
                call(2, "open_page", MAPPER.createObjectNode().put("url", fileUrl)),
                call(3, "list_webmcp_tools", MAPPER.createObjectNode())),
                browser, governance, context, 3);

        JsonNode listing = payload(first.get(2));
        Assume.assumeTrue("当前浏览器未启用 WebMCP，跳过子 frame E2E: "
                + listing.path("reason").asText(), listing.path("supported").asBoolean());
        JsonNode childTool = findTool(listing, FRAME_TOOL);
        if (childTool == null) {
            Assume.assumeTrue("当前浏览器未在子 frame 暴露 WebMCP（framesFailed="
                    + listing.path("framesFailed").asInt() + "），跳过子 frame E2E: " + listing, false);
            return;
        }
        String frame = childTool.path("frame").asText();
        assertFalse("子 frame 工具不得被当作主 frame 工具: " + childTool, "main".equals(frame));
        assertFalse("子 frame 元数据同样不可信", childTool.path("trusted").asBoolean());

        List<JsonNode> second = runFrames(List.of(
                call(4, "call_webmcp_tool", MAPPER.createObjectNode()
                        .put("tool", FRAME_TOOL).put("frame", frame)),
                call(5, "close_page", MAPPER.createObjectNode())),
                browser, governance, context, 2);

        JsonNode called = payload(second.get(0));
        assertEquals(frame, called.path("frame").asText());
        assertTrue("调用必须落到子 frame（而不是主 frame 的同名兜底）: " + called,
                called.path("result").asText().contains("Child"));
    }

    /**
     * 主页面 fixture：主 frame 注册 {@code page_status}，并用同源 iframe 引入子 frame fixture。
     *
     * <p>子 frame 是否真的暴露 WebMCP 取决于浏览器实现，因此子 frame 断言单独成测试并显式 skip。</p>
     */
    private static String pageFixture() {
        return """
                <!doctype html>
                <html lang="en"><body>
                <div id="status" role="status" aria-label="Pending">Pending</div>
                <iframe title="child" src="child.html"></iframe>
                """
                + registrationScript(PAGE_TOOL,
                        "Return the current page status text; optionally append a suffix.", "Pending")
                + """
                </body></html>
                """;
    }

    /** 子 frame fixture：注册同名 schema 的另一个工具，文本以 Child 开头便于区分调用落点。 */
    private static String frameFixture() {
        return """
                <!doctype html>
                <html lang="en"><body>
                <div id="child-status" role="status" aria-label="Child">Child</div>
                """
                + registrationScript(FRAME_TOOL, "Return the child frame status text.", "Child")
                + """
                </body></html>
                """;
    }

    /**
     * 用 {@code document.modelContext}（新）/ {@code navigator.modelContext}（旧）注册一个只读工具。
     *
     * <p>用占位符替换而不是 {@code String.format} / {@code formatted}：脚本是多行文本，
     * 格式化语义会把 {@code %} 当成指令，也触发「格式串含换行」的静态告警。</p>
     */
    private static String registrationScript(String toolName, String description, String textPrefix) {
        return """
                <script>
                  (function registerWebMcpTool() {
                    var ctx = (document.modelContext || navigator.modelContext);
                    if (!ctx || typeof ctx.registerTool !== 'function') {
                      return;
                    }
                    var tool = {
                      name: '{{toolName}}',
                      description: '{{description}}',
                      inputSchema: {
                        type: 'object',
                        properties: { suffix: { type: 'string' } },
                        additionalProperties: false
                      },
                      execute: function (input) {
                        var suffix = input && typeof input.suffix === 'string' ? input.suffix : '';
                        return { content: [{ type: 'text', text: '{{textPrefix}}' + suffix }] };
                      }
                    };
                    try {
                      ctx.registerTool(tool, { signal: new AbortController().signal });
                    } catch (e) {
                      try { ctx.registerTool(tool); } catch (ignored) { }
                    }
                  })();
                </script>
                """
                .replace("{{toolName}}", toolName)
                .replace("{{description}}", description)
                .replace("{{textPrefix}}", textPrefix);
    }

    private static List<JsonNode> runFrames(List<String> frames, BrowserToolAdapter browser,
                                            AgentGovernanceHarness governance,
                                            GovernanceContext context, int expected) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        try (PrintStream protocol = new PrintStream(out, true, StandardCharsets.UTF_8);
             PrintStream diagnostics = new PrintStream(err, true, StandardCharsets.UTF_8)) {
            McpStdioServer.run(
                    new ByteArrayInputStream((String.join("\n", frames) + "\n").getBytes(StandardCharsets.UTF_8)),
                    protocol, diagnostics, new SkeletonToolAdapter(), browser, governance, context);
        }
        List<JsonNode> responses = framesOf(out.toString(StandardCharsets.UTF_8));
        assertEquals(err.toString(StandardCharsets.UTF_8), expected, responses.size());
        return responses;
    }

    /** 复用已装配宿主的便捷入口。 */
    private List<JsonNode> runFrames(List<String> frames, AgentGovernanceHarness governance,
                                     int expected) throws Exception {
        return runFrames(frames, new BrowserToolAdapter(host), governance, e2eContext(), expected);
    }

    private static JsonNode findTool(JsonNode listing, String name) {
        for (JsonNode tool : listing.path("tools")) {
            if (name.equals(tool.path("name").asText())) {
                return tool;
            }
        }
        return null;
    }

    private static JsonNode payload(JsonNode frame) throws Exception {
        assertFalse("JSON-RPC 不得返回 error: " + frame, frame.has("error"));
        JsonNode result = frame.path("result");
        assertFalse("tool result 不得 isError: " + frame, result.path("isError").asBoolean());
        return rawPayload(frame);
    }

    private static JsonNode rawPayload(JsonNode frame) throws Exception {
        return MAPPER.readTree(frame.at("/result/content/0/text").asText());
    }

    private static String request(int id, String method, JsonNode params) throws Exception {
        ObjectNode request = MAPPER.createObjectNode();
        request.put("jsonrpc", "2.0");
        request.put("id", id);
        request.put("method", method);
        if (params != null) {
            request.set("params", params);
        }
        return MAPPER.writeValueAsString(request);
    }

    private static String call(int id, String name, ObjectNode args) throws Exception {
        return request(id, "tools/call", arguments(name, args));
    }

    private static String callWithApproval(int id, String name, ObjectNode args,
                                           String approvalId) throws Exception {
        ObjectNode params = arguments(name, args);
        params.putObject("approval").put("id", approvalId);
        return request(id, "tools/call", params);
    }

    private static ObjectNode arguments(String name, ObjectNode args) {
        ObjectNode params = MAPPER.createObjectNode();
        params.put("name", name);
        params.set("arguments", args);
        return params;
    }

    private static List<JsonNode> framesOf(String output) throws Exception {
        List<JsonNode> frames = new ArrayList<>();
        for (String line : output.split("\n")) {
            if (!line.isBlank()) {
                frames.add(MAPPER.readTree(line));
            }
        }
        return frames;
    }

    /** 优先使用本地 Chrome / Edge；都没有时回退到 Playwright 自带 chromium。 */
    private static BrowserType.LaunchOptions localLaunchOptions() {
        BrowserType.LaunchOptions options = new BrowserType.LaunchOptions().setHeadless(true);
        String chrome = firstExisting(
                "C:/Program Files/Google/Chrome/Application/chrome.exe",
                "C:/Program Files (x86)/Google/Chrome/Application/chrome.exe");
        if (chrome != null) {
            return options.setChannel("chrome").setExecutablePath(Path.of(chrome));
        }
        String edge = firstExisting(
                "C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe",
                "C:/Program Files/Microsoft/Edge/Application/msedge.exe");
        if (edge != null) {
            return options.setChannel("msedge").setExecutablePath(Path.of(edge));
        }
        return options;
    }

    private static String firstExisting(String... paths) {
        for (String path : paths) {
            if (Files.isRegularFile(Path.of(path))) {
                return path;
            }
        }
        return null;
    }

    private static void assumeBrowserAvailable(BrowserType.LaunchOptions options) {
        E2EBrowserRequirement.requireOrSkip(options);
    }

    private static AgentGovernanceHarness allowAllGovernance() {
        McpGovernanceConfig config = new McpGovernanceConfig(
                "webmcp-e2e", "e2e-user", GovernanceBudget.unlimited(),
                McpGovernanceConfig.BrowserWritePolicy.ALLOW, 120_000, null);
        InMemoryApprovalStore approvals = new InMemoryApprovalStore();
        return new DefaultAgentGovernanceHarness(config,
                new DefaultGovernancePolicy(config, approvals), approvals, new StderrAuditSink(System.err));
    }

    private AgentGovernanceHarness askGovernance(PrintStream diagnostics) {
        McpGovernanceConfig config = new McpGovernanceConfig(
                "webmcp-e2e", "e2e-user", GovernanceBudget.unlimited(),
                McpGovernanceConfig.BrowserWritePolicy.ASK, 120_000, null);
        approvals = new InMemoryApprovalStore();
        return new DefaultAgentGovernanceHarness(config,
                new DefaultGovernancePolicy(config, approvals), approvals, new StderrAuditSink(diagnostics));
    }

    private static GovernanceContext e2eContext() {
        return new GovernanceContext("webmcp-e2e", "e2e-user");
    }
}
