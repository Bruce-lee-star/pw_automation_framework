package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.browser.BrowserToolHost;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.BrowserCommandChannel;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.Command;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.CommandResult;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.LocatorSpec;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.PageDiagnostics;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.Snapshot;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.SnapshotVerificationResult;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.StepPlan;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.StepVerificationResult;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.navigation.SemanticElementException;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.observation.ObservedElement;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.observation.PageObservation;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.observation.PageObservationProvider;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.AuditSink;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.JsonlAuditSink;
import com.hsbc.cmb.hk.dbb.automation.framework.common.assertion.AssertionFailure;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * 浏览器工具面的契约测试：不启动浏览器，只验证装配可见性、白名单与参数门禁。
 */
public class BrowserMcpContractTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static String previousSchemes;
    private static String previousFileRoots;
    private static String previousAllowUnresolved;

    /** 契约测试只访问固定 fixture；生产默认仍只有 http/https。 */
    @BeforeClass
    public static void allowFixtureTargetsForContractTests() {
        previousSchemes = System.getProperty(McpConfig.OUTBOUND_SCHEMES_PROPERTY);
        previousFileRoots = System.getProperty(McpConfig.OUTBOUND_FILE_ROOTS_PROPERTY);
        previousAllowUnresolved = System.getProperty(McpConfig.OUTBOUND_ALLOW_UNRESOLVED_HOST_PROPERTY);
        System.setProperty(McpConfig.OUTBOUND_SCHEMES_PROPERTY, "http,https,file");
        System.setProperty(McpConfig.OUTBOUND_FILE_ROOTS_PROPERTY, "/fixture.html");
        //  契约测试用 example.test 等保留域名，本地不可解析；显式交给测试假定的受控代理。
        System.setProperty(McpConfig.OUTBOUND_ALLOW_UNRESOLVED_HOST_PROPERTY, "true");
    }

    @AfterClass
    public static void restoreOutboundTargetPolicy() {
        restoreProperty(McpConfig.OUTBOUND_SCHEMES_PROPERTY, previousSchemes);
        restoreProperty(McpConfig.OUTBOUND_FILE_ROOTS_PROPERTY, previousFileRoots);
        restoreProperty(McpConfig.OUTBOUND_ALLOW_UNRESOLVED_HOST_PROPERTY, previousAllowUnresolved);
    }

    private static void restoreProperty(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }

    @Test
    public void dialogAndDownloadToolsDispatchToChannel() throws Exception {
        InteractionHost host = new InteractionHost();
        BrowserToolAdapter adapter = new BrowserToolAdapter(host);
        JsonNode opened = payload(call(1, "tools/call", arguments("open_page",
                MAPPER.createObjectNode().put("url", "file:///fixture.html")), adapter));
        assertTrue(opened.at("/opened").asBoolean());

        JsonNode dialogFrame = call(2, "tools/call", arguments("handle_dialog",
                MAPPER.createObjectNode().put("accept", true)), adapter);
        JsonNode dialog = payload(dialogFrame);
        assertTrue(dialog.toString(), dialog.at("/success").asBoolean());
        assertFalse("对话框策略设置成功不得标为工具失败", dialogFrame.at("/result/isError").asBoolean());
        assertEquals("accept", dialog.at("/nextDialog").asText());
        assertTrue(host.channel().lastDialogAccept);

        JsonNode downloadFrame = call(3, "tools/call", arguments("wait_for_download",
                MAPPER.createObjectNode().put("timeoutMs", 10).put("target", "css=#download")), adapter);
        JsonNode download = payload(downloadFrame);
        assertTrue(download.at("/success").asBoolean());
        assertFalse("下载等待成功不得标为工具失败", downloadFrame.at("/result/isError").asBoolean());
        assertEquals("target/mcp-downloads/file.txt", download.at("/path").asText());
        assertEquals("42", download.at("/bytes").asText());
        assertEquals(10L, host.channel().lastDownloadTimeout);
        assertTrue(host.channel().lastDownloadAtomic);

        host.channel().failDialog = true;
        JsonNode failedDialogFrame = call(4, "tools/call", arguments("handle_dialog",
                MAPPER.createObjectNode().put("accept", true)), adapter);
        assertTrue("对话框策略设置失败必须标为工具失败", failedDialogFrame.at("/result/isError").asBoolean());
        JsonNode failedDialog = payload(failedDialogFrame);
        assertFalse(failedDialog.at("/success").asBoolean());
        assertEquals("dialog rejected", failedDialog.at("/message").asText());

        host.channel().failDownload = true;
        JsonNode failedDownloadFrame = call(5, "tools/call", arguments("wait_for_download",
                MAPPER.createObjectNode().put("timeoutMs", 10).put("target", "css=#download")), adapter);
        assertTrue("下载等待失败必须标为工具失败", failedDownloadFrame.at("/result/isError").asBoolean());
        JsonNode failedDownload = payload(failedDownloadFrame);
        assertFalse(failedDownload.at("/success").asBoolean());
        assertEquals("download rejected", failedDownload.at("/message").asText());
    }

    @Test
    public void handleDialogRejectsMissingBooleanAccept() throws Exception {
        InteractionHost host = new InteractionHost();
        BrowserToolAdapter adapter = new BrowserToolAdapter(host);
        payload(call(1, "tools/call", arguments("open_page",
                MAPPER.createObjectNode().put("url", "file:///fixture.html")), adapter));
        JsonNode invalid = call(2, "tools/call", arguments("handle_dialog",
                MAPPER.createObjectNode().put("accept", "true")), adapter);
        assertTrue(invalid.toString(), invalid.at("/error").isObject());
        assertTrue(invalid.at("/error/message").asText().contains("boolean"));
    }

    @Test
    public void browserToolsAreHiddenWhenHostIsNotConfigured() throws Exception {
        JsonNode frame = call(1, "tools/list", null, BrowserToolAdapter.unavailable());
        List<String> names = names(frame);
        assertEquals(6, names.size());
        assertFalse("未装配宿主时不得列出浏览器工具", names.contains("open_page"));
        assertFalse(names.contains("run_plan"));
        //  文案查询不依赖浏览器：只读文本工具，缺宿主也该可用
        assertTrue(names.contains("nls"));
    }

    @Test
    public void browserToolsAreListedWhenHostIsConfigured() throws Exception {
        JsonNode frame = call(1, "tools/list", null, new BrowserToolAdapter(new NoopHost()));
        List<String> names = names(frame);
        assertTrue(names.contains("open_page"));
        assertTrue(names.contains("snapshot"));
        assertTrue(names.contains("locate_element"));
        assertTrue(names.contains("perform_action"));
        assertTrue(names.contains("handle_dialog"));
        assertTrue(names.contains("wait_for_download"));
        assertFalse("business secret provider is required before exposing credential tools",
                names.contains("fill_configured_password"));
        assertTrue(names.contains("close_page"));
        assertTrue("排障工具属于浏览器只读面，装配宿主后必须可用", names.contains("page_diagnostics"));
        assertTrue(names.contains("run_plan"));

        JsonNode diagnostics = tool(frame, "page_diagnostics");
        assertEquals("boolean", diagnostics.at("/inputSchema/properties/fullPage/type").asText());
        assertFalse(diagnostics.at("/inputSchema/properties/fullPage/default").asBoolean());
        assertFalse("截图是未脱敏输出，必须显式开启",
                diagnostics.at("/inputSchema/properties/includeScreenshot/default").asBoolean());
        assertEquals(McpBoundaries.MAX_DIAGNOSTIC_EVENTS,
                diagnostics.at("/inputSchema/properties/maxConsoleErrors/maximum").asInt());

        JsonNode locate = tool(frame, "locate_element");
        //  text / selector 的必填取决于 by，schema 只声明可选，具体由适配器按模式判定
        assertEquals(0, locate.at("/inputSchema/required").size());
        assertEquals("text", locate.at("/inputSchema/properties/by/default").asText());
        assertTrue(locate.at("/inputSchema/properties/selector").isObject());
        assertTrue(locate.at("/inputSchema/properties/roles").isObject());

        JsonNode perform = tool(frame, "perform_action");
        assertEquals(1, perform.at("/inputSchema/required").size());
        assertTrue(perform.at("/inputSchema/properties/value").isObject());
        JsonNode actionEnum = perform.at("/inputSchema/properties/action/enum");
        assertEquals("schema 枚举必须与执行层 ActionType 逐项一致",
                Command.ActionType.values().length, actionEnum.size());
        for (Command.ActionType type : Command.ActionType.values()) {
            assertTrue("缺少动作: " + type, actionEnum.toString().contains("\"" + type.name() + "\""));
        }
        assertTrue(perform.at("/inputSchema/properties/url").isObject());
        assertTrue(perform.at("/inputSchema/properties/timeout").isObject());
        assertTrue(perform.at("/inputSchema/properties/settleMs").isObject());
        assertTrue(perform.at("/inputSchema/properties/includeSnapshot").isObject());
        assertTrue(perform.at("/inputSchema/properties/maxElements").isObject());
        assertTrue(perform.at("/inputSchema/properties/includeSnapshot/default").asBoolean());
        assertEquals(0, perform.at("/inputSchema/properties/timeout/minimum").asInt());
        assertEquals(0, perform.at("/inputSchema/properties/timeout/default").asInt());

        JsonNode dialog = tool(frame, "handle_dialog");
        assertEquals("accept 必须显式必填，缺省不能默默 dismiss",
                "boolean", dialog.at("/inputSchema/properties/accept/type").asText());
        assertTrue(dialog.at("/inputSchema/required").toString().contains("accept"));

        JsonNode download = tool(frame, "wait_for_download");
        assertEquals("integer", download.at("/inputSchema/properties/timeoutMs/type").asText());
        assertEquals(0, download.at("/inputSchema/properties/timeoutMs/minimum").asInt());
        assertTrue("下载等待必须要求 target，避免 click 与等待分离",
                download.at("/inputSchema/required").toString().contains("target"));

        JsonNode snapshot = tool(frame, "snapshot");
        assertEquals("integer", snapshot.at("/inputSchema/properties/maxElements/type").asText());
        //  默认值与上限是两个数：默认 200 不放宽，显式请求可到 500
        assertEquals(McpBoundaries.MAX_SNAPSHOT_PAGE_ELEMENTS,
                snapshot.at("/inputSchema/properties/maxElements/maximum").asInt());
        assertEquals(McpBoundaries.DEFAULT_SNAPSHOT_PAGE_ELEMENTS,
                snapshot.at("/inputSchema/properties/maxElements/default").asInt());
        assertEquals(0, snapshot.at("/inputSchema/properties/offset/minimum").asInt());
        assertEquals("role-name",
                snapshot.at("/inputSchema/properties/refFormat/default").asText());
        assertTrue(snapshot.at("/inputSchema/properties/includeOcclusion/default").asBoolean());
    }

    @Test
    public void performActionTreatsZeroTimeoutAsFrameworkDefault() throws Exception {
        ActionRecordingHost host = new ActionRecordingHost(snapshotOf("Submit"));
        BrowserToolAdapter adapter = new BrowserToolAdapter(host);
        payload(call(1, "tools/call", arguments("open_page",
                MAPPER.createObjectNode().put("url", "file:///fixture.html")), adapter));

        JsonNode frame = call(2, "tools/call", arguments("perform_action",
                MAPPER.createObjectNode().put("action", "CLICK")
                        .put("target", "role=button;name=Submit").put("timeout", 0)), adapter);

        assertFalse("timeout=0 是“用框架默认值”，不能被协议门禁当成非法值",
                frame.at("/result/isError").asBoolean());
        assertNotNull(host.lastCommand());
        assertNull("0 不得下传成显式 timeoutMs",
                host.lastCommand().params().get("timeoutMs"));
    }

    @Test
    public void pageDiagnosticsReturnsImageBlockAndRedactedSummaries() throws Exception {
        String base64 = "iVBORw0KGgo=";
        DiagnosticsHost host = new DiagnosticsHost(new PageDiagnostics(
                "file:///fixture.html?token=s3cr3t", "Fixture", base64, null,
                List.of("error: token=abc123", "error: reload failed"),
                List.of("GET https://fixture.test/api?api_key=xyz -> 500"), false));
        BrowserToolAdapter adapter = new BrowserToolAdapter(host);
        payload(call(1, "tools/call", arguments("open_page",
                MAPPER.createObjectNode().put("url", "file:///fixture.html")), adapter));

        JsonNode frame = call(2, "tools/call", arguments("page_diagnostics",
                MAPPER.createObjectNode().put("includeScreenshot", true).put("fullPage", false)
                        .put("maxConsoleErrors", 2).put("maxFailedRequests", 2)), adapter);
        assertFalse("排障失败不应悄悄变成成功", frame.at("/result/isError").asBoolean());
        assertEquals("文本摘要 + 独立图片块: " + frame, 2, frame.at("/result/content").size());
        JsonNode image = frame.at("/result/content/1");
        assertEquals("image", image.path("type").asText());
        assertEquals("image/png", image.path("mimeType").asText());
        assertEquals(base64, image.path("data").asText());

        JsonNode result = payload(frame);
        assertTrue(result.path("screenshotIncluded").asBoolean());
        assertFalse(result.path("fullPage").asBoolean());
        String summary = result.path("consoleErrors").toString()
                + result.path("failedRequests").toString();
        assertFalse("console 里的 token 值不得进入结果", summary.contains("abc123"));
        assertFalse("请求 URL 里的 api_key 值不得进入结果", summary.contains("xyz"));
        assertTrue(summary.contains("<redacted>"));
        assertEquals(2, host.lastConsoleLimit);
        assertEquals(2, host.lastRequestLimit);
        assertTrue("显式 opt-in 才会请求截图", host.lastIncludeScreenshot);
        assertFalse(host.lastFullPage);
    }

    @Test
    public void pageDiagnosticsRedactsScreenshotReason() throws Exception {
        String base64 = "iVBORw0KGgo=";
        DiagnosticsHost host = new DiagnosticsHost(new PageDiagnostics(
                "file:///fixture.html", "Fixture", base64,
                "screenshot denied: token=abc123; bearer s3cr3t",
                List.of(), List.of(), false));
        BrowserToolAdapter adapter = new BrowserToolAdapter(host);
        payload(call(1, "tools/call", arguments("open_page",
                MAPPER.createObjectNode().put("url", "file:///fixture.html")), adapter));

        JsonNode frame = call(2, "tools/call", arguments("page_diagnostics",
                MAPPER.createObjectNode().put("includeScreenshot", true)), adapter);
        JsonNode result = payload(frame);
        String reason = result.path("screenshotReason").asText();
        assertTrue("screenshotReason 必须走统一脱敏入口: " + reason, reason.contains("<redacted>"));
        assertFalse("screenshotReason 不得泄露 token 值: " + reason, reason.contains("abc123"));
        assertFalse("screenshotReason 不得泄露 bearer 凭据: " + reason, reason.contains("s3cr3t"));
        assertTrue("脱敏后仍保留可读上下文: " + reason, reason.contains("screenshot denied"));
    }

    @Test
    public void pageDiagnosticsOmitsScreenshotUnlessExplicitlyRequested() throws Exception {
        String base64 = "iVBORw0KGgo=";
        DiagnosticsHost host = new DiagnosticsHost(new PageDiagnostics(
                "file:///fixture.html", "Fixture", base64, "should not be returned",
                List.of(), List.of(), false));
        BrowserToolAdapter adapter = new BrowserToolAdapter(host);
        payload(call(1, "tools/call", arguments("open_page",
                MAPPER.createObjectNode().put("url", "file:///fixture.html")), adapter));

        JsonNode frame = call(2, "tools/call", arguments("page_diagnostics",
                MAPPER.createObjectNode()), adapter);
        assertFalse(frame.at("/result/isError").asBoolean());
        assertEquals("未开启截图时只能有文本摘要块: " + frame, 1, frame.at("/result/content").size());
        assertEquals("text", frame.at("/result/content/0/type").asText());
        assertFalse(frame.at("/result/content/1").isObject());

        JsonNode result = payload(frame);
        assertFalse(result.path("screenshotIncluded").asBoolean());
        assertFalse("未提供截图原因", result.has("screenshotReason"));
        assertFalse("通道未请求截图", host.lastIncludeScreenshot);
    }

    @Test
    public void locatorFailureIsToolErrorNotInvalidParams() throws Exception {
        ActionRecordingHost host = new ActionRecordingHost(snapshotOf("A"));
        host.nextFailure(SemanticElementException.notFound("Submit", List.of()));
        BrowserToolAdapter adapter = new BrowserToolAdapter(host);
        payload(call(1, "tools/call", arguments("open_page",
                MAPPER.createObjectNode().put("url", "file:///fixture.html")), adapter));

        JsonNode frame = call(2, "tools/call", arguments("perform_action",
                MAPPER.createObjectNode().put("action", "CLICK")
                        .put("target", "role=button;name=Submit")), adapter);
        assertFalse("定位失败不是参数非法，不能回 -32602", frame.has("error"));
        assertTrue(frame.at("/result/isError").asBoolean());
        JsonNode result = payload(frame);
        assertFalse(result.path("found").asBoolean());
        assertTrue(result.path("reason").asText().contains("No visible element matches"));
        assertTrue(result.path("candidates").isArray());
    }

    @Test
    public void configuredPasswordToolIsListedOnlyWithBusinessSecretProvider() throws Exception {
        JsonNode frame = call(1, "tools/list", null,
                new BrowserToolAdapter(new NoopHost(), reference -> "test".toCharArray()));
        JsonNode secretTool = tool(frame, "fill_configured_password");
        assertEquals(2, secretTool.at("/inputSchema/required").size());
        assertTrue(secretTool.at("/inputSchema/properties/secretRef").isObject());
        assertFalse(secretTool.at("/inputSchema/properties").has("password"));
    }

    @Test
    public void configuredPasswordIsResolvedOnlyForPasswordFillAndNeverReturned() throws Exception {
        String password = "test-only-secret";
        char[] resolvedSecret = password.toCharArray();
        RecordingHost host = new RecordingHost(snapshotOf("Password"));
        BrowserToolAdapter browser = new BrowserToolAdapter(host, reference -> {
            assertEquals("business-account-alias", reference);
            return resolvedSecret;
        });
        payload(call(1, "tools/call", arguments("open_page",
                MAPPER.createObjectNode().put("url", "file:///fixture.html")), browser));

        JsonNode frame = call(2, "tools/call", arguments("fill_configured_password",
                MAPPER.createObjectNode().put("secretRef", "business-account-alias")
                        .put("target", "role=textbox;name=Password")), browser);

        JsonNode result = payload(frame);
        assertTrue(result.path("success").asBoolean());
        assertEquals(password, host.lastSecret);
        assertEquals("role=textbox;name=Password", host.lastSecretTarget);
        assertFalse("password must not be returned to the MCP client", frame.toString().contains(password));
        for (char value : resolvedSecret) {
            assertEquals("provider secret buffer must be cleared after use", '\0', value);
        }
    }

    @Test
    public void secretProviderErrorsAreRedactedFromToolResult() throws Exception {
        String secret = "sensitive-decryption-error-detail";
        BrowserToolAdapter browser = new BrowserToolAdapter(new RecordingHost(snapshotOf("Password")),
                reference -> {
                    throw new IllegalStateException(secret);
                });
        payload(call(1, "tools/call", arguments("open_page",
                MAPPER.createObjectNode().put("url", "file:///fixture.html")), browser));

        JsonNode frame = call(2, "tools/call", arguments("fill_configured_password",
                MAPPER.createObjectNode().put("secretRef", "account-alias")
                        .put("target", "role=textbox;name=Password")), browser);

        assertFalse(frame.toString().contains(secret));
        assertTrue(frame.toString().contains("omitted"));
    }

    @Test
    public void securityInputMatrixRedactsFramesAndPersistedAudit() throws Exception {
        Path auditFile = Files.createTempFile("pw-mcp-security-matrix-", ".jsonl");
        JsonlAuditSink audit = new JsonlAuditSink(auditFile);
        try {
            String password = "matrix-only-secret";
            ActionRecordingHost urlHost = new ActionRecordingHost(snapshotOf("A"));
            BrowserToolAdapter urlBrowser = new BrowserToolAdapter(urlHost);
            for (String url : List.of("http://127.0.0.1/app",
                    "\\\\fileserver\\share\\otp-654321.txt",
                    "file:///fixtures/..%2f..%2fsecret.txt")) {
                JsonNode frame = call(1, "tools/call", arguments("open_page",
                        MAPPER.createObjectNode().put("url", url)), urlBrowser, audit);
                assertTrue(url + " 必须被框架拦截: " + frame, frame.at("/result/isError").asBoolean());
                assertTrue(url + " 必须标记 blocked", payload(frame).path("blocked").asBoolean());
                assertFalse("危险目标不得回显到帧: " + frame, frame.toString().contains("otp-654321"));
            }
            assertNull("危险目标不得进入命令通道", urlHost.lastCommand());

            payload(call(2, "tools/call", arguments("open_page",
                    MAPPER.createObjectNode().put("url", "file:///fixture.html")), urlBrowser, audit));
            JsonNode secretUrlFrame = call(3, "tools/call", arguments("perform_action",
                    MAPPER.createObjectNode().put("action", "NAVIGATE")
                            .put("url", "https://example.test/app?token=abc123&otp=654321")),
                    urlBrowser, audit);
            assertTrue(secretUrlFrame.at("/result/isError").asBoolean());
            assertFalse("token 不得回显: " + secretUrlFrame, secretUrlFrame.toString().contains("abc123"));
            assertFalse("otp 不得回显: " + secretUrlFrame, secretUrlFrame.toString().contains("654321"));

            RecordingHost passwordHost = new RecordingHost(snapshotOf("Password"));
            BrowserToolAdapter passwordBrowser = new BrowserToolAdapter(passwordHost,
                    reference -> password.toCharArray());
            payload(call(4, "tools/call", arguments("open_page",
                    MAPPER.createObjectNode().put("url", "file:///fixture.html")), passwordBrowser, audit));
            JsonNode fill = call(5, "tools/call", arguments("perform_action",
                    MAPPER.createObjectNode().put("action", "FILL")
                            .put("target", "role=textbox;name=Token")
                            .put("value", "Authorization: Bearer token-789")), passwordBrowser, audit);
            assertFalse("合法 FILL 不应被参数门禁拦下: " + fill, fill.has("error"));
            assertFalse("Authorization 值不得回显: " + fill, fill.toString().contains("token-789"));

            for (String reference : List.of("https://evil.test/key", "has space",
                    "x".repeat(129), "_leading")) {
                JsonNode frame = call(6, "tools/call", arguments("fill_configured_password",
                        MAPPER.createObjectNode().put("secretRef", reference)
                                .put("target", "role=textbox;name=Password")), passwordBrowser, audit);
                assertEquals(McpProtocol.INVALID_PARAMS, frame.at("/error/code").asInt());
                String message = frame.at("/error/message").asText();
                assertTrue(message, message.contains("invalid format") || message.contains("too long"));
            }
            JsonNode validAlias = call(7, "tools/call", arguments("fill_configured_password",
                    MAPPER.createObjectNode().put("secretRef", "business.alias_1:wp7")
                            .put("target", "role=textbox;name=Password")), passwordBrowser, audit);
            assertFalse(validAlias.has("error"));
            assertTrue(payload(validAlias).path("success").asBoolean());
            assertFalse(validAlias.toString().contains(password));
            assertEquals(password, passwordHost.lastSecret);

            String auditText = Files.readString(auditFile);
            for (String secret : List.of("abc123", "654321", "token-789", password)) {
                assertFalse("审计不得落盘敏感值: " + secret, auditText.contains(secret));
            }
            assertTrue("审计必须保留可追踪的脱敏标记", auditText.contains("<redacted>"));
        } finally {
            audit.close();
            Files.deleteIfExists(auditFile);
        }
    }

    @Test
    public void callingBrowserToolWithoutHostFailsClosed() throws Exception {
        JsonNode frame = call(1, "tools/call", arguments("open_page", MAPPER.createObjectNode()
                .put("url", "https://example.test")), BrowserToolAdapter.unavailable());
        assertEquals("工具未装配属于 tools/call 参数不可用，不是未知方法",
                McpProtocol.INVALID_PARAMS, frame.at("/error/code").asInt());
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
        String message = frame.at("/error/message").asText();
        assertTrue(message, message.contains("'action' must be one of"));
    }

    /** 执行层 10 个原语全部可从 MCP 到达；缺失的四个不再是“unsupported action”。 */
    @Test
    public void remainingActionTypesAreReachableThroughPerformAction() throws Exception {
        ActionRecordingHost host = new ActionRecordingHost(snapshotOf("A"));
        BrowserToolAdapter adapter = new BrowserToolAdapter(host);
        payload(call(1, "tools/call", arguments("open_page",
                MAPPER.createObjectNode().put("url", "file:///fixture.html")), adapter));

        JsonNode navigate = payload(call(2, "tools/call", arguments("perform_action",
                MAPPER.createObjectNode().put("action", "NAVIGATE")
                        .put("url", "file:///fixture.html")), adapter));
        assertTrue(navigate.path("success").asBoolean());
        assertEquals("file:///fixture.html", host.lastValidatedUrl());
        assertEquals(Command.ActionType.NAVIGATE, host.lastCommand().action());
        assertEquals("file:///fixture.html", host.lastCommand().params().get("url"));

        JsonNode wait = payload(call(3, "tools/call", arguments("perform_action",
                MAPPER.createObjectNode().put("action", "WAIT")), adapter));
        assertTrue(wait.path("success").asBoolean());
        assertEquals(Command.ActionType.WAIT, host.lastCommand().action());
        assertNull("WAIT 不带 target 时等待页面 load", host.lastCommand().target());

        JsonNode waitOnElement = payload(call(4, "tools/call", arguments("perform_action",
                MAPPER.createObjectNode().put("action", "WAIT")
                        .put("target", "role=button;name=A")), adapter));
        assertTrue(waitOnElement.path("success").asBoolean());
        assertEquals("role=button;name=A", host.lastCommand().targetRef());

        JsonNode popup = payload(call(5, "tools/call", arguments("perform_action",
                MAPPER.createObjectNode().put("action", "SWITCH_TO_POPUP")), adapter));
        assertTrue(popup.path("success").asBoolean());
        assertEquals(Command.ActionType.SWITCH_TO_POPUP, host.lastCommand().action());
        assertNull(host.lastCommand().target());

        JsonNode asserted = payload(call(6, "tools/call", arguments("perform_action",
                MAPPER.createObjectNode().put("action", "ASSERT_TEXT")
                        .put("target", "role=button;name=A").put("value", "A")), adapter));
        assertTrue(asserted.path("success").asBoolean());
        assertEquals(Command.ActionType.ASSERT_TEXT, host.lastCommand().action());
        assertEquals("A", host.lastCommand().params().get("text"));
    }

    /**
     * 结构定位：{@code css=} 原样透传到命令通道，{@code xpath=} 与裸 {@code //} 归一到同一策略，
     * {@code name=} 给出可执行错误而不是被当成"参数写错"的 INVALID_PARAMS。
     */
    @Test
    public void structuralTargetsReachChannelAsLocators() throws Exception {
        ActionRecordingHost host = new ActionRecordingHost(snapshotOf("A"));
        BrowserToolAdapter adapter = new BrowserToolAdapter(host);
        payload(call(1, "tools/call", arguments("open_page",
                MAPPER.createObjectNode().put("url", "file:///fixture.html")), adapter));

        payload(call(2, "tools/call", arguments("perform_action",
                MAPPER.createObjectNode().put("action", "CLICK").put("target", "css=#login .btn")), adapter));
        assertEquals("css=#login .btn", host.lastCommand().targetRef());

        payload(call(3, "tools/call", arguments("perform_action",
                MAPPER.createObjectNode().put("action", "CLICK")
                        .put("target", "xpath=//div[@id='x']//button")), adapter));
        assertEquals("xpath=//div[@id='x']//button", host.lastCommand().targetRef());

        payload(call(4, "tools/call", arguments("perform_action",
                MAPPER.createObjectNode().put("action", "CLICK").put("target", "//div[@id='x']")), adapter));
        //  裸 `//` 与 `xpath=` 归一成同一 canonical：下游只认一种形态，避免"同一元素两个 ref"
        assertEquals("xpath=//div[@id='x']", host.lastCommand().targetRef());

        JsonNode rejected = call(5, "tools/call", arguments("perform_action",
                MAPPER.createObjectNode().put("action", "CLICK").put("target", "name=Submit")), adapter);
        assertTrue(rejected.at("/error/message").asText().contains("role=<role>;name="));
    }

    /**
     * 先验后点：命中多个且定位符没声明 nth 时，动作不得进入命令通道。
     *
     * <p>断言四件事：结果是<b>工具错误</b>而不是 INVALID_PARAMS（模型参数没写错，是目标不唯一）、
     * 回执带 hits 与候选、reason 给出 nth 的可执行建议、命令从未执行。最后一条最关键——
     * 预检若只报错仍把动作发下去，就等于什么也没拦。</p>
     */
    @Test
    public void ambiguousTargetIsRejectedBeforeTheActionRuns() throws Exception {
        ActionRecordingHost host = new ActionRecordingHost(snapshotOf("A"));
        host.nextHits(3, "div.row \"A\"", "div.row \"B\"", "div.row \"C\"");
        BrowserToolAdapter adapter = new BrowserToolAdapter(host);
        payload(call(1, "tools/call", arguments("open_page",
                MAPPER.createObjectNode().put("url", "file:///fixture.html")), adapter));

        JsonNode frame = call(2, "tools/call", arguments("perform_action",
                MAPPER.createObjectNode().put("action", "CLICK").put("target", "css=.row")), adapter);
        assertTrue(frame.at("/result/isError").asBoolean());
        assertFalse("目标不唯一是执行期事实，不是参数格式错误", frame.has("error"));
        JsonNode result = payload(frame);
        assertFalse(result.path("success").asBoolean());
        assertEquals(3, result.path("hits").asInt());
        assertEquals(3, result.path("candidates").size());
        assertEquals("div.row \"B\"", result.at("/candidates/1").asText());
        assertEquals(3, result.path("candidateDetails").size());
        assertEquals("div.row \"B\"", result.at("/candidateDetails/1/locator").asText());
        assertFalse("旧通道展示串不得冒充可执行定位符",
                result.at("/candidateDetails/1/executable").asBoolean());
        assertEquals("div.row \"B\"", result.at("/candidateDetails/1/label").asText());
        assertTrue("必须给出 nth 的可执行建议", result.path("reason").asText().contains("nth"));
        assertNull("歧义时不得执行动作", host.lastCommand());
    }

    /** 加了 nth 就必须放行：否则预检会退化成"凡是多命中就谁也点不动"。 */
    @Test
    public void explicitNthSkipsTheAmbiguityPrecheck() throws Exception {
        ActionRecordingHost host = new ActionRecordingHost(snapshotOf("A"));
        host.nextHits(3, "div.row \"A\"", "div.row \"B\"", "div.row \"C\"");
        BrowserToolAdapter adapter = new BrowserToolAdapter(host);
        payload(call(1, "tools/call", arguments("open_page",
                MAPPER.createObjectNode().put("url", "file:///fixture.html")), adapter));

        JsonNode result = payload(call(2, "tools/call", arguments("perform_action",
                MAPPER.createObjectNode().put("action", "CLICK").put("target", "css=.row;nth=1")), adapter));
        assertTrue(result.path("success").asBoolean());
        assertEquals("css=.row;nth=1", host.lastCommand().targetRef());
    }

    /**
     * 0 命中不得拦截。
     *
     * <p>计数是即时快照、不带自动等待：SPA 刚点完还在渲染时命中数就是 0，若在此判失败，
     * 会把正常的异步渲染窗口全部变成假失败。这条用例把"放行"钉成契约，避免以后被"顺手加严"。</p>
     */
    @Test
    public void zeroHitsDoNotBlockBecauseTheActionOwnsTheAutoWait() throws Exception {
        ActionRecordingHost host = new ActionRecordingHost(snapshotOf("A"));
        host.nextHits(0);
        BrowserToolAdapter adapter = new BrowserToolAdapter(host);
        payload(call(1, "tools/call", arguments("open_page",
                MAPPER.createObjectNode().put("url", "file:///fixture.html")), adapter));

        JsonNode result = payload(call(2, "tools/call", arguments("perform_action",
                MAPPER.createObjectNode().put("action", "CLICK").put("target", "css=.late")), adapter));
        assertTrue(result.path("success").asBoolean());
        assertEquals("css=.late", host.lastCommand().targetRef());
    }

    /**
     * 结构探测：{@code by=css} 直接回答"命中几个、分别是谁"。
     *
     * <p>与 {@code perform_action} 的预检同源（同一个 count/matches），所以探测结论与动作结论不会分叉。</p>
     */
    @Test
    public void locateElementProbesStructuralSelectorAndReportsHits() throws Exception {
        ActionRecordingHost host = new ActionRecordingHost(snapshotOf("A"));
        host.nextHits(2, "div.row#r1 \"A\"", "div.row#r2 \"B\"");
        BrowserToolAdapter adapter = new BrowserToolAdapter(host);
        payload(call(1, "tools/call", arguments("open_page",
                MAPPER.createObjectNode().put("url", "file:///fixture.html")), adapter));

        JsonNode result = payload(call(2, "tools/call", arguments("locate_element",
                MAPPER.createObjectNode().put("by", "css").put("selector", ".row")), adapter));
        assertTrue(result.path("found").asBoolean());
        assertEquals(2, result.path("hits").asInt());
        assertEquals("css=.row", result.path("locator").asText());
        assertEquals(2, result.path("candidates").size());
        assertEquals(2, result.path("candidateDetails").size());
        assertTrue("多命中必须提示 nth", result.path("reason").asText().contains("nth"));
    }

    /** XPath 探测走同一出口，canonical 归一为 {@code xpath=...}，下游只认一种形态。 */
    @Test
    public void locateElementProbesXpathWithCanonicalLocator() throws Exception {
        ActionRecordingHost host = new ActionRecordingHost(snapshotOf("A"));
        host.nextHits(1, "button#ok \"OK\"");
        BrowserToolAdapter adapter = new BrowserToolAdapter(host);
        payload(call(1, "tools/call", arguments("open_page",
                MAPPER.createObjectNode().put("url", "file:///fixture.html")), adapter));

        JsonNode result = payload(call(2, "tools/call", arguments("locate_element",
                MAPPER.createObjectNode().put("by", "xpath").put("selector", "//button[@id='ok']")), adapter));
        assertEquals("xpath=//button[@id='ok']", result.path("locator").asText());
        assertEquals(1, result.path("hits").asInt());
        assertFalse("唯一命中不该报歧义", result.has("reason"));
    }

    /** by 写错必须是参数错误：不能悄悄按 text 处理，否则 selector 会被当成业务文案去搜。 */
    @Test
    public void unknownLocateModeIsRejectedAsInvalidParams() throws Exception {
        ActionRecordingHost host = new ActionRecordingHost(snapshotOf("A"));
        BrowserToolAdapter adapter = new BrowserToolAdapter(host);
        payload(call(1, "tools/call", arguments("open_page",
                MAPPER.createObjectNode().put("url", "file:///fixture.html")), adapter));

        JsonNode frame = call(2, "tools/call", arguments("locate_element",
                MAPPER.createObjectNode().put("by", "id").put("selector", "x")), adapter);
        String message = frame.at("/error/message").asText();
        assertTrue(message, message.contains("'by' must be one of"));
    }

    /** NAVIGATE 与 open_page 同一护栏：非靶场 URL 必须在不进入命令通道前被拒。 */
    @Test
    public void navigateRejectsNonSandboxTargetBeforeCommand() throws Exception {
        ActionRecordingHost host = new ActionRecordingHost(snapshotOf("A"));
        BrowserToolAdapter adapter = new BrowserToolAdapter(host);
        payload(call(1, "tools/call", arguments("open_page",
                MAPPER.createObjectNode().put("url", "file:///fixture.html")), adapter));

        JsonNode frame = call(2, "tools/call", arguments("perform_action",
                MAPPER.createObjectNode().put("action", "NAVIGATE")
                        .put("url", "https://evil.example.test/app")), adapter);
        assertTrue(frame.at("/result/isError").asBoolean());
        JsonNode result = payload(frame);
        assertFalse(result.path("success").asBoolean());
        assertTrue(result.path("reason").asText().contains("非靶场"));
        assertNull("非靶场 URL 不得进入命令通道", host.lastCommand());
    }

    /** 框架级护栏必须在宿主之前挡住 userinfo / IP 直连 / 本地文件等标准 SSRF 通道。 */
    @Test
    public void outboundPolicyBlocksDangerousTargetsBeforeHost() throws Exception {
        ActionRecordingHost host = new ActionRecordingHost(snapshotOf("A"));
        BrowserToolAdapter adapter = new BrowserToolAdapter(host);
        for (String url : List.of("https://user:pass@example.test/app",
                "http://127.0.0.1/app", "http://[::1]/app", "file:///etc/passwd")) {
            JsonNode frame = call(1, "tools/call", arguments("open_page",
                    MAPPER.createObjectNode().put("url", url)), adapter);
            assertTrue(url + " 必须被框架拒绝", frame.at("/result/isError").asBoolean());
            JsonNode result = payload(frame);
            assertTrue(url + " 必须标记 blocked", result.path("blocked").asBoolean());
            assertFalse("不得把 userinfo 原样回显: " + result, result.toString().contains("user:pass"));
        }
        assertNull("危险 URL 不得进入命令通道", host.lastCommand());
    }

    /** 测试开关只放行回环一类，不把任意 IP 字面量一并放开。 */
    @Test
    public void outboundTestSwitchAllowsLoopbackOnly() throws Exception {
        String previous = System.getProperty(McpConfig.OUTBOUND_TEST_ALLOW_LOOPBACK_PROPERTY);
        System.setProperty(McpConfig.OUTBOUND_TEST_ALLOW_LOOPBACK_PROPERTY, "true");
        try {
            for (String url : List.of("http://localhost/app", "http://127.0.0.1/app",
                    "http://[::1]/app")) {
                ActionRecordingHost host = new ActionRecordingHost(snapshotOf("A"));
                BrowserToolAdapter adapter = new BrowserToolAdapter(host);
                JsonNode frame = call(1, "tools/call", arguments("open_page",
                        MAPPER.createObjectNode().put("url", url)), adapter);
                assertFalse(url + " 应在测试开关下放行: " + frame, frame.at("/result/isError").asBoolean());
                assertTrue(url + " 应真正打开页面: " + frame, payload(frame).path("opened").asBoolean());
            }
            ActionRecordingHost blockedHost = new ActionRecordingHost(snapshotOf("A"));
            BrowserToolAdapter blockedAdapter = new BrowserToolAdapter(blockedHost);
            JsonNode blocked = call(1, "tools/call", arguments("open_page",
                    MAPPER.createObjectNode().put("url", "http://192.0.2.1/app")), blockedAdapter);
            assertTrue("非回环 IP 仍须拦截: " + blocked, blocked.at("/result/isError").asBoolean());
            assertTrue(payload(blocked).path("blocked").asBoolean());
            assertNull("非回环 IP 不得进入命令通道", blockedHost.lastCommand());
        } finally {
            restoreProperty(McpConfig.OUTBOUND_TEST_ALLOW_LOOPBACK_PROPERTY, previous);
        }
    }

    /** 入口 URL 合法不代表重定向落点合法：最终 URL 必须二次校验并收口会话。 */
    @Test
    public void finalUrlAfterNavigateIsRecheckedAndSessionIsCancelled() throws Exception {
        ActionRecordingHost host = new ActionRecordingHost(snapshotOf("A"));
        BrowserToolAdapter adapter = new BrowserToolAdapter(host);
        payload(call(1, "tools/call", arguments("open_page",
                MAPPER.createObjectNode().put("url", "file:///fixture.html")), adapter));

        host.nextCurrentUrl("http://169.254.169.254/latest/meta-data");
        JsonNode frame = call(2, "tools/call", arguments("perform_action",
                MAPPER.createObjectNode().put("action", "NAVIGATE")
                        .put("url", "file:///fixture.html")), adapter);

        assertTrue("逃逸落点必须让工具调用失败", frame.at("/result/isError").asBoolean());
        JsonNode result = payload(frame);
        assertTrue("逃逸落点必须标记 blocked", result.path("blocked").asBoolean());
        assertEquals("NAVIGATE", result.path("action").asText());
        assertTrue("回执要写明实际落点: " + result,
                result.path("finalUrl").asText().contains("169.254.169.254"));
        assertTrue("命中后必须按会话粒度收口，不能继续在逃逸页面上定位", host.cancelled());
    }

    /** file 根路径只按词法比对时，.. 与 %2e%2e 不能借前缀匹配逃出 fixture 根。 */
    @Test
    public void outboundPolicyRejectsEncodedFileTraversal() throws Exception {
        String previous = System.getProperty(McpConfig.OUTBOUND_FILE_ROOTS_PROPERTY);
        try {
            System.setProperty(McpConfig.OUTBOUND_FILE_ROOTS_PROPERTY, "/fixtures");
            ActionRecordingHost host = new ActionRecordingHost(snapshotOf("A"));
            BrowserToolAdapter adapter = new BrowserToolAdapter(host);
            for (String url : List.of("file:///fixtures/../secret.txt",
                    "file:///fixtures/%2e%2e/secret.txt",
                    "file:///fixtures/%2E%2E/secret.txt")) {
                JsonNode frame = call(1, "tools/call", arguments("open_page",
                        MAPPER.createObjectNode().put("url", url)), adapter);
                assertTrue(url + " 必须被框架拒绝", frame.at("/result/isError").asBoolean());
                assertTrue(url + " 必须标记 blocked", payload(frame).path("blocked").asBoolean());
            }
            assertNull("穿越路径不得进入命令通道", host.lastCommand());
        } finally {
            restoreProperty(McpConfig.OUTBOUND_FILE_ROOTS_PROPERTY, previous);
        }
    }

    /** 内部域名后缀来自服务端脱敏配置，不能因为模型给出域名就绕过。 */
    @Test
    public void outboundPolicyBlocksConfiguredInternalSuffixes() throws Exception {
        String previous = System.getProperty(McpConfig.INTERNAL_HOST_SUFFIXES_PROPERTY);
        try {
            System.setProperty(McpConfig.INTERNAL_HOST_SUFFIXES_PROPERTY, "internal.example.test");
            ActionRecordingHost host = new ActionRecordingHost(snapshotOf("A"));
            JsonNode frame = call(1, "tools/call", arguments("open_page",
                    MAPPER.createObjectNode().put("url", "https://app.internal.example.test/app")),
                    new BrowserToolAdapter(host));
            assertTrue(frame.at("/result/isError").asBoolean());
            assertTrue(payload(frame).path("blocked").asBoolean());
            assertNull("内部域名不得进入命令通道", host.lastCommand());
        } finally {
            restoreProperty(McpConfig.INTERNAL_HOST_SUFFIXES_PROPERTY, previous);
        }
    }

    /** NAVIGATE 与 run_plan 必须复用 open_page 的同一条 URL 策略，不能只管其中一个入口。 */
    @Test
    public void outboundPolicyCoversNavigateAndRunPlanTargets() throws Exception {
        ActionRecordingHost host = new ActionRecordingHost(snapshotOf("A"));
        BrowserToolAdapter adapter = new BrowserToolAdapter(host);
        payload(call(1, "tools/call", arguments("open_page",
                MAPPER.createObjectNode().put("url", "file:///fixture.html")), adapter));

        JsonNode navigate = call(2, "tools/call", arguments("perform_action",
                MAPPER.createObjectNode().put("action", "NAVIGATE")
                        .put("url", "http://169.254.169.254/latest/meta-data")), adapter);
        assertTrue(navigate.at("/result/isError").asBoolean());
        assertTrue(payload(navigate).path("blocked").asBoolean());
        assertNull("链路本地地址不得进入命令通道", host.lastCommand());

        String planJson = """
                {"schemaVersion":1,"planId":"url-policy-plan",
                 "scope":{"url":{"allow":["https://example.test"]}},
                 "steps":[{"action":"NAVIGATE","params":{"url":"https://example.test/app"},"scope":{}}]}
                """;
        JsonNode plan = call(3, "tools/call", arguments("run_plan",
                MAPPER.createObjectNode().put("planJson", planJson)
                        .put("targetUrl", "https://user@example.test/app")), adapter);
        assertTrue(plan.at("/result/isError").asBoolean());
        assertTrue("run_plan 的 targetUrl 必须走同一护栏", payload(plan).path("blocked").asBoolean());
    }

    /** 计划里的后续 NAVIGATE 也必须在派发前逐条过护栏，不能靠事后落点复核。 */
    @Test
    public void runPlanValidatesEveryNavigateStepBeforeDispatch() throws Exception {
        String planJson = """
                {"schemaVersion":1,"planId":"nested-navigate-plan",
                 "scope":{"url":{"allow":["https://example.test","http://169.254.169.254"]}},
                 "steps":[
                  {"action":"NAVIGATE","params":{"url":"https://example.test/start"},"scope":{}},
                  {"action":"NAVIGATE","params":{"url":"http://169.254.169.254/latest/meta-data"},"scope":{}}
                 ]}
                """;
        StepVerificationResult result = new StepVerificationResult(List.of(
                SnapshotVerificationResult.pass(0), SnapshotVerificationResult.pass(0)));
        JsonNode frame = call(1, "tools/call", arguments("run_plan", MAPPER.createObjectNode()
                .put("planJson", planJson)), new BrowserToolAdapter(new FixedHost(result)));

        assertTrue(frame.at("/result/isError").asBoolean());
        JsonNode refusal = payload(frame);
        assertTrue("第二步的内网地址必须在整份计划执行前被拒", refusal.path("blocked").asBoolean());
        assertEquals("拒绝回执必须指出是哪一步越权", 1, refusal.path("step").asInt());
    }

    /** run_plan 的最终落点来自批量执行通道，不能用交互会话的 channel 顶替。 */
    @Test
    public void runPlanFinalUrlIsTakenFromThePlanExecutionResult() throws Exception {
        String planJson = """
                {"schemaVersion":1,"planId":"final-url-plan",
                 "scope":{"url":{"allow":["https://example.test"]}},
                 "steps":[
                  {"action":"NAVIGATE","params":{"url":"https://example.test/start"},"scope":{}}
                 ]}
                """;
        FixedHost host = new FixedHost(new StepVerificationResult(List.of(),
                "http://169.254.169.254/latest/meta-data"));

        JsonNode frame = call(1, "tools/call", arguments("run_plan", MAPPER.createObjectNode()
                .put("planJson", planJson)), new BrowserToolAdapter(host));

        assertTrue(frame.at("/result/isError").asBoolean());
        JsonNode refusal = payload(frame);
        assertTrue(refusal.path("blocked").asBoolean());
        assertTrue("拒绝回执必须给出批量执行通道看到的落点: " + refusal,
                refusal.path("finalUrl").asText().contains("169.254.169.254"));
        assertTrue("落点拒绝只收口 plan 会话", host.planCancelled());
        assertFalse("落点拒绝不得关闭交互会话", host.cancelled());
    }

    /** 宿主未报告 finalUrl 时，护栏仍要按声明目标复核，不得整段跳过。 */
    @Test
    public void runPlanWithoutHostFinalUrlStillChecksDeclaredTarget() throws Exception {
        String planJson = """
                {"schemaVersion":1,"planId":"no-final-url-plan",
                 "scope":{"url":{"allow":["https://example.test/start"]}},
                 "steps":[{"action":"NAVIGATE","params":{"url":"https://example.test/start"},"scope":{}}]}
                """;
        //  finalUrl 为空：护栏必须退回声明的 targetUrl，并在回执里如实写出实际复核的落点。
        FixedHost host = new FixedHost(new StepVerificationResult(List.of()));
        JsonNode frame = call(1, "tools/call", arguments("run_plan", MAPPER.createObjectNode()
                .put("planJson", planJson).put("targetUrl", "https://example.test/start")),
                new BrowserToolAdapter(host));
        JsonNode result = payload(frame);
        assertFalse("宿主未给 finalUrl 时不得把结果判成出站拒绝", result.path("blocked").asBoolean());
        assertEquals("https://example.test/start", result.path("finalUrl").asText());
    }

    /** ASSERT_TEXT 失败必须把实际文本结构化回传，模型才知道该改期望还是改页面。 */
    @Test
    public void assertTextFailureReturnsExpectedAndActual() throws Exception {
        ActionRecordingHost host = new ActionRecordingHost(snapshotOf("A"));
        host.nextResult(CommandResult.fail("ASSERT_TEXT mismatch: expected=[B] actual=[A]",
                Map.of("expected", "B", "actual", "A")));
        BrowserToolAdapter adapter = new BrowserToolAdapter(host);
        payload(call(1, "tools/call", arguments("open_page",
                MAPPER.createObjectNode().put("url", "file:///fixture.html")), adapter));

        JsonNode frame = call(2, "tools/call", arguments("perform_action",
                MAPPER.createObjectNode().put("action", "ASSERT_TEXT")
                        .put("target", "role=button;name=A").put("value", "B")), adapter);
        assertTrue(frame.at("/result/isError").asBoolean());
        JsonNode result = payload(frame);
        assertEquals("B", result.path("expected").asText());
        assertEquals("A", result.path("actual").asText());
        assertTrue(result.path("message").asText().contains("actual=[A]"));
    }

    /** 宿主的 details 不得覆盖结构化保留字段，且文本必须经过审计同款脱敏。 */
    @Test
    public void actionDetailsCannotOverwriteReservedFieldsAndAreRedacted() throws Exception {
        ActionRecordingHost host = new ActionRecordingHost(snapshotOf("A"));
        host.nextResult(new CommandResult(true, snapshotOf("A"), "ok", null, java.util.Map.of(
                "success", "hacked",
                "action", "DANGEROUS",
                "url", "http://evil",
                "extra", "token=abc123")));
        BrowserToolAdapter adapter = new BrowserToolAdapter(host);
        payload(call(1, "tools/call", arguments("open_page",
                MAPPER.createObjectNode().put("url", "file:///fixture.html")), adapter));

        JsonNode frame = call(2, "tools/call", arguments("perform_action",
                MAPPER.createObjectNode().put("action", "CLICK")
                        .put("target", "role=button;name=A")), adapter);
        JsonNode result = payload(frame);
        assertTrue("success 必须仍是布尔值", result.path("success").isBoolean());
        assertEquals("CLICK", result.path("action").asText());
        assertFalse("details 不得注入 url 字段", result.has("url"));
        assertEquals("extra 明细保留键名", "token=<redacted>", result.path("extra").asText());
    }

    @Test
    public void assertTextResolvesNlsKeyToCurrentLanguage() throws Exception {
        java.nio.file.Path dir = java.nio.file.Files.createTempDirectory("page-nls-assert");
        dir.toFile().deleteOnExit();
        java.nio.file.Path bundle = dir.resolve("NLS_assert.json");
        java.nio.file.Files.writeString(bundle,
                "{\"en-US\": {\"confirm_key\": \"Submit\"}}", java.nio.charset.StandardCharsets.UTF_8);
        bundle.toFile().deleteOnExit();
        System.setProperty(PageNls.DIR_PROPERTY, dir.toString());
        PageNls.configure(null, "en-US");
        try {
            ActionRecordingHost host = new ActionRecordingHost(snapshotOf("Submit"));
            BrowserToolAdapter adapter = new BrowserToolAdapter(host);
            payload(call(1, "tools/call", arguments("open_page",
                    MAPPER.createObjectNode().put("url", "file:///fixture.html")), adapter));
            payload(call(2, "tools/call", arguments("perform_action",
                    MAPPER.createObjectNode().put("action", "ASSERT_TEXT")
                            .put("target", "role=button;name=Submit").put("value", "confirm_key")), adapter));
            assertEquals("Submit", host.lastCommand().params().get("text"));
        } finally {
            PageNls.reset();
            System.clearProperty(PageNls.DIR_PROPERTY);
        }
    }

    /** 动作响应一轮给出稳定后的快照与前后态差异，无需模型再发一次全量 snapshot。 */
    @Test
    public void actionResultCarriesSettledSnapshotAndDelta() throws Exception {
        Snapshot after = new Snapshot("file:///fixture.html", List.of(
                new Snapshot.ElementState("role=button;name=B", "button", "B", true, true, "B2"),
                new Snapshot.ElementState("role=button;name=C", "button", "C", true, true, "C")));
        ActionRecordingHost host = new ActionRecordingHost(snapshotOf("A", "B"));
        host.nextSnapshot(after);
        BrowserToolAdapter adapter = new BrowserToolAdapter(host);
        payload(call(1, "tools/call", arguments("open_page",
                MAPPER.createObjectNode().put("url", "file:///fixture.html")), adapter));

        JsonNode result = payload(call(2, "tools/call", arguments("perform_action",
                MAPPER.createObjectNode().put("action", "CLICK")
                        .put("target", "role=button;name=A")), adapter));
        assertEquals("CLICK 默认给 500ms 稳定窗口", 500L, host.lastSettledMs());
        assertTrue(result.has("snapshot"));
        assertEquals(after.snapshotDigest(), result.at("/snapshot/digest").asText());
        JsonNode delta = result.path("delta");
        assertEquals(1, delta.path("appearedCount").asInt());
        assertEquals("role=button;name=C", delta.at("/appeared/0").asText());
        assertEquals(1, delta.path("disappearedCount").asInt());
        assertEquals("role=button;name=A", delta.at("/disappeared/0").asText());
        assertEquals(1, delta.path("changedCount").asInt());
        assertEquals("role=button;name=B", delta.at("/changed/0/ref").asText());
        assertTrue(delta.at("/changed/0/fields").toString().contains("text"));

        payload(call(3, "tools/call", arguments("perform_action",
                MAPPER.createObjectNode().put("action", "CLICK")
                        .put("target", "role=button;name=B").put("settleMs", 0)
                        .put("includeSnapshot", false)), adapter));
        assertEquals(0L, host.lastSettledMs());
    }

    /** 后态快照拿不到时动作仍成功：附加诊断不能反过来把成功改成失败。 */
    @Test
    public void actionResultSurvivesMissingAfterSnapshot() throws Exception {
        ActionRecordingHost host = new ActionRecordingHost(snapshotOf("A"));
        BrowserToolAdapter adapter = new BrowserToolAdapter(host);
        payload(call(1, "tools/call", arguments("open_page",
                MAPPER.createObjectNode().put("url", "file:///fixture.html")), adapter));
        host.clearSnapshot();

        JsonNode result = payload(call(2, "tools/call", arguments("perform_action",
                MAPPER.createObjectNode().put("action", "CLICK")
                        .put("target", "role=button;name=A")), adapter));

        assertTrue(result.path("success").asBoolean());
        assertFalse(result.has("snapshot"));
        assertTrue(result.has("settleMs"));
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
        SnapshotHost host = new SnapshotHost(snapshot, observed, List.of("Pending", "Reference: REF-42"));
        BrowserToolAdapter adapter = new BrowserToolAdapter(host);

        payload(call(1, "tools/call", arguments("open_page",
                MAPPER.createObjectNode().put("url", "file:///fixture.html")), adapter));
        JsonNode payload = payload(call(2, "tools/call", arguments("snapshot",
                MAPPER.createObjectNode()), adapter));

        assertEquals(snapshot.elements().size(), host.lastObservedLimit());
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
    public void snapshotIncludesOcclusionObservationByDefault() throws Exception {
        SnapshotHost host = new SnapshotHost(snapshotOf("A"),
                List.of(new ObservedElement("button", "A", "A", true, true,
                        List.of(LocatorSpec.role("button", "A", 0)), Map.of(), null, false)),
                List.of());
        BrowserToolAdapter adapter = new BrowserToolAdapter(host);
        payload(call(1, "tools/call", arguments("open_page",
                MAPPER.createObjectNode().put("url", "file:///fixture.html")), adapter));

        JsonNode payload = payload(call(2, "tools/call", arguments("snapshot",
                MAPPER.createObjectNode()), adapter));

        assertEquals(1, host.lastObservedLimit());
        assertTrue(payload.at("/elements/0").has("occluded"));
        assertFalse(payload.at("/elements/0").path("occluded").asBoolean());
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
        String snapshotId = first.path("snapshotId").asText();
        assertEquals("首页必须给出可回传的分页版本令牌", 16, snapshotId.length());
        assertTrue("首页仍带文本摘要", first.has("textSummary"));

        JsonNode second = snapshotPayload(adapter, MAPPER.createObjectNode()
                .put("offset", 1).put("maxElements", 1).put("snapshotId", snapshotId));
        assertEquals("B", second.at("/elements/0/name").asText());
        assertTrue(second.path("truncatedForMcp").asBoolean());
        assertEquals("翻页必须还是同一份页面", snapshotId, second.path("snapshotId").asText());
        assertFalse("后续页不再重发文本摘要", second.has("textSummary"));
        assertFalse("后续页不再重发重复组", second.has("duplicateGroups"));
        List<String> omitted = new ArrayList<>();
        second.path("omitted").forEach(node -> omitted.add(node.asText()));
        assertTrue("省略了哪些固定字段必须显式声明",
                omitted.containsAll(List.of("textSummary", "duplicateGroups")));

        JsonNode last = snapshotPayload(adapter, MAPPER.createObjectNode()
                .put("offset", "2").put("maxElements", "5").put("snapshotId", snapshotId));
        assertEquals(2, last.path("offset").asInt());
        assertEquals(1, last.path("returned").asInt());
        assertEquals("C", last.at("/elements/0/name").asText());
        assertFalse("窗口已到末尾不得再报截断", last.path("truncatedForMcp").asBoolean());

        // offset > total：不是错误，就是空窗口，客户端据此停止翻页
        JsonNode beyond = snapshotPayload(adapter, MAPPER.createObjectNode()
                .put("offset", 10).put("maxElements", 5).put("snapshotId", snapshotId));
        assertEquals(3, beyond.path("total").asInt());
        assertEquals(0, beyond.path("returned").asInt());
        assertEquals(0, beyond.path("elements").size());
        assertFalse(beyond.path("truncatedForMcp").asBoolean());
    }

    @Test
    public void laterPagesDropTheFixedSummaryFields() throws Exception {
        List<String> lines = new ArrayList<>();
        for (int i = 0; i < 60; i++) {
            lines.add("line-" + i + "-" + "x".repeat(40));
        }
        Snapshot snapshot = snapshotOf("A", "B", "C", "D", "E");
        BrowserToolAdapter adapter = new BrowserToolAdapter(new SnapshotHost(snapshot, List.of(), lines));
        payload(call(1, "tools/call", arguments("open_page",
                MAPPER.createObjectNode().put("url", "file:///fixture.html")), adapter));

        JsonNode first = snapshotPayload(adapter, MAPPER.createObjectNode().put("maxElements", 1));
        String snapshotId = first.path("snapshotId").asText();
        JsonNode second = snapshotPayload(adapter, MAPPER.createObjectNode()
                .put("offset", 1).put("maxElements", 1).put("snapshotId", snapshotId));

        int firstBytes = first.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
        int laterBytes = second.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
        assertTrue("后续页省掉固定摘要，单页字节应至少降 40%（首页 " + firstBytes
                + "，后续页 " + laterBytes + "）", laterBytes * 10 <= firstBytes * 6);
    }

    @Test
    public void largeSnapshotPagesAcrossTheDefaultWindow() throws Exception {
        String[] names = new String[250];
        for (int i = 0; i < names.length; i++) {
            names[i] = "E" + i;
        }
        BrowserToolAdapter adapter = new BrowserToolAdapter(new SnapshotHost(snapshotOf(names)));
        payload(call(1, "tools/call", arguments("open_page",
                MAPPER.createObjectNode().put("url", "file:///fixture.html")), adapter));

        JsonNode first = snapshotPayload(adapter, MAPPER.createObjectNode());
        assertEquals(250, first.path("total").asInt());
        assertEquals(200, first.path("returned").asInt());
        assertTrue(first.path("truncatedForMcp").asBoolean());

        JsonNode second = snapshotPayload(adapter, MAPPER.createObjectNode()
                .put("offset", 200).put("snapshotId", first.path("snapshotId").asText()));
        assertEquals(50, second.path("returned").asInt());
        assertEquals("E249", second.at("/elements/49/name").asText());
        assertFalse("最后一页不得再报截断", second.path("truncatedForMcp").asBoolean());
    }

    @Test
    public void offsetWithoutSnapshotIdIsRejected() throws Exception {
        BrowserToolAdapter adapter = new BrowserToolAdapter(new SnapshotHost(snapshotOf("A", "B")));
        payload(call(1, "tools/call", arguments("open_page",
                MAPPER.createObjectNode().put("url", "file:///fixture.html")), adapter));

        JsonNode frame = call(2, "tools/call", arguments("snapshot",
                MAPPER.createObjectNode().put("offset", 1)), adapter);
        assertEquals(McpProtocol.INVALID_PARAMS, frame.at("/error/code").asInt());
        assertTrue("必须告诉客户端回首页拿令牌",
                frame.at("/error/message").asText().contains("snapshotId"));
    }

    @Test
    public void staleSnapshotIdIsRejectedAfterElementsAreDeleted() throws Exception {
        MutableSnapshotHost host = new MutableSnapshotHost(snapshotOf("A", "B", "C", "D"));
        BrowserToolAdapter adapter = new BrowserToolAdapter(host);
        payload(call(1, "tools/call", arguments("open_page",
                MAPPER.createObjectNode().put("url", "file:///fixture.html")), adapter));
        String staleId = snapshotPayload(adapter,
                MAPPER.createObjectNode().put("maxElements", 2)).path("snapshotId").asText();

        // 列表头部少了一行：后续页若仍按旧 offset 取，会静默漏掉一个元素
        host.replace(snapshotOf("B", "C", "D"));
        String freshId = snapshotPayload(adapter,
                MAPPER.createObjectNode().put("maxElements", 2)).path("snapshotId").asText();
        assertNotEquals("元素删除必须改变版本", staleId, freshId);

        JsonNode frame = call(2, "tools/call", arguments("snapshot", MAPPER.createObjectNode()
                .put("offset", 2).put("maxElements", 2).put("snapshotId", staleId)), adapter);
        assertEquals(McpProtocol.INVALID_PARAMS, frame.at("/error/code").asInt());
        assertTrue("版本不符要明确要求重翻",
                frame.at("/error/message").asText().contains("snapshot changed; restart paging"));
    }

    @Test
    public void staleSnapshotIdIsRejectedAfterElementsAreInserted() throws Exception {
        MutableSnapshotHost host = new MutableSnapshotHost(snapshotOf("B", "C", "D"));
        BrowserToolAdapter adapter = new BrowserToolAdapter(host);
        payload(call(1, "tools/call", arguments("open_page",
                MAPPER.createObjectNode().put("url", "file:///fixture.html")), adapter));
        String staleId = snapshotPayload(adapter,
                MAPPER.createObjectNode().put("maxElements", 2)).path("snapshotId").asText();

        // 头部插入一行：原来第 1 页末尾的元素会前移，旧 offset 会重复取到它
        host.replace(snapshotOf("A", "B", "C", "D"));
        String freshId = snapshotPayload(adapter,
                MAPPER.createObjectNode().put("maxElements", 2)).path("snapshotId").asText();
        assertNotEquals("元素插入必须改变版本", staleId, freshId);

        JsonNode frame = call(2, "tools/call", arguments("snapshot", MAPPER.createObjectNode()
                .put("offset", 2).put("maxElements", 2).put("snapshotId", staleId)), adapter);
        assertEquals(McpProtocol.INVALID_PARAMS, frame.at("/error/code").asInt());
        assertTrue(frame.at("/error/message").asText().contains("snapshot changed; restart paging"));
    }

    @Test
    public void pagingKeepsServingTheCapturedVersionWhenThePageChangesUnderneath() throws Exception {
        MutableSnapshotHost host = new MutableSnapshotHost(snapshotOf("A", "B", "C"));
        BrowserToolAdapter adapter = new BrowserToolAdapter(host);
        payload(call(1, "tools/call", arguments("open_page",
                MAPPER.createObjectNode().put("url", "file:///fixture.html")), adapter));
        JsonNode first = snapshotPayload(adapter, MAPPER.createObjectNode().put("maxElements", 1));

        host.replace(snapshotOf("X", "A", "B", "C"));
        JsonNode second = snapshotPayload(adapter, MAPPER.createObjectNode()
                .put("offset", 1).put("maxElements", 2)
                .put("snapshotId", first.path("snapshotId").asText()));

        // 同一版本内翻页：仍是首页看到的那份元素表，不会把新插入的 X 混进来
        assertEquals("B", second.at("/elements/0/name").asText());
        assertEquals("C", second.at("/elements/1/name").asText());
        assertEquals(3, second.path("total").asInt());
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

    @Test
    public void integerOverflowOffsetIsRejectedInsteadOfWrappingToZero() throws Exception {
        BrowserToolAdapter adapter = new BrowserToolAdapter(new SnapshotHost(snapshotOf("A")));
        payload(call(1, "tools/call", arguments("open_page",
                MAPPER.createObjectNode().put("url", "file:///fixture.html")), adapter));

        //  4294967296 = 2^32：Jackson 的 asInt() 会截成 0，绕过 offset 上界与快照版本校验。
        JsonNode wrappedToZero = call(2, "tools/call", arguments("snapshot",
                MAPPER.createObjectNode().put("offset", 4_294_967_296L)), adapter);
        assertEquals("超出 int 范围的 offset 必须按非法参数拒绝，不能静默回绕成 0",
                McpProtocol.INVALID_PARAMS, wrappedToZero.at("/error/code").asInt());
        assertTrue(wrappedToZero.at("/error/message").asText().contains("offset"));

        JsonNode wrappedToNegative = call(3, "tools/call", arguments("snapshot",
                MAPPER.createObjectNode().put("offset", 2_147_483_648L)), adapter);
        assertEquals("超出 int 范围的 offset 必须按非法参数拒绝，不能回绕成负数",
                McpProtocol.INVALID_PARAMS, wrappedToNegative.at("/error/code").asInt());
        assertTrue(wrappedToNegative.at("/error/message").asText().contains("must be an integer"));
    }

    /**
     * 载荷字节预算：5k 元素翻完的总字节 ≤ 500 KB。
     *
     * <p>评审基线是 799,891 B（160 B/元素）。瘦身的收益来自两处：常量默认值（visible /
     * enabled / depth / frame / context）提到页级 {@code defaults} 声明一次、{@code text}
     * 与 {@code name} 相同时不重复传输。</p>
     *
     * <p>fixture 刻意不理想化：混了嵌套容器（非空 context）、text 与 name 不同、
     * 不可见元素——否则这条用例会因为「全是默认值」而虚假通过。</p>
     */
    @Test
    public void fiveThousandElementsStayUnderThePayloadByteBudget() throws Exception {
        int roots = 4285; // 4285 根 + 715 个嵌套子元素 = 5000 个元素
        List<Snapshot.ElementState> tree = new ArrayList<>();
        for (int i = 0; i < roots; i++) {
            String name = "Element " + i;
            boolean visible = i % 10 != 0;
            boolean enabled = i % 20 != 0;
            // 三分之一的元素带可见文本（与 name 不同），六分之一嵌在容器里（context 非空）
            String text = i % 3 == 0 ? name + " label" : name;
            int depth = i % 6 == 0 ? 2 : 1;
            List<Snapshot.ElementState> children = List.of();
            if (i % 6 == 0) {
                children = List.of(new Snapshot.ElementState("role=button;name=Inner " + i,
                        "button", "Inner " + i, true, true, "Inner " + i, 3, "main",
                        List.of(), false, null));
            }
            tree.add(new Snapshot.ElementState("role=button;name=" + name, "button", name,
                    visible, enabled, text, depth, "main", children, false, null));
        }
        Snapshot snapshot = new Snapshot("file:///fixture.html", tree);
        BrowserToolAdapter adapter = new BrowserToolAdapter(new SnapshotHost(snapshot));
        payload(call(1, "tools/call", arguments("open_page",
                MAPPER.createObjectNode().put("url", "file:///fixture.html")), adapter));

        int bytes = 0;
        int offset = 0;
        String snapshotId = null;
        int pages = 0;
        while (true) {
            var args = MAPPER.createObjectNode().put("offset", offset);
            if (snapshotId != null) {
                args.put("snapshotId", snapshotId);
            }
            JsonNode page = snapshotPayload(adapter, args);
            bytes += page.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
            snapshotId = page.path("snapshotId").asText();
            int returned = page.path("returned").asInt();
            offset += returned;
            pages++;
            if (!page.path("truncatedForMcp").asBoolean()) {
                break;
            }
        }

        assertEquals(5000, offset);
        assertEquals(25, pages);
        assertTrue("5k 元素总字节必须 ≤ 500 KB（实测 " + bytes + " B）",
                bytes <= 500 * 1024);
    }

    /** 页级默认值：与默认值相同的字段在元素里省略，客户端按"缺省即默认"还原。 */
    @Test
    public void elementFieldsEqualToThePageDefaultsAreOmitted() throws Exception {
        Snapshot snapshot = new Snapshot("file:///fixture.html", List.of(
                new Snapshot.ElementState("role=button;name=A", "button", "A", true, true, "A",
                        1, "main", List.of(), false, null),
                // 文本与名字不同：text 必须保留
                new Snapshot.ElementState("role=button;name=B", "button", "B", true, true, "B label",
                        1, "main", List.of(), false, null),
                // 不可见 / 不可用 / 更深：这些字段与默认值不同，必须保留
                new Snapshot.ElementState("role=button;name=C", "button", "C", false, false, "C",
                        3, "frame-2", List.of(), false, null)));
        BrowserToolAdapter adapter = new BrowserToolAdapter(new SnapshotHost(snapshot));
        payload(call(1, "tools/call", arguments("open_page",
                MAPPER.createObjectNode().put("url", "file:///fixture.html")), adapter));
        JsonNode payload = payload(call(2, "tools/call", arguments("snapshot",
                MAPPER.createObjectNode()), adapter));

        JsonNode defaults = payload.path("defaults");
        assertTrue("必须声明页级默认值", defaults.isObject());
        assertTrue(defaults.path("visible").asBoolean());
        assertTrue(defaults.path("enabled").asBoolean());
        assertEquals(1, defaults.path("depth").asInt());
        assertEquals("main", defaults.path("frame").asText());
        assertEquals("", defaults.path("context").asText());
        assertEquals("name", payload.path("textFallback").asText());

        JsonNode first = payload.at("/elements/0");
        assertFalse("与默认值相同的字段必须省略", first.has("visible"));
        assertFalse(first.has("enabled"));
        assertFalse(first.has("depth"));
        assertFalse(first.has("frame"));
        assertFalse(first.has("context"));
        assertFalse("text 与 name 相同就不重复传输", first.has("text"));
        assertEquals("A", first.path("name").asText());

        JsonNode second = payload.at("/elements/1");
        assertEquals("text 与 name 不同时必须保留", "B label", second.path("text").asText());

        JsonNode third = payload.at("/elements/2");
        assertFalse("不可见必须显式声明", third.path("visible").asBoolean());
        assertTrue(third.has("visible"));
        assertTrue(third.has("enabled"));
        assertEquals(3, third.path("depth").asInt());
        assertEquals("frame-2", third.path("frame").asText());
    }

    /**
     * 容器上下文不能被默认值整段吞掉：弹层里的同名元素必须仍带 context。
     *
     * <p>若把 context 取众数，弹层元素多的页面上"在弹层里"这个信息会整段消失，
     * 客户端再也分不出页面按钮与遮罩按钮——这正是快照分页要解决的问题。</p>
     */
    @Test
    public void containerContextSurvivesTheDefaultOmission() throws Exception {
        Snapshot.ElementState overlay = new Snapshot.ElementState(
                "role=button;name=Continue;nth=1", "button", "Continue",
                true, true, "Continue", 2, "main", List.of(), false, null);
        Snapshot snapshot = new Snapshot("file:///fixture.html", List.of(
                new Snapshot.ElementState("role=button;name=Continue", "button", "Continue",
                        true, true, "Continue"),
                new Snapshot.ElementState("role=dialog;name=Confirm", "dialog", "Confirm",
                        true, true, "", 1, "main", List.of(overlay), false, null)));
        BrowserToolAdapter adapter = new BrowserToolAdapter(new SnapshotHost(snapshot));
        payload(call(1, "tools/call", arguments("open_page",
                MAPPER.createObjectNode().put("url", "file:///fixture.html")), adapter));
        JsonNode payload = payload(call(2, "tools/call", arguments("snapshot",
                MAPPER.createObjectNode()), adapter));

        JsonNode pageButton = payload.at("/elements/0");
        JsonNode overlayButton = payload.at("/elements/2");
        assertEquals("页面按钮的容器上下文为空", "", pageButton.path("context").asText());
        assertTrue("页面按钮的 context 与默认值相同，可省略", !pageButton.has("context"));
        assertEquals("弹层里的按钮必须仍带 dialog 上下文",
                "dialog \"Confirm\"", overlayButton.path("context").asText());
    }

    /**
 * 超大页面必须被硬上限截住，并明确声明"没给全"。
 *
 * <p>评审实测 100k 元素会构建 10 万个 JSON 节点。判据：不超时、不 OOM，
 * 返回 {@code complete=false} 与可执行的分次抓取建议。</p>
 */
    @Test
    public void hugeSnapshotIsCappedAndSaysHowToFetchTheRest() throws Exception {
        int total = 100_000;
        List<Snapshot.ElementState> elements = new ArrayList<>(total);
        for (int i = 0; i < total; i++) {
            String name = "Element " + i;
            elements.add(new Snapshot.ElementState("role=button;name=" + name, "button", name,
                    true, true, name, 1, "main", List.of(), false, null));
        }
        Snapshot snapshot = new Snapshot("file:///fixture.html", elements);
        BrowserToolAdapter adapter = new BrowserToolAdapter(new SnapshotHost(snapshot));
        payload(call(1, "tools/call", arguments("open_page",
                MAPPER.createObjectNode().put("url", "file:///fixture.html")), adapter));

        long started = System.currentTimeMillis();
        JsonNode payload = snapshotPayload(adapter, MAPPER.createObjectNode());
        long elapsed = System.currentTimeMillis() - started;

        assertTrue("10 万元素的快照必须在 30 秒内返回（实测 " + elapsed + " ms）", elapsed < 30_000);
        assertTrue("超限快照必须显式给出 complete 字段", payload.has("complete"));
        assertFalse("超限快照必须声明不完整", payload.path("complete").asBoolean());
        assertEquals(McpBoundaries.MAX_SNAPSHOT_TOTAL_ELEMENTS, payload.path("total").asInt());
        assertEquals(total, payload.path("totalElements").asInt());
        assertTrue(payload.path("cappedByLimit").asBoolean());
        assertEquals(McpBoundaries.MAX_SNAPSHOT_TOTAL_ELEMENTS,
                payload.path("elementLimit").asInt());
        assertTrue("必须给出可执行的下一步建议",
                payload.path("suggestion").asText().contains("narrow the scope"));
        assertEquals("重复度口径必须写明只统计保留段", "retained",
                payload.path("duplicatedScope").asText());

        //  触到硬上限后，“翻到保留段的末尾”不等于“读完了”：
        //  还有 totalElements - elementLimit 个元素从未出现，必须继续报截断。
        JsonNode tail = snapshotPayload(adapter, MAPPER.createObjectNode()
                .put("offset", McpBoundaries.MAX_SNAPSHOT_TOTAL_ELEMENTS - 200)
                .put("maxElements", 200)
                .put("snapshotId", payload.path("snapshotId").asText()));
        assertEquals(200, tail.path("returned").asInt());
        assertTrue("触到上限后即使翻到底也必须继续报截断",
                tail.path("truncatedForMcp").asBoolean());
    }

    /** 翻页命中缓存时不重采；响应必须显式说明这一点（重采 = 又跑了一次全量观测）。 */
    @Test
    public void pagingReportsWhetherThePageWasRecaptured() throws Exception {
        Snapshot snapshot = snapshotOf("A", "B", "C");
        BrowserToolAdapter adapter = new BrowserToolAdapter(new SnapshotHost(snapshot));
        payload(call(1, "tools/call", arguments("open_page",
                MAPPER.createObjectNode().put("url", "file:///fixture.html")), adapter));

        JsonNode first = snapshotPayload(adapter, MAPPER.createObjectNode().put("maxElements", 1));
        assertFalse("首页是首次采集，不是重采", first.path("recaptured").asBoolean());
        String snapshotId = first.path("snapshotId").asText();

        JsonNode second = snapshotPayload(adapter, MAPPER.createObjectNode()
                .put("offset", 1).put("maxElements", 1).put("snapshotId", snapshotId));
        assertFalse("命中缓存只是切窗口，不得报告重采", second.path("recaptured").asBoolean());
    }

    /**
 * 缓存 TTL 必须与 LLM 往返时间对齐：间隔 60 秒翻页不得触发重采。
 *
 * <p>这是评审点名的失败模式：过期一次不是"再读一遍内存"，而是再调一次全量 observation，
 * 25 页就等于 25 次全量观测，缓存形同虚设。</p>
     */
    @Test
    public void pagingAfterSixtySecondsStillServesTheCachedVersion() throws Exception {
        CountingSnapshotHost host = new CountingSnapshotHost(snapshotOf("A", "B", "C"));
        BrowserToolAdapter adapter = new BrowserToolAdapter(host);
        long[] now = {1_000_000L};
        adapter.useClock(() -> now[0], 300_000L);
        payload(call(1, "tools/call", arguments("open_page",
                MAPPER.createObjectNode().put("url", "file:///fixture.html")), adapter));

        JsonNode first = snapshotPayload(adapter, MAPPER.createObjectNode().put("maxElements", 1));
        String snapshotId = first.path("snapshotId").asText();
        int snapshotsAfterFirst = host.snapshotCalls();

        // 60 秒后翻页：仍在 5 分钟 TTL 内，必须命中缓存
        now[0] += 60_000L;
        JsonNode second = snapshotPayload(adapter, MAPPER.createObjectNode()
                .put("offset", 1).put("maxElements", 1).put("snapshotId", snapshotId));
        assertEquals("B", second.at("/elements/0/name").asText());
        assertEquals("60 秒后翻页不得再采一次快照", snapshotsAfterFirst, host.snapshotCalls());
        assertFalse("命中缓存不得报告重采", second.path("recaptured").asBoolean());
    }

    /** TTL 真过期后必须重采一次，并明确告诉客户端这一页来自新的全量观测。 */
    @Test
    public void pagingAfterTheCacheTtlExpiresRecapturesAndSaysSo() throws Exception {
        CountingSnapshotHost host = new CountingSnapshotHost(snapshotOf("A", "B", "C"));
        BrowserToolAdapter adapter = new BrowserToolAdapter(host);
        long[] now = {1_000_000L};
        adapter.useClock(() -> now[0], 300_000L);
        payload(call(1, "tools/call", arguments("open_page",
                MAPPER.createObjectNode().put("url", "file:///fixture.html")), adapter));

        JsonNode first = snapshotPayload(adapter, MAPPER.createObjectNode().put("maxElements", 1));
        String snapshotId = first.path("snapshotId").asText();
        int snapshotsAfterFirst = host.snapshotCalls();

        // 超过 5 分钟 TTL：必须重采一次，并明确报告重采
        now[0] += 300_001L;
        JsonNode second = snapshotPayload(adapter, MAPPER.createObjectNode()
                .put("offset", 1).put("maxElements", 1).put("snapshotId", snapshotId));
        assertEquals(snapshotsAfterFirst + 1, host.snapshotCalls());
        assertTrue("过期重采必须显式声明", second.path("recaptured").asBoolean());
    }

    /** TTL 过期只重采同一份快照，不能借重采机会改分页口径。 */
    @Test
    public void cacheExpiryDoesNotAllowChangingSnapshotOptions() throws Exception {
        CountingSnapshotHost host = new CountingSnapshotHost(snapshotOf("A", "B", "C"));
        BrowserToolAdapter adapter = new BrowserToolAdapter(host);
        long[] now = {1_000_000L};
        adapter.useClock(() -> now[0], 300_000L);
        payload(call(1, "tools/call", arguments("open_page",
                MAPPER.createObjectNode().put("url", "file:///fixture.html")), adapter));
        JsonNode first = snapshotPayload(adapter, MAPPER.createObjectNode().put("maxElements", 1));
        String snapshotId = first.path("snapshotId").asText();
        int snapshotsAfterFirst = host.snapshotCalls();
        now[0] += 300_001L;

        JsonNode refFormatSwitch = call(2, "tools/call", arguments("snapshot",
                MAPPER.createObjectNode().put("offset", 1).put("maxElements", 1)
                        .put("snapshotId", snapshotId).put("refFormat", "index")), adapter);
        assertTrue(refFormatSwitch.at("/result/isError").asBoolean());
        assertTrue(refFormatSwitch.at("/result/content/0/text").asText()
                .contains("refFormat cannot change"));

        JsonNode nlsSwitch = call(3, "tools/call", arguments("snapshot",
                MAPPER.createObjectNode().put("offset", 1).put("maxElements", 1)
                        .put("snapshotId", snapshotId).put("nlsKeys", true)), adapter);
        assertTrue(nlsSwitch.at("/result/isError").asBoolean());
        assertTrue(nlsSwitch.at("/result/content/0/text").asText()
                .contains("nlsKeys cannot change"));

        JsonNode occlusionSwitch = call(4, "tools/call", arguments("snapshot",
                MAPPER.createObjectNode().put("offset", 1).put("maxElements", 1)
                        .put("snapshotId", snapshotId).put("includeOcclusion", false)), adapter);
        assertTrue(occlusionSwitch.at("/result/isError").asBoolean());
        assertTrue(occlusionSwitch.at("/result/content/0/text").asText()
                .contains("includeOcclusion cannot change"));

        assertEquals("参数变更在重采前就被拒绝，不得多跑一次全量观测",
                snapshotsAfterFirst, host.snapshotCalls());
    }

    /** 默认 ref 形态不变，且分页口径恒在：客户端不必靠字段在不在判断是否被截断。 */
    @Test
    public void snapshotDefaultsToRoleNameRefsAndAlwaysReportsTotals() throws Exception {
        BrowserToolAdapter adapter = new BrowserToolAdapter(new SnapshotHost(snapshotOf("A", "B")));
        payload(call(1, "tools/call", arguments("open_page",
                MAPPER.createObjectNode().put("url", "file:///fixture.html")), adapter));

        JsonNode page = snapshotPayload(adapter, MAPPER.createObjectNode());
        assertEquals("role-name", page.path("refSchema").asText());
        assertEquals("role=button;name=A", page.at("/elements/0/ref").asText());
        //  未超限时两个口径也在，且相等；截断标志为 false 而不是缺席
        assertTrue("cappedByLimit 必须恒在", page.has("cappedByLimit"));
        assertFalse(page.path("cappedByLimit").asBoolean());
        assertTrue("totalElements 必须恒在", page.has("totalElements"));
        assertEquals(page.path("total").asInt(), page.path("totalElements").asInt());
        assertFalse("未超限不得出现 suggestion", page.has("suggestion"));
    }

    /** 默认值与上限拆开后：显式请求可越过默认 200，但越不过 500 的契约上限。 */
    @Test
    public void explicitWindowMayExceedTheDefaultButNotTheCeiling() throws Exception {
        BrowserToolAdapter adapter = new BrowserToolAdapter(new SnapshotHost(snapshotOf("A", "B")));
        payload(call(1, "tools/call", arguments("open_page",
                MAPPER.createObjectNode().put("url", "file:///fixture.html")), adapter));

        JsonNode page = snapshotPayload(adapter, MAPPER.createObjectNode()
                .put("maxElements", McpBoundaries.MAX_SNAPSHOT_PAGE_ELEMENTS));
        assertEquals(2, page.path("returned").asInt());

        JsonNode rejected = call(2, "tools/call", arguments("snapshot", MAPPER.createObjectNode()
                .put("maxElements", McpBoundaries.MAX_SNAPSHOT_PAGE_ELEMENTS + 1)), adapter);
        assertEquals(McpProtocol.INVALID_PARAMS, rejected.at("/error/code").asInt());
        assertTrue(rejected.at("/error/message").asText()
                .contains(String.valueOf(McpBoundaries.MAX_SNAPSHOT_PAGE_ELEMENTS)));
    }

    /** index-v1：ref 变短，但 perform_action 仍要落到同一个真定位符上（双读的正面用例）。 */
    @Test
    public void indexRefsAreShortAndResolveToTheSameLocator() throws Exception {
        RecordingHost host = new RecordingHost(snapshotOf("A", "B"));
        BrowserToolAdapter adapter = new BrowserToolAdapter(host);
        payload(call(1, "tools/call", arguments("open_page",
                MAPPER.createObjectNode().put("url", "file:///fixture.html")), adapter));

        JsonNode page = snapshotPayload(adapter, MAPPER.createObjectNode().put("refFormat", "index"));
        assertEquals("index-v1", page.path("refSchema").asText());
        assertEquals("e0", page.at("/elements/0/ref").asText());
        assertEquals("e1", page.at("/elements/1/ref").asText());

        JsonNode acted = payload(call(3, "tools/call", arguments("perform_action",
                MAPPER.createObjectNode().put("action", "CLICK").put("target", "e1")), adapter));
        assertEquals("role=button;name=B", acted.path("locator").asText());
        assertEquals("role=button;name=B", host.lastCommand().targetRef());
    }

    /**
     * 动作后回带的后态快照必须与客户端上一个快照同形，且这批 ref 立刻可用。
     *
     * <p>此前固定按 {@code role-name} 采：要 {@code index} 的客户端拿到的是它认不了的 ref，
     * 下一动作还会被要求"改用 refFormat=index"（它本来就是那么要的），并且回执里的
     * {@code snapshotId} 不在缓存里、翻页等于重采。</p>
     */
    @Test
    public void performActionSnapshotKeepsRequestedRefFormatAndStaysUsable() throws Exception {
        RecordingHost host = new RecordingHost(snapshotOf("A", "B"));
        BrowserToolAdapter adapter = new BrowserToolAdapter(host);
        payload(call(1, "tools/call", arguments("open_page",
                MAPPER.createObjectNode().put("url", "file:///fixture.html")), adapter));
        snapshotPayload(adapter, MAPPER.createObjectNode().put("refFormat", "index"));

        JsonNode acted = payload(call(2, "tools/call", arguments("perform_action",
                MAPPER.createObjectNode().put("action", "CLICK").put("target", "e0")), adapter));
        JsonNode post = acted.path("snapshot");
        assertEquals("index-v1", post.path("refSchema").asText());
        assertEquals("e0", post.at("/elements/0/ref").asText());
        assertFalse("后态快照必须带 snapshotId，否则翻不了页",
                post.path("snapshotId").asText().isBlank());

        //  后态快照里的 ref 直接拿来动作：失败就说明它没进缓存或形态没沿用
        JsonNode second = payload(call(3, "tools/call", arguments("perform_action",
                MAPPER.createObjectNode().put("action", "CLICK").put("target", "e1")), adapter));
        assertEquals("role=button;name=B", second.path("locator").asText());
        assertEquals("role=button;name=B", host.lastCommand().targetRef());
    }

    /** 未显式要过 index 时保持默认口径：后态快照仍是 role-name，不因这次改动改默认行为。 */
    @Test
    public void performActionSnapshotDefaultsToRoleName() throws Exception {
        RecordingHost host = new RecordingHost(snapshotOf("A"));
        BrowserToolAdapter adapter = new BrowserToolAdapter(host);
        payload(call(1, "tools/call", arguments("open_page",
                MAPPER.createObjectNode().put("url", "file:///fixture.html")), adapter));
        snapshotPayload(adapter, MAPPER.createObjectNode());

        JsonNode acted = payload(call(2, "tools/call", arguments("perform_action",
                MAPPER.createObjectNode().put("action", "CLICK").put("target", "role=button;name=A")), adapter));
        assertEquals("role-name", acted.at("/snapshot/refSchema").asText());
        assertEquals("role=button;name=A", acted.at("/snapshot/elements/0/ref").asText());
    }

    @Test
    public void snapshotAnnotatesOnlyUniquelyMappedNlsKeys() throws Exception {
        java.nio.file.Path dir = java.nio.file.Files.createTempDirectory("page-nls-snapshot");
        dir.toFile().deleteOnExit();
        java.nio.file.Path bundle = dir.resolve("NLS_fixture.json");
        java.nio.file.Files.writeString(bundle, """
                {"en-US": {"key_a": "A", "key_b": "B", "dup_one": "C", "dup_two": "C"}}
                """, java.nio.charset.StandardCharsets.UTF_8);
        bundle.toFile().deleteOnExit();
        System.setProperty(PageNls.DIR_PROPERTY, dir.toString());
        PageNls.configure(null, "en-US");
        try {
            BrowserToolAdapter adapter = new BrowserToolAdapter(
                    new MutableSnapshotHost(snapshotOf("A", "B", "C")));
            payload(call(1, "tools/call", arguments("open_page",
                    MAPPER.createObjectNode().put("url", "file:///fixture.html")), adapter));

            JsonNode page = snapshotPayload(adapter,
                    MAPPER.createObjectNode().put("nlsKeys", true));
            assertTrue(page.path("nlsKeys").asBoolean());
            assertEquals("key_a", page.at("/elements/0/nls").asText());
            assertEquals("key_b", page.at("/elements/1/nls").asText());
            //  C 被两个 key 争用：宁可不标，也不能让生成脚本断言到另一个功能的文案
            assertFalse(page.at("/elements/2").has("nls"));

            //  未请求时一律不标，载荷与旧行为逐字节一致
            BrowserToolAdapter plain = new BrowserToolAdapter(
                    new MutableSnapshotHost(snapshotOf("A")));
            payload(call(1, "tools/call", arguments("open_page",
                    MAPPER.createObjectNode().put("url", "file:///fixture.html")), plain));
            assertFalse(snapshotPayload(plain, MAPPER.createObjectNode())
                    .at("/elements/0").has("nls"));
        } finally {
            PageNls.reset();
            System.clearProperty(PageNls.DIR_PROPERTY);
        }
    }

    /** 翻页改 nlsKeys 会让两页的"有没有 key"口径不一致，必须要求重翻。 */
    @Test
    public void nlsKeysFlagCannotChangeWithinOneSnapshot() throws Exception {
        BrowserToolAdapter adapter = new BrowserToolAdapter(
                new MutableSnapshotHost(snapshotOf("A", "B", "C")));
        payload(call(1, "tools/call", arguments("open_page",
                MAPPER.createObjectNode().put("url", "file:///fixture.html")), adapter));
        String snapshotId = snapshotPayload(adapter,
                MAPPER.createObjectNode().put("maxElements", 2)).path("snapshotId").asText();

        JsonNode frame = call(2, "tools/call", arguments("snapshot", MAPPER.createObjectNode()
                .put("offset", 2).put("maxElements", 2).put("snapshotId", snapshotId)
                .put("nlsKeys", true)), adapter);
        assertTrue("快照不变量冲突不是参数格式错误，而是工具失败",
                frame.at("/result/isError").asBoolean());
        assertTrue(frame.at("/result/content/0/text").asText().contains("nlsKeys cannot change"));
    }

    /** 双读的负面用例：role-name 快照下收到 eN 必须报错，且错误说明怎么改，而不是猜一个元素。 */
    @Test
    public void indexRefOnRoleNameSnapshotIsRejectedWithAnActionableError() throws Exception {
        RecordingHost host = new RecordingHost(snapshotOf("A"));
        BrowserToolAdapter adapter = new BrowserToolAdapter(host);
        payload(call(1, "tools/call", arguments("open_page",
                MAPPER.createObjectNode().put("url", "file:///fixture.html")), adapter));
        snapshotPayload(adapter, MAPPER.createObjectNode());

        JsonNode frame = call(2, "tools/call", arguments("perform_action",
                MAPPER.createObjectNode().put("action", "CLICK").put("target", "e0")), adapter);
        assertEquals(McpProtocol.INVALID_PARAMS, frame.at("/error/code").asInt());
        String message = frame.at("/error/message").asText();
        assertTrue(message, message.contains("index ref"));
        assertTrue("错误必须给出开启方式: " + message, message.contains("refFormat=index"));
        assertNull("不得退化成猜测定位", host.lastCommand());
    }

    /** 索引越界与翻页改形态都必须失败：这两种情况继续执行都会落到错误元素上。 */
    @Test
    public void indexRefOutOfRangeAndFormatSwitchAreRejected() throws Exception {
        RecordingHost host = new RecordingHost(snapshotOf("A", "B"));
        BrowserToolAdapter adapter = new BrowserToolAdapter(host);
        payload(call(1, "tools/call", arguments("open_page",
                MAPPER.createObjectNode().put("url", "file:///fixture.html")), adapter));

        JsonNode page = snapshotPayload(adapter, MAPPER.createObjectNode()
                .put("refFormat", "index").put("maxElements", 1));
        String snapshotId = page.path("snapshotId").asText();

        JsonNode outOfRange = call(2, "tools/call", arguments("perform_action",
                MAPPER.createObjectNode().put("action", "CLICK").put("target", "e9")), adapter);
        assertEquals(McpProtocol.INVALID_PARAMS, outOfRange.at("/error/code").asInt());
        assertTrue(outOfRange.at("/error/message").asText().contains("out of range"));
        assertNull(host.lastCommand());

        JsonNode switched = call(3, "tools/call", arguments("snapshot", MAPPER.createObjectNode()
                .put("offset", 1).put("maxElements", 1).put("snapshotId", snapshotId)), adapter);
        assertTrue("快照不变量冲突不是参数格式错误，而是工具失败",
                switched.at("/result/isError").asBoolean());
        assertTrue(switched.at("/result/content/0/text").asText().contains("refFormat cannot change"));
    }

    /** 记录动作命令、导航校验、稳定窗口，并可替换后态快照；用于动作面闭环契约。 */
    @Test
    public void cancelClosesSessionThroughHostWithoutClosingPlaywright() throws Exception {
        Snapshot empty = new Snapshot("file:///fixture.html", List.of());
        CancelTrackingHost host = new CancelTrackingHost(empty);
        BrowserToolAdapter adapter = new BrowserToolAdapter(host);
        call(1, "tools/call", arguments("open_page",
                MAPPER.createObjectNode().put("url", "file:///fixture.html")), adapter);

        adapter.cancelCurrentSession();

        assertEquals("取消必须走宿主的会话级收口", 1, host.cancels.get());
        assertEquals("取消不得先 host.close()，那会顺带 release 并关掉整个 Playwright", 0, host.closes.get());
    }

    /** 区分“会话级取消”与“关页/关靶场”：取消一次调用不得把 Playwright 一起收掉。 */
    private static final class CancelTrackingHost implements BrowserToolHost {
        private final Snapshot snapshot;
        private final java.util.concurrent.atomic.AtomicInteger closes =
                new java.util.concurrent.atomic.AtomicInteger();
        private final java.util.concurrent.atomic.AtomicInteger cancels =
                new java.util.concurrent.atomic.AtomicInteger();

        CancelTrackingHost(Snapshot snapshot) {
            this.snapshot = snapshot;
        }

        @Override
        public BrowserCommandChannel open(String url) {
            return new SnapshotChannel(snapshot, List.of());
        }

        @Override
        public void close(BrowserCommandChannel channel) {
            closes.incrementAndGet();
        }

        @Override
        public void cancelCurrentSession() {
            cancels.incrementAndGet();
        }

        @Override
        public PageObservationProvider observationProvider() {
            return url -> new PageObservation(url, url, List.of(), "cancel-tracking");
        }

        @Override
        public StepVerificationResult runPlan(StepPlan plan, String targetUrl) {
            throw new UnsupportedOperationException("no browser in contract test");
        }

        @Override
        public void closeAll() {
        }
    }

    private static final class ActionRecordingHost implements BrowserToolHost {
        private volatile Snapshot snapshot;
        private volatile Snapshot nextSnapshot;
        private volatile CommandResult nextResult;
        private volatile RuntimeException nextFailure;
        private volatile Command lastCommand;
        private volatile String lastValidatedUrl;
        private volatile String nextCurrentUrl;
        private volatile boolean cancelled;
        private volatile long lastSettledMs = -1;
        /** 命中数探针返回值；-1 = 不支持（默认），与真实通道的缺口语义保持一致。 */
        private volatile int nextHits = -1;
        private volatile List<String> nextCandidates = List.of();

        ActionRecordingHost(Snapshot snapshot) {
            this.snapshot = snapshot;
        }

        void nextSnapshot(Snapshot next) {
            this.nextSnapshot = next;
        }

        void clearSnapshot() {
            this.snapshot = null;
        }

        void nextResult(CommandResult result) {
            this.nextResult = result;
        }

        void nextCurrentUrl(String url) {
            this.nextCurrentUrl = url;
        }

        boolean cancelled() {
            return cancelled;
        }

        void nextFailure(RuntimeException failure) {
            this.nextFailure = failure;
        }

        /** 让通道交付一个确定的命中数（含候选摘要），用于验证"先验后点"与结构探测。 */
        void nextHits(int hits, String... candidates) {
            this.nextHits = hits;
            this.nextCandidates = List.of(candidates);
        }

        Command lastCommand() {
            return lastCommand;
        }

        String lastValidatedUrl() {
            return lastValidatedUrl;
        }

        long lastSettledMs() {
            return lastSettledMs;
        }

        @Override
        public BrowserCommandChannel open(String url) {
            return new BrowserCommandChannel() {
                @Override
                public Snapshot snapshot() {
                    return snapshot;
                }

                @Override
                public List<String> ariaTextLines() {
                    return List.of();
                }

                @Override
                public void validateTarget(String target) {
                    lastValidatedUrl = target;
                    if (!"file:///fixture.html".equals(target)) {
                        throw new IllegalStateException("RouteTestBed 拒绝非靶场目标 [" + target + "]");
                    }
                }

                @Override
                public void settle(long windowMs) {
                    lastSettledMs = windowMs;
                }

                @Override
                public String currentUrl() {
                    return nextCurrentUrl == null ? "" : nextCurrentUrl;
                }

                @Override
                public int count(com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.LocatorSpec spec) {
                    return nextHits;
                }

                @Override
                public List<String> matches(
                        com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.LocatorSpec spec, int limit) {
                    return nextCandidates.size() <= limit ? nextCandidates : nextCandidates.subList(0, limit);
                }

                @Override
                public CommandResult execute(Command command) {
                    lastCommand = command;
                    RuntimeException failure = nextFailure;
                    if (failure != null) {
                        throw failure;
                    }
                    CommandResult scripted = nextResult;
                    if (scripted != null) {
                        return scripted;
                    }
                    Snapshot pending = nextSnapshot;
                    if (pending != null) {
                        snapshot = pending;
                        nextSnapshot = null;
                    }
                    return CommandResult.ok(snapshot);
                }
            };
        }

        @Override
        public void close(BrowserCommandChannel channel) {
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
        public void cancelCurrentSession() {
            cancelled = true;
        }

        @Override
        public void closeAll() {
        }
    }

    /** 固定诊断返回值的宿主：验证图块、脱敏与调用参数是否被正确透传。 */
    private static final class DiagnosticsHost implements BrowserToolHost {
        private final PageDiagnostics diagnostics;
        private int lastConsoleLimit = -1;
        private int lastRequestLimit = -1;
        private boolean lastIncludeScreenshot;
        private boolean lastFullPage = true;

        DiagnosticsHost(PageDiagnostics diagnostics) {
            this.diagnostics = diagnostics;
        }

        @Override
        public BrowserCommandChannel open(String url) {
            return new BrowserCommandChannel() {
                @Override
                public Snapshot snapshot() {
                    return snapshotOf("A");
                }

                @Override
                public CommandResult execute(Command command) {
                    throw new UnsupportedOperationException("no browser in contract test");
                }

                @Override
                public PageDiagnostics diagnostics(int maxConsoleErrors, int maxFailedRequests,
                                                   boolean includeScreenshot, boolean fullPage) {
                    lastConsoleLimit = maxConsoleErrors;
                    lastRequestLimit = maxFailedRequests;
                    lastIncludeScreenshot = includeScreenshot;
                    lastFullPage = fullPage;
                    return diagnostics;
                }
            };
        }

        @Override
        public void close(BrowserCommandChannel channel) {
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

    /** 记录最后一次执行的命令：用来证明 ref 解析落到的是<b>哪个</b>元素，而不是"成功执行了"。 */
    private static final class RecordingHost implements BrowserToolHost {
        private final Snapshot snapshot;
        private Command lastCommand;
        private String lastSecret;
        private String lastSecretTarget;

        RecordingHost(Snapshot snapshot) {
            this.snapshot = snapshot;
        }

        Command lastCommand() {
            return lastCommand;
        }

        @Override
        public BrowserCommandChannel open(String url) {
            return new BrowserCommandChannel() {
                @Override
                public Snapshot snapshot() {
                    return snapshot;
                }

                @Override
                public List<String> ariaTextLines() {
                    return List.of();
                }

                @Override
                public CommandResult execute(Command command) {
                    lastCommand = command;
                    return CommandResult.ok(snapshot);
                }

                @Override
                public CommandResult fillSecret(LocatorSpec target, java.util.function.Supplier<char[]> secretSupplier) {
                    char[] secret = secretSupplier.get();
                    lastSecretTarget = target.canonical();
                    try {
                        lastSecret = new String(secret);
                    } finally {
                        java.util.Arrays.fill(secret, '\0');
                    }
                    return CommandResult.ok(snapshot);
                }
            };
        }

        @Override
        public void close(BrowserCommandChannel channel) {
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

    /** 统计快照采集次数的宿主：重采是"又跑了一次全量观测"，必须能被观测到。 */
    private static final class CountingSnapshotHost implements BrowserToolHost {
        private final Snapshot snapshot;
        private int snapshotCalls;

        CountingSnapshotHost(Snapshot snapshot) {
            this.snapshot = snapshot;
        }

        int snapshotCalls() {
            return snapshotCalls;
        }

        @Override
        public BrowserCommandChannel open(String url) {
            return new BrowserCommandChannel() {
                @Override
                public Snapshot snapshot() {
                    snapshotCalls++;
                    return snapshot;
                }

                @Override
                public List<String> ariaTextLines() {
                    return List.of();
                }

                @Override
                public CommandResult execute(Command command) {
                    throw new UnsupportedOperationException("no browser in contract test");
                }
            };
        }

        @Override
        public void close(BrowserCommandChannel channel) {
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

    private static Snapshot snapshotOf(String... names) {
        List<Snapshot.ElementState> elements = new ArrayList<>();
        for (String name : names) {
            elements.add(new Snapshot.ElementState("role=button;name=" + name, "button", name,
                    true, true, name));
        }
        return new Snapshot("file:///fixture.html", elements);
    }

    private static JsonNode payload(JsonNode frame) throws Exception {
        JsonNode text = frame.at("/result/content/0/text");
        assertTrue("工具结果必须是单帧 JSON 文本: " + frame, text.isTextual());
        return MAPPER.readTree(text.asText());
    }

    private static JsonNode snapshotPayload(BrowserToolAdapter adapter, JsonNode args) throws Exception {
        return payload(call(2, "tools/call", arguments("snapshot", args), adapter));
    }

    private static JsonNode call(int id, String method, JsonNode params,
                                 BrowserToolAdapter browser) throws Exception {
        return call(id, method, params, browser, GovernanceTestSupport.auditSink());
    }

    private static JsonNode call(int id, String method, JsonNode params,
                                 BrowserToolAdapter browser, AuditSink sink) throws Exception {
        var request = MAPPER.createObjectNode();
        request.put("jsonrpc", "2.0");
        request.put("id", id);
        request.put("method", method);
        if (params != null) {
            request.set("params", params);
        }
        JsonNode frame = McpProtocol.handle(request, new SkeletonToolAdapter(), browser,
                ApiToolAdapter.unavailable(), GovernanceTestSupport.allowAll(sink),
                GovernanceTestSupport.context(), null, new ProtocolLimiters());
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

    /** 快照可在测试中途替换，模拟列表插入/删除导致的 DOM 漂移。 */
    private static final class MutableSnapshotHost implements BrowserToolHost {
        private volatile Snapshot snapshot;
        private final List<String> textLines;

        MutableSnapshotHost(Snapshot snapshot) {
            this(snapshot, List.of());
        }

        MutableSnapshotHost(Snapshot snapshot, List<String> textLines) {
            this.snapshot = snapshot;
            this.textLines = textLines;
        }

        void replace(Snapshot next) {
            this.snapshot = next;
        }

        @Override
        public BrowserCommandChannel open(String url) {
            return new MutableChannel(this, textLines);
        }

        @Override
        public void close(BrowserCommandChannel channel) {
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

    private static final class MutableChannel implements BrowserCommandChannel {
        private final MutableSnapshotHost host;
        private final List<String> textLines;

        MutableChannel(MutableSnapshotHost host, List<String> textLines) {
            this.host = host;
            this.textLines = textLines;
        }

        @Override
        public Snapshot snapshot() {
            return host.snapshot;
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

    /** 只验证装配与参数门禁：任何浏览器调用都会显式失败，防止测试误触真实浏览器。 */
    /** 记录 dialog/download 调用的桩宿主；页面本身不启动浏览器。 */
    private static final class InteractionHost implements BrowserToolHost {
        private InteractionChannel channel;

        InteractionChannel channel() {
            return channel;
        }

        @Override
        public BrowserCommandChannel open(String url) {
            channel = new InteractionChannel();
            return channel;
        }

        @Override
        public void close(BrowserCommandChannel channel) {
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

    private static final class InteractionChannel implements BrowserCommandChannel {
        private boolean lastDialogAccept;
        private boolean lastDownloadAtomic;
        private boolean failDialog;
        private boolean failDownload;
        private long lastDownloadTimeout = -1;

        @Override
        public Snapshot snapshot() {
            return snapshotOf("A");
        }

        @Override
        public CommandResult execute(Command command) {
            throw new UnsupportedOperationException("no browser in contract test");
        }

        @Override
        public CommandResult setNextDialogPolicy(boolean acceptNext) {
            if (failDialog) {
                return CommandResult.fail("dialog rejected");
            }
            lastDialogAccept = acceptNext;
            return new CommandResult(true, null, "dialog policy recorded", null,
                    Map.of("nextDialog", acceptNext ? "accept" : "dismiss"));
        }

        @Override
        public CommandResult clickAndWaitDownload(LocatorSpec locator, long timeoutMillis) {
            if (failDownload) {
                return CommandResult.fail("download rejected");
            }
            lastDownloadAtomic = true;
            lastDownloadTimeout = timeoutMillis;
            return downloadResult();
        }

        private CommandResult downloadResult() {
            return new CommandResult(true, null, "download saved", null,
                    Map.of("path", "target/mcp-downloads/file.txt", "bytes", "42"));
        }
    }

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
        private boolean cancelled;
        private boolean planCancelled;

        FixedHost(StepVerificationResult result) {
            this.result = result;
        }

        boolean cancelled() {
            return cancelled;
        }

        boolean planCancelled() {
            return planCancelled;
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
        public void cancelCurrentSession() {
            cancelled = true;
        }

        @Override
        public void cancelPlanSession() {
            planCancelled = true;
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
        private int lastObservedLimit = -1;

        SnapshotHost(Snapshot snapshot) {
            this(snapshot, List.of(), List.of());
        }

        SnapshotHost(Snapshot snapshot, List<ObservedElement> observed, List<String> textLines) {
            this.snapshot = snapshot;
            this.observed = observed;
            this.textLines = textLines;
        }

        int lastObservedLimit() {
            return lastObservedLimit;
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
            return new PageObservationProvider() {
                @Override
                public PageObservation observe(String url) {
                    return new PageObservation(url, url, observed, "stub");
                }

                @Override
                public PageObservation observe(String url, int maxElements) {
                    lastObservedLimit = maxElements;
                    return new PageObservation(url, url,
                            observed.subList(0, Math.min(observed.size(), maxElements)), "stub");
                }
            };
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
