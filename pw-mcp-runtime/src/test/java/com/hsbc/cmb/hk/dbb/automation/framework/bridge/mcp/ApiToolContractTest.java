package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolRisk;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.AgentGovernanceHarness;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.AuditSink;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.JsonlAuditSink;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.ToolRiskCatalog;
import com.hsbc.cmb.hk.dbb.automation.framework.common.api.ApiOperationResult;
import org.junit.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public class ApiToolContractTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    public void toolIsOptionalAndAcceptsOnlyNamedOperationAndReference() {
        JsonNode hiddenCatalog = McpToolCatalog.tools(false, false, false);
        JsonNode enabledCatalog = McpToolCatalog.tools(false, false, true);

        assertFalse(hasTool(hiddenCatalog, McpToolCatalog.CALL_API));
        JsonNode definition = findTool(enabledCatalog, McpToolCatalog.CALL_API);
        assertEquals(2, definition.at("/inputSchema/required").size());
        assertTrue(definition.at("/inputSchema/properties/operation").isObject());
        assertTrue(definition.at("/inputSchema/properties/reference").isObject());
        assertFalse(definition.at("/inputSchema/properties").has("url"));
        assertFalse(definition.at("/inputSchema/properties").has("method"));
        assertTrue(definition.at("/annotations/destructiveHint").asBoolean());
        assertTrue(definition.at("/annotations/openWorldHint").asBoolean());
        assertEquals(ToolRisk.HIGH, ToolRiskCatalog.riskOf(McpToolCatalog.CALL_API));
    }

    @Test
    public void providerResultsFilterSensitiveFieldsAndNeverEchoReference() throws Exception {
        ApiToolAdapter adapter = new ApiToolAdapter((operation, reference) ->
                ApiOperationResult.success("{\"status\":\"ready\",\"nested\":{\"accessToken\":\"hidden\","
                        + "\"count\":3,\"note\":\"4111111111111111\","
                        + "\"hint\":\"token=abc123\"},"
                        + "\"contacts\":[\"13800138000\"]}"), Set.of("lookup_status"));

        ApiToolAdapter.Result result = adapter.call(MAPPER.readTree(
                "{\"operation\":\"lookup_status\",\"reference\":\"O63_SIT1:WP7UAT2_2\"}"));
        JsonNode payload = MAPPER.readTree(result.text());

        assertTrue(payload.path("success").asBoolean());
        assertEquals("lookup_status", payload.path("operation").asText());
        assertEquals("ready", payload.at("/data/status").asText());
        assertEquals(3, payload.at("/data/nested/count").asInt());
        assertEquals("***", payload.at("/data/nested/note").asText());
        assertEquals("***", payload.at("/data/contacts/0").asText());
        assertEquals("token=<redacted>", payload.at("/data/nested/hint").asText());
        assertFalse(result.text().contains("hidden"));
        assertFalse(result.text().contains("abc123"));
        assertFalse(result.text().contains("4111111111111111"));
        assertFalse(result.text().contains("13800138000"));
        assertFalse(result.text().contains("O63_SIT1:WP7UAT2_2"));
    }

    @Test
    public void sensitiveOperationCanSucceedWithoutReturningItsOutput() throws Exception {
        ApiToolAdapter adapter = new ApiToolAdapter((operation, reference) ->
                ApiOperationResult.sensitiveSuccess(), Set.of("get_security_code"));

        ApiToolAdapter.Result result = adapter.call(MAPPER.readTree(
                "{\"operation\":\"get_security_code\",\"reference\":\"test-user\"}"));
        JsonNode payload = MAPPER.readTree(result.text());

        assertTrue(payload.path("success").asBoolean());
        assertTrue(payload.path("dataSuppressed").asBoolean());
        assertFalse(result.text().contains("token"));
        assertFalse(result.text().contains("test-user"));
    }

    @Test
    public void arbitraryUrlReferencesAreRejectedBeforeProviderExecution() throws Exception {
        AtomicBoolean called = new AtomicBoolean();
        ApiToolAdapter adapter = new ApiToolAdapter((operation, reference) -> {
            called.set(true);
            return ApiOperationResult.success("{}");
        }, Set.of("get_security_code"));

        assertThrows(IllegalArgumentException.class, () -> adapter.call(MAPPER.readTree(
                "{\"operation\":\"get_security_code\",\"reference\":\"https://invalid.example/path\"}")));
        assertFalse(called.get());
    }

    @Test
    public void unregisteredOperationIsRejectedBeforeProviderExecution() {
        AtomicBoolean called = new AtomicBoolean();
        ApiToolAdapter adapter = new ApiToolAdapter((operation, reference) -> {
            called.set(true);
            return ApiOperationResult.success("{}");
        }, Set.of("lookup_status"));

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> adapter.call(MAPPER.readTree(
                        "{\"operation\":\"not_registered\",\"reference\":\"qa\"}")));
        assertTrue(error.getMessage(), error.getMessage().contains("not registered"));
        assertFalse("未注册的别名不得进入业务 provider", called.get());
    }

    @Test
    public void providerExceptionsAndInvalidResultsAreRedacted() throws Exception {
        String secret = "sensitive-provider-error";
        ApiToolAdapter throwing = new ApiToolAdapter((operation, reference) -> {
            throw new IllegalStateException(secret);
        }, Set.of("get_security_code"));
        ApiToolAdapter invalid = new ApiToolAdapter((operation, reference) ->
                ApiOperationResult.success("{\"status\":\"ok\"} trailing"), Set.of("lookup_status"));

        ApiToolAdapter.Result failure = throwing.call(MAPPER.readTree(
                "{\"operation\":\"get_security_code\",\"reference\":\"test-user\"}"));
        ApiToolAdapter.Result malformed = invalid.call(MAPPER.readTree(
                "{\"operation\":\"lookup_status\",\"reference\":\"test-user\"}"));

        assertTrue(failure.isError());
        assertFalse(failure.text().contains(secret));
        assertTrue(malformed.isError());
        assertFalse(malformed.text().contains("trailing"));
    }

    @Test
    public void sensitiveFieldsKeepTheirKeyAndAreReportedInsteadOfVanishing() throws Exception {
        ApiToolAdapter adapter = new ApiToolAdapter((operation, reference) ->
                ApiOperationResult.success("{\"status\":\"ready\",\"accessToken\":\"hidden\","
                        + "\"nested\":{\"refreshToken\":\"hidden-2\"}}"), Set.of("lookup_status"));

        JsonNode payload = MAPPER.readTree(adapter.call(MAPPER.readTree(
                "{\"operation\":\"lookup_status\",\"reference\":\"qa-user\"}")).text());

        //  删键会让调用方以为接口没这个字段；保留键名 + 占位值，结构才对得上
        assertEquals("[redacted]", payload.at("/data/accessToken").asText());
        assertEquals("[redacted]", payload.at("/data/nested/refreshToken").asText());
        assertEquals("ready", payload.at("/data/status").asText());
        java.util.List<String> names = new java.util.ArrayList<>();
        payload.path("redactedFields").forEach(node -> names.add(node.asText()));
        assertTrue(names.toString(), names.contains("accessToken"));
        assertTrue(names.toString(), names.contains("nested.refreshToken"));
        assertFalse(payload.toString().contains("hidden"));
    }

    @Test
    public void protocolExposesAndExecutesApiOnlyWhenProviderIsConfigured() throws Exception {
        JsonNode hiddenList = handle("tools/list", MAPPER.createObjectNode(),
                ApiToolAdapter.unavailable());
        assertFalse(hiddenList.at("/result/tools").findValues("name").stream()
                .anyMatch(value -> McpToolCatalog.CALL_API.equals(value.asText())));

        ApiToolAdapter api = new ApiToolAdapter((operation, reference) ->
                ApiOperationResult.success("{\"status\":\"available\"}"), Set.of("lookup_status"));
        JsonNode visibleList = handle("tools/list", MAPPER.createObjectNode(), api);
        assertTrue(visibleList.at("/result/tools").findValues("name").stream()
                .anyMatch(value -> McpToolCatalog.CALL_API.equals(value.asText())));

        JsonNode arguments = MAPPER.createObjectNode()
                .put("operation", "lookup_status")
                .put("reference", "O63_SIT1:WP7UAT2_2");
        ObjectNode params = MAPPER.createObjectNode().put("name", McpToolCatalog.CALL_API);
        params.set("arguments", arguments);
        JsonNode response = handle("tools/call", params, api);
        String text = response.at("/result/content/0/text").asText();

        assertFalse(response.has("error"));
        assertTrue(text.contains("\"status\":\"available\""));
        assertFalse(text.contains("O63_SIT1:WP7UAT2_2"));
    }

    @Test
    public void protocolRejectsArbitraryUrlArgument() {
        ApiToolAdapter api = new ApiToolAdapter((operation, reference) ->
                ApiOperationResult.success("{}"), Set.of("lookup_status"));
        ObjectNode arguments = MAPPER.createObjectNode()
                .put("operation", "lookup_status")
                .put("reference", "qa")
                .put("url", "https://not-allowed.example");
        ObjectNode params = MAPPER.createObjectNode().put("name", McpToolCatalog.CALL_API);
        params.set("arguments", arguments);

        JsonNode response = handle("tools/call", params, api);

        assertEquals(McpProtocol.INVALID_PARAMS, response.at("/error/code").asInt());
    }

    @Test
    public void callApiSecurityInputMatrixRedactsFrameAndPersistedAudit() throws Exception {
        Path auditFile = Files.createTempFile("pw-mcp-api-matrix-", ".jsonl");
        JsonlAuditSink audit = new JsonlAuditSink(auditFile);
        try {
            AtomicBoolean called = new AtomicBoolean();
            ApiToolAdapter throwing = new ApiToolAdapter((operation, reference) -> {
                called.set(true);
                throw new IllegalStateException("Authorization: Bearer token-abc123 otp=654321");
            }, Set.of("lookup_status", "get_security_code"));
            for (String reference : List.of("https://evil.test/path", "../local",
                    "\\\\fileserver\\share\\secret.txt", "x".repeat(257), "_leading", "has space")) {
                JsonNode frame = callApi(throwing, "lookup_status", reference, audit);
                assertEquals(McpProtocol.INVALID_PARAMS, frame.at("/error/code").asInt());
                String message = frame.at("/error/message").asText();
                assertTrue(message, message.contains("invalid format") || message.contains("too long"));
            }
            assertFalse("非法 reference 不得进入业务 provider", called.get());

            JsonNode failure = callApi(throwing, "get_security_code", "O63_SIT1:WP7UAT2_2", audit);
            assertFalse(failure.has("error"));
            String failureText = failure.at("/result/content/0/text").asText();
            assertFalse(failureText.contains("token-abc123"));
            assertFalse(failureText.contains("654321"));
            assertTrue(failureText.contains("omitted"));
            assertTrue("合法别名应进入 provider", called.get());

            JsonNode safe = callApi(new ApiToolAdapter((operation, reference) ->
                            ApiOperationResult.success("{\"status\":\"ok\",\"accessToken\":\"hidden\"}"),
                            Set.of("lookup_status")),
                    "lookup_status", "account.alias_1:wp7", audit);
            assertFalse(safe.has("error"));
            String safeText = safe.at("/result/content/0/text").asText();
            assertFalse(safeText.contains("hidden"));
            assertFalse(safeText.contains("account.alias_1:wp7"));

            String auditText = Files.readString(auditFile);
            for (String secret : List.of("token-abc123", "654321")) {
                assertFalse("审计不得落盘敏感值: " + secret, auditText.contains(secret));
            }
        } finally {
            audit.close();
            Files.deleteIfExists(auditFile);
        }
    }

    private static JsonNode callApi(ApiToolAdapter api, String operation, String reference,
                                    AuditSink sink) {
        ObjectNode arguments = MAPPER.createObjectNode()
                .put("operation", operation)
                .put("reference", reference);
        ObjectNode params = MAPPER.createObjectNode().put("name", McpToolCatalog.CALL_API);
        params.set("arguments", arguments);
        return handle("tools/call", params, api, sink);
    }

    private static JsonNode handle(String method, JsonNode params, ApiToolAdapter api) {
        return handle(method, params, api, GovernanceTestSupport.auditSink());
    }

    private static JsonNode handle(String method, JsonNode params, ApiToolAdapter api, AuditSink sink) {
        ObjectNode request = MAPPER.createObjectNode()
                .put("jsonrpc", "2.0")
                .put("id", 1)
                .put("method", method);
        request.set("params", params);
        AgentGovernanceHarness governance = GovernanceTestSupport.allowAll(sink);
        return McpProtocol.handle(request, new SkeletonToolAdapter(),
                BrowserToolAdapter.unavailable(), api, governance, GovernanceTestSupport.context(),
                null, new ProtocolLimiters());
    }

    private static boolean hasTool(JsonNode tools, String name) {
        return tools.findValues("name").stream().anyMatch(value -> name.equals(value.asText()));
    }

    private static JsonNode findTool(JsonNode tools, String name) {
        for (JsonNode tool : tools) {
            if (name.equals(tool.path("name").asText())) {
                return tool;
            }
        }
        throw new AssertionError("tool not found: " + name);
    }
}
