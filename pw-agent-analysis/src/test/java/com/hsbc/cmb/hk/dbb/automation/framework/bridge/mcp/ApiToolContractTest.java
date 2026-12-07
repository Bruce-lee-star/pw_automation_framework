package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolRisk;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.AgentGovernanceHarness;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.ToolRiskCatalog;
import com.hsbc.cmb.hk.dbb.automation.framework.common.api.ApiOperationResult;
import org.junit.Test;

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
                        + "\"count\":3}}"));

        ApiToolAdapter.Result result = adapter.call(MAPPER.readTree(
                "{\"operation\":\"lookup_status\",\"reference\":\"O63_SIT1:WP7UAT2_2\"}"));
        JsonNode payload = MAPPER.readTree(result.text());

        assertTrue(payload.path("success").asBoolean());
        assertEquals("lookup_status", payload.path("operation").asText());
        assertEquals("ready", payload.at("/data/status").asText());
        assertEquals(3, payload.at("/data/nested/count").asInt());
        assertFalse(result.text().contains("hidden"));
        assertFalse(result.text().contains("O63_SIT1:WP7UAT2_2"));
    }

    @Test
    public void sensitiveOperationCanSucceedWithoutReturningItsOutput() throws Exception {
        ApiToolAdapter adapter = new ApiToolAdapter((operation, reference) ->
                ApiOperationResult.sensitiveSuccess());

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
        });

        assertThrows(IllegalArgumentException.class, () -> adapter.call(MAPPER.readTree(
                "{\"operation\":\"get_security_code\",\"reference\":\"https://invalid.example/path\"}")));
        assertFalse(called.get());
    }

    @Test
    public void providerExceptionsAndInvalidResultsAreRedacted() throws Exception {
        String secret = "sensitive-provider-error";
        ApiToolAdapter throwing = new ApiToolAdapter((operation, reference) -> {
            throw new IllegalStateException(secret);
        });
        ApiToolAdapter invalid = new ApiToolAdapter((operation, reference) ->
                ApiOperationResult.success("{\"status\":\"ok\"} trailing"));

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
    public void protocolExposesAndExecutesApiOnlyWhenProviderIsConfigured() throws Exception {
        JsonNode hiddenList = handle("tools/list", MAPPER.createObjectNode(),
                ApiToolAdapter.unavailable());
        assertFalse(hiddenList.at("/result/tools").findValues("name").stream()
                .anyMatch(value -> McpToolCatalog.CALL_API.equals(value.asText())));

        ApiToolAdapter api = new ApiToolAdapter((operation, reference) ->
                ApiOperationResult.success("{\"status\":\"available\"}"));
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
                ApiOperationResult.success("{}"));
        ObjectNode arguments = MAPPER.createObjectNode()
                .put("operation", "lookup_status")
                .put("reference", "qa")
                .put("url", "https://not-allowed.example");
        ObjectNode params = MAPPER.createObjectNode().put("name", McpToolCatalog.CALL_API);
        params.set("arguments", arguments);

        JsonNode response = handle("tools/call", params, api);

        assertEquals(McpProtocol.INVALID_PARAMS, response.at("/error/code").asInt());
    }

    private static JsonNode handle(String method, JsonNode params, ApiToolAdapter api) {
        ObjectNode request = MAPPER.createObjectNode()
                .put("jsonrpc", "2.0")
                .put("id", 1)
                .put("method", method);
        request.set("params", params);
        AgentGovernanceHarness governance =
                GovernanceTestSupport.allowAll(GovernanceTestSupport.auditSink());
        return McpProtocol.handle(request, new SkeletonToolAdapter(),
                BrowserToolAdapter.unavailable(), api, governance, GovernanceTestSupport.context());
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
