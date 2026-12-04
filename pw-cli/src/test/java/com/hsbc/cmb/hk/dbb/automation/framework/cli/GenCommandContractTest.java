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

    /** 接口案例表：两列入参 + 两列期望，三行 = 三个案例。 */
    private static final String API_TABLE = """
            ## POST /api/login

            | username | password | status | code              |
            |----------|----------|--------|-------------------|
            | ""       | Secret#1 | 400    | USERNAME_REQUIRED  |
            | alice    | 123456   | 400    | PASSWORD_TOO_SHORT |
            | alice    | Secret#1 | 200    | OK                 |
            """;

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

    /**
     * 接口案例表 → 用例：表格的一行必须变成<b>一条独立 Scenario</b>，
     * feature 里只有 UI 行为（没有 api 校验步骤），期望落在 Steps 类的清单里。
     */
    @Test
    public void apiCaseTableBecomesOneScenarioPerRow() throws Exception {
        Path project = folder.newFolder("biz-api").toPath();
        writeRequirement(project, "login", "v1", REQUIREMENT);
        writeApiCaseTable(project, "login", "login-submit.md", API_TABLE);

        Result result = run("gen", "--function", "login", "--module", project.toString());

        assertEquals(result.err, PwCli.EXIT_OK, result.exit);
        String feature = Files.readString(
                project.resolve("src/test/resources/features/function/login.v1.feature"), StandardCharsets.UTF_8);
        assertEquals("需求正文一条 + 案例表三行 = 四条 Scenario",
                4, count(feature, "  Scenario: "));
        assertFalse("案例表不合成 Scenario Outline",
                feature.contains("Scenario Outline") || feature.contains("Examples"));
        assertTrue("场景名要带接口与期望，便于 review：" + feature,
                feature.contains("expect 400/USERNAME_REQUIRED"));
        assertFalse("feature 只描述 UI 行为，不放 api 校验步骤", feature.contains("the api"));
    }

    /** 期望不丢：落在生成的 Steps 类的清单里，运行时动态编排路由能力时取用。 */
    @Test
    public void apiExpectationsLandInTheGeneratedStepsClass() throws Exception {
        Path project = folder.newFolder("biz-api-expect").toPath();
        writeRequirement(project, "login", "v1", REQUIREMENT);
        writeApiCaseTable(project, "login", "login-submit.md", API_TABLE);

        Result result = run("gen", "--function", "login", "--module", project.toString());

        assertEquals(result.err, PwCli.EXIT_OK, result.exit);
        String steps = Files.readString(
                project.resolve("src/test/java/com/hsbc/cmb/hk/dbb/automation/tests/function/login/steps/LoginSteps.java"),
                StandardCharsets.UTF_8);
        assertTrue("期望清单要落在生成的 Steps 类里", steps.contains("API_EXPECTATIONS"));
        assertTrue(steps.contains("\"endpoint\", \"POST /api/login\""));
        assertTrue(steps.contains("\"expectStatus\", 400"));
        assertFalse("生成物不引入路由 DSL 依赖（路由能力由业务在运行时动态编排）",
                steps.contains("import com.hsbc.cmb.hk.dbb.automation.framework.route"));
    }

    /** 台账要能回答"这条用例来自哪张表"，还要带上生成期提醒。 */
    @Test
    public void ledgerRecordsApiCaseSourceAndWarnings() throws Exception {
        Path project = folder.newFolder("biz-api-ledger").toPath();
        writeRequirement(project, "login", "v1", REQUIREMENT);
        writeApiCaseTable(project, "login", "login-submit.md", """
                ## POST /api/login

                | username | clientType | status | code |
                |----------|------------|--------|------|
                | alice    | WEB        | 200    | OK   |
                """);

        Result result = run("gen", "--function", "login", "--module", project.toString(), "--json");

        assertEquals(result.err, PwCli.EXIT_OK, result.exit);
        JsonNode ledger = MAPPER.readTree(result.out);
        assertEquals("案例数进台账", 1, ledger.get("apiCases").asInt());
        assertEquals("案例表来源进台账", 1, ledger.get("apiCaseFiles").size());
        assertTrue(ledger.get("apiCaseFiles").get(0).asText()
                .endsWith("requirements/login/api/login-submit.md"));
        assertTrue("需求正文里没有的字段要提醒", ledger.get("warnings").size() >= 1);
        assertTrue(ledger.get("warnings").get(0).asText().contains("clientType"));
    }

    /** 案例表结构不合法必须报错并说清原因：静默少生成一条用例极难排查。 */
    @Test
    public void malformedApiCaseTableIsInputError() throws Exception {
        Path project = folder.newFolder("biz-api-bad").toPath();
        writeRequirement(project, "login", "v1", REQUIREMENT);
        writeApiCaseTable(project, "login", "login-submit.md", """
                ## POST /api/login

                | username | status | code |
                |----------|--------|------|
                | alice    | oops   | OK   |
                """);

        Result result = run("gen", "--function", "login", "--module", project.toString());

        assertEquals(PwCli.EXIT_INPUT, result.exit);
        assertTrue(result.err.contains("接口案例表"));
        assertTrue(result.err.contains("status"));
    }

    private static void writeRequirement(Path project, String function, String version, String text)
            throws IOException {
        Path file = project.resolve("requirements").resolve(function).resolve(version).resolve("requirement.md");
        Files.createDirectories(Objects.requireNonNull(file.getParent()));
        Files.writeString(file, text, StandardCharsets.UTF_8);
    }

    /** 接口案例表：{@code requirements/<function>/api/<name>.md}。 */
    private static void writeApiCaseTable(Path project, String function, String name, String text)
            throws IOException {
        Path file = project.resolve("requirements").resolve(function).resolve("api").resolve(name);
        Files.createDirectories(Objects.requireNonNull(file.getParent()));
        Files.writeString(file, text, StandardCharsets.UTF_8);
    }

    private static int count(String text, String needle) {
        int total = 0;
        for (int i = text.indexOf(needle); i >= 0; i = text.indexOf(needle, i + needle.length())) {
            total++;
        }
        return total;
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
