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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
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
            for (int index = 0; index < 3; index++) {
                JsonNode frame = resultFrame(12 * 1024 * 1024);
                frames.add(frame);
                McpProtocol.registerResultCallId(frame, request("call-" + index));
            }

            assertTrue("字节闸必须把滞留量压在 32MB 以内，实际=" + McpProtocol.retainedResultBytes(),
                    McpProtocol.retainedResultBytes() <= RETAINED_CAP);
            assertNull("超字节时先淘汰最旧票据", McpProtocol.takeResultCallId(frames.get(0)));
            assertEquals("最新票据必须仍在", "call-2", McpProtocol.takeResultCallId(frames.get(2)));
        } finally {
            for (JsonNode frame : frames) {
                McpProtocol.takeResultCallId(frame);
            }
        }
        assertEquals("全部取走后账本必须归零", 0L, McpProtocol.retainedResultBytes());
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
    }

    @Test
    public void unreadableGovernanceStateIsMovedAsideAsEvidence() throws Exception {
        Path dir = Files.createTempDirectory("pw-mcp-gov-state-");
        Path audit = dir.resolve("audit.jsonl");
        Files.writeString(audit, "", StandardCharsets.UTF_8);
        Path state = GovernanceState.stateFile(audit);
        Files.writeString(state, "{not-json", StandardCharsets.UTF_8);

        Path backup = GovernanceState.moveAside(audit);

        assertFalse("原快照必须让位，否则重启仍会读失败", Files.exists(state));
        assertTrue("坏快照要改名留证而不是删除", Files.exists(backup));
        assertTrue("备份名要能看出是坏快照: " + backup.getFileName(),
                backup.getFileName().toString().contains(".corrupt-"));
        assertNull("改名后按首次启动处理", GovernanceState.read(audit));
    }
}