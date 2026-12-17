package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.GovernanceContext;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * 协议层只依赖 {@link ToolInvoker} 的契约：换一个执行面，协议行为必须原样可跑。
 *
 * <p>这组用例故意<b>不</b>装配骨架/浏览器/API 任一适配器：只要协议层还偷偷依赖某个具体适配器，
 * 这里就编译不过或跑不出结果。它是 P2-5 的护栏，也是将来新增工具宿主时的回归基线。</p>
 */
public class ToolInvokerContractTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 只回固定文本的执行面，记录被调用的工具名。 */
    private static final class StubInvoker implements ToolInvoker {
        private final Capabilities capabilities;
        private final Rejection rejection;
        private final Result result;
        private final List<String> calls = new ArrayList<>();

        StubInvoker(Capabilities capabilities, Rejection rejection, Result result) {
            this.capabilities = capabilities;
            this.rejection = rejection;
            this.result = result;
        }

        @Override
        public Capabilities capabilities() {
            return capabilities;
        }

        @Override
        public Rejection rejection(String tool) {
            return rejection;
        }

        @Override
        public Result invoke(String tool, JsonNode arguments) {
            calls.add(tool);
            return result;
        }
    }

    private static ToolInvoker.Capabilities caps(boolean browserAvailable) {
        return new ToolInvoker.Capabilities(browserAvailable, false, "", false, false);
    }

    private static JsonNode call(String tool, ObjectNode arguments) {
        ObjectNode params = MAPPER.createObjectNode();
        params.put("name", tool);
        params.set("arguments", arguments);
        ObjectNode request = MAPPER.createObjectNode();
        request.put("jsonrpc", "2.0");
        request.put("id", 1);
        request.put("method", "tools/call");
        request.set("params", params);
        return request;
    }

    @Test
    public void toolsCallRunsThroughTheInjectedInvoker() {
        StubInvoker invoker = new StubInvoker(caps(false), null,
                ToolInvoker.Result.ok("hello from stub", false, null, ""));
        ObjectNode arguments = MAPPER.createObjectNode();
        arguments.put("skeletonJson", "{}");
        JsonNode frame = McpProtocol.handle(call(McpToolCatalog.PROMPT, arguments), invoker,
                GovernanceTestSupport.allowAll(GovernanceTestSupport.auditSink()),
                GovernanceTestSupport.context(), null, new ProtocolLimiters());

        assertEquals("执行面必须收到工具名", List.of(McpToolCatalog.PROMPT), invoker.calls);
        JsonNode content = frame.path("result").path("content").path(0);
        assertEquals("结果文本必须来自执行面", "hello from stub", content.path("text").asText());
        assertFalse("未失败的工具结果不带 isError", frame.path("result").path("isError").asBoolean());
    }

    @Test
    public void rejectionShortCircuitsBeforeGovernance() {
        StubInvoker invoker = new StubInvoker(caps(false),
                new ToolInvoker.Rejection(McpProtocol.METHOD_NOT_FOUND, "no provider on classpath"),
                ToolInvoker.Result.ok("should not run", false, null, ""));
        ObjectNode arguments = MAPPER.createObjectNode();
        arguments.put("operation", "ping");
        arguments.put("reference", "r");
        JsonNode frame = McpProtocol.handle(call(McpToolCatalog.CALL_API, arguments), invoker,
                GovernanceTestSupport.allowAll(GovernanceTestSupport.auditSink()),
                GovernanceTestSupport.context(), null, new ProtocolLimiters());

        assertEquals("拒绝码必须原样透传", McpProtocol.METHOD_NOT_FOUND, frame.path("error").path("code").asInt());
        assertEquals("no provider on classpath", frame.path("error").path("message").asText());
        assertTrue("被短路时不得真的执行", invoker.calls.isEmpty());
    }

    @Test
    public void capabilitiesDriveTheAdvertisedToolSurface() {
        JsonNode withBrowser = advertisedTools(caps(true));
        JsonNode withoutBrowser = advertisedTools(caps(false));

        assertTrue("有浏览器宿主时必须广告浏览器工具",
                withBrowser.size() > withoutBrowser.size());
        assertTrue("没有浏览器宿主时不得出现 open_page",
                !withoutBrowser.toString().contains("\"" + McpToolCatalog.OPEN_PAGE + "\""));
        assertTrue("有浏览器宿主时必须出现 open_page",
                withBrowser.toString().contains("\"" + McpToolCatalog.OPEN_PAGE + "\""));
    }

    private static JsonNode advertisedTools(ToolInvoker.Capabilities capabilities) {
        JsonNode frame = McpProtocol.handle(listTools(),
                new StubInvoker(capabilities, null, null),
                GovernanceTestSupport.allowAll(GovernanceTestSupport.auditSink()),
                GovernanceTestSupport.context(), null, new ProtocolLimiters());
        return frame.path("result").path("tools");
    }

    @Test
    public void argumentErrorsFromTheInvokerStayInvalidParams() {
        StubInvoker invoker = new StubInvoker(caps(false), null,
                ToolInvoker.Result.argument("argument 'target' must be a ref"));
        ObjectNode arguments = MAPPER.createObjectNode();
        arguments.put("skeletonJson", "{}");
        JsonNode frame = McpProtocol.handle(call(McpToolCatalog.PROMPT, arguments), invoker,
                GovernanceTestSupport.allowAll(GovernanceTestSupport.auditSink()),
                GovernanceTestSupport.context(), null, new ProtocolLimiters());

        assertEquals(McpProtocol.INVALID_PARAMS, frame.path("error").path("code").asInt());
        assertEquals("argument 'target' must be a ref",
                frame.path("error").path("message").asText());
    }


    private static JsonNode listTools() {
        ObjectNode request = MAPPER.createObjectNode();
        request.put("jsonrpc", "2.0");
        request.put("id", 3);
        request.put("method", "tools/list");
        return request;
    }
}