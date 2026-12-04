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
import java.util.Objects;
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

    /**
     * 按功能生成：产物必须落在用例工程的源码树里（能编译、能 review、能提交），
     * 而不是 target 下的临时目录 —— 落在 target 的脚本不在任何编译路径上。
     */
    @Test
    public void functionModeWritesIntoTheProjectSourceTree() throws Exception {
        Path project = folder.newFolder("biz").toPath();
        writeRequirement(project, "login", "v1", REQUIREMENT);

        Result result = run("gen", "--function", "login", "--module", project.toString());

        assertEquals(result.err, PwCli.EXIT_OK, result.exit);
        Path feature = project.resolve("src/test/resources/features/function/login.v1.feature");
        Path glue = project.resolve("src/test/java/com/hsbc/cmb/hk/dbb/automation/tests/function/login/glue/LoginGlue.java");
        Path steps = project.resolve("src/test/java/com/hsbc/cmb/hk/dbb/automation/tests/function/login/steps/LoginSteps.java");
        assertTrue("feature 必须按 <base>/<function>.<version>.feature 落位", Files.isRegularFile(feature));
        assertTrue("Glue 必须按 <base>/<function>/glue/<Function>Glue.java 落位", Files.isRegularFile(glue));
        assertTrue("Steps 必须与 Glue 分目录（角色分开）", Files.isRegularFile(steps));

        String glueSource = Files.readString(glue, StandardCharsets.UTF_8);
        assertTrue("包名必须与目录同构",
                glueSource.contains("package com.hsbc.cmb.hk.dbb.automation.tests.function.login.glue;"));
        String featureSource = Files.readString(feature, StandardCharsets.UTF_8);
        assertTrue("版本号进文件名，也进标签（否则跑不了某一版）", featureSource.contains("@v1"));
        assertTrue(featureSource.contains("@login"));
    }

    /** 需求树里没有这一版时必须失败并说清期望路径，而不是静默生成空壳。 */
    @Test
    public void missingRequirementVersionIsInputError() throws Exception {
        Path project = folder.newFolder("biz2").toPath();

        Result result = run("gen", "--function", "login", "--version", "v7", "--module", project.toString());

        assertEquals(PwCli.EXIT_INPUT, result.exit);
        assertTrue(result.err.contains("不可读"));
    }

    /** 非法功能名（会进目录名与 Java 包名）必须当用法错误拒绝。 */
    @Test
    public void illegalFunctionNameIsUsageError() throws Exception {
        Path project = folder.newFolder("biz3").toPath();

        Result result = run("gen", "--function", "Login-X", "--module", project.toString());

        assertEquals(PwCli.EXIT_USAGE, result.exit);
        assertTrue(result.err.contains("function"));
    }

    /** 没有 --function 就没有需求来源：必须说清，而不是默默生成空文件。 */
    @Test
    public void neitherFunctionNorTextIsUsageError() throws Exception {
        Result result = run("gen");

        assertEquals(PwCli.EXIT_USAGE, result.exit);
        assertTrue(result.err.contains("--function"));
    }

    private static void writeRequirement(Path project, String function, String version, String text)
            throws IOException {
        Path file = project.resolve("requirements").resolve(function).resolve(version).resolve("requirement.md");
        Files.createDirectories(Objects.requireNonNull(file.getParent()));
        Files.writeString(file, text, StandardCharsets.UTF_8);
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
