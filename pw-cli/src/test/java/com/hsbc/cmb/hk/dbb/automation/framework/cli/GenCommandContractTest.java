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

    /** 预检开关只对"按功能生成"有意义：草稿目录每次都是新的，没有可比对的旧文件。 */
    @Test
    public void checkWithoutFunctionIsUsageError() {
        Result result = run("gen", "--text", REQUIREMENT, "--check");

        assertEquals(PwCli.EXIT_USAGE, result.exit);
        assertTrue(result.err.contains("--check"));
    }

    /**
     * 需求变了、脚本还是老的，是最贵的一种错：测试还绿，行为已经不对。
     *
     * <p>默认口径是<b>收敛</b>：把仓里那条场景按新需求改写，旧块归档到 {@code ~/.pw}，
     * 报告里逐行列出删了什么、加了什么。仓必须一直是最新的，否则"生成完还要人再点一次"很快就会失效。</p>
     */
    @Test
    public void changedStepsInHandwrittenFeatureAreRewrittenAndReported() throws Exception {
        Path project = folder.newFolder("biz-change").toPath();
        Path home = folder.newFolder("pw-home").toPath();
        writeRequirement(project, "login", "v1", REQUIREMENT);
        assertEquals(PwCli.EXIT_OK,
                run("gen", "--function", "login", "--module", project.toString()).exit);

        Path feature = project.resolve("src/test/resources/features/function/login.v1.feature");
        //  去掉生成标记 = 模拟人写过的 feature；带标记的整份归生成器所有，重跑本就该覆盖
        Files.writeString(feature, withoutMarker(Files.readString(feature, StandardCharsets.UTF_8)),
                StandardCharsets.UTF_8);

        writeRequirement(project, "login", "v1", REQUIREMENT.replace("username=alice", "username=bob"));
        Result updated = withHome(home, () -> run("gen", "--function", "login",
                "--module", project.toString()));

        assertEquals(updated.err, PwCli.EXIT_OK, updated.exit);
        String rewritten = Files.readString(feature, StandardCharsets.UTF_8);
        assertTrue("需求变了，仓里必须跟着变", rewritten.contains("bob"));
        assertFalse("旧值被替换掉", rewritten.contains("alice"));

        Path report = firstFileEndingWith(home, "change-report.md");
        String body = Files.readString(report, StandardCharsets.UTF_8);
        assertTrue(body.contains("## behavior changed"));
        assertTrue("报告要给出删了哪一行", body.contains("- removed: "));
        assertTrue("报告要给出加了哪一行", body.contains("+ added: "));
        assertTrue("旧块要归档，覆盖不等于丢失", body.contains("previous blocks archived under"));

        Path archived = firstFileEndingWith(home, ".feature");
        assertTrue("归档里能查到改写前的原文",
                Files.readString(archived, StandardCharsets.UTF_8).contains("alice"));
    }

    /** 预检：只问"仓里追得上需求吗"，不写盘；追不上就退出码 3。 */
    @Test
    public void checkReportsDriftWithoutTouchingTheRepo() throws Exception {
        Path project = folder.newFolder("biz-check").toPath();
        Path home = folder.newFolder("pw-home-check").toPath();
        writeRequirement(project, "login", "v1", REQUIREMENT);
        assertEquals(PwCli.EXIT_OK,
                run("gen", "--function", "login", "--module", project.toString()).exit);

        Path feature = project.resolve("src/test/resources/features/function/login.v1.feature");
        Files.writeString(feature, withoutMarker(Files.readString(feature, StandardCharsets.UTF_8)),
                StandardCharsets.UTF_8);
        String handwritten = Files.readString(feature, StandardCharsets.UTF_8);

        writeRequirement(project, "login", "v1", REQUIREMENT.replace("username=alice", "username=bob"));
        Result drift = withHome(home, () -> run("gen", "--function", "login",
                "--module", project.toString(), "--check"));

        assertEquals(drift.err, PwCli.EXIT_FAILED, drift.exit);
        assertTrue(drift.err.contains("behind the requirement"));
        assertEquals("预检一个字都不写", handwritten, Files.readString(feature, StandardCharsets.UTF_8));
        Files.deleteIfExists(feature);
    }

    /** 确认过就走：{@code --accept-changes} 按新需求重写那一条，退出码回到 0。 */
    @Test
    public void acceptChangesRewritesTheScenarioAndPasses() throws Exception {
        Path project = folder.newFolder("biz-accept").toPath();
        Path home = folder.newFolder("pw-home-accept").toPath();
        writeRequirement(project, "login", "v1", REQUIREMENT);
        assertEquals(PwCli.EXIT_OK,
                run("gen", "--function", "login", "--module", project.toString()).exit);

        Path feature = project.resolve("src/test/resources/features/function/login.v1.feature");
        Files.writeString(feature, withoutMarker(Files.readString(feature, StandardCharsets.UTF_8)),
                StandardCharsets.UTF_8);
        String handwritten = Files.readString(feature, StandardCharsets.UTF_8);

        writeRequirement(project, "login", "v1", REQUIREMENT.replace("username=alice", "username=bob"));
        Result accepted = withHome(home, () -> run("gen", "--function", "login",
                "--module", project.toString(), "--augment", "--accept-changes"));

        assertEquals(accepted.err, PwCli.EXIT_OK, accepted.exit);
        String rewritten = Files.readString(feature, StandardCharsets.UTF_8);
        assertNotEquals("确认过就必须真的落到文件里", handwritten, rewritten);
        assertTrue("重写后仍是一条正常的 feature", rewritten.contains("Scenario:"));
        assertFalse("重写不是这份文件的删除重建：Feature 头还在", rewritten.isBlank());
    }

    /** 去掉首行的生成标记（带标记的文件归生成器所有，增量模式会整份覆盖）。 */
    private static String withoutMarker(String feature) {
        String[] lines = feature.split("\n", -1);
        StringBuilder out = new StringBuilder();
        boolean skipped = false;
        for (String line : lines) {
            if (!skipped && line.contains("GENERATED")) {
                skipped = true;
                continue;
            }
            out.append(line).append('\n');
        }
        return out.toString();
    }

    private static Path firstFileEndingWith(Path root, String suffix) throws IOException {
        try (Stream<Path> stream = Files.walk(root)) {
            return stream.filter(p -> p.toString().endsWith(suffix)).findFirst()
                    .orElseThrow(() -> new AssertionError("应生成 " + suffix + "，实际目录："
                            + root));
        }
    }

    /** 把 {@code pw.home} 指到临时目录：变更报告属于用户目录，测试不该写进真实 {@code ~/.pw}。 */
    private static Result withHome(Path home, java.util.function.Supplier<Result> body) {
        String previous = System.getProperty("pw.home");
        System.setProperty("pw.home", home.toString());
        try {
            return body.get();
        } finally {
            if (previous == null) {
                System.clearProperty("pw.home");
            } else {
                System.setProperty("pw.home", previous);
            }
        }
    }

    /**
     * 需求语义由 LLM / 人写成计划：一个 Scenario 是一个故事，没有定位符。
     *
     * <p>框架只负责三件事——故事级校验、按功能落点、收敛；Steps / 页面对象<b>不生成</b>，
     * 新步骤是独立的代码任务，不能靠模板伪造。</p>
     */
    @Test
    public void businessPlanGeneratesFeatureAndGlueOnly() throws Exception {
        Path project = folder.newFolder("biz-plan").toPath();
        Path home = folder.newFolder("pw-home-plan").toPath();
        Path plan = folder.newFolder("plan-in").toPath().resolve("login.plan.json");
        Files.writeString(plan, PLAN, StandardCharsets.UTF_8);

        Result result = withHome(home, () -> run("gen", "--function", "login",
                "--module", project.toString(), "--plan", plan.toString()));

        assertEquals(result.err, PwCli.EXIT_OK, result.exit);
        Path feature = project.resolve("src/test/resources/features/function/login.v1.feature");
        String body = Files.readString(feature, StandardCharsets.UTF_8);
        assertTrue("故事要原样落进 feature", body.contains("Given I am on the logon page"));
        assertTrue("期望要原样落进 feature", body.contains("Then I expect the home page"));

        Path glue = firstFileEndingWith(project, "Glue.java");
        assertTrue("Glue 由绑定计划生成", Files.readString(glue, StandardCharsets.UTF_8).contains("steps."));
        boolean stepsPresent;
        try (Stream<Path> stream = Files.walk(project)) {
            stepsPresent = stream.anyMatch(p -> p.toString().endsWith("Steps.java"));
        }
        assertFalse("计划不产生 Steps：新步骤是独立的代码任务", stepsPresent);
    }

    /** 定位符写进故事是最常见的模型错误：能编译，但场景被绑死在选择器上。 */
    @Test
    public void businessPlanWithLocatorInStepIsRejected() throws Exception {
        Path project = folder.newFolder("biz-plan-bad").toPath();
        Path plan = folder.newFolder("plan-in-bad").toPath().resolve("login.plan.json");
        Files.writeString(plan, PLAN.replace("I am on the logon page",
                "I am on role=button;name=Logon"), StandardCharsets.UTF_8);

        Result result = run("gen", "--function", "login", "--module", project.toString(),
                "--plan", plan.toString());

        assertEquals(PwCli.EXIT_INPUT, result.exit);
        assertTrue(result.err.contains("business plan rejected"));
        assertTrue(result.err.contains("locator"));
    }

    /** 数据给了却不透传：feature 写着 "alice"，Steps 收到空气，用例还是绿的。 */
    @Test
    public void businessPlanWithArgsButNoForwardingIsRejected() throws Exception {
        Path project = folder.newFolder("biz-plan-fwd").toPath();
        Path plan = folder.newFolder("plan-in-fwd").toPath().resolve("login.plan.json");
        Files.writeString(plan, PLAN.replace("\"forward\": true,", ""), StandardCharsets.UTF_8);

        Result result = run("gen", "--function", "login", "--module", project.toString(),
                "--plan", plan.toString());

        assertEquals(PwCli.EXIT_INPUT, result.exit);
        assertTrue(result.err.contains("does not forward"));
    }

    /** 计划只描述故事，落点仍由功能分区决定：没有 --function 就无处安放 Glue 包名。 */
    @Test
    public void planWithoutFunctionIsUsageError() throws Exception {
        Path plan = folder.newFolder("plan-in-nofn").toPath().resolve("login.plan.json");
        Files.writeString(plan, PLAN, StandardCharsets.UTF_8);

        Result result = run("gen", "--plan", plan.toString());

        assertEquals(PwCli.EXIT_USAGE, result.exit);
        assertTrue(result.err.contains("--plan"));
    }

    /** 需求改了，代码里哪些东西该跟着动：先出影响报告，删不删另说。 */
    @Test
    public void impactReportsOrphansButOnlyPruneRemovesThem() throws Exception {
        Path project = folder.newFolder("biz-impact").toPath();
        Path home = folder.newFolder("pw-home-impact").toPath();
        writeRequirement(project, "login", "v1", REQUIREMENT);
        Path steps = project.resolve(
                "src/test/java/com/hsbc/cmb/hk/dbb/automation/tests/function/login/steps/LegacySteps.java");
        //  夹具自带注解桩：校验期的 javac 没有业务仓依赖，缺了它编译不过
        writeFile(project.resolve("src/test/java/io/cucumber/java/en/Then.java"), """
                package io.cucumber.java.en;

                public @interface Then {
                    String value();
                }
                """);
        writeFile(steps, """
                package com.hsbc.cmb.hk.dbb.automation.tests.function.login.steps;

                import io.cucumber.java.en.Then;

                public class LegacySteps {
                    @Then("the old dashboard is shown")
                    public void oldDashboard() {}
                }
                """);

        Result generated = withHome(home, () -> run("gen", "--function", "login",
                "--module", project.toString()));
        assertEquals(generated.out + generated.err, PwCli.EXIT_OK, generated.exit);
        String impact = Files.readString(firstFileEndingWith(home, ".impact.md"), StandardCharsets.UTF_8);
        assertTrue(impact, impact.contains("delete candidates"));
        assertTrue("孤儿要指名道姓", impact.contains("the old dashboard is shown"));
        assertTrue("默认不删代码", Files.readString(steps, StandardCharsets.UTF_8).contains("oldDashboard"));

        Path runDir = folder.newFolder("biz-impact-run").toPath();
        Result pruned = withHome(home, () -> run("gen", "--function", "login",
                "--module", project.toString(), "--prune-orphans", "--run-dir", runDir.toString()));
        assertEquals(pruned.err, PwCli.EXIT_OK, pruned.exit);
        assertFalse("显式开关才删", Files.readString(steps, StandardCharsets.UTF_8).contains("oldDashboard"));
        boolean archived;
        try (Stream<Path> stream = Files.walk(home)) {
            archived = stream.filter(p -> p.toString().replace('\\', '/').contains("/previous/login.v1/"))
                    .filter(p -> p.toString().endsWith("LegacySteps.java"))
                    .anyMatch(p -> {
                        try {
                            return Files.readString(p, StandardCharsets.UTF_8).contains("oldDashboard");
                        } catch (java.io.IOException e) {
                            return false;
                        }
                    });
        }
        assertTrue("删之前必须归档，且归档里要是删除前的原文", archived);

        JsonNode ledger = MAPPER.readTree(Files.readString(runDir.resolve("gen/gen.json")));
        assertTrue("影响报告路径必须进台账", ledger.has("impactFile"));
        assertTrue("删除明细必须进台账", ledger.has("pruned"));
        boolean recorded = false;
        for (JsonNode entry : ledger.get("pruned")) {
            recorded |= entry.get("symbols").toString().contains("the old dashboard is shown");
        }
        assertTrue("删掉的符号要能回溯", recorded);
    }

    /**
     * 删除失败（归档写不进）必须抬退出码、单独报"孤儿删除失败"，
     * 不能吞成"影响报告写不进"，也不能在归档失败后改写源码。
     */
    @Test
    public void pruneFailureRaisesExitAndIsNotMisreportedAsReportWriteFailure() throws Exception {
        Path project = folder.newFolder("biz-prune-fail").toPath();
        Path home = folder.newFolder("pw-home-prune-fail").toPath();
        writeRequirement(project, "login", "v1", REQUIREMENT);
        writeFile(project.resolve("src/test/java/io/cucumber/java/en/Then.java"), """
                package io.cucumber.java.en;

                public @interface Then {
                    String value();
                }
                """);
        Path steps = project.resolve(
                "src/test/java/com/hsbc/cmb/hk/dbb/automation/tests/function/login/steps/LegacySteps.java");
        writeFile(steps, """
                package com.hsbc.cmb.hk.dbb.automation.tests.function.login.steps;

                import io.cucumber.java.en.Then;

                public class LegacySteps {
                    @Then("the old dashboard is shown")
                    public void oldDashboard() {}
                }
                """);

        //  先生成一次（不删），确认孤儿已被识别、impact.md 已落盘
        Result generated = withHome(home, () -> run("gen", "--function", "login",
                "--module", project.toString()));
        assertEquals(generated.err, PwCli.EXIT_OK, generated.exit);

        //  归档目录位置放一个普通文件：prune 建归档目录时必然 IOException
        Path impact = firstFileEndingWith(home, ".impact.md");
        Path previous = Objects.requireNonNull(impact.getParent()).resolve("previous");
        Files.writeString(previous, "not a directory", StandardCharsets.UTF_8);

        String before = Files.readString(steps, StandardCharsets.UTF_8);
        Path runDir = folder.newFolder("biz-prune-fail-run").toPath();
        Result result = withHome(home, () -> run("gen", "--function", "login",
                "--module", project.toString(), "--prune-orphans", "--run-dir", runDir.toString()));

        assertEquals(PwCli.EXIT_FAILED, result.exit);
        assertTrue("删除失败必须报成孤儿删除失败，实际：" + result.err,
                result.err.contains("孤儿删除失败"));
        assertFalse("不能误报成影响报告写不进，实际：" + result.err,
                result.err.contains("影响报告写不进"));
        assertEquals("归档失败时源码不能被改写", before,
                Files.readString(steps, StandardCharsets.UTF_8));

        JsonNode ledger = MAPPER.readTree(Files.readString(runDir.resolve("gen/gen.json")));
        assertEquals(PwCli.EXIT_FAILED, ledger.get("exitCode").asInt());
        assertTrue("台账必须记录删除失败状态", ledger.has("pruneStatus"));
        assertTrue("失败原因要进台账",
                ledger.get("pruneStatus").asText().contains("prune failed"));
        assertEquals("失败时不得有删除明细", 0, ledger.get("pruned").size());
    }

    /** 首次生成时目标 feature 尚不存在：报告必须写 NEW，不能在写盘后一律报 UPDATE。 */
    @Test
    public void firstGenerationReportsFeatureAsNew() throws Exception {
        Path project = folder.newFolder("biz-role").toPath();
        Path home = folder.newFolder("pw-home-role").toPath();
        writeRequirement(project, "login", "v1", REQUIREMENT);

        Result result = withHome(home, () -> run("gen", "--function", "login",
                "--module", project.toString()));

        assertEquals(result.err, PwCli.EXIT_OK, result.exit);
        String impact = Files.readString(firstFileEndingWith(home, ".impact.md"), StandardCharsets.UTF_8);
        assertTrue(impact, impact.contains("- feature: NEW"));
    }

    /** 同名的功能落在不同分区：impact 报告必须各写各的，后跑的不能覆盖先跑的。 */
    @Test
    public void impactReportsAreSeparatedByArea() throws Exception {
        Path project = folder.newFolder("biz-area").toPath();
        Path home = folder.newFolder("pw-home-area").toPath();
        writeRequirement(project, "login", "v1", REQUIREMENT);

        Result logon = withHome(home, () -> run("gen", "--function", "login",
                "--module", project.toString(), "--area", "logon"));
        assertEquals(logon.err, PwCli.EXIT_OK, logon.exit);
        Result homepage = withHome(home, () -> run("gen", "--function", "login",
                "--module", project.toString(), "--area", "homepage"));
        assertEquals(homepage.err, PwCli.EXIT_OK, homepage.exit);

        boolean logonReport = false;
        boolean homepageReport = false;
        try (Stream<Path> files = Files.walk(home)) {
            for (Path file : files.filter(p -> p.toString().endsWith(".impact.md")).toList()) {
                String name = Objects.requireNonNull(file.getFileName()).toString();
                logonReport |= name.equals("logon.login.v1.impact.md");
                homepageReport |= name.equals("homepage.login.v1.impact.md");
            }
        }
        assertTrue("logon 分区报告必须独立", logonReport);
        assertTrue("homepage 分区报告必须独立", homepageReport);
    }

    /** 分区不只隔离 impact：变更报告与被改写场景的归档原文都不能被后跑的分区盖掉。 */
    @Test
    public void areaScopedChangeReportsAndArchivesDoNotCollide() throws Exception {
        Path project = folder.newFolder("biz-area-state").toPath();
        Path home = folder.newFolder("pw-home-area-state").toPath();
        writeRequirement(project, "login", "v1", REQUIREMENT);

        assertEquals(PwCli.EXIT_OK, withHome(home, () -> run("gen", "--function", "login",
                "--module", project.toString(), "--area", "logon")).exit);
        Path logonFeature = project.resolve(
                "src/test/resources/features/function/logon/login.v1.feature");
        Files.writeString(logonFeature,
                withoutMarker(Files.readString(logonFeature, StandardCharsets.UTF_8)),
                StandardCharsets.UTF_8);
        writeRequirement(project, "login", "v1", REQUIREMENT.replace("username=alice", "username=bob"));
        assertEquals(PwCli.EXIT_OK, withHome(home, () -> run("gen", "--function", "login",
                "--module", project.toString(), "--area", "logon")).exit);
        assertEquals(PwCli.EXIT_OK, withHome(home, () -> run("gen", "--function", "login",
                "--module", project.toString(), "--area", "homepage")).exit);

        Path changes = Objects.requireNonNull(firstFileEndingWith(home, ".impact.md").getParent());
        assertTrue("logon 的变更报告不能被覆盖",
                Files.isRegularFile(changes.resolve("logon.login.v1.change-report.md")));
        assertTrue("logon 归档的旧场景原文不能被覆盖",
                Files.isDirectory(changes.resolve("previous").resolve("logon.login.v1")));
        assertTrue("homepage 有独立 impact",
                Files.isRegularFile(changes.resolve("homepage.login.v1.impact.md")));
    }

    /** 上下文包同样带分区：两个分区的 brief 不能互相覆盖。 */
    @Test
    public void briefReportsAreSeparatedByArea() throws Exception {
        Path project = folder.newFolder("biz-area-brief").toPath();
        Path home = folder.newFolder("pw-home-area-brief").toPath();
        writeRequirement(project, "login", "v1", REQUIREMENT);

        assertEquals(PwCli.EXIT_OK, withHome(home, () -> run("gen", "--function", "login",
                "--module", project.toString(), "--area", "logon", "--brief")).exit);
        assertEquals(PwCli.EXIT_OK, withHome(home, () -> run("gen", "--function", "login",
                "--module", project.toString(), "--area", "homepage", "--brief")).exit);

        boolean logon = false;
        boolean homepage = false;
        try (Stream<Path> files = Files.walk(home)) {
            for (Path file : files.filter(p -> p.toString().endsWith(".brief.json")).toList()) {
                String name = Objects.requireNonNull(file.getFileName()).toString();
                logon |= name.equals("logon.login.v1.brief.json");
                homepage |= name.equals("homepage.login.v1.brief.json");
            }
        }
        assertTrue("logon 的 brief 必须独立", logon);
        assertTrue("homepage 的 brief 必须独立", homepage);
    }

    /** inline 注解两端同源：不会被判成永远删不掉的孤儿，prune 不该因此变红。 */
    @Test
    public void inlineAnnotationDoesNotFailPrune() throws Exception {
        Path project = folder.newFolder("biz-inline").toPath();
        Path home = folder.newFolder("pw-home-inline").toPath();
        Path runDir = folder.newFolder("biz-inline-run").toPath();
        writeRequirement(project, "login", "v1", REQUIREMENT);
        writeFile(project.resolve("src/test/java/io/cucumber/java/en/Then.java"), """
                package io.cucumber.java.en;

                public @interface Then {
                    String value();
                }
                """);
        writeFile(project.resolve(
                "src/test/java/com/hsbc/cmb/hk/dbb/automation/tests/function/login/steps/LegacySteps.java"), """
                package com.hsbc.cmb.hk.dbb.automation.tests.function.login.steps;

                import io.cucumber.java.en.Then;

                public class LegacySteps {
                    public @Then("inline step") void inline() {}
                }
                """);

        Result result = withHome(home, () -> run("gen", "--function", "login",
                "--module", project.toString(), "--prune-orphans", "--run-dir", runDir.toString()));

        assertEquals(result.err, PwCli.EXIT_OK, result.exit);
        JsonNode ledger = MAPPER.readTree(Files.readString(runDir.resolve("gen/gen.json")));
        assertFalse(ledger.get("pruneFailed").asBoolean());
        assertEquals(0, ledger.get("pruneSkipped").size());
    }

    /** 判定要删、实际没删必须抬失败并把原因写进报告与台账。 */
    @Test
    public void skippedPruneMakesGenerationFailAndIsRecorded() throws Exception {
        Path project = folder.newFolder("biz-prune-skip").toPath();
        Path home = folder.newFolder("pw-home-prune-skip").toPath();
        writeRequirement(project, "login", "v1", REQUIREMENT);
        writeFile(project.resolve("src/test/java/io/cucumber/java/en/Then.java"), """
                package io.cucumber.java.en;

                public @interface Then {
                    String value();
                }
                """);
        writeFile(project.resolve(
                "src/test/java/com/hsbc/cmb/hk/dbb/automation/tests/function/login/steps/LegacySteps.java"), """
                package com.hsbc.cmb.hk.dbb.automation.tests.function.login.steps;

                import io.cucumber.java.en.Then;

                public class LegacySteps {
                    @Then("dup")
                    void one() {}

                    @Then("dup")
                    void two() {}
                }
                """);
        Path runDir = folder.newFolder("biz-prune-skip-run").toPath();

        Result result = withHome(home, () -> run("gen", "--function", "login",
                "--module", project.toString(), "--prune-orphans", "--run-dir", runDir.toString()));

        assertEquals(result.err, PwCli.EXIT_FAILED, result.exit);
        assertTrue(result.err, result.err.contains("孤儿删除未完成"));
        assertTrue("不得误报成生成失败", result.err.contains("孤儿删除未完成："));
        assertFalse("生成本身是成功的，别把人带偏", result.err.contains("生成失败："));
        String impact = Files.readString(firstFileEndingWith(home, ".impact.md"), StandardCharsets.UTF_8);
        assertTrue("报告要写明跳过原因", impact.contains("(ambiguous)"));
        String steps = Files.readString(project.resolve(
                "src/test/java/com/hsbc/cmb/hk/dbb/automation/tests/function/login/steps/LegacySteps.java"),
                StandardCharsets.UTF_8);
        assertEquals("没删成就一行都别动", 2, count(steps, "@Then(\"dup\")"));

        JsonNode ledger = MAPPER.readTree(Files.readString(runDir.resolve("gen/gen.json")));
        assertTrue("台账要标记删除失败", ledger.get("pruneFailed").asBoolean());
        boolean dupPruned = false;
        for (JsonNode entry : ledger.get("pruned")) {
            dupPruned |= entry.get("symbols").toString().contains("dup");
        }
        assertFalse("没删成的定义不得计入已删", dupPruned);
        assertTrue("台账要记录跳过明细", ledger.get("pruneSkipped").size() >= 1);
        assertEquals("ambiguous", ledger.get("pruneSkipped").get(0).get("reason").asText());
    }

    /** plan 只写 feature + glue，旧 steps 可能被整批判成孤儿：禁止与删除开关组合。 */
    @Test
    public void pruneOrphansIsRejectedWithPlan() {
        Result result = run("gen", "--function", "login", "--plan", "plan.json", "--prune-orphans");

        assertEquals(PwCli.EXIT_USAGE, result.exit);
        assertTrue(result.err.contains("--prune-orphans"));
    }

    /** --check 预检一次盘都不写：连 gen 目录和台账都不该留下。 */
    @Test
    public void checkDoesNotWriteLedger() throws Exception {
        Path project = folder.newFolder("biz-check-ledger").toPath();
        Path runDir = folder.newFolder("biz-check-ledger-run").toPath();
        writeRequirement(project, "login", "v1", REQUIREMENT);
        assertEquals(PwCli.EXIT_OK, run("gen", "--function", "login",
                "--module", project.toString()).exit);

        Result check = run("gen", "--function", "login", "--module", project.toString(),
                "--check", "--run-dir", runDir.toString());

        assertEquals(check.err, PwCli.EXIT_OK, check.exit);
        assertFalse("--check 不得建 gen 目录", Files.exists(runDir.resolve("gen")));
        assertFalse("--check 不得写 gen.json", Files.exists(runDir.resolve("gen/gen.json")));
    }

    /** 预检不写盘：impact.md 也不能在 --check 时被创建或改写。 */
    @Test
    public void checkDoesNotWriteImpactReport() throws Exception {
        Path project = folder.newFolder("biz-impact-check").toPath();
        Path home = folder.newFolder("pw-home-impact-check").toPath();
        writeRequirement(project, "login", "v1", REQUIREMENT);
        withHome(home, () -> run("gen", "--function", "login", "--module", project.toString()));
        Path impact = firstFileEndingWith(home, ".impact.md");
        String before = Files.readString(impact, StandardCharsets.UTF_8);
        long mtime = Files.getLastModifiedTime(impact).toMillis();

        Result check = withHome(home, () -> run("gen", "--function", "login",
                "--module", project.toString(), "--check"));

        assertEquals(check.err, PwCli.EXIT_OK, check.exit);
        assertEquals("--check 不得改写 impact.md", before,
                Files.readString(impact, StandardCharsets.UTF_8));
        assertEquals("--check 不得触碰 impact.md", mtime,
                Files.getLastModifiedTime(impact).toMillis());
    }

    /** --check 不写盘，与 --prune-orphans 互斥：预检只该回答"落后没有"。 */
    @Test
    public void pruneOrphansIsRejectedWithCheck() {
        Result result = run("gen", "--function", "login", "--check", "--prune-orphans");
        assertEquals(PwCli.EXIT_USAGE, result.exit);
        assertTrue(result.err.contains("--prune-orphans"));
    }

    /** 上下文包：模型写计划前要先知道本仓已有什么，不能靠猜。 */
    @Test
    public void briefExportsContextUnderUserHome() throws Exception {
        Path project = folder.newFolder("biz-brief").toPath();
        Path home = folder.newFolder("pw-home-brief").toPath();
        writeRequirement(project, "login", "v1", REQUIREMENT);
        //  先落一份产物，brief 才有场景与页面字段可导
        assertEquals(PwCli.EXIT_OK, withHome(home, () -> run("gen", "--function", "login",
                "--module", project.toString())).exit);

        Result result = withHome(home, () -> run("gen", "--function", "login",
                "--module", project.toString(), "--brief"));

        assertEquals(result.err, PwCli.EXIT_OK, result.exit);
        Path brief = firstFileEndingWith(home, ".brief.json");
        assertTrue("brief 落在用户目录，不进业务仓",
                brief.toString().contains("briefs"));
        String body = Files.readString(brief, StandardCharsets.UTF_8);
        assertTrue(body.contains("\"function\" : \"login\""));
        assertTrue("要给出本仓已注册的句式", body.contains("\"steps\""));
        assertTrue("要给出该功能已有场景", body.contains("existingScenarios"));
        assertTrue("要给出计划模板", body.contains("planTemplate"));
        assertFalse("brief 只读，不碰业务仓的 feature",
                Files.readString(project.resolve(
                        "src/test/resources/features/function/login.v1.feature"), StandardCharsets.UTF_8)
                        .contains("planTemplate"));
    }

    /** 盘点：旧位置的用例不进资产索引，这是事实；先列清楚再决定采用还是合并。 */
    @Test
    public void inventoryReportsLegacyFeaturesAndProblems() throws Exception {
        Path project = folder.newFolder("biz-inventory").toPath();
        Path home = folder.newFolder("pw-home-inventory").toPath();
        Path legacy = project.resolve("src/test/resources/features/web/login_dbb.feature");
        Path legacyParent = legacy.getParent();
        if (legacyParent == null) {
            throw new IllegalStateException("test path has no parent: " + legacy);
        }
        Files.createDirectories(legacyParent);
        Files.writeString(legacy, """
                Feature: legacy logon

                  Scenario: legacy logon scenario
                    Given I navigate to "https://portal.example.test/logon"
                    When I fill "role=textbox;name=username" with "alice"
                """, StandardCharsets.UTF_8);

        Result result = withHome(home, () -> run("gen", "--module", project.toString(), "--inventory"));

        assertEquals(result.err, PwCli.EXIT_OK, result.exit);
        Path report = firstFileEndingWith(home, "features.md");
        String body = Files.readString(report, StandardCharsets.UTF_8);
        assertTrue("旧位置的用例要被认出来", body.contains("legacy"));
        assertTrue("建议命令要能直接抄", body.contains("pw gen --function login_dbb"));
        assertTrue("没有 Then 的场景无法判定通过", body.contains("scenario without Then"));
        assertTrue("定位符进故事要被点名", body.contains("locator in scenario text"));
        assertFalse("盘点只读，不搬文件", Files.exists(
                project.resolve("src/test/resources/features/function")));
    }

    /** 路径本身就是资产：glue / steps / pageObject 站错目录、短语重复注册，都要在盘点里说清。 */
    @Test
    public void inventoryCoversGlueStepsAndPageObjectPaths() throws Exception {
        Path project = folder.newFolder("biz-assets").toPath();
        Path home = folder.newFolder("pw-home-assets").toPath();
        Path functionBase = project.resolve(
                "src/test/java/com/hsbc/cmb/hk/dbb/automation/tests/function");
        writeFile(functionBase.resolve("login/steps/LoginSteps.java"), """
                class LoginSteps {
                    @Then("the home heading is shown")
                    void home() {}
                }
                """);
        writeFile(functionBase.resolve("login/page/LoginPage.java"), """
                class LoginPage {
                    @RoleElement(name = "username") RoleElement usernameInput;
                }
                """);
        writeFile(project.resolve("src/test/java/legacy/OldSteps.java"), """
                class OldSteps {
                    @Then("the home heading is shown")
                    void home() {}
                }
                """);

        Result result = withHome(home, () -> run("gen", "--module", project.toString(), "--inventory"));

        assertEquals(result.err, PwCli.EXIT_OK, result.exit);
        String assets = Files.readString(firstFileEndingWith(home, "assets.md"), StandardCharsets.UTF_8);
        assertTrue("四类角色都要列出来", assets.contains("pageObject") && assets.contains("steps"));
        assertTrue("站错目录要标 legacy location", assets.contains("legacy location"));
        assertTrue("重复短语在注册期就炸", assets.contains("the home heading is shown"));
        assertTrue(assets, assets.contains("DuplicateStepDefinition"));
        assertTrue("在标准落点的要标 in place", assets.contains("in place"));
    }

    /** 计划要覆盖的业务可能已经在别的 feature 里：brief 必须把它给出来。 */
    @Test
    public void briefListsRepoFeaturesOutsideTheTargetFunction() throws Exception {
        Path project = folder.newFolder("biz-brief-repo").toPath();
        Path home = folder.newFolder("pw-home-brief-repo").toPath();
        writeRequirement(project, "login", "v1", REQUIREMENT);
        Path legacy = project.resolve("src/test/resources/features/web/login_dbb.feature");
        Path legacyParent = legacy.getParent();
        if (legacyParent == null) {
            throw new IllegalStateException("test path has no parent: " + legacy);
        }
        Files.createDirectories(legacyParent);
        Files.writeString(legacy, """
                Feature: legacy logon

                  Scenario: legacy logon scenario
                    Given logon DBB "O63_SIT1" environment as user "WP7UAT2_2"
                    Then the home heading is shown
                """, StandardCharsets.UTF_8);

        Result result = withHome(home, () -> run("gen", "--function", "login",
                "--module", project.toString(), "--brief"));

        assertEquals(result.err, PwCli.EXIT_OK, result.exit);
        String body = Files.readString(firstFileEndingWith(home, ".brief.json"), StandardCharsets.UTF_8);
        assertTrue("仓里其它 feature 的场景要出现在上下文包里", body.contains("repoFeatures"));
        assertTrue(body.contains("legacy logon scenario"));
    }

    @Test
    public void briefWithoutFunctionIsUsageError() {
        Result result = run("gen", "--brief");

        assertEquals(PwCli.EXIT_USAGE, result.exit);
        assertTrue(result.err.contains("--brief"));
    }

    /** 一份最小业务计划：三段故事、无定位、每步声明委托。 */
    private static final String PLAN = """
            {
              "version": 1,
              "featureName": "Logon",
              "scenarios": [{
                "name": "Maker logs on with valid credentials",
                "steps": [
                  {"keyword": "Given", "phrase": "I am on the logon page", "delegate": "step1"},
                  {"keyword": "When", "phrase": "I log on as {string}", "delegate": "logon", "forward": true,
                   "params": [{"name": "user", "type": "string"}], "args": ["alice"]},
                  {"keyword": "Then", "phrase": "I expect the home page", "delegate": "step9"}
                ]
              }]
            }
            """;

    private static void writeRequirement(Path project, String function, String version, String text)
            throws IOException {
        Path file = project.resolve("requirements").resolve(function).resolve(version).resolve("requirement.md");
        Files.createDirectories(Objects.requireNonNull(file.getParent()));
        Files.writeString(file, text, StandardCharsets.UTF_8);
    }

    /** 任意落点的源码/资源文件（盘点用例要摆出"站错目录"的资产）。 */
    private static void writeFile(Path file, String text) throws IOException {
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
