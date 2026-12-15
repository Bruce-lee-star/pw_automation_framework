package com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.codegen.binding;

import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.StepPlan;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * "已有就不新建"的契约：本仓已注册的句式不重复生成，手写文件只追加缺口。
 *
 * <p>两条断言都盯着"没做什么"：没重复注册（否则整个套件起不来）、没覆盖人工方法（否则历史修正被冲掉）。</p>
 */
public class ArtifactReuseTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static final String PLAN_JSON = """
            {
              "schemaVersion": 1,
              "planId": "logon-happy-path",
              "steps": [
                {"action":"NAVIGATE","params":{"url":"https://portal.example.com/logon"}},
                {"action":"FILL","target":"css=#userName","params":{"value":"alice"}},
                {"action":"CLICK","target":"css=#next"}
              ]
            }
            """;

    private static StepPlanCodegenAdapter.Naming naming() {
        return new StepPlanCodegenAdapter.Naming("logon_happy_path", null, "glue", "LogonHappyPathGlue",
                "steps", "LogonHappyPathSteps", List.of());
    }

    /** 本仓的 LogonGlue：手写，已有 {@code I fill ... with ...} 这句。 */
    private static final String EXISTING_GLUE = """
            package tests.glue;

            import io.cucumber.java.en.Given;

            public class LogonGlue {

                @Given("I fill {string} with {string}")
                public void fillWith(String target, String value) {
                    // 人工修过：这里补了重试
                    steps.fillWith(target, value);
                }
            }
            """;

    @Test
    public void registered_phrase_is_not_generated_again() throws Exception {
        Path javaRoot = tmp.newFolder("java").toPath();
        Path glueDir = Files.createDirectories(javaRoot.resolve("tests/glue"));
        Files.writeString(glueDir.resolve("LogonGlue.java"), EXISTING_GLUE, StandardCharsets.UTF_8);

        StepRegistry registry = StepRegistry.scan(javaRoot);
        assertEquals("应扫到一句已注册句式", 1, registry.size());
        assertTrue(registry.contains("I fill {string} with {string}"));

        StepPlanCodegenAdapter.StepPlanCodegenResult result = StepPlanCodegenAdapter.toArtifacts(
                StepPlan.parse(PLAN_JSON), naming(), List.of(), StepVocabulary.empty(), registry);

        assertFalse("这句本仓已经有了，不得再生成 Glue：重复注册会让整个套件起不来\n" + result.glueContent,
                result.glueContent.contains("I fill {string} with {string}"));
        assertTrue("没有的句式照常生成缺口", result.glueContent.contains("I navigate to {string}"));
        assertTrue("feature 里该句照常出现", result.featureContent.contains("I fill"));
    }

    @Test
    public void augment_appends_only_missing_members_and_keeps_manual_bodies() {
        String desired = """
                package tests.glue;

                public class LogonHappyPathGlue {

                    @Given("I fill {string} with {string}")
                    public void fillWith(String target, String value) {
                        steps.fillWith(target, value);
                    }

                    @Then("I expect {string} to be visible")
                    public void expectVisible(String target) {
                        steps.expectVisible(target);
                    }
                }
                """;

        ArtifactAugmenter.Merge merge = ArtifactAugmenter.mergeGlue(EXISTING_GLUE, desired, "appended by pw gen");

        assertTrue(merge.changed());
        assertEquals(List.of("I expect {string} to be visible"), merge.added());
        assertEquals(List.of("I fill {string} with {string}"), merge.skipped());
        assertTrue("人工补的重试必须还在", merge.content().contains("这里补了重试"));
        assertEquals("已有的填充方法不能出现第二份", 1,
                merge.content().split("public void fillWith", -1).length - 1);
        assertTrue("新增方法要真的进来了", merge.content().contains("expectVisible"));
        assertTrue(merge.content().trim().endsWith("}"));
    }

    @Test
    public void augment_is_a_no_op_when_nothing_is_missing() {
        String desired = """
                public class LogonGlue {

                    @Given("I fill {string} with {string}")
                    public void fillWith(String target, String value) {
                        steps.fillWith(target, value);
                    }
                }
                """;

        ArtifactAugmenter.Merge merge = ArtifactAugmenter.mergeGlue(EXISTING_GLUE, desired, "banner");

        assertFalse("没有缺口就不要动文件", merge.changed());
        assertEquals(EXISTING_GLUE, merge.content());
    }

    @Test
    public void steps_class_dedupes_by_signature() {
        String existing = """
                public class LogonHappyPathSteps {

                    public void fillWith(String target, String value) {
                        sink().fillWith(target, value);
                    }
                }
                """;
        String desired = """
                public class LogonHappyPathSteps {

                    public void fillWith(String target, String value) {
                        sink().fillWith(target, value);
                    }

                    public void clickOn(String target) {
                        sink().clickOn(target);
                    }
                }
                """;

        ArtifactAugmenter.Merge merge = ArtifactAugmenter.mergeSteps(existing, desired, "appended by pw gen");

        assertEquals(List.of("clickOn"), merge.added());
        assertEquals(List.of("fillWith"), merge.skipped());
        assertEquals("同名方法不能有两份", 1, merge.content().split("public void fillWith", -1).length - 1);
    }

    @Test
    public void registry_ignores_non_java_and_missing_root() throws Exception {
        Path root = tmp.newFolder("empty").toPath();
        assertEquals(0, StepRegistry.scan(root).size());
        assertEquals(0, StepRegistry.scan(root.resolve("does-not-exist")).size());
    }

    /** 注释里的用法示例不是已注册步骤：否则 brief 会给出本仓根本没有的句式。 */
    @Test
    public void registry_ignores_phrases_inside_comments() throws Exception {
        Path root = tmp.newFolder("commented").toPath();
        Path file = root.resolve("LoginSteps.java");
        Files.writeString(file, """
                class LoginSteps {
                    /**
                     * 用法示例：
                     * @Given("logon DBB {string} environment as user {string}")
                     */
                    // @When("I comment out a step")
                    @Then("the home heading is shown")
                    void home() {
                        String notAComment = "// not a comment";
                    }
                }
                """, StandardCharsets.UTF_8);

        StepRegistry registry = StepRegistry.scan(root);

        assertEquals(1, registry.size());
        assertTrue(registry.contains("the home heading is shown"));
        assertFalse(registry.contains("logon DBB {string} environment as user {string}"));
    }
}