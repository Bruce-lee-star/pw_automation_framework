package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.AgentGovernanceHarness;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.GovernanceAction;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.GovernanceDecision;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolCallAuditEvent;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolCallRequest;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolRisk;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/** stdio 帧协议契约：帧纯净、notification 静默、错误码与工具目录边界。 */
public class McpStdioServerTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    public void initializeReturnsProtocolVersionAndCapabilities() throws Exception {
        JsonNode frame = one("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\","
                + "\"params\":{\"protocolVersion\":\"2024-11-05\"}}");

        assertEquals("老客户端请求的版本必须被回显（不必为新服务端改配置）",
                "2024-11-05", frame.at("/result/protocolVersion").asText());
        assertTrue(frame.at("/result/capabilities/tools").isObject());
        assertEquals("pw-agent-driver-mcp", frame.at("/result/serverInfo/name").asText());
        assertEquals("1", frame.at("/id").asText());
        assertTrue("桥只做协议与门禁，必须明示零 LLM 调用",
                frame.at("/result/instructions").asText().toLowerCase().contains("never calls an llm"));
    }

    @Test
    public void initializeNegotiatesProtocolVersion() throws Exception {
        JsonNode latest = one("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\","
                + "\"params\":{\"protocolVersion\":\"2025-11-25\"}}");
        JsonNode unsupported = one("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"initialize\","
                + "\"params\":{\"protocolVersion\":\"2099-01-01\"}}");
        JsonNode missing = one("{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"initialize\"}");

        assertEquals("2025-11-25", latest.at("/result/protocolVersion").asText());
        assertEquals("不兼容时回退到服务端自己的版本（不静默降级到旧版）",
                McpProtocol.PROTOCOL_VERSION, unsupported.at("/result/protocolVersion").asText());
        assertEquals("未声明时回退到服务端自己的版本",
                McpProtocol.PROTOCOL_VERSION, missing.at("/result/protocolVersion").asText());
        assertEquals(McpProtocol.SUPPORTED_PROTOCOL_VERSIONS.get(0), McpProtocol.PROTOCOL_VERSION);
    }

    @Test
    public void toolsListExposesApprovedToolsOnly() throws Exception {
        JsonNode frame = one("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}");
        JsonNode tools = frame.at("/result/tools");
        assertTrue(tools.isArray());
        Set<String> names = new LinkedHashSet<>();
        for (JsonNode tool : tools) {
            names.add(tool.at("/name").asText());
            assertEquals("inputSchema 必须拒绝额外参数（防路径/白名单注入）",
                    false, tool.at("/inputSchema/additionalProperties").asBoolean(true));
            JsonNode properties = tool.at("/inputSchema/properties");
            for (String forbidden : List.of("origins", "sources", "out", "features", "keepValues")) {
                assertFalse("不得暴露参数: " + forbidden, properties.has(forbidden));
            }
        }
        assertEquals(Set.of("prompt", "check", "analyze_requirement", "plan_requirement", "verify_plan"), names);
        assertFalse("impact 不得出现在 tools/list", names.contains("impact"));
    }

    @Test
    public void toolsCarryAnnotationsAndActionEnum() throws Exception {
        JsonNode tools = MAPPER.valueToTree(McpToolCatalog.tools(true));
        JsonNode prompt = null;
        JsonNode perform = null;
        JsonNode openPage = null;
        JsonNode webCall = null;
        for (JsonNode tool : tools) {
            switch (tool.at("/name").asText()) {
                case "analyze_requirement" -> prompt = tool;
                case "perform_action" -> perform = tool;
                case "open_page" -> openPage = tool;
                case "call_webmcp_tool" -> webCall = tool;
                default -> { }
            }
        }
        assertNotNull(prompt);
        assertNotNull(perform);
        assertNotNull(openPage);
        assertNotNull(webCall);
        assertTrue("只读工具必须标 readOnlyHint，客户端才能自动放行",
                prompt.at("/annotations/readOnlyHint").asBoolean(false));
        assertFalse("analyze_requirement 不写任何文件，不得标 destructiveHint",
                prompt.at("/annotations/destructiveHint").asBoolean(true));
        assertFalse("写工具不得谎报 readOnlyHint",
                perform.at("/annotations/readOnlyHint").asBoolean(true));
        assertTrue("写工具必须声明破坏性",
                perform.at("/annotations/destructiveHint").asBoolean(false));
        assertFalse("open_page 会改变会话并访问网络，不得标只读",
                openPage.at("/annotations/readOnlyHint").asBoolean(true));
        assertTrue("页面工具可能有副作用，不得标幂等",
                webCall.at("/annotations/destructiveHint").asBoolean(false));
        assertFalse("页面工具可能有副作用，不得标幂等",
                webCall.at("/annotations/idempotentHint").asBoolean(true));
        JsonNode actionEnum = perform.at("/inputSchema/properties/action/enum");
        assertTrue("action 必须给枚举，模型拼错可在 schema 层拒掉", actionEnum.isArray());
        assertEquals(6, actionEnum.size());
        assertTrue("枚举必须与浏览器白名单一致",
                MAPPER.writeValueAsString(actionEnum).contains("ASSERT_VISIBLE")
                        && MAPPER.writeValueAsString(actionEnum).contains("CLICK"));
    }

    @Test
    public void utf8BomOnFirstFrameDoesNotBreakHandshake() throws Exception {
        List<JsonNode> frames = exchange(
                "\uFEFF{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\"}",
                "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}");

        assertEquals(2, frames.size());
        assertFalse("带 BOM 的 initialize 首帧不得回 parse error", frames.get(0).has("error"));
        assertEquals("无 params 的 initialize 也回服务端版本",
                McpProtocol.PROTOCOL_VERSION,
                frames.get(0).at("/result/protocolVersion").asText());
    }

    @Test
    public void notificationDoesNotProduceFrame() throws Exception {
        assertTrue(exchange("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}")
                .isEmpty());
    }

    @Test
    public void unknownMethodAndMalformedJsonProduceRpcErrors() throws Exception {
        List<JsonNode> frames = exchange(
                "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"nope\"}",
                "not json at all",
                "[1,2,3]");

        assertEquals(3, frames.size());
        assertEquals(McpProtocol.METHOD_NOT_FOUND, frames.get(0).at("/error/code").asInt());
        assertEquals(McpProtocol.PARSE_ERROR, frames.get(1).at("/error/code").asInt());
        assertEquals(McpProtocol.PARSE_ERROR, frames.get(2).at("/error/code").asInt());
        assertEquals("2.0", frames.get(0).at("/jsonrpc").asText());
    }

    @Test
    public void capabilityProbesAndPingAreServedWithoutFramesLeaking() throws Exception {
        List<JsonNode> frames = exchange(
                "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"ping\"}",
                "{\"jsonrpc\":\"2.0\",\"id\":5,\"method\":\"resources/list\"}",
                "{\"jsonrpc\":\"2.0\",\"id\":6,\"method\":\"prompts/list\"}");

        assertEquals(3, frames.size());
        assertTrue(frames.get(0).at("/result").isObject());
        assertTrue(frames.get(1).at("/result/resources").isArray());
        assertTrue(frames.get(2).at("/result/prompts").isArray());
    }

    @Test
    public void oversizedFrameIsRejectedBeforeJsonParsing() throws Exception {
        String huge = "x".repeat(McpBoundaries.MAX_FRAME_CHARS + 1);
        List<JsonNode> frames = exchange(
                huge,
                "{\"jsonrpc\":\"2.0\",\"id\":9,\"method\":\"ping\"}");

        assertEquals("超长帧不读进 JSON 解析器，但仍要回一帧错误", 2, frames.size());
        assertEquals(McpProtocol.INVALID_REQUEST, frames.get(0).at("/error/code").asInt());
        assertTrue(frames.get(0).at("/error/message").asText().contains("frame exceeds"));
        assertTrue("超限行之后的正常帧不能被吞掉", frames.get(1).at("/result").isObject());
    }

    /**
     * 工具调用卡住时读循环不能被拖死：ping 仍要回帧，卡住的那次调用回超时错误并写审计。
     *
     * <p>用阻塞的治理器模拟"工具执行很慢"（真实浏览器不可在单测里可靠地卡住），
     * 并把 deadline 设到 300ms 让测试快速返回。</p>
     */
    @Test
    public void slowToolCallIsCancelledWithoutInterruptAndBlockedByCircuitBreaker() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch lateAudited = new CountDownLatch(1);
        List<ToolCallAuditEvent> audits = new CopyOnWriteArrayList<>();
        AgentGovernanceHarness slow = new AgentGovernanceHarness() {
            @Override
            public GovernanceDecision decide(ToolCallRequest request) {
                entered.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    throw new IllegalStateException("worker must not be interrupted on timeout", e);
                }
                return GovernanceDecision.deny("late result");
            }

            @Override
            public void audit(ToolCallAuditEvent event) {
                audits.add(event);
                if ("true".equals(event.metadata().get("lateCompletion"))) {
                    lateAudited.countDown();
                }
            }
        };
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        String input = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"check\",\"arguments\":{}}}\n"
                + "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"ping\"}\n"
                + "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"check\",\"arguments\":{}}}\n";
        int handled = McpStdioServer.run(
                new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)),
                new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                new SkeletonToolAdapter(), BrowserToolAdapter.unavailable(), slow,
                GovernanceTestSupport.context(), 200L);

        List<JsonNode> frames = new ArrayList<>();
        for (String line : out.toString(StandardCharsets.UTF_8).split("\n")) {
            if (!line.isBlank()) {
                frames.add(MAPPER.readTree(line));
            }
        }
        assertTrue("治理器必须真的进入阻塞", entered.await(2, TimeUnit.SECONDS));
        assertEquals("卡住的工具 + ping + 熔断回帧", 3, handled);
        assertEquals(3, frames.size());
        assertEquals(McpProtocol.INTERNAL_ERROR, frames.get(0).at("/error/code").asInt());
        assertTrue("超时审计必须声明结果未知",
                frames.get(0).at("/error/message").asText().contains("result unknown"));
        assertTrue("ping 不能被卡住的工具拖死", frames.get(1).at("/result").isObject());
        assertTrue("在途调用未结束时第二次调用必须立即失败",
                frames.get(2).at("/error/message").asText().contains("still running"));
        assertEquals("超时事件先写入", 1, audits.size());
        assertEquals("true", audits.get(0).metadata().get("resultUnknown"));
        assertEquals("超时不得写成 DENY（DENY 断言动作没发生）",
                GovernanceAction.TIMEOUT, audits.get(0).decision());
        assertEquals("风险等级取工具实际等级，不写死 CRITICAL",
                ToolRisk.MEDIUM, audits.get(0).risk());

        release.countDown();
        assertTrue("worker 迟到完成仍要写真实审计", lateAudited.await(2, TimeUnit.SECONDS));
        assertEquals(2, audits.size());
        assertEquals("true", audits.get(1).metadata().get("lateCompletion"));
    }

    /**
     * worker 永不返回时，{@code inFlight} 不能把桥永久卡死：显式 reset 后必须能换新 worker 继续服务。
     */
    @Test
    public void wedgedCallCanBeResetAndNewCallsRunOnAFreshWorker() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        AgentGovernanceHarness harness = new AgentGovernanceHarness() {
            @Override
            public GovernanceDecision decide(ToolCallRequest request) {
                if (calls.incrementAndGet() == 1) {
                    entered.countDown();
                    try {
                        release.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                return GovernanceDecision.deny("denied by test");
            }

            @Override
            public void audit(ToolCallAuditEvent event) {
            }
        };
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        String input = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"check\",\"arguments\":{}}}\n"
                + "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"check\",\"arguments\":{}}}\n"
                + "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"pw/inflight/reset\"}\n"
                + "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"check\",\"arguments\":{}}}\n";
        int handled = McpStdioServer.run(
                new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)),
                new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                new SkeletonToolAdapter(), BrowserToolAdapter.unavailable(), harness,
                GovernanceTestSupport.context(), 150L);

        List<JsonNode> frames = new ArrayList<>();
        for (String line : out.toString(StandardCharsets.UTF_8).split("\n")) {
            if (!line.isBlank()) {
                frames.add(MAPPER.readTree(line));
            }
        }
        assertTrue("治理器必须真的进入阻塞", entered.await(2, TimeUnit.SECONDS));
        assertEquals(4, handled);
        assertEquals(4, frames.size());
        assertTrue("第一次调用超时", frames.get(0).at("/error/message").asText()
                .contains("result unknown"));
        assertTrue("未复位时后续调用立即熔断",
                frames.get(1).at("/error/message").asText().contains("still running"));
        assertTrue("复位要报告是否真的放弃了一个在途调用",
                frames.get(2).at("/result/reset").asBoolean());
        assertTrue("复位后必须能继续调用，而不是只能重启桥",
                frames.get(3).has("result"));

        release.countDown();
    }

    @Test
    public void everyStdoutLineIsExactlyOneJsonFrame() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        String input = String.join("\n", List.of(
                "{\"jsonrpc\":\"2.0\",\"id\":\"a\",\"method\":\"tools/list\"}",
                "",
                "{\"jsonrpc\":\"2.0\",\"id\":\"b\",\"method\":\"ping\"}")) + "\n";
        int handled = McpStdioServer.run(
                new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)),
                new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8));

        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(2, handled);
        int lines = 0;
        for (String line : stdout.split("\n")) {
            if (line.isBlank()) {
                continue;
            }
            lines++;
            JsonNode frame = MAPPER.readTree(line);
            assertNotNull("stdout 出现非 JSON 行: " + line, frame);
            assertTrue(frame.isObject());
            assertEquals("2.0", frame.at("/jsonrpc").asText());
        }
        assertEquals(handled, lines);
    }

    // ------------------------------------------------------------------
    // 夹具
    // ------------------------------------------------------------------

    private static JsonNode one(String request) throws Exception {
        List<JsonNode> frames = exchange(request);
        assertEquals(1, frames.size());
        return frames.get(0);
    }

    private static List<JsonNode> exchange(String... requests) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        String input = String.join("\n", requests) + "\n";
        int handled = McpStdioServer.run(
                new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)),
                new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8));
        List<JsonNode> frames = new ArrayList<>();
        for (String line : out.toString(StandardCharsets.UTF_8).split("\n")) {
            if (!line.isBlank()) {
                frames.add(MAPPER.readTree(line));
            }
        }
        assertEquals("回帧数必须与 handled 一致", handled, frames.size());
        return frames;
    }
}
