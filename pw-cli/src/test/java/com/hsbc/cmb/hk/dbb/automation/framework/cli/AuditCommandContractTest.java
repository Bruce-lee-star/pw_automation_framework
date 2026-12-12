package com.hsbc.cmb.hk.dbb.automation.framework.cli;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.AuditReportCli;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * {@code pw audit} 的契约：退出码直通、缺省文件来源、run 目录汇总。
 *
 * <p>此处只验证装配层的行为：审计的统计口径归 pw-agent-analysis 的契约测试管，
 * 这里若重算一遍，就会有两份"真相"。</p>
 */
public class AuditCommandContractTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    @Test
    public void missingFileExitsInput() throws Exception {
        Path missing = folder.getRoot().toPath().resolve("none.jsonl");

        Result result = run("audit", "--file", missing.toString());

        assertEquals(PwCli.EXIT_INPUT, result.exit);
        assertTrue(result.err.contains("cannot read audit file"));
    }

    @Test
    public void malformedLineExitsDirty() throws Exception {
        Path file = folder.newFile("audit.jsonl").toPath();
        Files.writeString(file, "{\"tool\":\"x\",\"decision\":\"ALLOW\"}\nnot-json\n", StandardCharsets.UTF_8);

        Result result = run("audit", "--file", file.toString(), "--json");

        assertEquals("报告已生成但数据面破损 → 3", AuditReportCli.EXIT_DIRTY, result.exit);
    }

    @Test
    public void cleanFileExitsZeroAndWritesSummaryIntoRunDir() throws Exception {
        Path file = folder.newFile("audit.jsonl").toPath();
        Files.writeString(file,
                "{\"tool\":\"x\",\"decision\":\"ALLOW\",\"succeeded\":true}\n", StandardCharsets.UTF_8);
        Path runDir = folder.getRoot().toPath().resolve("run");

        Result result = run("audit", "--file", file.toString(), "--run-dir", runDir.toString());

        assertEquals(result.err, PwCli.EXIT_OK, result.exit);
        JsonNode summary = MAPPER.readTree(Files.readString(
                runDir.resolve("audit").resolve("summary.json")));
        assertEquals(0, summary.get("events").get("malformed").asInt());
        assertEquals(1, summary.get("events").get("total").asInt());
    }

    @Test
    public void topOutOfRangeIsUsageError() throws Exception {
        Path file = folder.newFile("audit.jsonl").toPath();
        Files.writeString(file, "", StandardCharsets.UTF_8);

        Result result = run("audit", "--file", file.toString(), "--top", "0");

        assertEquals(PwCli.EXIT_USAGE, result.exit);
        assertTrue(result.err.contains("--top"));
    }

    @Test
    public void defaultFileFallsBackToLogsDirectory() throws Exception {
        Path root = folder.newFolder("project").toPath();

        assertEquals(root.resolve("logs").resolve("mcp-audit.jsonl").toAbsolutePath().normalize(),
                AuditCommand.defaultAuditFile(root));
    }

    private static Result run(String... args) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int exit;
        try (PrintStream outStream = new PrintStream(out, true, StandardCharsets.UTF_8);
             PrintStream errStream = new PrintStream(err, true, StandardCharsets.UTF_8)) {
            exit = PwCli.run(args, outStream, errStream);
        }
        return new Result(exit, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }

    private static final class Result {
        private final int exit;
        private final String out;
        private final String err;

        Result(int exit, String out, String err) {
            this.exit = exit;
            this.out = out;
            this.err = err;
        }
    }
}
