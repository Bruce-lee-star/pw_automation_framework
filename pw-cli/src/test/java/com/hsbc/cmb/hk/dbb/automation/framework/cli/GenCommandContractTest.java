package com.hsbc.cmb.hk.dbb.automation.framework.cli;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

/**
 * {@code pw gen} 的契约：退出码映射、产物位置、需求摘要。
 *
 * <p>退出码映射是重点：pw-codegen 用 0/1/2（通过 / 输入错误 / 校验冲突），编排层用 0/1/2/3/4，
 * 两者含义不同，映射错了 CI 会把"需求写错"当成"用例失败"。</p>
 */
public class GenCommandContractTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String REQUIREMENT = "Feature: 跨行转账\n"
            + "URL: https://example.test/app\n"
            + "菜单: Payments > Transfers\n"
            + "数据: username=alice, amount=100\n"
            + "Scenario: 提交转账\nWhen 填写表单\nThen 显示成功";

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    @Test
    public void generatesThreeFilesAndLedgerUnderRunDir() throws Exception {
        Path root = folder.newFolder("run").toPath();
        Path text = folder.newFile("requirement.txt").toPath();
        Files.writeString(text, REQUIREMENT, StandardCharsets.UTF_8);

        Result result = run("gen", "--text-file", text.toString(), "--run-dir", root.toString());

        assertEquals(result.err, PwCli.EXIT_OK, result.exit);
        assertTrue(hasFiles(root.resolve("gen").resolve("features")));
        assertTrue(hasFiles(root.resolve("gen").resolve("glue")));

        JsonNode ledger = MAPPER.readTree(Files.readString(root.resolve("gen").resolve("gen.json")));
        assertEquals(0, ledger.get("exitCode").asInt());
        assertEquals(3, ledger.get("files").size());
        assertEquals(GenCommand.sha256(REQUIREMENT), ledger.get("requirementSha256").asText());
        assertEquals(REQUIREMENT.length(), ledger.get("requirementChars").asInt());
        assertEquals("PASS", ledger.get("verification").get("status").asText());
    }

    @Test
    public void unreadableTextFileExitsInput() throws Exception {
        Path missing = folder.getRoot().toPath().resolve("nope.txt");

        Result result = run("gen", "--text-file", missing.toString());

        assertEquals(PwCli.EXIT_INPUT, result.exit);
        assertTrue(result.err.contains("不可读"));
    }

    @Test
    public void bothTextSourcesIsUsageError() throws Exception {
        Path text = folder.newFile("requirement.txt").toPath();
        Files.writeString(text, REQUIREMENT, StandardCharsets.UTF_8);

        Result result = run("gen", "--text", REQUIREMENT, "--text-file", text.toString());

        assertEquals(PwCli.EXIT_USAGE, result.exit);
        assertTrue(result.err.contains("只能给一个"));
    }

    @Test
    public void invalidPackageIsUsageErrorAndCreatesNothing() throws Exception {
        Path root = folder.getRoot().toPath().resolve("run");
        Path text = folder.newFile("requirement.txt").toPath();
        Files.writeString(text, REQUIREMENT, StandardCharsets.UTF_8);

        Result result = run("gen", "--text-file", text.toString(), "--run-dir", root.toString(),
                "--package", "a-b.c");

        assertEquals(PwCli.EXIT_USAGE, result.exit);
        assertFalse("参数非法时不得先建目录", Files.exists(root));
    }

    @Test
    public void digestIsStableAndSensitiveToText() {
        assertEquals(GenCommand.sha256(REQUIREMENT), GenCommand.sha256(REQUIREMENT));
        assertNotEquals(GenCommand.sha256(REQUIREMENT), GenCommand.sha256(REQUIREMENT + " "));
        assertEquals(64, GenCommand.sha256("").length());
    }

    private static boolean hasFiles(Path dir) throws IOException {
        if (!Files.isDirectory(dir)) {
            return false;
        }
        try (Stream<Path> stream = Files.list(dir)) {
            return stream.findAny().isPresent();
        }
    }

    private static Result run(String... args) {        ByteArrayOutputStream out = new ByteArrayOutputStream();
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
