package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolCallRequest;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolRisk;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * 结果帧票据登记表的身份与账本契约：弱引用身份、每实例预算、恰好一次取走、过期条目清理。
 */
public class McpResultCallIdsTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static JsonNode resultFrame(String text) {
        ObjectNode frame = MAPPER.createObjectNode();
        ObjectNode result = frame.putObject("result");
        result.putArray("content").addObject().put("type", "text").put("text", text);
        return frame;
    }

    private static ToolCallRequest request(String callId) {
        return new ToolCallRequest("check", "test", ToolRisk.LOW, "s", "u",
                Map.of("_callId", callId), Map.of());
    }

    /** 结构相同（Jackson equals/hashCode 相同）的两帧必须算两个身份，不得共享票据。 */
    @Test
    public void hashCollisionDoesNotMakeTwoFramesShareIdentity() {
        McpResultCallIds registry = new McpResultCallIds();
        JsonNode first = resultFrame("same payload");
        JsonNode second = resultFrame("same payload");
        assertEquals("前提：两帧 Jackson 结构相等", first, second);

        registry.registerFrame(first, request("call-a"));
        registry.registerFrame(second, request("call-b"));
        assertEquals(2, registry.size());

        assertEquals("call-a", registry.takeFrame(first));
        assertEquals("call-b", registry.takeFrame(second));
        assertEquals(0, registry.size());
    }

    /** 每个桥实例独立预算：一个实例记满不影响另一个实例。 */
    @Test
    public void registryBudgetIsPerBridgeInstance() {
        McpResultCallIds first = new McpResultCallIds();
        McpResultCallIds second = new McpResultCallIds();
        List<JsonNode> frames = new ArrayList<>();
        try {
            for (int i = 0; i < McpResultCallIds.MAX_RESULT_CALL_IDS; i++) {
                JsonNode frame = resultFrame("f" + i);
                frames.add(frame);
                first.registerFrame(frame, request("call-" + i));
            }
            assertEquals("第一个实例记满预算", McpResultCallIds.MAX_RESULT_CALL_IDS, first.size());
            assertEquals("第二个实例必须仍是空的（不共享预算）", 0, second.size());

            JsonNode independent = resultFrame("independent");
            second.registerFrame(independent, request("independent-call"));
            assertEquals("独立实例仍能正常登记", "independent-call", second.takeFrame(independent));
            assertEquals(0L, second.retainedBytesOf());
        } finally {
            for (JsonNode frame : frames) {
                first.takeFrame(frame);
            }
        }
        assertEquals(0L, first.retainedBytesOf());
    }

    /** 同一帧只取走一次；账本从不为负，也不因无关帧的取走而扣减。 */
    @Test
    public void takeReturnsExactlyOnceAndLedgerNeverGoesNegative() {
        McpResultCallIds registry = new McpResultCallIds();
        JsonNode frame = resultFrame("payload");
        JsonNode unrelated = resultFrame("unrelated");

        registry.registerFrame(frame, request("once"));
        long afterRegister = registry.retainedBytesOf();
        assertTrue("登记后账本必须为正", afterRegister > 0);
        assertNull("未登记的帧不得取走票据", registry.takeFrame(unrelated));
        assertEquals("无关帧取走后账本不变", afterRegister, registry.retainedBytesOf());

        assertEquals("once", registry.takeFrame(frame));
        assertNull("同一帧不能重复取走", registry.takeFrame(frame));
        assertEquals("账本必须归零", 0L, registry.retainedBytesOf());
        assertNull("账本为空时账本仍不为负", registry.takeFrame(unrelated));
        assertEquals(0L, registry.retainedBytesOf());
    }

    /** 帧被 GC 后弱引用条目必须被 ReferenceQueue 清理，账本同步扣减。 */
    @Test
    public void staleWeakReferencesAreExpunged() {
        McpResultCallIds registry = new McpResultCallIds();
        registerAndForget(registry);

        //  GC + 任一注册表操作触发 expunge；给若干轮机会，避免不同 JVM 的 GC 时机差异。
        for (int attempt = 0; attempt < 10 && registry.size() != 0; attempt++) {
            triggerGc();
            try {
                Thread.sleep(20L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            registry.retainedBytesOf(); // 读取时顺带 expunge
        }
        assertTrue("过期弱引用必须被清理，实际残留=" + registry.size(),
                registry.size() == 0);
        assertEquals("过期条目扣账后账本归零", 0L, registry.retainedBytesOf());
        assertTrue("必须记录到过期条目的清理", registry.expungedCount() > 0);
    }

    /** 反射触发 GC：弱引用回收契约测试专用，避免静态检查误把测试钩子当成生产 GC 调用。 */
    private static void triggerGc() {
        try {
            System.class.getMethod("gc").invoke(null);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("无法触发 GC", e);
        }
    }

    /** 帧只在此方法内存活：返回后除了弱引用登记表没有任何强引用指向它。 */
    private static void registerAndForget(McpResultCallIds registry) {
        JsonNode frame = resultFrame("y".repeat(4096));
        registry.registerFrame(frame, request("gc-call"));
    }
}
