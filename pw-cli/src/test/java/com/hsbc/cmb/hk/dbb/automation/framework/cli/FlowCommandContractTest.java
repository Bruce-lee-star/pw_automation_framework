package com.hsbc.cmb.hk.dbb.automation.framework.cli;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * {@code pw flow} 的契约：失败即停、跳过必须留痕、台账必须完整。
 *
 * <p>台账的三种状态是本命令唯一的对外承诺。把 skipped 写成 ok 会制造假绿；
 * 把 skipped 写成 failed 会让从没用过 IDE 桥的人永远红着——所以这两条都被钉死。</p>
 */
public class FlowCommandContractTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String REQUIREMENT = "Feature: 跨行转账\n"
            + "URL: https://example.test/app\n"
            + "菜单: Payments > Transfers\n"
            + "数据: username=alice, amount=100\n"
            + "Scenario: 提交转账\nWhen 填写表单\nThen 显示成功";

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    @Test
    public void failedGenStopsFlowAndRecordsRemainingStepsAsSkipped() throws Exception {
        Path runDir = folder.getRoot().toPath().resolve("run");
        Path missing = folder.getRoot().toPath().resolve("nope.txt");

        Result result = run("flow", "--text-file", missing.toString(),
                "--run-dir", runDir.toString(), "--skip-audit");

        assertEquals(PwCli.EXIT_INPUT, result.exit);
        JsonNode ledger = MAPPER.readTree(Files.readString(runDir.resolve("run.json")));
        assertTrue("台账必须标记本轮已结束", ledger.get("complete").asBoolean());
        assertEquals(PwCli.EXIT_INPUT, ledger.get("exitCode").asInt());
        assertEquals(3, ledger.get("steps").size());
        assertEquals("failed", ledger.get("steps").get(0).get("status").asText());
        assertEquals("skipped", ledger.get("steps").get(1).get("status").asText());
        assertTrue(ledger.get("steps").get(1).get("detail").asText().contains("gen"));
        assertEquals("skipped", ledger.get("steps").get(2).get("status").asText());
    }

    @Test
    public void explicitSkipsAreRecordedWithReason() throws Exception {
        Path runDir = folder.getRoot().toPath().resolve("run");
        Path text = folder.newFile("requirement.txt").toPath();
        Files.writeString(text, REQUIREMENT, StandardCharsets.UTF_8);

        Result result = run("flow", "--text-file", text.toString(), "--run-dir", runDir.toString(),
                "--skip-run", "--skip-audit");

        assertEquals(result.err, PwCli.EXIT_OK, result.exit);
        JsonNode ledger = MAPPER.readTree(Files.readString(runDir.resolve("run.json")));
        assertEquals(0, ledger.get("exitCode").asInt());
        assertTrue(ledger.get("complete").asBoolean());
        assertEquals("ok", ledger.get("steps").get(0).get("status").asText());
        assertTrue(ledger.get("steps").get(1).get("detail").asText().contains("--skip-run"));
        assertTrue(ledger.get("steps").get(2).get("detail").asText().contains("--skip-audit"));
    }

    @Test
    public void absentTextSourceIsUsageError() {
        Result result = run("flow", "--skip-run");

        assertEquals(PwCli.EXIT_USAGE, result.exit);
        assertTrue(result.err.contains("--text"));
    }

    @Test
    public void bothTextSourcesIsUsageError() throws Exception {
        Path text = folder.newFile("requirement.txt").toPath();
        Files.writeString(text, REQUIREMENT, StandardCharsets.UTF_8);

        Result result = run("flow", "--text", REQUIREMENT, "--text-file", text.toString());

        assertEquals(PwCli.EXIT_USAGE, result.exit);
        assertTrue(result.err.contains("只能给一个"));
    }

    @Test
    public void usageErrorDoesNotCreateRunDirectory() throws Exception {
        Path runDir = folder.getRoot().toPath().resolve("run");

        assertEquals(PwCli.EXIT_USAGE, run("flow", "--run-dir", runDir.toString(), "--skip-run").exit);
        assertFalse(Files.exists(runDir));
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
