package com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.codegen.binding;

import com.hsbc.cmb.hk.dbb.automation.framework.agent.analysis.apicase.ApiCaseTable;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.analysis.apicase.ApiCaseTableParser;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * 接口案例表 → 独立 Scenario 的生成契约。
 *
 * <p>三条硬契约：① 一行一个案例 → 一条独立 Scenario（不合成 Outline）；
 * ② feature 里只有 UI 行为，<b>没有 api 校验步骤</b>（路由能力留给运行时动态编排）；
 * ③ 期望（status / code）不丢，落在生成的 Steps 类的期望清单里。</p>
 */
public class ApiCaseScenarioCodegenTest {

    private static final String REQUIREMENT = "Feature: 登录\n"
            + "URL: https://example.test/logon\n"
            + "数据: username=alice, password=Secret#1\n"
            + "Scenario: 提交登录\nWhen 填写表单\nThen 显示成功";

    private static final String API_TABLE = """
            ## POST /api/login

            | username | password | status | code              |
            |----------|----------|--------|-------------------|
            | ""       | Secret#1 | 400    | USERNAME_REQUIRED  |
            | alice    | 123456   | 400    | PASSWORD_TOO_SHORT |
            | alice    | Secret#1 | 200    | OK                 |
            """;

    @Test
    public void eachApiRowBecomesItsOwnScenario() throws Exception {
        Path root = Files.createTempDirectory("pw-api-case-");
        try {
            Generated generated = generate(root);

            assertEquals("需求正文一条 + 案例表三行 = 四条 Scenario",
                    4, count(generated.feature(), "  Scenario: "));
            assertFalse("案例表不合成 Scenario Outline",
                    generated.feature().contains("Scenario Outline")
                            || generated.feature().contains("Examples"));
            assertTrue("案例场景要带接口与期望，便于 review：" + generated.feature(),
                    generated.feature().contains(
                            "POST /api/login - username=, password=Secret#1 - expect 400/USERNAME_REQUIRED"));
            assertTrue(generated.feature().contains("expect 400/PASSWORD_TOO_SHORT"));
            assertTrue(generated.feature().contains("expect 200/OK"));
        } finally {
            deleteRecursively(root);
        }
    }

    @Test
    public void featureCarriesNoApiAssertionStep() throws Exception {
        Path root = Files.createTempDirectory("pw-api-nostep-");
        try {
            Generated generated = generate(root);

            assertFalse("feature 只描述 UI 行为，不放 api 校验步骤",
                    generated.feature().contains("the api"));
            assertFalse("生成物不引入路由 DSL 依赖（路由能力由业务在运行时动态编排）",
                    generated.steps().contains("import com.hsbc.cmb.hk.dbb.automation.framework.route"));
            assertFalse(generated.glue().contains("import com.hsbc.cmb.hk.dbb.automation.framework.route"));
        } finally {
            deleteRecursively(root);
        }
    }

    @Test
    public void rowValuesReplaceTheRequirementData() throws Exception {
        Path root = Files.createTempDirectory("pw-api-values-");
        try {
            Generated generated = generate(root);

            assertTrue("案例行的取值要顶替需求正文的取值",
                    generated.feature().contains("I fill \"role=textbox;name=username\" with \"\""));
            assertTrue(generated.feature().contains("I fill \"role=textbox;name=password\" with \"123456\""));
        } finally {
            deleteRecursively(root);
        }
    }

    @Test
    public void expectationsLandInTheGeneratedStepsClass() throws Exception {
        Path root = Files.createTempDirectory("pw-api-expect-");
        try {
            Generated generated = generate(root);

            assertTrue("期望清单要落在生成的 Steps 类里",
                    generated.steps().contains("API_EXPECTATIONS"));
            assertTrue(generated.steps().contains("\"endpoint\", \"POST /api/login\""));
            assertTrue(generated.steps().contains("\"pattern\", \"/api/login\""));
            assertTrue(generated.steps().contains("\"expectStatus\", 400"));
            assertTrue("业务码是字符串就按字符串断言",
                    generated.steps().contains("\"expectJsonPath\", java.util.Map.of(\"$.code\", \"USERNAME_REQUIRED\")"));
        } finally {
            deleteRecursively(root);
        }
    }

