package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.McpConfig;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.OutboundUrlPolicy;
import org.junit.After;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public class ToolResultSanitizerTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @After
    public void clearAliasAndHostProperties() {
        System.clearProperty(McpConfig.ENV_PROFILES_PROPERTY);
        System.clearProperty(McpConfig.USER_ALIASES_PROPERTY);
        System.clearProperty(McpConfig.INTERNAL_HOST_SUFFIXES_PROPERTY);
        System.clearProperty(McpConfig.OUTBOUND_ALLOW_UNRESOLVED_HOST_PROPERTY);
    }

    @Test
    public void masksSensitiveFieldsAndUrlsInToolResult() throws Exception {
        JsonNode frame = MAPPER.readTree("{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{"
                + "\"content\":[{\"type\":\"text\",\"text\":\"token=abc123; "
                + "GET https://fixture.test/api?api_key=xyz failed; "
                + "security code is 483920; otp=654321; cookie=session-xyz\"}],"
                + "\"structuredContent\":{\"username\":\"alice\","
                + "\"password\":\"hunter2\","
                + "\"otp\":\"111222\","
                + "\"nested\":{\"apiKey\":\"nested-secret\",\"value\":\"alice\"}},"
                + "\"isError\":false}}");

        ToolResultSanitizer.sanitize(frame);

        String serialized = frame.toString();
        assertFalse(serialized.contains("abc123"));
        assertFalse(serialized.contains("api_key=xyz"));
        assertFalse(serialized.contains("483920"));
        assertFalse(serialized.contains("hunter2"));
        assertFalse(serialized.contains("nested-secret"));
        assertFalse(serialized.contains("654321"));
        assertFalse(serialized.contains("session-xyz"));
        assertFalse(serialized.contains("111222"));
        assertTrue(serialized.contains("alice"));
        assertTrue(frame.at("/result/content/0/text").asText().contains(mask()));
        assertTrue(frame.at("/result/structuredContent/password").asText().equals(mask()));
        assertTrue(frame.at("/result/structuredContent/otp").asText().equals(mask()));
        assertTrue(frame.at("/result/structuredContent/nested/apiKey").asText().equals(mask()));
        assertEquals("alice", frame.at("/result/structuredContent/nested/value").asText());
    }

    @Test
    public void keepsImagePayloadUntouched() throws Exception {
        JsonNode frame = MAPPER.readTree("{\"jsonrpc\":\"2.0\",\"id\":2,\"result\":{"
                + "\"content\":["
                + "{\"type\":\"text\",\"text\":\"token=abc123\"},"
                + "{\"type\":\"image\",\"data\":\"iVBORw0KGgoAAA\",\"mimeType\":\"image/png\"}],"
                + "\"isError\":false}}");

        ToolResultSanitizer.sanitize(frame);

        assertEquals("iVBORw0KGgoAAA", frame.at("/result/content/1/data").asText());
        assertFalse(frame.at("/result/content/0/text").asText().contains("abc123"));
    }

    @Test
    public void masksSensitiveAssignmentsInErrorMessages() {
        ObjectNode frame = MAPPER.createObjectNode();
        ObjectNode error = frame.putObject("error");
        error.put("code", -32602);
        error.put("message", "invalid Authorization: Bearer token-123");

        ToolResultSanitizer.sanitize(frame);

        assertFalse(frame.at("/error/message").asText().contains("token-123"));
    }

    @Test
    public void masksSensitiveDataInsideErrorData() throws Exception {
        System.setProperty(McpConfig.INTERNAL_HOST_SUFFIXES_PROPERTY, "internal.example.test");
        ObjectNode frame = MAPPER.createObjectNode();
        ObjectNode error = frame.putObject("error");
        error.put("code", -32603);
        error.put("message", "internal error in tool execution");
        ObjectNode data = error.putObject("data");
        data.put("phase", "tool execution");
        data.put("reason", "GET https://api.internal.example.test/x?token=abc123 failed;"
                + " otp=654321; see C:\\Users\\svc\\secret\\session.json");
        data.putArray("chain").add("Authorization: Bearer token-456789");

        ToolResultSanitizer.sanitize(frame);

        String serialized = frame.toString();
        assertFalse(serialized.contains("abc123"));
        assertFalse(serialized.contains("token-456789"));
        assertFalse(serialized.contains("api.internal.example.test"));
        assertFalse(serialized.contains("654321"));
        assertFalse("Windows 绝对路径不得出域: " + serialized,
                serialized.contains("C:\\Users\\svc\\secret\\session.json"));
        assertEquals("tool execution", frame.at("/error/data/phase").asText());
    }

    @Test
    public void masksWindowsPathsWithSpacesAndUncShares() {
        ObjectNode frame = MAPPER.createObjectNode();
        ObjectNode error = frame.putObject("error");
        error.put("message", "read C:\\Program Files\\Acme\\secrets\\key.txt;"
                + " then \\\\fileserver\\share\\private folder\\key.txt; failed");

        ToolResultSanitizer.sanitize(frame);

        String serialized = frame.toString();
        assertFalse("路径段含空格也不得残留", serialized.contains("Program Files"));
        assertFalse("UNC 主机不得出域", serialized.contains("fileserver"));
        assertFalse("文件名不得出域", serialized.contains("key.txt"));
        assertEquals("read <redacted-path>; then <redacted-path>; failed",
                frame.at("/error/message").asText());
    }

    @Test
    public void keepsProseAfterWindowsPath() {
        String safe = ToolResultSanitizer.sanitizeText(
                "screenshot saved at D:/work/out/shot.png then click Submit");

        assertEquals("screenshot saved at <redacted-path> then click Submit", safe);
    }

    @Test
    public void keepsTrailingNoteAfterWindowsPath() {
        String safe = ToolResultSanitizer.sanitizeText(
                "artifact written to C:\\Users\\x\\.pw\\runs\\a.zip (size 12KB);"
                        + " reload the page to continue");

        assertEquals("artifact written to <redacted-path> (size 12KB);"
                + " reload the page to continue", safe);
    }

    @Test
    public void masksConfiguredInternalHostsWithoutTouchingPublicHosts() throws Exception {
        System.setProperty(McpConfig.INTERNAL_HOST_SUFFIXES_PROPERTY, "internal.example.test");
        ObjectNode frame = MAPPER.createObjectNode();
        ObjectNode result = frame.putObject("result");
        ObjectNode textBlock = result.putArray("content").addObject();
        textBlock.put("type", "text");
        textBlock.put("text", "open https://portal.internal.example.test/logon"
                + " or https://public.example.test/home");
        result.putObject("structuredContent").put("endpoint",
                "https://api.internal.example.test:8443/path");

        ToolResultSanitizer.sanitize(frame);

        String serialized = frame.toString();
        assertFalse(serialized.contains("portal.internal.example.test"));
        assertFalse(serialized.contains("api.internal.example.test"));
        assertTrue(serialized.contains("public.example.test"));
        assertTrue(frame.at("/result/content/0/text").asText().contains("/logon"));
        assertTrue(frame.at("/result/structuredContent/endpoint").asText().contains(":8443/path"));
    }

    @Test
    public void trailingDotInternalHostIsBlockedAndRedacted() {
        System.setProperty(McpConfig.INTERNAL_HOST_SUFFIXES_PROPERTY, "internal.corp");

        assertTrue("根点不能成为后缀判定的盲区",
                McpConfig.hostMatchesSuffix("foo.internal.corp.", "internal.corp"));
        assertFalse("标签边界仍要成立", McpConfig.hostMatchesSuffix("notinternal.corp.", "internal.corp"));
        assertThrows("出站拦截侧必须拒绝带根点的内部域名",
                IllegalArgumentException.class,
                () -> OutboundUrlPolicy.validate("https://foo.internal.corp./"));

        ObjectNode frame = MAPPER.createObjectNode();
        frame.putObject("error").put("message", "open https://foo.internal.corp./ failed");
        ToolResultSanitizer.sanitize(frame);

        assertFalse("遮蔽侧也要共用同一份后缀判定",
                frame.at("/error/message").asText().contains("foo.internal.corp"));
    }

    @Test
    public void numericHostNotationsCannotSmuggleLoopbackPastThePolicy() {
        System.setProperty(McpConfig.OUTBOUND_ALLOW_UNRESOLVED_HOST_PROPERTY, "true");
        try {
            //  浏览器按 WHATWG 解析 IPv4：这几种写法都会落到 127.0.0.1，但字符串形状不是点分十进制。
            assertThrows("0x 十六进制写法", IllegalArgumentException.class,
                    () -> OutboundUrlPolicy.validate("http://0x7f000001/"));
            assertThrows("纯整数写法", IllegalArgumentException.class,
                    () -> OutboundUrlPolicy.validate("http://2130706433/"));
            assertThrows("前导零八进制写法", IllegalArgumentException.class,
                    () -> OutboundUrlPolicy.validate("http://0177.0.0.1/"));
            assertThrows("根点回环写法", IllegalArgumentException.class,
                    () -> OutboundUrlPolicy.validate("http://127.0.0.1./"));
            assertThrows("大写回环写法", IllegalArgumentException.class,
                    () -> OutboundUrlPolicy.validate("http://LOCALHOST/"));

            //  正常域名与端点不能被这条规则误伤。
            OutboundUrlPolicy.validate("https://sit.example.com:8443/logon");
            OutboundUrlPolicy.validate("https://20.10.example.com/");
        } finally {
            System.clearProperty(McpConfig.OUTBOUND_ALLOW_UNRESOLVED_HOST_PROPERTY);
        }
    }

    @Test
    public void unresolvedHostIsRejectedByDefault() {
        IllegalArgumentException error = assertThrows("本地解析失败必须 fail-closed",
                IllegalArgumentException.class,
                () -> OutboundUrlPolicy.validate("https://unresolved-host.invalid/"));
        assertTrue(error.getMessage().contains("fail-closed"));
    }

    @Test
    public void unresolvedHostCanBeDelegatedOnlyByExplicitTrustSwitch() {
        System.setProperty(McpConfig.OUTBOUND_ALLOW_UNRESOLVED_HOST_PROPERTY, "true");
        try {
            OutboundUrlPolicy.validate("https://unresolved-host.invalid/");
        } finally {
            System.clearProperty(McpConfig.OUTBOUND_ALLOW_UNRESOLVED_HOST_PROPERTY);
        }
    }

    @Test
    public void masksOnlyAliasesOutsideConfiguredWhitelist() throws Exception {
        System.setProperty(McpConfig.ENV_PROFILES_PROPERTY, "O63_SIT1");
        System.setProperty(McpConfig.USER_ALIASES_PROPERTY, "O63_SIT1=user.alias");
        ObjectNode frame = MAPPER.createObjectNode();
        ObjectNode result = frame.putObject("result");
        ObjectNode textBlock = result.putArray("content").addObject();
        textBlock.put("type", "text");
        textBlock.put("text", "username=real.user and userAlias=user.alias");
        ObjectNode structured = result.putObject("structuredContent");
        structured.put("username", "real.user");
        structured.put("userAlias", "user.alias");
        structured.put("environment", "O63_SIT1");
        structured.put("site", "OTHER_SITE");

        ToolResultSanitizer.sanitize(frame);

        assertEquals("<redacted>", frame.at("/result/structuredContent/username").asText());
        assertEquals("user.alias", frame.at("/result/structuredContent/userAlias").asText());
        assertEquals("O63_SIT1", frame.at("/result/structuredContent/environment").asText());
        assertEquals("<redacted>", frame.at("/result/structuredContent/site").asText());
        String text = frame.at("/result/content/0/text").asText();
        assertFalse(text.contains("real.user"));
        assertTrue(text.contains("user.alias"));
    }

    @Test
    public void masksSensitiveFieldsWhateverShapeTheValueHas() throws Exception {
        JsonNode frame = MAPPER.readTree("{\"result\":{\"structuredContent\":{"
                + "\"password\":[\"hunter2\",\"hunter3\"],"
                + "\"apiKey\":{\"value\":\"nested-secret\"},"
                + "\"username\":\"alice\"}}}");

        ToolResultSanitizer.sanitize(frame);

        String serialized = frame.toString();
        assertFalse(serialized.contains("hunter2"));
        assertFalse(serialized.contains("hunter3"));
        assertFalse(serialized.contains("nested-secret"));
        assertEquals(mask(), frame.at("/result/structuredContent/password").asText());
        assertEquals(mask(), frame.at("/result/structuredContent/apiKey").asText());
        assertEquals("alice", frame.at("/result/structuredContent/username").asText());
    }

    @Test
    public void masksQuotedAndUnderscoreSensitiveAssignmentsInFreeText() {
        String safe = ToolResultSanitizer.sanitizeText(
                "upstream error body: {\"token\":\"abc123\"}; access_token=def456; refresh_token=ghi789");

        assertFalse(safe.contains("abc123"));
        assertFalse(safe.contains("def456"));
        assertFalse(safe.contains("ghi789"));
        assertTrue(safe.contains("<redacted>"));
    }

    @Test
    public void masksSingleLabelInternalHosts() {
        System.setProperty(McpConfig.INTERNAL_HOST_SUFFIXES_PROPERTY, "intranet");

        String safe = ToolResultSanitizer.sanitizeText("open http://intranet/home from intranet host");

        assertFalse("单标签内部主机不得绕过遮蔽: " + safe, safe.contains("intranet"));
        assertTrue(safe.contains("/home"));
    }

    @Test
    public void masksLoopbackHostsWithoutExplicitSuffix() {
        String safe = ToolResultSanitizer.sanitizeText(
                "open http://localhost:8080/x from 127.0.0.1 and 0.0.0.0");

        assertFalse("回环主机名不得出域: " + safe, safe.contains("localhost"));
        assertFalse("回环 IPv4 不得出域: " + safe, safe.contains("127.0.0.1"));
        assertFalse("通配地址不得出域: " + safe, safe.contains("0.0.0.0"));
        assertTrue("端口仍须可读", safe.contains(":8080"));
    }

    @Test
    public void masksPosixPathsAndCredentialedNonHttpUrls() {
        String safe = ToolResultSanitizer.sanitizeText(
                "open /home/alice/.ssh/id_rsa and ftp://alice:secret@example.com/a");

        assertFalse("POSIX 绝对路径不得出域: " + safe, safe.contains("/home/alice/.ssh/id_rsa"));
        assertFalse("非 HTTP URL 的 userinfo 不得出域: " + safe, safe.contains("secret@example.com"));
        assertTrue(safe.contains("ftp://"));
    }

    @Test
    public void masksFileUrlsJdbcCredentialsAndTildePaths() {
        String safe = ToolResultSanitizer.sanitizeText(
                "read file:///home/alice/.ssh/id_rsa or file:/etc/shadow or ~/secret;"
                + " connect jdbc:h2:mem:test;USER=sa;PASSWORD=hunter2");

        assertFalse("三斜杠 file URL 不得残留路径: " + safe,
                safe.contains("/home/alice/.ssh/id_rsa"));
        assertFalse("单斜杠 file URL 不得残留路径: " + safe, safe.contains("/etc/shadow"));
        assertFalse("家目录相对路径不得出域: " + safe, safe.contains("~/secret"));
        assertFalse("JDBC 口令不得出域: " + safe, safe.contains("hunter2"));
        assertTrue("URL 结构仍需可读: " + safe, safe.contains("jdbc:"));
    }

    @Test
    public void keepsApiPathsWhileMaskingFilesystemPaths() {
        String safe = ToolResultSanitizer.sanitizeText(
                "POST /api/accounts returned 201; Location: /v1/users/1; GET /health;"
                        + " saved /home/alice/report.json, /Users/alice/Documents/a.txt, /var/log/app.log");

        assertTrue("接口路径必须保留: " + safe, safe.contains("/api/accounts"));
        assertTrue("版本化接口路径必须保留: " + safe, safe.contains("/v1/users/1"));
        assertTrue("健康检查路径必须保留: " + safe, safe.contains("/health"));
        assertFalse("文件名不得出域: " + safe, safe.contains("report.json"));
        assertFalse("macOS 家目录不得出域: " + safe, safe.contains("/Users/alice"));
        assertFalse("日志目录不得出域: " + safe, safe.contains("/var/log"));
        assertTrue("必须真的遮蔽过: " + safe, safe.contains("<redacted-path>"));
    }

    @Test
    public void keepsApiPathInsideStructuredEvidence() {
        String safe = ToolResultSanitizer.sanitizeText("{\"url\":\"/v2/orders/42\",\"next\":\"/api/v2/orders?page=2\"}");

        assertFalse("响应体里的接口路径不得被抹掉: " + safe, safe.contains("<redacted-path>"));
        assertTrue(safe.contains("/v2/orders/42"));
        assertTrue(safe.contains("/api/v2/orders"));
    }

    @Test
    public void stillMasksTraversalAndHiddenSegments() {
        String safe = ToolResultSanitizer.sanitizeText("read /api/../../etc/passwd and /.ssh/config");

        assertFalse("遍历段不得出域: " + safe, safe.contains("/api/../../etc/passwd"));
        assertFalse("隐藏段不得出域: " + safe, safe.contains("/.ssh"));
    }

    private static String mask() {
        return "<redacted>";
    }
}
