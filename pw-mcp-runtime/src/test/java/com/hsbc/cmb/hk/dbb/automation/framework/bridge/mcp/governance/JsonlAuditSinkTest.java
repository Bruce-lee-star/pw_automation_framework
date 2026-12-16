package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.GovernanceAction;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolCallAuditEvent;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolRisk;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/** 审计落盘：写完即可读（不依赖 close），轮转保留多代而不是覆盖同一份 .1。 */
public class JsonlAuditSinkTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private String previousChainKey;
    private String previousAnchorDir;

    @Before
    public void isolateChainKey() {
        previousChainKey = System.getProperty(McpGovernanceConfig.AUDIT_CHAIN_KEY_FILE_PROPERTY);
        System.setProperty(McpGovernanceConfig.AUDIT_CHAIN_KEY_FILE_PROPERTY,
                tmp.getRoot().toPath().resolve("keys").resolve("audit.chain.key").toString());
        previousAnchorDir = System.getProperty(McpGovernanceConfig.AUDIT_CHAIN_ANCHOR_DIR_PROPERTY);
        System.setProperty(McpGovernanceConfig.AUDIT_CHAIN_ANCHOR_DIR_PROPERTY,
                tmp.getRoot().toPath().resolve("anchors").toString());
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
    public void writtenEventIsReadableBeforeClose() throws Exception {
        Path file = tmp.getRoot().toPath().resolve("audit.jsonl");
        JsonlAuditSink sink = new JsonlAuditSink(file);
        sink.write(event("evt-1"));

        String content = Files.readString(file, StandardCharsets.UTF_8);
        assertTrue("事件写完就应落盘，不能等进程退出", content.contains("\"evt-1\""));
        assertTrue(content.endsWith("\n"));
        sink.close();
    }

    @Test
    public void residualLineIsNotExtendedByAppend() throws Exception {
        Path file = tmp.getRoot().toPath().resolve("residual.jsonl");
        String residual = "{\"eventId\":\"partial\"";
        Files.writeString(file, residual, StandardCharsets.UTF_8);
        JsonlAuditSink sink = new JsonlAuditSink(file);
        try {
            sink.write(event("evt-after-residual"));
            fail("残行必须以 fail-closed 拒绝，不能让 APPEND 把两条记录粘成一行");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("unterminated trailing line"));
        } finally {
            sink.close();
        }
        assertEquals("拒绝写入后残行必须原样保留", residual,
                Files.readString(file, StandardCharsets.UTF_8));
    }

    @Test
    public void firstWriteCreatesTheMissingAuditDirectoryOnce() throws Exception {
        //  目录只在首次写入时建一次（每个事件都 mkdir 是工具调用热路径上的纯浪费），
        //  但"第一次就把全路径建出来"这条不能退：调用方不会替我们建目录。
        Path deep = tmp.getRoot().toPath().resolve("state").resolve("audit").resolve("audit.jsonl");
        assertFalse(Files.exists(deep.getParent()));

        JsonlAuditSink sink = new JsonlAuditSink(deep);
        sink.write(event("evt-1"));
        sink.write(event("evt-2"));
        sink.close();

        assertTrue(Files.isDirectory(deep.getParent()));
        String[] lines = Files.readString(deep, StandardCharsets.UTF_8).split("\n");
        assertEquals(2, lines.length);
        ObjectMapper mapper = new ObjectMapper();
        assertEquals(1L, mapper.readTree(lines[0]).path("seq").asLong());
        assertEquals(2L, mapper.readTree(lines[1]).path("seq").asLong());
    }

    @Test
    public void writtenEventsFormAnHmacChain() throws Exception {
        Path file = tmp.getRoot().toPath().resolve("chained.jsonl");
        JsonlAuditSink sink = new JsonlAuditSink(file);
        sink.write(event("evt-1"));
        sink.write(event("evt-2"));
        sink.close();

        String[] lines = Files.readString(file, StandardCharsets.UTF_8).split("\n");
        ObjectMapper mapper = new ObjectMapper();
        JsonNode first = mapper.readTree(lines[0]);
        JsonNode second = mapper.readTree(lines[1]);
        assertEquals(1L, first.path("seq").asLong());
        assertEquals(2L, second.path("seq").asLong());
        assertEquals(first.path("chainHash").asText(), second.path("prevHash").asText());
        assertTrue("chainHash 必须是 HMAC-SHA256 十六进制",
                first.path("chainHash").asText().matches("[0-9a-f]{64}"));
        Path keyFile = McpGovernanceConfig.auditChainKeyFile(file);
        assertTrue("链密钥默认不在审计目录", Files.isRegularFile(keyFile));
        assertFalse("链密钥不得写进审计目录",
                Files.exists(file.resolveSibling(McpGovernanceConfig.AUDIT_CHAIN_KEY_NAME)));

        Path anchorFile = McpGovernanceConfig.auditChainAnchorFile(file);
        assertTrue("链锚点必须写在审计目录之外", Files.isRegularFile(anchorFile));
        JsonNode anchor = mapper.readTree(Files.readString(anchorFile, StandardCharsets.UTF_8));
        assertEquals(McpGovernanceConfig.auditFileId(file), anchor.path("auditId").asText());
        assertEquals(2L, anchor.path("seq").asLong());
        assertEquals(second.path(AuditChain.FIELD_HASH).asText(), anchor.path("hash").asText());
    }

    @Test
    public void anchorIsBatchedForIntentEventsAndFlushedOnClose() throws Exception {
        Path file = tmp.getRoot().toPath().resolve("batched-anchor.jsonl");
        Path anchor = McpGovernanceConfig.auditChainAnchorFile(file);
        JsonlAuditSink sink = new JsonlAuditSink(file);
        for (int i = 0; i < 5; i++) {
            sink.write(event("intent-" + i, "intent"));
        }
        assertFalse("按批推进锚点：5 条 intent 不应产生 5 次外部锚点写", Files.exists(anchor));

        sink.close();
        assertTrue("关闭必须补齐最后一批锚点", Files.isRegularFile(anchor));
        JsonNode node = new ObjectMapper().readTree(Files.readString(anchor, StandardCharsets.UTF_8));
        assertEquals(5L, node.path("seq").asLong());
    }

    @Test
    public void anchorAdvancesAtBatchBoundaryWithoutClose() throws Exception {
        Path file = tmp.getRoot().toPath().resolve("batch-boundary.jsonl");
        Path anchor = McpGovernanceConfig.auditChainAnchorFile(file);
        JsonlAuditSink sink = new JsonlAuditSink(file);
        for (int i = 0; i < 32; i++) {
            sink.write(event("intent-" + i, "intent"));
        }

        assertTrue("达到 32 条阈值后应立刻推进锚点", Files.isRegularFile(anchor));
        JsonNode node = new ObjectMapper().readTree(Files.readString(anchor, StandardCharsets.UTF_8));
        assertEquals(32L, node.path("seq").asLong());
        sink.close();
    }

    @Test
    public void tamperedAnchorFailsIntentWriteImmediately() throws Exception {
        Path file = tmp.getRoot().toPath().resolve("tampered-anchor.jsonl");
        Path anchor = McpGovernanceConfig.auditChainAnchorFile(file);
        Path parent = anchor.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Files.writeString(anchor, "{\"auditId\":\"x\",\"keyId\":\"\",\"seq\":-1,\"hash\":\"\"}",
                StandardCharsets.UTF_8);

        try (JsonlAuditSink ignored = new JsonlAuditSink(file)) {
            ignored.write(event("intent-evt", "intent"));
            fail("锚点损坏时必须拒绝写入，而不是等下一次按批推进才失败");
        } catch (IOException expected) {
            assertTrue("失败原因应指向锚点", expected.getMessage().contains("anchor"));
        }
    }

    @Test
    public void legacyKeyPlantedInAuditDirectoryIsIgnored() throws Exception {
        String keyProperty = McpGovernanceConfig.AUDIT_CHAIN_KEY_FILE_PROPERTY;
        String configured = System.getProperty(keyProperty);
        System.clearProperty(keyProperty);
        try {
            Path file = tmp.getRoot().toPath().resolve("planted.jsonl");
            Path legacy = file.resolveSibling(McpGovernanceConfig.AUDIT_CHAIN_KEY_NAME)
                    .toAbsolutePath().normalize();
            Files.writeString(legacy, "ab".repeat(32), StandardCharsets.UTF_8);

            Path resolved = McpGovernanceConfig.auditChainKeyFile(file);

            assertFalse("审计目录里的同名文件不能被当成信任锚",
                    legacy.equals(resolved.toAbsolutePath().normalize()));
            assertEquals(McpGovernanceConfig.runtimeHome().resolve(McpGovernanceConfig.AUDIT_CHAIN_KEY_NAME),
                    resolved);
        } finally {
            if (configured == null) {
                System.clearProperty(keyProperty);
            } else {
                System.setProperty(keyProperty, configured);
            }
        }
    }

    @Test
    public void chainSurvivesRotation() throws Exception {
        Path file = tmp.getRoot().toPath().resolve("rotated.jsonl");
        JsonlAuditSink sink = new JsonlAuditSink(file, 500);
        for (int i = 0; i < 4; i++) {
            sink.write(event("evt-" + i));
        }
        sink.close();

        assertTrue("用例必须真的触发轮转", Files.exists(file.resolveSibling("rotated.jsonl.1")));
        AuditSummary summary = AuditSummary.read(file);

        assertEquals(4L, summary.totalEvents());
        assertEquals("轮转后新文件必须续上旧文件的 hash", 0L, summary.chainFailures());
        assertTrue(summary.clean());
    }

    @Test
    public void twoSinksInterleaveWithoutBreakingChain() throws Exception {
        Path file = tmp.getRoot().toPath().resolve("shared.jsonl");
        JsonlAuditSink first = new JsonlAuditSink(file);
        JsonlAuditSink second = new JsonlAuditSink(file);
        for (int i = 0; i < 8; i++) {
            (i % 2 == 0 ? first : second).write(event("evt-" + i));
        }
        first.close();
        second.close();

        List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        ObjectMapper mapper = new ObjectMapper();
        for (int i = 0; i < lines.size(); i++) {
            JsonNode node = mapper.readTree(lines.get(i));
            assertEquals("交叉写入必须连续递增序号", i + 1L, node.path("seq").asLong());
            assertEquals("evt-" + i, node.path(AuditJson.EVENT_ID).asText());
        }
        AuditSummary summary = AuditSummary.read(file);
        assertEquals(8L, summary.totalEvents());
        assertEquals(0L, summary.chainFailures());
        assertTrue(summary.clean());
    }

    @Test
    public void newSinkContinuesChainAfterRotation() throws Exception {
        Path file = tmp.getRoot().toPath().resolve("restart.jsonl");
        JsonlAuditSink before = new JsonlAuditSink(file, 500);
        for (int i = 0; i < 4; i++) {
            before.write(event("before-" + i));
        }
        before.close();
        assertTrue("用例必须真的触发轮转", Files.exists(file.resolveSibling("restart.jsonl.1")));

        JsonlAuditSink after = new JsonlAuditSink(file, 500);
        after.write(event("after-restart"));
        after.close();

        AuditSummary summary = AuditSummary.read(file);
        assertEquals(5L, summary.totalEvents());
        assertEquals(0L, summary.chainFailures());
        assertTrue(summary.clean());
    }

    @Test
    public void rotationKeepsMultipleGenerationsAndDropsOnlyTheOldest() throws Exception {
        Path file = tmp.getRoot().toPath().resolve("audit.jsonl");
        JsonlAuditSink sink = new JsonlAuditSink(file, 400);
        for (int i = 0; i < 14; i++) {
            sink.write(event("evt-" + i));
        }
        sink.close();

        assertTrue(Files.exists(file));
        for (int generation = 1; generation <= 5; generation++) {
            assertTrue("必须保留第 " + generation + " 代",
                    Files.exists(generation(file, generation)));
        }
        assertFalse("超过保留代数的最旧一代应被丢弃（而不是覆盖现役 .1）",
                Files.exists(generation(file, 6)));

        // 每一代都是完整 JSONL：没有写一半的行
        for (int generation = 0; generation <= 5; generation++) {
            Path candidate = generation == 0 ? file : generation(file, generation);
            if (!Files.exists(candidate)) {
                continue;
            }
            List<String> lines = Files.readAllLines(candidate, StandardCharsets.UTF_8);
            for (String line : lines) {
                if (line.isBlank()) {
                    continue;
                }
                assertTrue("轮转不得切出半行：" + line, line.startsWith("{") && line.endsWith("}"));
            }
        }
    }

    private static Path generation(Path file, int generation) {
        return file.resolveSibling(file.getFileName() + "." + generation);
    }

    private static ToolCallAuditEvent event(String eventId) {
        return event(eventId, Map.of("k", "v"));
    }

    private static ToolCallAuditEvent event(String eventId, String phase) {
        return event(eventId, Map.of(AuditJson.AUDIT_PHASE, phase));
    }

    private static ToolCallAuditEvent event(String eventId, Map<String, String> metadata) {
        return new ToolCallAuditEvent(eventId, 1_700_000_000_000L,
                "test-session", "test-user", "snapshot", "browser", ToolRisk.MEDIUM,
                GovernanceAction.ALLOW, "allowed-" + "x".repeat(80),
                "", true, "", 10, 20, 1L, "fp", "rf", metadata);
    }
}
