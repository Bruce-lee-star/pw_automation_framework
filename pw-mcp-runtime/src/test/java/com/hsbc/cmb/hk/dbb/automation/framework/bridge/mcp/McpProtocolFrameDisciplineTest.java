package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** JSON-RPC 帧方向纪律：响应帧不得被当作请求回复，缺 method 的请求仍必须是 Invalid Request。 */
public class McpProtocolFrameDisciplineTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static JsonNode handle(String json) throws Exception {
        return McpProtocol.handle(MAPPER.readTree(json), new SkeletonToolAdapter(),
                BrowserToolAdapter.unavailable(), ApiToolAdapter.unavailable(),
                GovernanceTestSupport.allowAll(GovernanceTestSupport.auditSink()),
                GovernanceTestSupport.context(), null, new ProtocolLimiters());
    }

    @Test
    public void doesNotAnswerInboundResponseFrames() throws Exception {
        assertNull("带 result 的响应帧不得被回复",
                handle("{\"jsonrpc\":\"2.0\",\"id\":9,\"result\":{\"ok\":true}}"));
        assertNull("带 error 的响应帧不得被回复",
                handle("{\"jsonrpc\":\"2.0\",\"id\":\"abc\",\"error\":{\"code\":-32000,\"message\":\"x\"}}"));
    }

    @Test
    public void stillRejectsRequestsWithoutMethod() throws Exception {
        JsonNode frame = handle("{\"jsonrpc\":\"2.0\",\"id\":11}");

        assertTrue("缺 method 且不是响应，仍是 Invalid Request", frame != null);
        assertEquals(McpProtocol.INVALID_REQUEST, frame.at("/error/code").asInt());
        assertEquals(11, frame.path("id").asInt());
    }

    @Test
    public void resultWithoutMethodIsNotMistakenForARequest() throws Exception {
        //  method 存在但为空串、同时带 result：仍按响应帧丢弃，不回帧。
        assertNull(handle("{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"\",\"result\":{}}"));
    }
}