    @Test
    public void numericBusinessCodeKeepsItsJsonType() throws Exception {
        Path root = Files.createTempDirectory("pw-api-num-");
        try {
            ApiCaseTable table = ApiCaseTableParser.parse("""
                    ## GET /api/ping

                    | status | code |
                    |--------|------|
                    | 200    | 0    |
                    """, "ping.md");
            RequirementScriptService.Result result = RequirementScriptService.generate(
                    REQUIREMENT, target(root), List.of(table));

            assertEquals(RequirementScriptService.EXIT_OK, result.exitCode());
            String steps = Files.readString(root.resolve("steps/LoginSteps.java"), StandardCharsets.UTF_8);
            assertTrue("裸数字业务码按 JSON 数字断言（否则与字符串 '0' 永远不等）",
                    steps.contains("java.util.Map.of(\"$.code\", 0)"));
        } finally {
            deleteRecursively(root);
        }
    }

    @Test
    public void verificationPassesAndWarnsAboutUnmappedFields() throws Exception {
        Path root = Files.createTempDirectory("pw-api-verify-");
        try {
            ApiCaseTable table = ApiCaseTableParser.parse("""
                    ## POST /api/login

                    | username | clientType | status | code |
                    |----------|------------|--------|------|
                    | alice    | WEB        | 200    | OK   |
                    """, "login.md");
            RequirementScriptService.Result result = RequirementScriptService.generate(
                    REQUIREMENT, target(root), List.of(table));

            assertEquals(result.message(), RequirementScriptService.EXIT_OK, result.exitCode());
            assertTrue("校验要通过（Glue/Steps 一致 + javac）",
                    result.verification().issues().isEmpty());
            assertEquals("PASS", result.verification().status());
            assertEquals("需求正文里没有的字段要提醒", 1, result.warnings().size());
            assertTrue(result.warnings().get(0).contains("clientType"));
        } finally {
            deleteRecursively(root);
        }
    }

    // ------------------------------------------------------------------

    /**
     * 同一功能再生成一次必须成功（覆盖守卫只认自己生成的产物）。
     *
     * <p>"生成 → 改需求/案例表 → 再生成"是主流程；生成物若首行没带规范标记，
     * 第二次就会被当成"要覆盖手写代码"而拒绝，这条主流程就断了。</p>
     */
    @Test
    public void regeneratingOverTheSameTargetsSucceeds() throws Exception {
        Path root = Files.createTempDirectory("pw-api-regen-");
        try {
            ApiCaseTable table = ApiCaseTableParser.parse(API_TABLE, "login-submit.md");
            RequirementScriptService.Result first = RequirementScriptService.generate(
                    REQUIREMENT, target(root), List.of(table));
            assertEquals(first.message(), RequirementScriptService.EXIT_OK, first.exitCode());

            RequirementScriptService.Result second = RequirementScriptService.generate(
                    REQUIREMENT, target(root), List.of(table));

            assertEquals("第二次生成必须成功：" + second.message(),
                    RequirementScriptService.EXIT_OK, second.exitCode());
        } finally {
            deleteRecursively(root);
        }
    }

    private static Generated generate(Path root) throws Exception {
        ApiCaseTable table = ApiCaseTableParser.parse(API_TABLE, "login-submit.md");
        RequirementScriptService.Result result = RequirementScriptService.generate(
                REQUIREMENT, target(root), List.of(table));
        assertEquals(result.message(), RequirementScriptService.EXIT_OK, result.exitCode());
        return new Generated(
                Files.readString(root.resolve("features/login.v1.feature"), StandardCharsets.UTF_8),
                Files.readString(root.resolve("glue/LoginGlue.java"), StandardCharsets.UTF_8),
                Files.readString(root.resolve("steps/LoginSteps.java"), StandardCharsets.UTF_8));
    }

    private static RequirementScriptService.Target target(Path root) {
        return new RequirementScriptService.Target(
                root.resolve("features/login.v1.feature"),
                root.resolve("glue/LoginGlue.java"),
                root.resolve("steps/LoginSteps.java"),
                "login",
                "com.example.login.glue", "LoginGlue",
                "com.example.login.steps", "LoginSteps",
                List.of("login", "v1"));
    }

    private record Generated(String feature, String glue, String steps) {
    }

    private static int count(String text, String needle) {
        int total = 0;
        for (int i = text.indexOf(needle); i >= 0; i = text.indexOf(needle, i + needle.length())) {
            total++;
        }
        return total;
    }

    private static void deleteRecursively(Path root) throws Exception {
        try (java.util.stream.Stream<Path> paths = Files.walk(root)) {
            paths.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (Exception ignored) {
                    // 临时目录清理失败不影响断言
                }
            });
        }
    }
}
