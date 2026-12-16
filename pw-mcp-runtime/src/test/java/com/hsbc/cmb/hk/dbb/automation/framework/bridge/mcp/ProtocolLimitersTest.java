package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.GovernanceContext;
import org.junit.Test;

import java.util.concurrent.atomic.AtomicLong;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * 限流窗口的作用域契约：窗口跟着桥实例走，不跟着 JVM 走。
 *
 * <p>改造前两只限流器是 {@code static final}：同一 JVM 里的第二个桥会继承第一个的配额，
 * 于是一批拒绝被静默折叠在“别人”的窗口里。这里用同一只可控时钟证明两件事——
 * 窗口确实按实例隔离，且协议层真的用调用方注进来的那只窗口写证据。</p>
 */
public class ProtocolLimitersTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final class StubInvoker implements ToolInvoker {
        @Override
        public Capabilities capabilities() {
            return new Capabilities(false, false, "", false, false);
        }

        @Override
        public Rejection rejection(String tool) {
            return null;
        }

        @Override
        public Result invoke(String tool, JsonNode arguments) {
            return Result.ok("unused", false, null, "");
        }
    }

    private static JsonNode unknownToolCall(String tool, int id) {
        ObjectNode params = MAPPER.createObjectNode();
        params.put("name", tool);
        params.set("arguments", MAPPER.createObjectNode());
        ObjectNode request = MAPPER.createObjectNode();
        request.put("jsonrpc", "2.0");
        request.put("id", id);
        request.put("method", "tools/call");
        request.set("params", params);
        return request;
    }

    /** 窗口是实例属性：耗尽 A 的配额不能影响 B。 */
    @Test
    public void windowsAreScopedToTheirOwner() {
        AtomicLong clock = new AtomicLong(1_000L);
        ProtocolLimiters a = new ProtocolLimiters(clock::get);
        ProtocolLimiters b = new ProtocolLimiters(clock::get);

        for (int i = 0; i < McpProtocol.AuditLimiter.MAX_PER_CATEGORY; i++) {
            assertTrue(a.validation().acquire("unknown-tool").audited());
        }
        McpProtocol.AuditLimiter.Acquisition exhausted = a.validation().acquire("unknown-tool");
        assertFalse("第 65 条起进入抑制", exhausted.audited());
        assertEquals("首条抑制必须交代折叠量", 1L, exhausted.suppressed());

        McpProtocol.AuditLimiter.Acquisition fresh = b.validation().acquire("unknown-tool");
        assertTrue("另一个实例的窗口必须还是空的", fresh.audited());
        assertEquals("干净的窗口不该有折叠量", 0L, fresh.suppressed());
        assertFalse("干净窗口不需要补汇总", fresh.summary());
    }

    /** 协议层把校验拒绝写进调用方注入的那只窗口。 */
    @Test
    public void protocolWritesValidationEvidenceIntoTheInjectedWindow() {
        GovernanceTestSupport.ListAuditSink sink = GovernanceTestSupport.auditSink();
        GovernanceContext context = GovernanceTestSupport.context();
        ProtocolLimiters first = new ProtocolLimiters(new AtomicLong()::get);

        int attempts = McpProtocol.AuditLimiter.MAX_PER_CATEGORY + 1;
        for (int i = 0; i < attempts; i++) {
            JsonNode frame = McpProtocol.handle(unknownToolCall("pw/no-such-tool", i),
                    new StubInvoker(), GovernanceTestSupport.allowAll(sink), context, null, first);
            assertEquals("拒绝码不因限流而改变",
                    McpProtocol.INVALID_PARAMS, frame.path("error").path("code").asInt());
        }
        int afterFirst = sink.events().size();
        assertEquals("64 条明细 + 1 条汇总",
                McpProtocol.AuditLimiter.MAX_PER_CATEGORY + 1, afterFirst);

        ProtocolLimiters second = new ProtocolLimiters(new AtomicLong()::get);
        McpProtocol.handle(unknownToolCall("pw/no-such-tool", 999),
                new StubInvoker(), GovernanceTestSupport.allowAll(sink), context, null, second);
        assertEquals("第二个实例的第一条拒绝必须逐条留证，不能落进别人的抑制窗口",
                afterFirst + 1, sink.events().size());
    }
}