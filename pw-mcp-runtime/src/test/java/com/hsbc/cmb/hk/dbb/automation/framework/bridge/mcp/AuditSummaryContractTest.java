package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.GovernanceAction;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolCallAuditEvent;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolRisk;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.AuditJson;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.AuditReportCli;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.AuditSummary;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.JsonlAuditSink;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.McpGovernanceConfig;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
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

    private String previousChainKey;
    private String previousAnchorDir;

    @Before
    public void isolateChainKey() {
        previousChainKey = System.getProperty(McpGovernanceConfig.AUDIT_CHAIN_KEY_FILE_PROPERTY);
        System.setProperty(McpGovernanceConfig.AUDIT_CHAIN_KEY_FILE_PROPERTY,
                folder.getRoot().toPath().resolve("audit.chain.key").toString());
        previousAnchorDir = System.getProperty(McpGovernanceConfig.AUDIT_CHAIN_ANCHOR_DIR_PROPERTY);
        System.setProperty(McpGovernanceConfig.AUDIT_CHAIN_ANCHOR_DIR_PROPERTY,
                folder.getRoot().toPath().resolve("anchors").toString());
    }

    @After
    public void restoreChainKey() {
        if (previousChainKey == null) {
            System.clearProperty(McpGovernanceConfig.AUDIT_CHAIN_KEY_FILE_PROPERTY);
        } else {
            System.setProperty(McpGovernanceConfig.AUDIT_CHAIN_KEY_FILE_PROPERTY, previousChainKey);
        }
        if (previousAnchorDir == null) {
            System.clearProperty(McpGovernanceConfig.AUDIT_CHAIN_ANCHOR_DIR_PROPERTY);
        } else {
            System.setProperty(McpGovernanceConfig.AUDIT_CHAIN_ANCHOR_DIR_PROPERTY, previousAnchorDir);
        }
    }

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
        assertEquals("只有 ALLOW 且执行失败才进 failureReasons", 1L, summary.failureReasons().size());
        assertEquals(Long.valueOf(1L), summary.failureReasons().get("locator not found"));
        assertEquals("DENY 的拒绝原因单列，不与执行失败混算", 1L, summary.denyReasons().size());
        assertEquals(Long.valueOf(1L), summary.denyReasons().get("denied: budget exhausted"));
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
    public void legacyPrefixBeforeFirstChainedRecordIsNotChainFailure() throws Exception {
        Path file = folder.newFile("migrated.jsonl").toPath();
        Files.writeString(file, String.join("\n",
                "{\"tool\":\"check\",\"decision\":\"ALLOW\",\"risk\":\"LOW\",\"succeeded\":true}",
                "{\"tool\":\"check\",\"decision\":\"DENY\",\"risk\":\"LOW\",\"succeeded\":false}")
                + "\n", StandardCharsets.UTF_8);
        // 共享信任锚已存在：不能因为别的审计文件创建过密钥就把这里的历史行全判脏。
        Files.writeString(McpGovernanceConfig.auditChainKeyFile(file), "ab".repeat(32),
                StandardCharsets.UTF_8);

        JsonlAuditSink sink = new JsonlAuditSink(file);
        sink.write(event("snapshot", "browser-host", ToolRisk.MEDIUM, GovernanceAction.ALLOW,
                null, true, "", 1_000L, "allowed"));
        sink.close();

        AuditSummary summary = AuditSummary.read(file);
        assertEquals(3L, summary.totalEvents());
        assertEquals(0L, summary.chainFailures());
        assertTrue(summary.clean());

        List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        JsonNode firstChained = MAPPER.readTree(lines.get(2));
        assertEquals("迁移后的第一条链记录必须以 seq=1 建立基线", 1L,
                firstChained.path("seq").asLong());
        assertEquals("0".repeat(64), firstChained.path("prevHash").asText());
    }

    @Test
    public void unchainedLineAfterChainStartIsChainFailure() throws Exception {
        Path file = folder.newFile("mixed.jsonl").toPath();
        JsonlAuditSink sink = new JsonlAuditSink(file);
        sink.write(event("snapshot", "browser-host", ToolRisk.MEDIUM, GovernanceAction.ALLOW,
                null, true, "", 1_000L, "allowed"));
        sink.close();

        String chained = Files.readString(file, StandardCharsets.UTF_8).trim();
        Files.writeString(file, chained + "\n"
                + "{\"tool\":\"check\",\"decision\":\"ALLOW\",\"risk\":\"LOW\",\"succeeded\":true}\n",
                StandardCharsets.UTF_8);

        AuditSummary summary = AuditSummary.read(file);
        assertEquals("链开始后混入无链行必须报脏", 1L, summary.chainFailures());
        assertEquals("链损坏行不计入合法事件", 1L, summary.totalEvents());
        assertFalse(summary.clean());
    }

    @Test
    public void tamperedLineFailsChainVerificationAndIsNotCounted() throws Exception {
        Path file = folder.newFile("tampered.jsonl").toPath();
        JsonlAuditSink sink = new JsonlAuditSink(file);
        sink.write(event("check", "local-cli", ToolRisk.MEDIUM, GovernanceAction.ALLOW,
                null, true, "", 1_000L, "allowed"));
        sink.write(event("check", "local-cli", ToolRisk.MEDIUM, GovernanceAction.DENY,
                null, false, "denied", 2_000L, "denied"));
        sink.close();

        String[] lines = Files.readString(file, StandardCharsets.UTF_8).split("\n");
        ObjectNode first = (ObjectNode) MAPPER.readTree(lines[0]);
        first.put("decision", "DENY");
        Files.writeString(file, first + "\n" + lines[1] + "\n", StandardCharsets.UTF_8);

        AuditSummary summary = AuditSummary.read(file);

        assertEquals("改过的行不能算作合法 DENY", 1L, summary.chainFailures());
        assertFalse(summary.clean());
        assertEquals("链在损坏行之后重同步，未篡改的那条仍可读", 1L, summary.totalEvents());
        assertEquals(Long.valueOf(1L), summary.decisions().get("DENY"));
        assertEquals(Long.valueOf(0L), summary.decisions().get("ALLOW"));
    }

    @Test
    public void deletedMiddleLineBreaksTheChain() throws Exception {
        Path file = folder.newFile("deleted.jsonl").toPath();
        JsonlAuditSink sink = new JsonlAuditSink(file);
        for (int i = 0; i < 3; i++) {
            sink.write(event("check", "local-cli", ToolRisk.MEDIUM, GovernanceAction.ALLOW,
                    null, true, "", 1_000L + i, "allowed"));
        }
        sink.close();

        String[] lines = Files.readString(file, StandardCharsets.UTF_8).split("\n");
        Files.writeString(file, lines[0] + "\n" + lines[2] + "\n", StandardCharsets.UTF_8);

        AuditSummary summary = AuditSummary.read(file);

        assertEquals("删行造成序号断口，锚点也会指出链尾缺失", 2L, summary.chainFailures());
        assertFalse(summary.clean());
        assertEquals("断口处那条的前驱已被删掉，不能因为它 JSON 完整就当合法事件", 1L,
                summary.totalEvents());
    }

    @Test
    public void deletedFirstLineBreaksChain() throws Exception {
        Path file = folder.newFile("deleted-head.jsonl").toPath();
        JsonlAuditSink sink = new JsonlAuditSink(file);
        for (int i = 0; i < 3; i++) {
            sink.write(event("check", "local-cli", ToolRisk.MEDIUM, GovernanceAction.ALLOW,
                    null, true, "", 1_000L + i, "allowed"));
        }
        sink.close();

        String[] lines = Files.readString(file, StandardCharsets.UTF_8).split("\n");
        Files.writeString(file, lines[1] + "\n" + lines[2] + "\n", StandardCharsets.UTF_8);

        AuditSummary summary = AuditSummary.read(file);

        assertEquals("删掉链首后剩余记录虽能自洽，锚点起点仍必须报脏", 1L, summary.chainFailures());
        assertFalse(summary.clean());
    }

    @Test
    public void anchorDetectsWholeChainDeletion() throws Exception {
        Path file = folder.newFile("anchor-deleted.jsonl").toPath();
        JsonlAuditSink sink = new JsonlAuditSink(file);
        for (int i = 0; i < 3; i++) {
            sink.write(event("check", "local-cli", ToolRisk.MEDIUM, GovernanceAction.ALLOW,
                    null, true, "", 1_000L + i, "allowed"));
        }
        sink.close();
        Files.writeString(file, "", StandardCharsets.UTF_8);

        AuditSummary summary = AuditSummary.read(file);

        assertEquals("整条链被删回空文件也必须报脏", 1L, summary.chainFailures());
        assertFalse(summary.clean());
    }

    @Test
    public void anchorDetectsRollbackToEarlierValidChain() throws Exception {
        Path file = folder.newFile("anchor-rollback.jsonl").toPath();
        JsonlAuditSink sink = new JsonlAuditSink(file);
        for (int i = 0; i < 3; i++) {
            sink.write(event("check", "local-cli", ToolRisk.MEDIUM, GovernanceAction.ALLOW,
                    null, true, "", 1_000L + i, "allowed"));
        }
        sink.close();

        String[] lines = Files.readString(file, StandardCharsets.UTF_8).split("\n");
        Files.writeString(file, lines[0] + "\n" + lines[1] + "\n", StandardCharsets.UTF_8);

        AuditSummary summary = AuditSummary.read(file);

        assertEquals("回滚到旧的合法链仍应被锚点发现", 1L, summary.chainFailures());
        assertFalse(summary.clean());
    }

    @Test
    public void anchorLagAfterCrashIsTolerated() throws Exception {
        Path file = folder.newFile("anchor-lag.jsonl").toPath();
        JsonlAuditSink sink = new JsonlAuditSink(file);
        for (int i = 0; i < 3; i++) {
            sink.write(event("check", "local-cli", ToolRisk.MEDIUM, GovernanceAction.ALLOW,
                    null, true, "", 1_000L + i, "allowed"));
        }
        sink.close();

        String[] lines = Files.readString(file, StandardCharsets.UTF_8).split("\n");
        JsonNode second = MAPPER.readTree(lines[1]);
        Path anchorFile = McpGovernanceConfig.auditChainAnchorFile(file);
        ObjectNode lagged = (ObjectNode) MAPPER.readTree(Files.readString(anchorFile, StandardCharsets.UTF_8));
        lagged.put("seq", 2L);
        lagged.put("hash", second.path("chainHash").asText());
        Files.writeString(anchorFile, lagged.toString(), StandardCharsets.UTF_8);

        AuditSummary summary = AuditSummary.read(file);

        assertEquals("写审计后、更新锚点前崩溃应允许锚点落后", 0L, summary.chainFailures());
        assertEquals(3L, summary.totalEvents());
        assertTrue(summary.clean());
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
        assertEquals("拒绝原因与失败原因分账，JSON 也必须有独立字段",
                0, json.at("/denyReasons").size());
        assertEquals(0, json.at("/denyReasonKinds").asInt());
        assertTrue(json.at("/window/firstAt").asText().endsWith("Z"));

        JsonNode narrow = MAPPER.readTree(AuditSummary.read(file).toJson(1));
        assertEquals(1, narrow.at("/failureReasons").size());
        assertEquals("截断后仍要给出总类数，否则读不出漏了多少", 2,
                narrow.at("/failureReasonKinds").asInt());
        assertTrue(narrow.at("/failureReasonsTruncated").asBoolean());
    }

    @Test
    public void intentWithoutResultIsAnAuditGap() throws Exception {
        Path file = folder.newFile("intent-only.jsonl").toPath();
        JsonlAuditSink sink = new JsonlAuditSink(file);
        sink.write(new ToolCallAuditEvent("intent-only-" + UUID.randomUUID(), 1_000L,
                "s1", "u1", "perform_action", "browser-host", ToolRisk.HIGH,
                GovernanceAction.ALLOW, "allowed", null, false, "", 12, 0, 0L, "fp", "",
                Map.of("auditphase", "intent", "callid", "call-only-intent")));
        sink.close();

        AuditSummary summary = AuditSummary.read(file);

        assertEquals(1L, summary.totalEvents());
        assertEquals("intent 不算执行", 0L, summary.executed());
        assertEquals("intent 也不算一次已结算决策", Long.valueOf(0L), summary.decisions().get("ALLOW"));
        assertEquals("intent 的 pending 提示不算失败原因", 0L, summary.failureReasons().size());
        assertEquals(1L, summary.unknownOutcome());
        assertEquals(1L, summary.auditGaps());
        assertFalse("审计缺口必须让报告变脏", summary.clean());
        JsonNode json = MAPPER.readTree(summary.toJson(5));
        assertEquals(1, json.at("/events/auditGaps").asInt());
        assertEquals(1, json.at("/outcomes/unknownOutcome").asInt());
        assertFalse(json.at("/events/clean").asBoolean());

        Capture capture = run("--file", file.toString());
        assertEquals(AuditReportCli.EXIT_DIRTY, capture.exit);
        assertTrue(capture.out.contains("Gaps      : 1"));
        assertTrue(capture.err.contains("intents have no matching result"));
    }

    @Test
    public void interruptEvidenceDoesNotDoubleCountLateResult() throws Exception {
        Path file = folder.newFile("interrupt-count.jsonl").toPath();
        JsonlAuditSink sink = new JsonlAuditSink(file);
        sink.write(new ToolCallAuditEvent("intent-1", 1_000L, "s1", "u1", "check", "local-cli",
                ToolRisk.MEDIUM, GovernanceAction.ALLOW, "allowed", null, false, "", 12, 0, 0L,
                "fp", "", Map.of("auditphase", "intent", "callid", "call-1")));
        sink.write(new ToolCallAuditEvent("timeout-1", 2_000L, "s1", "u1", "check", "local-cli",
                ToolRisk.MEDIUM, GovernanceAction.TIMEOUT, "deadline exceeded", null, false,
                "result unknown", 0, 0, 120L, "", "",
                Map.of("auditphase", "interrupt", "resultUnknown", "true")));
        sink.write(new ToolCallAuditEvent("result-1", 3_000L, "s1", "u1", "check", "local-cli",
                ToolRisk.MEDIUM, GovernanceAction.ALLOW, "allowed", null, true, "", 12, 34, 240L,
                "fp", "rf", Map.of("auditphase", "result", "callid", "call-1")));
        sink.close();

        AuditSummary summary = AuditSummary.read(file);

        assertEquals(3L, summary.totalEvents());
        assertEquals("超时事件只保留独立指标", 1L, summary.timedOut());
        assertEquals("迟到的真实 result 才是唯一一次调用", 1L, summary.executed());
        assertEquals("intent 与 result 配对只允许结算一次决策",
                Long.valueOf(1L), summary.decisions().get("ALLOW"));
        assertEquals("超时证据也要进决策分布，否则与 timedOut 对不上账",
                Long.valueOf(1L), summary.decisions().get("TIMEOUT"));
        assertEquals("风险不能按 intent+result 双计", Long.valueOf(1L), summary.risks().get("MEDIUM"));
        assertEquals("来源不能按 intent+result 双计", Long.valueOf(1L), summary.sources().get("local-cli"));
        assertEquals("主体不能按 intent+result 双计", Long.valueOf(1L), summary.principals().get("u1"));
        assertEquals("配对成功后不留缺口", 0L, summary.auditGaps());
        AuditSummary.ToolCounts counts = summary.tools().get("check");
        assertEquals(1L, counts.calls());
        assertEquals(1L, counts.timedOut());
        assertEquals(1L, counts.succeeded());
    }

    @Test
    public void timeoutEvidenceExcludesIntentFromUnknownOutcome() throws Exception {
        Path file = folder.newFile("timeout-gap.jsonl").toPath();
        JsonlAuditSink sink = new JsonlAuditSink(file);
        sink.write(new ToolCallAuditEvent("intent-timeout", 1_000L, "s1", "u1", "check",
                "local-cli", ToolRisk.MEDIUM, GovernanceAction.ALLOW, "allowed", null, false, "",
                12, 0, 0L, "fp", "", Map.of(AuditJson.AUDIT_PHASE, "intent",
                        AuditJson.CALL_ID, "audit-call-timeout", AuditJson.RPC_ID, "rpc-timeout")));
        sink.write(new ToolCallAuditEvent("timeout-event", 2_000L, "s1", "u1", "check",
                "local-cli", ToolRisk.MEDIUM, GovernanceAction.TIMEOUT, "deadline exceeded", null,
                false, "result unknown", 0, 0, 120L, "", "",
                Map.of(AuditJson.AUDIT_PHASE, "interrupt", AuditJson.CALL_ID, "rpc-timeout",
                        AuditJson.RPC_ID, "rpc-timeout", "resultUnknown", "true")));
        sink.close();

        AuditSummary summary = AuditSummary.read(file);

        assertEquals(1L, summary.timedOut());
        assertEquals("超时证据不算未知结果", 0L, summary.unknownOutcome());
        assertEquals(0L, summary.auditGaps());
        assertTrue("超时本身不应让报告永久变脏", summary.clean());
        assertEquals(Long.valueOf(1L), summary.decisions().get("TIMEOUT"));
    }

    @Test
    public void cancelEventWithClientIdExcludesIntentFromUnknownOutcome() throws Exception {
        Path file = folder.newFile("cancel-gap.jsonl").toPath();
        JsonlAuditSink sink = new JsonlAuditSink(file);
        sink.write(new ToolCallAuditEvent("intent-cancel", 1_000L, "s1", "u1", "perform_action",
                "browser", ToolRisk.HIGH, GovernanceAction.ALLOW, "allowed", null, false, "",
                12, 0, 0L, "fp", "", Map.of(AuditJson.AUDIT_PHASE, "intent",
                        AuditJson.CALL_ID, "audit-call-cancel", AuditJson.RPC_ID, "rpc-cancel")));
        sink.write(new ToolCallAuditEvent("cancel-event", 2_000L, "s1", "u1", "perform_action",
                "browser", ToolRisk.HIGH, GovernanceAction.CANCELLED, "cancelled by client", null,
                false, "no side effect", 0, 0, 0L, "", "",
                Map.of(AuditJson.CALL_ID, "rpc-cancel", AuditJson.RPC_ID, "rpc-cancel")));
        sink.close();

        AuditSummary summary = AuditSummary.read(file);

        assertEquals("取消事件用 rpcid 与 intent 对账后不再算缺口", 0L, summary.unknownOutcome());
        assertTrue(summary.clean());
        assertEquals(Long.valueOf(1L), summary.decisions().get("CANCELLED"));
    }

    @Test
    public void cliPrintsReportAndExitsZeroOnCleanFile() throws Exception {
        Path file = folder.newFile("cli.jsonl").toPath();
        new JsonlAuditSink(file).write(event("verify_plan", "local-cli", ToolRisk.LOW,
                GovernanceAction.ALLOW, null, true, "", 1_000L, "allowed"));

        Capture capture = run("--file", file.toString());

        assertEquals(AuditReportCli.EXIT_OK, capture.exit);
        assertTrue(capture.out.contains("Audit summary"));
        assertTrue(capture.out.contains("Events    : 1 ("));
        assertTrue(capture.out.contains(
                "CANCELLED/RESET/POLICY_CHANGE/OUTPUT_REJECTED/OUTPUT_DELIVERY_FAILED"));
        assertTrue(capture.out.contains("not counted as tool calls"));
        assertTrue(capture.err.isEmpty());
    }

    @Test
    public void cliExitsDirtyWhenMalformedLinesExist() throws Exception {
        Path file = folder.newFile("dirty-cli.jsonl").toPath();
        Files.writeString(file, "not-json{", StandardCharsets.UTF_8);

        Capture capture = run("--file", file.toString());

        assertEquals(AuditReportCli.EXIT_DIRTY, capture.exit);
        assertTrue("the report is still produced; corruption only shows in the exit code and stderr",
                capture.out.contains("Audit summary"));
        assertTrue(capture.err.contains("malformed"));
    }

    @Test
    public void cliExitsDirtyWhenChainLineIsTampered() throws Exception {
        Path file = folder.newFile("tampered-cli-chain.jsonl").toPath();
        JsonlAuditSink sink = new JsonlAuditSink(file);
        sink.write(event("check", "local-cli", ToolRisk.MEDIUM, GovernanceAction.ALLOW,
                null, true, "", 1_000L, "allowed"));
        sink.write(event("check", "local-cli", ToolRisk.MEDIUM, GovernanceAction.DENY,
                null, false, "denied", 2_000L, "denied"));
        sink.close();

        String[] lines = Files.readString(file, StandardCharsets.UTF_8).split("\n");
        ObjectNode tampered = (ObjectNode) MAPPER.readTree(lines[1]);
        tampered.put("decision", "ALLOW");
        Files.writeString(file, lines[0] + "\n" + tampered + "\n", StandardCharsets.UTF_8);

        Capture capture = run("--file", file.toString());

        assertEquals(AuditReportCli.EXIT_DIRTY, capture.exit);
        assertTrue(capture.out.contains("chain failures 2"));
        assertTrue(capture.err.contains("hash-chain verification failures"));
    }

    @Test
    public void cliExitsDirtyWhenChainedLineWasDeleted() throws Exception {
        Path file = folder.newFile("deleted-cli-chain.jsonl").toPath();
        JsonlAuditSink sink = new JsonlAuditSink(file);
        for (int i = 0; i < 3; i++) {
            sink.write(event("check", "local-cli", ToolRisk.MEDIUM, GovernanceAction.ALLOW,
                    null, true, "", 1_000L + i, "allowed"));
        }
        sink.close();

        String[] lines = Files.readString(file, StandardCharsets.UTF_8).split("\n");
        Files.writeString(file, lines[0] + "\n" + lines[2] + "\n", StandardCharsets.UTF_8);

        Capture capture = run("--file", file.toString());

        assertEquals(AuditReportCli.EXIT_DIRTY, capture.exit);
        assertTrue(capture.out.contains("chain failures 2"));
        assertTrue(capture.err.contains("had lines removed"));
    }

    @Test
    public void cliExitsDirtyWhenChainKeyIsMissing() throws Exception {
        Path file = folder.newFile("missing-key-cli.jsonl").toPath();
        JsonlAuditSink sink = new JsonlAuditSink(file);
        sink.write(event("check", "local-cli", ToolRisk.MEDIUM,
                GovernanceAction.ALLOW, null, true, "", 1_000L, "allowed"));
        sink.close();
        assertTrue("用例前提：链密钥必须真的存在过",
                Files.deleteIfExists(McpGovernanceConfig.auditChainKeyFile(file)));

        Capture capture = run("--file", file.toString());

        assertEquals("缺密钥时不能把带链记录当成干净文件", AuditReportCli.EXIT_DIRTY, capture.exit);
        assertTrue(capture.out.contains("chain failures 2"));
        assertTrue(capture.err.contains("hash-chain verification failures"));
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
        assertTrue(capture.err.contains("cannot read audit file"));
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

    @Test
    public void controlPlaneActionsAreNotCountedAsToolNotExecuted() throws Exception {
        Path file = folder.newFile("control.jsonl").toPath();
        JsonlAuditSink sink = new JsonlAuditSink(file);
        sink.write(event("pw/inflight/reset", "server-config", ToolRisk.MEDIUM,
                GovernanceAction.RESET, null, true, "", 1_000L, "reset"));
        sink.write(event("snapshot", "browser-host", ToolRisk.MEDIUM,
                GovernanceAction.CANCELLED, null, false, "cancelled", 2_000L, "cancelled"));
        sink.write(event("governance_policy_change", "server-config", ToolRisk.MEDIUM,
                GovernanceAction.POLICY_CHANGE, null, true, "", 3_000L, "policy changed"));
        sink.write(event("check", "local-cli", ToolRisk.MEDIUM,
                GovernanceAction.DENY, null, false, "denied", 4_000L, "denied"));
        sink.close();

        AuditSummary summary = AuditSummary.read(file);

        assertEquals(4L, summary.totalEvents());
        assertEquals("复位、取消、策略变更都是控制面事件", 3L, summary.controlEvents());
        assertEquals(0L, summary.executed());
        assertEquals(0L, summary.timedOut());
        assertFalse(summary.tools().containsKey("pw/inflight/reset"));
        assertFalse(summary.tools().containsKey("snapshot"));
        assertFalse(summary.tools().containsKey("governance_policy_change"));
        assertEquals(1L, summary.tools().get("check").notExecuted());
        assertEquals(Long.valueOf(1L), summary.decisions().get("RESET"));
        assertEquals(Long.valueOf(1L), summary.decisions().get("CANCELLED"));
        assertEquals(Long.valueOf(1L), summary.decisions().get("POLICY_CHANGE"));
        assertEquals("控制面不进风险面", Long.valueOf(1L), summary.risks().get("MEDIUM"));
        assertEquals("控制面不进来源面", Long.valueOf(1L), summary.sources().get("local-cli"));
        assertEquals("控制面只进主体面", Long.valueOf(4L), summary.principals().get("u1"));
    }

    @Test
    public void outputRejectionIsCountedAsDeliveryEvidenceNotToolExecution() throws Exception {
        Path file = folder.newFile("output-rejected.jsonl").toPath();
        JsonlAuditSink sink = new JsonlAuditSink(file);
        sink.write(rejectionEvent(AuditJson.FRAME_KIND_RESULT));
        sink.write(rejectionEvent(AuditJson.FRAME_KIND_ERROR));
        sink.write(rejectionSummaryEvent(AuditJson.FRAME_KIND_ERROR, 5L));
        sink.close();

        AuditSummary summary = AuditSummary.read(file);

        assertEquals(3L, summary.totalEvents());
        assertEquals(3L, summary.controlEvents());
        assertEquals("明细只算逐条留证的，不把汇总行当成一次丢失", 2L, summary.outputRejected());
        assertEquals(1L, summary.outputRejectedResults());
        assertEquals(1L, summary.outputRejectedErrors());
        assertEquals(1L, summary.outputRejectedSummaryRows());
        assertEquals("折叠数是窗口累计量，取峰值而不是求和", 5L, summary.outputRejectedSuppressed());
        assertEquals(0L, summary.outputRejectedUnclassified());
        assertEquals(0L, summary.executed());
        assertEquals(Long.valueOf(3L), summary.decisions().get("OUTPUT_REJECTED"));
        assertFalse(summary.tools().containsKey("protocol"));

        Capture capture = run("--file", file.toString());
        assertTrue("after throttling the report must give a lower bound, not pass the detail count off as the total",
                capture.out.contains(">= 7"));
        assertTrue(capture.out.contains("detail 2 + throttle-collapsed at least 5"));
        assertTrue(capture.out.contains("result 1 / error 1 / unclassified 0"));
    }

    private static ToolCallAuditEvent rejectionEvent(String frameKind) {
        return new ToolCallAuditEvent(UUID.randomUUID().toString(), 1_000L, "s1", "u1",
                "protocol", "output", ToolRisk.LOW, GovernanceAction.OUTPUT_REJECTED,
                "byte budget exhausted", "", false,
                "response frame was rejected by stdout budget", 0, 34, 0L, "", "",
                Map.of(AuditJson.FRAME_KIND, frameKind));
    }

    private static ToolCallAuditEvent rejectionSummaryEvent(String frameKind, long suppressed) {
        return new ToolCallAuditEvent(UUID.randomUUID().toString(), 1_000L, "s1", "u1",
                "protocol", "output", ToolRisk.LOW, GovernanceAction.OUTPUT_REJECTED,
                "output rejection delivery audit suppressed by limiter", "", false,
                suppressed + " response frames were rejected by stdout budget; only a summary is audited",
                0, 0, 0L, "", "",
                Map.of(AuditJson.FRAME_KIND, frameKind,
                        AuditJson.OUTPUT_REJECTION_SUMMARY, "true",
                        AuditJson.SUPPRESSED, Long.toString(suppressed)));
    }

    @Test
    public void approvalGrantIsIssuanceEvidenceNotAToolCall() throws Exception {
        Path file = folder.newFile("grant-audit.jsonl").toPath();
        try (JsonlAuditSink sink = new JsonlAuditSink(file)) {
            sink.write(event("perform_action", "pw-approve", ToolRisk.CRITICAL,
                    GovernanceAction.APPROVAL_GRANTED, "grant-1", true, "", 1_000L,
                    "approval granted out of band by u1"));
        }

        AuditSummary summary = AuditSummary.read(file);

        assertEquals(1L, summary.approvalGranted());
        assertEquals("签发不算消费", 0L, summary.approvalUsed());
        assertEquals("签发不算工具执行", 0L, summary.executed());
        assertEquals(1L, summary.controlEvents());
        assertEquals(Long.valueOf(1L), summary.decisions().get("APPROVAL_GRANTED"));
        assertTrue(summary.clean());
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
