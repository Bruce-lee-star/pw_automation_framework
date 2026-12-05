package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.GovernanceAction;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolCallAuditEvent;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolRisk;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.AuditReportCli;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.AuditSummary;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.JsonlAuditSink;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/**
 * 审计汇总契约：口径（ALLOW 才算执行、审批消费、畸形行不猜）、JSON 字段与 CLI 退出码。
 *
 * <p>事件一律用 {@link JsonlAuditSink} 真实写出再读回，避免测试自带一份"想象的" JSON——
 * 读写字段名一旦分叉，手工构造的样本反而会掩盖问题。
 */
public class AuditSummaryContractTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    @Test
    public void summarizesDecisionsOutcomesAndApprovals() throws Exception {
        Path file = folder.newFile("audit.jsonl").toPath();
        JsonlAuditSink sink = new JsonlAuditSink(file);

        sink.write(event("perform_action", "browser-host", ToolRisk.HIGH, GovernanceAction.ALLOW,
                null, true, "", 1_000L, "browser write actions are explicitly allowed by server policy"));
        sink.write(event("perform_action", "browser-host", ToolRisk.HIGH, GovernanceAction.ALLOW,
                null, false, "locator not found", 2_000L, "browser write actions are explicitly allowed by server policy"));
        sink.write(event("perform_action", "browser-host", ToolRisk.HIGH, GovernanceAction.ASK,
                "ap-1", false, "high-risk tool requires out-of-band approval", 3_000L,
                "high-risk tool requires out-of-band approval"));
        sink.write(event("perform_action", "browser-host", ToolRisk.HIGH, GovernanceAction.ALLOW,
                "ap-1", true, "", 4_000L, "approved by one-time grant ap-1"));
        sink.write(event("check", "local-cli", ToolRisk.MEDIUM, GovernanceAction.DENY,
                null, false, "denied: budget exhausted", 5_000L, "denied: budget exhausted"));
        sink.write(event("list_webmcp_tools", "page", ToolRisk.MEDIUM, GovernanceAction.ALLOW,
                null, true, "", 6_000L, "tool risk MEDIUM is within policy"));

        AuditSummary summary = AuditSummary.read(file);

        assertEquals(6L, summary.totalEvents());
        assertEquals(0L, summary.malformedLines());
        assertTrue(summary.clean());
        assertEquals(1, summary.sessionCount());

        assertEquals(Long.valueOf(4L), summary.decisions().get("ALLOW"));
        assertEquals(Long.valueOf(1L), summary.decisions().get("ASK"));
        assertEquals(Long.valueOf(1L), summary.decisions().get("DENY"));
        assertEquals(Long.valueOf(0L), summary.risks().get("CRITICAL"));

        assertEquals("ALLOW 才算执行", 4L, summary.executed());
        assertEquals(3L, summary.succeeded());
        assertEquals(1L, summary.failed());
        assertEquals("ASK 记录的 succeeded=false 不是执行失败", 1L, summary.approvalRequested());
        assertEquals(1L, summary.approvalUsed());

        AuditSummary.ToolCounts perform = summary.tools().get("perform_action");
        assertEquals(4L, perform.calls());
        assertEquals(2L, perform.succeeded());
        assertEquals(1L, perform.failed());
        assertEquals("ASK 与 DENY 都未进入执行，不得并入 failed", 1L, perform.notExecuted());

        AuditSummary.ToolCounts check = summary.tools().get("check");
        assertEquals(1L, check.calls());
        assertEquals(1L, check.notExecuted());

        assertEquals(Long.valueOf(1L), summary.sources().get("page"));
        assertEquals(Long.valueOf(4L), summary.sources().get("browser-host"));
        assertEquals(1_000L, summary.firstTimestampMillis());
        assertEquals(6_000L, summary.lastTimestampMillis());
        assertEquals("待审批的固定提示语不计入失败原因", 2L, summary.failureReasons().size());
        assertEquals(Long.valueOf(1L), summary.failureReasons().get("locator not found"));
        assertEquals(Long.valueOf(1L), summary.failureReasons().get("denied: budget exhausted"));
    }

    @Test
    public void malformedLinesAreCountedNotGuessed() throws Exception {
        Path file = folder.newFile("dirty.jsonl").toPath();
        String content = String.join("\n",
                "{\"tool\":\"check\",\"decision\":\"ALLOW\",\"risk\":\"MEDIUM\",\"succeeded\":true}",
                "not-json{",
                "[1,2,3]",
                "{\"decision\":\"ALLOW\",\"risk\":\"LOW\"}",
                "{\"tool\":\"check\",\"decision\":\"YES\",\"risk\":\"LOW\"}",
                "",
                "");
        Files.writeString(file, content, StandardCharsets.UTF_8);

        AuditSummary summary = AuditSummary.read(file);

        assertEquals("只有一行是合法事件", 1L, summary.totalEvents());
        assertEquals("4 行畸形（含非法 decision 取值），不猜归类", 4L, summary.malformedLines());
        assertFalse(summary.clean());
        assertEquals(1L, summary.decisions().get("ALLOW").longValue());
        assertEquals(0L, summary.decisions().get("DENY").longValue());
    }

    @Test
    public void emptyFileIsZeroEventsNotAnError() throws Exception {
        Path file = folder.newFile("empty.jsonl").toPath();

        AuditSummary summary = AuditSummary.read(file);

        assertEquals(0L, summary.totalEvents());
        assertTrue(summary.clean());
        assertEquals("无事件时不编造时间窗", 0L, summary.firstTimestampMillis());
        assertEquals(0L, summary.executed());
    }

    @Test
    public void missingFileFailsInsteadOfReportingZeroEvents() throws Exception {
        Path file = folder.getRoot().toPath().resolve("absent.jsonl");

        java.nio.file.NoSuchFileException failure = assertThrows(
                java.nio.file.NoSuchFileException.class, () -> AuditSummary.read(file));
        assertTrue(failure.getMessage().contains("absent.jsonl"));
    }

    @Test
    public void jsonOutputIsMachineReadableContract() throws Exception {
        Path file = folder.newFile("json.jsonl").toPath();
        JsonlAuditSink sink = new JsonlAuditSink(file);
        sink.write(event("perform_action", "browser-host", ToolRisk.HIGH, GovernanceAction.ALLOW,
                null, true, "", 1_000L, "allowed"));
        sink.write(event("perform_action", "browser-host", ToolRisk.HIGH, GovernanceAction.ALLOW,
                null, false, "click intercepted by overlay", 2_000L, "allowed"));
        sink.write(event("perform_action", "browser-host", ToolRisk.HIGH, GovernanceAction.ALLOW,
                null, false, "locator not found", 3_000L, "allowed"));

        JsonNode json = MAPPER.readTree(AuditSummary.read(file).toJson(2));

        assertEquals(3, json.at("/events/total").asInt());
        assertEquals(0, json.at("/events/malformed").asInt());
        assertTrue(json.at("/events/clean").asBoolean());
        assertEquals(3, json.at("/outcomes/executed").asInt());
        assertEquals(1, json.at("/outcomes/succeeded").asInt());
        assertEquals(2, json.at("/outcomes/failed").asInt());
        assertEquals("perform_action", json.at("/tools/0/tool").asText());
        assertEquals(0, json.at("/tools/0/notExecuted").asInt());
        assertEquals("TOP N 截断失败原因但保留总类数", 2, json.at("/failureReasons").size());
        assertEquals(2, json.at("/failureReasonKinds").asInt());
        assertFalse("2 类原因都在 TOP 2 内，不应标截断", json.at("/failureReasonsTruncated").asBoolean());
        assertTrue(json.at("/window/firstAt").asText().endsWith("Z"));

        JsonNode narrow = MAPPER.readTree(AuditSummary.read(file).toJson(1));
        assertEquals(1, narrow.at("/failureReasons").size());
        assertEquals("截断后仍要给出总类数，否则读不出漏了多少", 2,
                narrow.at("/failureReasonKinds").asInt());
        assertTrue(narrow.at("/failureReasonsTruncated").asBoolean());
    }

    @Test
    public void cliPrintsReportAndExitsZeroOnCleanFile() throws Exception {
        Path file = folder.newFile("cli.jsonl").toPath();
        new JsonlAuditSink(file).write(event("verify_plan", "local-cli", ToolRisk.LOW,
                GovernanceAction.ALLOW, null, true, "", 1_000L, "allowed"));

        Capture capture = run("--file", file.toString());

        assertEquals(AuditReportCli.EXIT_OK, capture.exit);
        assertTrue(capture.out.contains("审计汇总"));
        assertTrue(capture.out.contains("事件    : 1 条"));
        assertTrue(capture.err.isEmpty());
    }

    @Test
    public void cliExitsDirtyWhenMalformedLinesExist() throws Exception {
        Path file = folder.newFile("dirty-cli.jsonl").toPath();
        Files.writeString(file, "not-json{", StandardCharsets.UTF_8);

        Capture capture = run("--file", file.toString());

        assertEquals(AuditReportCli.EXIT_DIRTY, capture.exit);
        assertTrue("报告仍要产出，破损只体现在退出码与 stderr", capture.out.contains("审计汇总"));
        assertTrue(capture.err.contains("无法解析"));
    }

    @Test
    public void cliRejectsUsageErrorsWithoutTouchingFiles() throws Exception {
        assertEquals(AuditReportCli.EXIT_USAGE, run().exit);
        assertEquals(AuditReportCli.EXIT_USAGE, run("--file").exit);
        assertEquals(AuditReportCli.EXIT_USAGE, run("--file", "a.jsonl", "--top", "0").exit);
        assertEquals(AuditReportCli.EXIT_USAGE, run("--file", "a.jsonl", "--top", "101").exit);
        assertEquals(AuditReportCli.EXIT_USAGE, run("--bogus", "x").exit);
        assertEquals(AuditReportCli.EXIT_OK, run("--help").exit);
    }

    @Test
    public void cliReportsUnreadableFileAsInputError() throws Exception {
        Capture capture = run("--file", folder.getRoot().toPath().resolve("absent.jsonl").toString());

        assertEquals(AuditReportCli.EXIT_INPUT, capture.exit);
        assertTrue(capture.err.contains("无法读取审计文件"));
    }

    @Test
    public void cliJsonFlagEmitsSingleJsonDocument() throws Exception {
        Path file = folder.newFile("cli-json.jsonl").toPath();
        new JsonlAuditSink(file).write(event("check", "local-cli", ToolRisk.MEDIUM,
                GovernanceAction.DENY, null, false, "denied by policy", 1_000L, "denied by policy"));

        Capture capture = run("--file", file.toString(), "--json");

        assertEquals(AuditReportCli.EXIT_OK, capture.exit);
        JsonNode json = MAPPER.readTree(capture.out);
        assertEquals("DENY 不算执行", 0, json.at("/outcomes/executed").asInt());
        assertEquals(1, json.at("/decisions/DENY").asInt());
        assertEquals(1, json.at("/tools/0/notExecuted").asInt());
        assertTrue(capture.err.isEmpty());
    }

    @Test
    public void timeoutIsItsOwnBucketAndNotCountedAsNotExecuted() throws Exception {
        Path file = folder.newFile("timeout.jsonl").toPath();
        new JsonlAuditSink(file).write(event("snapshot", "browser-host", ToolRisk.MEDIUM,
                GovernanceAction.TIMEOUT, null, false, "120000 ms deadline exceeded; result unknown",
                1_000L, "execution deadline exceeded; result unknown"));

        AuditSummary summary = AuditSummary.read(file);

        assertEquals(1L, summary.timedOut());
        assertEquals("超时不算执行", 0L, summary.executed());
        assertEquals("超时不是已知失败", 0L, summary.failed());
        AuditSummary.ToolCounts snapshot = summary.tools().get("snapshot");
        assertEquals(1L, snapshot.calls());
        assertEquals(1L, snapshot.timedOut());
        assertEquals("超时不能读成“没执行”（DENY/ASK 才是）", 0L, snapshot.notExecuted());

        JsonNode json = MAPPER.readTree(summary.toJson(5));
        assertEquals(1, json.at("/outcomes/timedOut").asInt());
        assertEquals(1, json.at("/decisions/TIMEOUT").asInt());
        assertEquals(1, json.at("/tools/0/timedOut").asInt());
    }

    // ------------------------------------------------------------------
    // 装配
    // ------------------------------------------------------------------

    private static ToolCallAuditEvent event(String tool, String source, ToolRisk risk,
                                            GovernanceAction action, String approvalId, boolean succeeded,
                                            String failureReason, long timestamp, String reason) {
        return new ToolCallAuditEvent(UUID.randomUUID().toString(), timestamp, "s1", "u1", tool, source,
                risk, action, reason, approvalId, succeeded, failureReason, 12, 34, 5L, "fp", "rf",
                Map.of("approvalId", approvalId == null ? "" : approvalId));
    }

    private static Capture run(String... args) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int exit;
        try (PrintStream outStream = new PrintStream(out, true, StandardCharsets.UTF_8);
             PrintStream errStream = new PrintStream(err, true, StandardCharsets.UTF_8)) {
            exit = AuditReportCli.run(args, outStream, errStream);
        }
        return new Capture(exit, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }

    private static final class Capture {
        private final int exit;
        private final String out;
        private final String err;

        Capture(int exit, String out, String err) {
            this.exit = exit;
            this.out = out;
            this.err = err;
        }
    }
}
