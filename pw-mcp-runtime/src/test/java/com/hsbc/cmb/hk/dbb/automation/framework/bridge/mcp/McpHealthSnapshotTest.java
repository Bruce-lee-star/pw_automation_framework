package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * {@code pw/health} 的契约：无需 initialize 就能读、只读、字段齐全且类型固定。
 *
 * <p>这几条断言的作用不是"跑通"，而是锁住三件事：①启动失败现场仍能取断面（不要求握手）；
 * ②断面不会改变任何状态（连读两次结果一致、不影响后续调用）；③字段名与类型是运维脚本的接口，
 * 改它等于破接口，必须被单测挡住。</p>
 */
public class McpHealthSnapshotTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static List<JsonNode> exchange(String... requests) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        String input = String.join("\n", requests) + "\n";
        McpStdioServer.run(
                new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)),
                new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8));
        List<JsonNode> frames = new ArrayList<>();
        for (String line : out.toString(StandardCharsets.UTF_8).split("\n")) {
            if (!line.isBlank()) {
                frames.add(MAPPER.readTree(line));
            }
        }
        return frames;
    }

    @Test
    public void healthAnswersBeforeInitialize() throws Exception {
        List<JsonNode> frames = exchange("{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"pw/health\"}");

        assertEquals("健康断面必须回一帧", 1, frames.size());
        JsonNode result = frames.get(0).path("result");
        assertEquals(7, frames.get(0).path("id").asInt());
        assertTrue("桥空闲时 ok 必须为 true", result.path("ok").asBoolean());
        assertEquals(McpProtocol.PROTOCOL_VERSION, result.path("protocolVersion").asText());
        assertEquals("pw/health 未跑关停链之前应仍是 RUNNING",
                "RUNNING", result.path("lifecycle").path("status").asText());
    }

    @Test
    public void healthExposesThreadQueueAndMetricsSections() throws Exception {
        List<JsonNode> frames = exchange("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"pw/health\"}");
        JsonNode result = frames.get(0).path("result");

        //  字段是脚本接口：少一个就说明有人改了断面结构，必须让门禁红。
        assertTrue(result.path("lifecycle").has("ownedThreads"));
        assertTrue(result.path("lifecycle").has("aliveThreads"));
        assertTrue(result.path("threads").has("workerThreads"));
        assertTrue(result.path("inflight").has("busy"));
        assertTrue(result.path("inflight").has("tool"));
        assertTrue(result.path("inflight").has("elapsedMillis"));
        assertTrue(result.path("queues").has("inbound"));
        assertTrue(result.path("queues").has("outboundProgress"));
        assertTrue(result.path("queues").has("outboundControl"));
        assertTrue(result.path("queues").has("outboundDeferred"));
        assertTrue(result.path("metrics").isTextual());
        assertTrue("空闲时不应有在途调用", result.path("inflight").path("busy").isBoolean());
    }

    @Test
    public void healthIsReadOnly() throws Exception {
        List<JsonNode> frames = exchange(
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"pw/health\"}",
                "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"pw/health\"}");

        assertEquals("两次查询各回一帧", 2, frames.size());
        JsonNode first = frames.get(0).path("result");
        JsonNode second = frames.get(1).path("result");
        //  只读：状态类字段不许因为"被查了一次"而变化。
        assertEquals(first.path("lifecycle").path("status").asText(),
                second.path("lifecycle").path("status").asText());
        assertEquals(first.path("inflight").path("busy").asBoolean(),
                second.path("inflight").path("busy").asBoolean());
        //  metrics 复用既有单行口径（workers/inbound/audit/...），不另造计数器。
        String summary = second.path("metrics").asText();
        assertTrue("metrics 必须带 workers 断面: " + summary, summary.contains("workers="));
        assertTrue("metrics 必须带 inbound 深度: " + summary, summary.contains("inbound="));
    }
}