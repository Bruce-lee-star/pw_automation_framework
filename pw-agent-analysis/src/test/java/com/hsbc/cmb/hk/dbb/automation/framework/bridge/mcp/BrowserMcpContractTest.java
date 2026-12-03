package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.browser.BrowserToolHost;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.BrowserCommandChannel;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.StepPlan;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.StepVerificationResult;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.observation.PageObservationProvider;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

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

    private static JsonNode call(int id, String method, JsonNode params,
                                 BrowserToolAdapter browser) throws Exception {
        var request = MAPPER.createObjectNode();
        request.put("jsonrpc", "2.0");
        request.put("id", id);
        request.put("method", method);
        if (params != null) {
            request.set("params", params);
        }
        JsonNode frame = McpProtocol.handle(request, new SkeletonToolAdapter(), browser);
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
}
