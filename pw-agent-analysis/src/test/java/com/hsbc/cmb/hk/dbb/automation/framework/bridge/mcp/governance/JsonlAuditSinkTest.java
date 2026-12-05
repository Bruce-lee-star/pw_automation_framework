package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance;

import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.GovernanceAction;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolCallAuditEvent;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolRisk;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** 审计落盘：写完即可读（不依赖 close），轮转保留多代而不是覆盖同一份 .1。 */
public class JsonlAuditSinkTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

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
        return new ToolCallAuditEvent(eventId, 1_700_000_000_000L,
                "test-session", "test-user", "snapshot", "browser", ToolRisk.MEDIUM,
                GovernanceAction.ALLOW, "allowed-" + "x".repeat(80),
                "", true, "", 10, 20, 1L, "fp", "rf", Map.of("k", "v"));
    }
}
