package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolCallRequest;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolRisk;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.GovernanceState;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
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
                McpResultCallIds.register(frame, request("call-" + index));
            }

            assertTrue("字节闸必须把滞留量压在 32MB 以内，实际=" + McpResultCallIds.retainedBytes(),
                    McpResultCallIds.retainedBytes() <= RETAINED_CAP);
            assertNull("超字节时先淘汰最旧票据", McpResultCallIds.take(frames.get(0)));
            assertEquals("最新票据必须仍在", "call-1", McpResultCallIds.take(frames.get(1)));
        } finally {
            for (JsonNode frame : frames) {
                McpResultCallIds.take(frame);
            }
        }
        assertEquals("全部取走后账本必须归零", 0L, McpResultCallIds.retainedBytes());
    }

    @Test
    public void structuredContentTextCountsTowardsRetainedBytes() {
        //  快照类结果的主要体积在 structuredContent 里：只数 content 会让字节闸形同虚设。
        ObjectNode frame = MAPPER.createObjectNode();
        ObjectNode result = frame.putObject("result");
        result.putArray("content").addObject().put("type", "text").put("text", "ok");
        result.putObject("structuredContent").putObject("snapshot")
                .put("markdown", "y".repeat(1024 * 1024));

        McpResultCallIds.register(frame, request("call-structured"));
        try {
            assertTrue("structuredContent 的文本必须计入滞留量，实际=" + McpResultCallIds.retainedBytes(),
                    McpResultCallIds.retainedBytes() >= 1024 * 1024);
        } finally {
            McpResultCallIds.take(frame);
        }
    }

    @Test
    public void retainedBytesCountUtf8BytesRatherThanChars() {
        ObjectNode frame = MAPPER.createObjectNode();
        ObjectNode result = frame.putObject("result");
        //  1024 个中文（UTF-8 3072 字节，length()=1024）+ 256 个 emoji（UTF-8 1024 字节，length()=512）。
        result.putArray("content").addObject().put("type", "text")
                .put("text", "中".repeat(1024) + "\uD83D\uDE00".repeat(256));
        McpResultCallIds.register(frame, request("call-utf8"));
        try {
            assertTrue("结果帧字节必须按 UTF-8 计，实际=" + McpResultCallIds.retainedBytes(),
                    McpResultCallIds.retainedBytes() >= 4096);
        } finally {
            McpResultCallIds.take(frame);
        }
    }

    @Test
    public void ticketIsReleasedOnlyOnce() {
        JsonNode frame = resultFrame(16);
        McpResultCallIds.register(frame, request("call-once"));

        assertEquals("call-once", McpResultCallIds.take(frame));
        assertNull("同一帧不能重复取走票据", McpResultCallIds.take(frame));
        assertEquals(0L, McpResultCallIds.retainedBytes());
    }

    /**
     * 主循环从 queuedInbound 取帧时必须先扫描控制帧，不能被排队工具调用饿死。
     *
     * <p>工具卡住期间堆积的 tools/call 会把取消/复位/探测挡在队尾；这里把三类控制帧
     * 埋在 64 个业务帧之后，验证它们仍优先出队，且业务帧之间保持 FIFO。</p>
     */
    @Test
    public void controlNotificationIsNotStarvedByQueuedToolCalls() {
        java.util.Deque<JsonNode> queued = new java.util.ArrayDeque<>();
        for (int i = 0; i < McpStdioServer.MAX_QUEUED_INBOUND; i++) {
            queued.addLast(callFrame(i + 100, "tools/call"));
        }
        JsonNode cancel = controlFrame("notifications/cancelled");
        JsonNode reset = controlFrame("pw/inflight/reset");
        JsonNode ping = controlFrame("ping");
        queued.addLast(cancel);
        queued.addLast(reset);
        queued.addLast(ping);

        assertEquals("取消通知必须优先于排队工具调用", cancel, McpStdioServer.takeNextQueued(queued));
        assertEquals("复位控制帧次之", reset, McpStdioServer.takeNextQueued(queued));
        assertEquals("ping 再次之", ping, McpStdioServer.takeNextQueued(queued));
        assertEquals("业务帧之间的 FIFO 顺序不变", 100,
                McpStdioServer.takeNextQueued(queued).path("id").asInt());
        assertEquals(McpStdioServer.MAX_QUEUED_INBOUND - 1, queued.size());
    }

    /**
     * 统一待处理预算超限时必须显式拒绝并回错误帧，不静默丢弃；控制帧不受预算饿死。
     */
    @Test
    public void inboundOverLimitReturnsExplicitRejectionRatherThanSilentDrop() throws Exception {
        InboundQueue.PendingBudget budget = new InboundQueue.PendingBudget();
        for (int i = 0; i < budget.maxPendingBusiness(); i++) {
            assertTrue("预算内业务帧必须准入", budget.tryReserveBusiness());
        }
        assertFalse("超出聚合预算后必须拒绝", budget.tryReserveBusiness());
        budget.releaseBusiness();
        assertTrue("释放后立即恢复准入", budget.tryReserveBusiness());
        for (int i = 0; i <= budget.maxPendingBusiness(); i++) {
            budget.releaseBusiness();
        }
        assertEquals("账本不得为负", 0, budget.businessPending());

        //  端到端：在途调用期间灌入超过共享预算的业务帧，必须收到显式错误帧，且随后到达的
        //  取消控制帧仍能穿透预算把在途调用收掉。
        BlockingPlanHost host = new BlockingPlanHost();
        String previousSchemes = System.getProperty(McpConfig.OUTBOUND_SCHEMES_PROPERTY);
        String previousFileRoots = System.getProperty(McpConfig.OUTBOUND_FILE_ROOTS_PROPERTY);
        System.setProperty(McpConfig.OUTBOUND_SCHEMES_PROPERTY, "http,https,file");
        System.setProperty(McpConfig.OUTBOUND_FILE_ROOTS_PROPERTY, "/fixture.html");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try {
            StringBuilder input = new StringBuilder();
            input.append("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{")
                    .append("\"name\":\"run_plan\",\"arguments\":{\"planJson\":\"{\\\"schemaVersion\\\":1,"
                    + "\\\"planId\\\":\\\"bounds\\\",\\\"scope\\\":{\\\"url\\\":{\\\"allow\\\":[\\\"file:///fixture.html\\\"]}},"
                    + "\\\"steps\\\":[{\\\"action\\\":\\\"NAVIGATE\\\",\\\"params\\\":{\\\"url\\\":\\\"file:///fixture.html\\\"},"
                    + "\\\"scope\\\":{}}]}\",\"targetUrl\":\"file:///fixture.html\"}}}\n");
            for (int i = 0; i < budget.maxPendingBusiness() + 8; i++) {
                input.append("{\"jsonrpc\":\"2.0\",\"id\":").append(100 + i)
                        .append(",\"method\":\"tools/list\"}\n");
            }
            input.append("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\","
                    + "\"params\":{\"requestId\":1}}\n");
            McpStdioServer.run(new ByteArrayInputStream(input.toString().getBytes(StandardCharsets.UTF_8)),
                    new PrintStream(out, true, StandardCharsets.UTF_8),
                    new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                    new SkeletonToolAdapter(), new BrowserToolAdapter(host),
                    GovernanceTestSupport.allowAll(GovernanceTestSupport.auditSink()),
                    GovernanceTestSupport.context(), 10_000L);
        } finally {
            host.release.countDown();
            if (previousSchemes == null) {
                System.clearProperty(McpConfig.OUTBOUND_SCHEMES_PROPERTY);
            } else {
                System.setProperty(McpConfig.OUTBOUND_SCHEMES_PROPERTY, previousSchemes);
            }
            if (previousFileRoots == null) {
                System.clearProperty(McpConfig.OUTBOUND_FILE_ROOTS_PROPERTY);
            } else {
                System.setProperty(McpConfig.OUTBOUND_FILE_ROOTS_PROPERTY, previousFileRoots);
            }
        }
        List<JsonNode> frames = new ArrayList<>();
        for (String line : out.toString(StandardCharsets.UTF_8).split("\n")) {
            if (!line.isBlank()) {
                frames.add(MAPPER.readTree(line));
            }
        }
        assertTrue("超预算必须回显式错误帧而非静默丢弃", frames.stream()
                .anyMatch(frame -> frame.path("error").path("message").asText()
                        .contains("inbound pending budget exceeded")));
        JsonNode cancelled = frames.stream()
                .filter(frame -> frame.path("id").asInt() == 1).findFirst().orElseThrow();
        assertTrue("末尾取消控制帧不得被排队业务帧饿死",
                cancelled.at("/result/content/0/text").asText().contains("cancelled"));
    }

    private static JsonNode callFrame(int id, String method) {
        ObjectNode frame = MAPPER.createObjectNode();
        frame.put("jsonrpc", "2.0");
        frame.put("id", id);
        frame.put("method", method);
        return frame;
    }

    private static JsonNode controlFrame(String method) {
        ObjectNode frame = MAPPER.createObjectNode();
        frame.put("jsonrpc", "2.0");
        frame.put("method", method);
        return frame;
    }

    /** 只用来把调用留在在途状态，以复现业务帧排队。 */
    private static final class BlockingPlanHost implements com.hsbc.cmb.hk.dbb.automation.framework.agent.browser.BrowserToolHost {
        private final java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);

        @Override
        public com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.BrowserCommandChannel open(String url) {
            throw new UnsupportedOperationException("not used");
        }

        @Override
        public void close(com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.BrowserCommandChannel channel) {
        }

        @Override
        public com.hsbc.cmb.hk.dbb.automation.framework.agent.observation.PageObservationProvider observationProvider() {
            return url -> new com.hsbc.cmb.hk.dbb.automation.framework.agent.observation.PageObservation(
                    url, url, List.of(), "stub");
        }

        @Override
        public com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.StepVerificationResult runPlan(
                com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.StepPlan plan, String targetUrl) {
            try {
                release.await(10, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return new com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.StepVerificationResult(List.of());
        }

        @Override
        public void closeAll() {
        }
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
    public void uncPathIsRedactedByLocalOnly() {
        String unc = NlsToolAdapter.localOnly(
                "cannot read \\\\fileserver.corp.local\\share\\requirements\\NLS_login.json");

        assertFalse("UNC 服务器名不得回给模型: " + unc, unc.contains("fileserver.corp.local"));
        assertFalse("UNC 共享与用户目录不得回给模型: " + unc, unc.contains("requirements"));
        assertTrue("目录段需折叠: " + unc, unc.contains("<local>"));
        assertTrue("文件名要保留可定位性: " + unc, unc.contains("NLS_login.json"));
    }

    @Test
    public void apiPathIsNotTreatedAsLocalPath() {
        String api = NlsToolAdapter.localOnly("reload failed for /api/v1/nls/reload");

        assertTrue("无 scheme 的接口路径不是本机路径，折叠了就查不出调用的是哪个端点: " + api,
                api.contains("/api/v1/nls/reload"));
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
