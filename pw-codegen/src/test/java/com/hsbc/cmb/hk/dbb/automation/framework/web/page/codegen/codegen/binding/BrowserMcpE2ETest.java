package com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.codegen.binding;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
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
 * 真实浏览器 E2E：通过 stdio MCP 帧跑通
 * 「打开页面 → 快照 → 语义定位 → 受控点击 → 再快照 → AgentDriver 批量执行 → 关闭」。
 *
 * <p>浏览器不可用时显式 skip（不静默通过）；fixture 走 {@code file://}，不依赖任何网络。</p>
 */
public class BrowserMcpE2ETest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String FIXTURE_ROOT_KEY = "pw.agent.testbed.fixtureRoot";

    private PlaywrightBrowserToolHost host;
    private Path fixture;
    private InMemoryApprovalStore approvals;
    private String previousFixtureRoot;
    private String previousSchemes;
    private String previousFileRoots;
    private String previousAllowLoopback;

    @Before
    public void setUp() throws Exception {
        PlaywrightInitializer.initializePlaywrightPaths();
        BrowserType.LaunchOptions options = localLaunchOptions();
        assumeBrowserAvailable(options);
        //  靶场 fail-closed：file:// 只允许 fixtureRoot 下的真实普通文件。
        //  E2E 必须自己声明根目录，不能为了让用例过而放宽生产侧守卫。
        previousFixtureRoot = System.getProperty(FIXTURE_ROOT_KEY);
        Path fixtureDir = Files.createTempDirectory("pw-mcp-e2e-");
        System.setProperty(FIXTURE_ROOT_KEY, fixtureDir.toAbsolutePath().toString());
        previousSchemes = System.getProperty(McpConfig.OUTBOUND_SCHEMES_PROPERTY);
        previousFileRoots = System.getProperty(McpConfig.OUTBOUND_FILE_ROOTS_PROPERTY);
        previousAllowLoopback = System.getProperty(McpConfig.OUTBOUND_TEST_ALLOW_LOOPBACK_PROPERTY);
        System.setProperty(McpConfig.OUTBOUND_SCHEMES_PROPERTY, "http,https,file");
        System.setProperty(McpConfig.OUTBOUND_FILE_ROOTS_PROPERTY, fixtureDir.toAbsolutePath().toString());
        System.setProperty(McpConfig.OUTBOUND_TEST_ALLOW_LOOPBACK_PROPERTY, "true");
        fixture = fixtureDir.resolve("page.html");
        Files.writeString(fixture, """
                <!doctype html>
                <html lang="en"><body>
                <h1>Transfer</h1>
                <label>Principal Account Number
                  <input aria-label="Principal Account Number">
                </label>
                <button onclick="markSubmitted()">Submit</button>
                <div id="status" role="status" aria-label="Pending">Pending</div>
                <script>
                  function markSubmitted() {
                    const status = document.getElementById('status');
                    status.textContent = 'Submitted';
                    // 快照只收录无障碍树元素（role/可访问名），纯文本节点不进快照，故同时更新 aria-label
                    status.setAttribute('aria-label', 'Submitted');
                  }
                </script>
                </body></html>
                """, StandardCharsets.UTF_8);
        host = new PlaywrightBrowserToolHost(null, options);
    }

    @After
    public void tearDown() throws Exception {
        if (host != null) {
            host.closeAll();
        }
        if (fixture != null) {
            Files.deleteIfExists(fixture);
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
    }

    private static void restoreProperty(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }

    @Test
    public void browserToolsRunFullFlowOverStdio() throws Exception {
        String fileUrl = fixture.toUri().toString();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        try (PrintStream protocol = new PrintStream(out, true, StandardCharsets.UTF_8);
             PrintStream diagnostics = new PrintStream(err, true, StandardCharsets.UTF_8)) {
            McpStdioServer.run(
                    new ByteArrayInputStream(frames(fileUrl).getBytes(StandardCharsets.UTF_8)),
                    protocol, diagnostics, new SkeletonToolAdapter(), new BrowserToolAdapter(host),
                    allowAllGovernance(diagnostics), e2eContext());
        }

        List<JsonNode> responses = framesOf(out.toString(StandardCharsets.UTF_8));
        assertEquals(err.toString(StandardCharsets.UTF_8), 9, responses.size());

        List<String> toolNames = new ArrayList<>();
        responses.get(1).at("/result/tools").forEach(tool -> toolNames.add(tool.path("name").asText()));
        assertTrue(toolNames.contains("open_page"));
        assertTrue(toolNames.contains("snapshot"));
        assertTrue(toolNames.contains("locate_element"));
        assertTrue(toolNames.contains("perform_action"));
        assertTrue(toolNames.contains("run_plan"));

        JsonNode opened = payload(responses.get(2));
        assertTrue(opened.path("opened").asBoolean());
        String pageRef = opened.path("pageRef").asText();
        assertTrue("本地路径必须按脱敏契约回显: " + pageRef,
                pageRef.contains("<redacted-path>"));
        assertFalse("原始本地 file URL 不得出域: " + pageRef, pageRef.contains(fileUrl));
        assertFalse("本地文件名不得出域: " + pageRef, pageRef.contains("page.html"));
        assertFalse("本地目录名不得出域: " + pageRef, pageRef.contains("pw-mcp-e2e-"));
        assertFalse("file scheme 不得出域: " + pageRef, pageRef.contains("file:"));

        JsonNode snapshot = payload(responses.get(3));
        assertNotNull("快照必须包含 Submit 按钮", element(snapshot, "button", "Submit"));
        assertTrue("快照必须显式给出 duplicated 计数，不能靠读不存在字段得到恒真断言",
                snapshot.has("duplicated"));
        assertEquals("fixture 的 role+name 均唯一，不应有歧义元素", 0,
                snapshot.path("duplicated").asInt());
        assertEquals(snapshot.path("total").asInt(), snapshot.path("returned").asInt());

        JsonNode located = payload(responses.get(4));
        assertTrue("语义定位必须命中 Submit: " + located, located.path("found").asBoolean());
        assertEquals("role=button;name=Submit", located.path("locator").asText());

        JsonNode clicked = payload(responses.get(5));
        assertTrue("点击必须成功: " + clicked, clicked.path("success").asBoolean());

        JsonNode after = payload(responses.get(6));
        assertTrue("点击后必须看到 Submitted", containsText(after, "Submitted"));

        JsonNode planResult = payload(responses.get(7));
        assertTrue("AgentDriver 批量执行必须通过: " + planResult,
                planResult.path("allPassed").asBoolean());
        assertEquals("通过的计划不得有失败步", 0, planResult.path("failedSteps").size());
        assertEquals(0, planResult.path("failureCount").asInt());

        JsonNode closed = payload(responses.get(8));
        assertTrue(closed.path("closed").asBoolean());
    }

    /**
     * 遮罩场景：弹出 overlay 后页面上出现两个同名同 role 的 Continue 按钮，
     * 两个都必须可定位——助手要能点遮罩里的那个，不能因为"同名"被丢弃。
     */
    @Test
    public void duplicateContinueButtonsRemainAddressableAfterOverlay() throws Exception {
        Files.writeString(fixture, """
                <!doctype html>
                <html lang="en"><body>
                <style>#overlay{position:fixed;inset:0;background:rgba(0,0,0,.4);z-index:10}</style>
                <button id="page-continue" onclick="showOverlay()">Continue</button>
                <div id="overlay" role="dialog" aria-label="Confirm" hidden>
                  <button id="overlay-continue" onclick="confirmIt()">Continue</button>
                </div>
                <div id="status" role="status" aria-label="Pending">Pending</div>
                <div>Reference: REF-42</div>
                <script>
                  function showOverlay() { document.getElementById('overlay').hidden = false; }
                  function confirmIt() {
                    const status = document.getElementById('status');
                    status.textContent = 'Confirmed';
                    status.setAttribute('aria-label', 'Confirmed');
                  }
                </script>
                </body></html>
                """, StandardCharsets.UTF_8);
        String fileUrl = fixture.toUri().toString();

        List<String> frames = new ArrayList<>();
        frames.add(request(1, "initialize", null));
        frames.add(call(2, "open_page", MAPPER.createObjectNode().put("url", fileUrl)));
        frames.add(call(3, "snapshot", MAPPER.createObjectNode()));
        frames.add(call(4, "perform_action", MAPPER.createObjectNode()
                .put("action", "CLICK").put("target", "role=button;name=Continue")));
        frames.add(call(5, "snapshot", MAPPER.createObjectNode()));
        frames.add(call(6, "perform_action", MAPPER.createObjectNode()
                .put("action", "CLICK").put("target", "role=button;name=Continue;nth=1")));
        frames.add(call(7, "snapshot", MAPPER.createObjectNode()));
        frames.add(call(8, "close_page", MAPPER.createObjectNode()));

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        try (PrintStream protocol = new PrintStream(out, true, StandardCharsets.UTF_8);
             PrintStream diagnostics = new PrintStream(err, true, StandardCharsets.UTF_8)) {
            McpStdioServer.run(
                    new ByteArrayInputStream((String.join("\n", frames) + "\n").getBytes(StandardCharsets.UTF_8)),
                    protocol, diagnostics, new SkeletonToolAdapter(), new BrowserToolAdapter(host),
                    allowAllGovernance(diagnostics), e2eContext());
        }
        List<JsonNode> responses = framesOf(out.toString(StandardCharsets.UTF_8));
        assertEquals(err.toString(StandardCharsets.UTF_8), 8, responses.size());

        JsonNode before = payload(responses.get(2));
        assertEquals("弹层前只有一个 Continue: " + before, 1, countContinues(before));

        assertTrue("点击页面按钮必须成功", payload(responses.get(3)).path("success").asBoolean());
        JsonNode afterOverlay = payload(responses.get(4));
        assertEquals("弹层后两个 Continue 都必须下发，不能丢弃", 2, countContinues(afterOverlay));
        assertEquals("截断只指条数上限，不能因同名而丢元素", afterOverlay.path("total").asInt(),
                afterOverlay.path("returned").asInt());
        assertEquals(2, afterOverlay.path("duplicated").asInt());
        assertTrue("纯文本摘要必须包含 aria 文本节点: " + afterOverlay.path("textSummary"),
                afterOverlay.path("textSummary").asText().contains("REF-42"));
        assertFalse(afterOverlay.path("textSummaryTruncated").asBoolean());

        JsonNode overlayRef = null;
        JsonNode pageButton = null;
        for (JsonNode element : afterOverlay.path("elements")) {
            if ("button".equals(element.path("role").asText())
                    && "Continue".equals(element.path("name").asText())) {
                if (element.path("context").asText().contains("dialog")) {
                    overlayRef = element.path("ref");
                    assertFalse("遮罩上的按钮不应标记 occluded", element.path("occluded").asBoolean());
                } else {
                    pageButton = element;
                }
            }
        }
        assertNotNull("遮罩里的 Continue 必须带 dialog 上下文", overlayRef);
        assertEquals("role=button;name=Continue;nth=1", overlayRef.asText());
        assertNotNull("页面上的 Continue 仍须可见", pageButton);
        assertTrue("被遮罩拦住的按钮必须标记 occluded: " + pageButton,
                pageButton.path("occluded").asBoolean());

        assertTrue("点遮罩里的 Continue 必须成功: " + responses.get(5),
                payload(responses.get(5)).path("success").asBoolean());
        assertTrue("遮罩按钮点击后状态必须变为 Confirmed",
                containsText(payload(responses.get(6)), "Confirmed"));
    }

    private static int countContinues(JsonNode snapshot) {
        int count = 0;
        for (JsonNode element : snapshot.path("elements")) {
            if ("button".equals(element.path("role").asText())
                    && "Continue".equals(element.path("name").asText())) {
                count++;
            }
        }
        return count;
    }

    /** 高风险动作默认必须审批；未批准不执行，携带一次性审批 ID 后才允许执行。 */
    @Test
    public void highRiskActionRequiresOneTimeApproval() throws Exception {
        Files.writeString(fixture, """
                <!doctype html>
                <html lang="en"><body>
                <button onclick="submit()">Submit</button>
                <div id="status" role="status" aria-label="Pending">Pending</div>
                <script>
                  function submit() {
                    const status = document.getElementById('status');
                    status.textContent = 'Submitted';
                    status.setAttribute('aria-label', 'Submitted');
                  }
                </script>
                </body></html>
                """, StandardCharsets.UTF_8);
        String fileUrl = fixture.toUri().toString();
        BrowserToolAdapter browser = new BrowserToolAdapter(host);
        ByteArrayOutputStream diagnosticsBuffer = new ByteArrayOutputStream();
        PrintStream diagnostics = new PrintStream(diagnosticsBuffer, true, StandardCharsets.UTF_8);
        AgentGovernanceHarness governance = askGovernance(diagnostics);
        GovernanceContext context = e2eContext();

        ByteArrayOutputStream firstOut = new ByteArrayOutputStream();
        try (PrintStream protocol = new PrintStream(firstOut, true, StandardCharsets.UTF_8)) {
            McpStdioServer.run(
                    new ByteArrayInputStream(String.join("\n", List.of(
                            request(1, "initialize", null),
                            call(2, "open_page", MAPPER.createObjectNode().put("url", fileUrl)),
                            call(3, "perform_action", MAPPER.createObjectNode()
                                    .put("action", "CLICK").put("target", "role=button;name=Submit")),
                            call(4, "snapshot", MAPPER.createObjectNode()))).getBytes(StandardCharsets.UTF_8)),
                            protocol, diagnostics, new SkeletonToolAdapter(), browser,
                            governance, context);
        }
        List<JsonNode> first = framesOf(firstOut.toString(StandardCharsets.UTF_8));
        assertFalse("等待签核不是工具故障",
                first.get(2).path("result").path("isError").asBoolean());
        JsonNode denied = rawPayload(first.get(2));
        assertEquals("ASK", denied.path("decision").asText());
        assertTrue(denied.path("approvalRequired").asBoolean());
        String approvalId = denied.path("approvalId").asText();
        // 模拟人类 CLI：用 ASK 返回的指纹登记一次性 grant；桥不会自签。
        approvals.grant(new ApprovalGrant(approvalId, "perform_action",
                denied.path("requestFingerprint").asText(),
                denied.path("expiresAtMillis").asLong(), 1, "e2e-user"));
        assertFalse("未批准不得改变页面状态", containsText(payload(first.get(3)), "Submitted"));

        ByteArrayOutputStream secondOut = new ByteArrayOutputStream();
        try (PrintStream protocol = new PrintStream(secondOut, true, StandardCharsets.UTF_8)) {
            McpStdioServer.run(
                    new ByteArrayInputStream(String.join("\n", List.of(
                            callWithApproval(5, "perform_action", MAPPER.createObjectNode()
                                    .put("action", "CLICK").put("target", "role=button;name=Submit"), approvalId),
                            call(6, "snapshot", MAPPER.createObjectNode()),
                            call(7, "close_page", MAPPER.createObjectNode()))).getBytes(StandardCharsets.UTF_8)),
                            protocol, diagnostics, new SkeletonToolAdapter(), browser,
                            governance, context);
        }
        List<JsonNode> second = framesOf(secondOut.toString(StandardCharsets.UTF_8));
        assertTrue("携带一次性审批 ID 后必须执行成功", payload(second.get(0)).path("success").asBoolean());
        assertTrue("审批后页面状态必须改变", containsText(payload(second.get(1)), "Submitted"));
    }

    private String frames(String fileUrl) throws Exception {
        ObjectNode plan = MAPPER.createObjectNode();
        plan.put("schemaVersion", 1);
        plan.put("planId", "e2e-plan");
        plan.putObject("scope").putObject("url").putArray("allow").add(fileUrl);
        ArrayNode steps = plan.putArray("steps");
        ObjectNode navigate = steps.addObject();
        navigate.put("action", "NAVIGATE");
        navigate.putObject("params").put("url", fileUrl);
        navigate.putObject("scope");
        ObjectNode click = steps.addObject();
        click.put("action", "CLICK");
        click.put("target", "role=button;name=Submit");
        click.putObject("params");
        click.putObject("scope");

        List<String> frames = new ArrayList<>();
        frames.add(request(1, "initialize", null));
        frames.add(request(2, "tools/list", null));
        frames.add(call(3, "open_page", MAPPER.createObjectNode().put("url", fileUrl)));
        frames.add(call(4, "snapshot", MAPPER.createObjectNode()));
        frames.add(call(5, "locate_element", MAPPER.createObjectNode().put("text", "Submit")));
        frames.add(call(6, "perform_action", MAPPER.createObjectNode()
                .put("action", "CLICK").put("target", "role=button;name=Submit")));
        frames.add(call(7, "snapshot", MAPPER.createObjectNode()));
        frames.add(call(8, "run_plan", MAPPER.createObjectNode()
                .put("planJson", MAPPER.writeValueAsString(plan)).put("targetUrl", fileUrl)));
        frames.add(call(9, "close_page", MAPPER.createObjectNode()));
        return String.join("\n", frames) + "\n";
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
        ObjectNode params = MAPPER.createObjectNode();
        params.put("name", name);
        params.set("arguments", args);
        return request(id, "tools/call", params);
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

    private static JsonNode payload(JsonNode frame) throws Exception {
        assertFalse("JSON-RPC 不得返回 error: " + frame, frame.has("error"));
        JsonNode result = frame.path("result");
        assertFalse("tool result 不得 isError: " + frame, result.path("isError").asBoolean());
        return rawPayload(frame);
    }

    private static JsonNode rawPayload(JsonNode frame) throws Exception {
        return MAPPER.readTree(frame.at("/result/content/0/text").asText());
    }

    private static String callWithApproval(int id, String name, ObjectNode args,
                                           String approvalId) throws Exception {
        ObjectNode params = MAPPER.createObjectNode();
        params.put("name", name);
        params.set("arguments", args);
        params.putObject("approval").put("id", approvalId);
        return request(id, "tools/call", params);
    }

    private static JsonNode element(JsonNode snapshot, String role, String name) {
        for (JsonNode element : snapshot.path("elements")) {
            if (role.equals(element.path("role").asText())
                    && name.equals(element.path("name").asText())) {
                return element;
            }
        }
        return null;
    }

    private static boolean containsText(JsonNode snapshot, String text) {
        for (JsonNode element : snapshot.path("elements")) {
            if (element.path("text").asText().contains(text)
                    || element.path("name").asText().contains(text)) {
                return true;
            }
        }
        return false;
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

    /** E2E 显式注入允许写动作的治理器；生产默认仍为 ASK。 */
    private static AgentGovernanceHarness allowAllGovernance(PrintStream diagnostics) {
        McpGovernanceConfig config = new McpGovernanceConfig(
                "e2e-session", "e2e-user", GovernanceBudget.unlimited(),
                McpGovernanceConfig.BrowserWritePolicy.ALLOW, 120_000, null);
        InMemoryApprovalStore approvals = new InMemoryApprovalStore();
        return new DefaultAgentGovernanceHarness(config,
                new DefaultGovernancePolicy(config, approvals), approvals,
                new StderrAuditSink(diagnostics));
    }

    private AgentGovernanceHarness askGovernance(PrintStream diagnostics) {
        McpGovernanceConfig config = new McpGovernanceConfig(
                "e2e-session", "e2e-user", GovernanceBudget.unlimited(),
                McpGovernanceConfig.BrowserWritePolicy.ASK, 120_000, null);
        approvals = new InMemoryApprovalStore();
        return new DefaultAgentGovernanceHarness(config,
                new DefaultGovernancePolicy(config, approvals), approvals,
                new StderrAuditSink(diagnostics));
    }

    private static GovernanceContext e2eContext() {
        return new GovernanceContext("e2e-session", "e2e-user");
    }
}
