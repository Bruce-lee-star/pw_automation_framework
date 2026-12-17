package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolCallRequest;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolRisk;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.GovernanceState;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** 资源上界与"本机信息不出域"的契约：帧滞留、诊断文案、治理快照留证。 */
public class McpResourceBoundsContractTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final long RETAINED_CAP = 32L * 1024 * 1024;

    private static JsonNode resultFrame(int textBytes) {
        ObjectNode frame = MAPPER.createObjectNode();
        ObjectNode result = frame.putObject("result");
        ArrayNode content = result.putArray("content");
        content.addObject().put("type", "text").put("text", "x".repeat(textBytes));
        return frame;
    }

    private static ToolCallRequest request(String callId) {
        return new ToolCallRequest("check", "test", ToolRisk.LOW, "s", "u", Map.of("_callId", callId), Map.of());
    }

    @Test
    public void evictsOldestTicketsWhenRetainedBytesExceedTheCap() {
        List<JsonNode> frames = new ArrayList<>();
        try {
            //  两帧各 17MB：登记第二帧时 34MB 超闸，最旧那条必须让位（峰值滞留 17MB，别把堆压给同 JVM 的其他用例）。
            for (int index = 0; index < 2; index++) {
                JsonNode frame = resultFrame(17 * 1024 * 1024);
                frames.add(frame);
                McpProtocol.registerResultCallId(frame, request("call-" + index));
            }

            assertTrue("字节闸必须把滞留量压在 32MB 以内，实际=" + McpProtocol.retainedResultBytes(),
                    McpProtocol.retainedResultBytes() <= RETAINED_CAP);
            assertNull("超字节时先淘汰最旧票据", McpProtocol.takeResultCallId(frames.get(0)));
            assertEquals("最新票据必须仍在", "call-1", McpProtocol.takeResultCallId(frames.get(1)));
        } finally {
            for (JsonNode frame : frames) {
                McpProtocol.takeResultCallId(frame);
            }
        }
        assertEquals("全部取走后账本必须归零", 0L, McpProtocol.retainedResultBytes());
    }

    @Test
    public void structuredContentTextCountsTowardsRetainedBytes() {
        //  快照类结果的主要体积在 structuredContent 里：只数 content 会让字节闸形同虚设。
        ObjectNode frame = MAPPER.createObjectNode();
        ObjectNode result = frame.putObject("result");
        result.putArray("content").addObject().put("type", "text").put("text", "ok");
        result.putObject("structuredContent").putObject("snapshot")
                .put("markdown", "y".repeat(1024 * 1024));

        McpProtocol.registerResultCallId(frame, request("call-structured"));
        try {
            assertTrue("structuredContent 的文本必须计入滞留量，实际=" + McpProtocol.retainedResultBytes(),
                    McpProtocol.retainedResultBytes() >= 1024 * 1024);
        } finally {
            McpProtocol.takeResultCallId(frame);
        }
    }

    @Test
    public void retainedBytesCountUtf8BytesRatherThanChars() {
        ObjectNode frame = MAPPER.createObjectNode();
        ObjectNode result = frame.putObject("result");
        //  1024 个中文（UTF-8 3072 字节，length()=1024）+ 256 个 emoji（UTF-8 1024 字节，length()=512）。
        result.putArray("content").addObject().put("type", "text")
                .put("text", "中".repeat(1024) + "\uD83D\uDE00".repeat(256));
        McpProtocol.registerResultCallId(frame, request("call-utf8"));
        try {
            assertTrue("结果帧字节必须按 UTF-8 计，实际=" + McpProtocol.retainedResultBytes(),
                    McpProtocol.retainedResultBytes() >= 4096);
        } finally {
            McpProtocol.takeResultCallId(frame);
        }
    }

    @Test
    public void ticketIsReleasedOnlyOnce() {
        JsonNode frame = resultFrame(16);
        McpProtocol.registerResultCallId(frame, request("call-once"));

        assertEquals("call-once", McpProtocol.takeResultCallId(frame));
        assertNull("同一帧不能重复取走票据", McpProtocol.takeResultCallId(frame));
        assertEquals(0L, McpProtocol.retainedResultBytes());
    }

    @Test
    public void diagnosticsReturnedToTheModelDoNotCarryLocalPaths() {
        String windows = NlsToolAdapter.localOnly(
                "no *.json under C:\\Users\\dev\\requirements\\nls");
        String posix = NlsToolAdapter.localOnly(
                "conflict: /home/dev/project/requirements/a.json vs /home/dev/project/requirements/b.json");

        assertFalse("Windows 绝对路径不得回给模型: " + windows, windows.contains("C:\\Users"));
        assertFalse("POSIX 绝对路径不得回给模型: " + posix, posix.contains("/home/dev"));
        assertTrue("原因文本要保留可读性: " + windows, windows.contains("<local>"));
        assertTrue("文件名要保留可定位性: " + posix, posix.contains("b.json"));

        String url = NlsToolAdapter.localOnly("reload failed for https://nls.example.com/v1/a/b");
        assertTrue("URL 不是本机路径，折叠了就查不出调的是哪个地址: " + url,
                url.contains("https://nls.example.com/v1/a/b"));
    }

    @Test
    public void unreadableGovernanceStateIsMovedAsideAsEvidence() throws Exception {
        Path dir = Files.createTempDirectory("pw-mcp-gov-state-");
        Path audit = dir.resolve("audit.jsonl");
        Files.writeString(audit, "", StandardCharsets.UTF_8);
        Path state = GovernanceState.stateFile(audit);
        Files.writeString(state, "{not-json", StandardCharsets.UTF_8);

        //  requireNonNull 同时也是给静态分析看的"已判空"，只写 JUnit 断言它认不出来。
        Path backup = Objects.requireNonNull(GovernanceState.moveAside(audit), "坏快照必须给出留证路径");

        assertFalse("原快照必须让位，否则重启仍会读失败", Files.exists(state));
        assertTrue("坏快照要改名留证而不是删除", Files.exists(backup));
        //  Path.getFileName() 声明可返回 null，先钉住再断言：静态分析认这种情况，人的读法也更直。
        String backupName = Objects.requireNonNull(backup.getFileName(), "备份路径必须带文件名").toString();
        assertTrue("备份名要能看出是坏快照: " + backupName, backupName.contains(".corrupt-"));
        assertNull("改名后按首次启动处理", GovernanceState.read(audit));
    }
}
