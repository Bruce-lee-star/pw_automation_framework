package com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.codegen.binding;

import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.StepPlan;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/**
 * 业务步骤词表契约测试：录制级动作序列被抬升成本仓已有的业务句式，且<b>不重复注册</b>。
 *
 * <p>断言重点不在"生成了什么"，而在"没生成什么"——抬升过的句子若再生成一遍 Glue，
 * Cucumber 注册阶段就抛 {@code DuplicateStepDefinition}，整个套件起不来。</p>
 */
public class StepVocabularyTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static final String PLAN_JSON = """
            {
              "schemaVersion": 1,
              "planId": "logon-happy-path",
              "steps": [
                {"action":"NAVIGATE","params":{"url":"https://portal.example.com/logon"}},
                {"action":"FILL","target":"css=#userName","params":{"value":"alice"}},
                {"action":"FILL","target":"css=#password","params":{"value":"secret"}},
                {"action":"CLICK","target":"css=#next"},
                {"action":"ASSERT_VISIBLE","target":"css=#home"}
              ]
            }
            """;

    private static final String VOCAB_JSON = """
            {
              "rules": [
                {
                  "id": "logon",
                  "match": [
                    {"action": "FILL", "target": "css=#userName"},
                    {"action": "FILL", "target": "css=#password"},
                    {"action": "CLICK", "target": "css=#next"}
                  ],
                  "emit": {
                    "keyword": "Given",
                    "phrase": "logon DBB {string} environment as user {string}",
                    "args": ["const:O63_SIT1", "value:0"],
                    "definedBy": "tests/glue/LogonGlue.java:logon"
                  }
                }
              ]
            }
            """;

    private Path vocab(String json) throws Exception {
        Path file = tmp.newFile("steps-map.json").toPath();
        Files.writeString(file, json, StandardCharsets.UTF_8);
        return file;
    }

    private static StepPlanCodegenAdapter.Naming naming() {
        return new StepPlanCodegenAdapter.Naming("logon_happy_path", null, "glue", "LogonHappyPathGlue",
                "steps", "LogonHappyPathSteps", List.of("@web"));
    }

    @Test
    public void lifts_a_command_sequence_into_a_business_step() throws Exception {
        StepVocabulary vocabulary = StepVocabulary.load(vocab(VOCAB_JSON));

        StepPlanCodegenAdapter.StepPlanCodegenResult result = StepPlanCodegenAdapter.toArtifacts(
                StepPlan.parse(PLAN_JSON), naming(), List.of(), vocabulary);

        String feature = result.featureContent;
        assertTrue("三条控件动作应被抬升成一句业务步骤，实际:\n" + feature,
                feature.contains("logon DBB \"O63_SIT1\" environment as user \"alice\""));
        assertFalse("抬升后不应残留填充密码这类控件级步骤", feature.contains("with \"secret\""));
        assertTrue("未命中规则的导航仍是录制级步骤", feature.contains("I navigate to"));
    }

    @Test
    public void lifted_steps_are_not_generated_again() throws Exception {
        StepVocabulary vocabulary = StepVocabulary.load(vocab(VOCAB_JSON));

        StepPlanCodegenAdapter.StepPlanCodegenResult result = StepPlanCodegenAdapter.toArtifacts(
                StepPlan.parse(PLAN_JSON), naming(), List.of(), vocabulary);

        assertFalse("本仓已实现的句子不得再生成 Glue：重复注册会让整个套件起不来\n" + result.glueContent,
                result.glueContent.contains("logon DBB"));
        assertFalse("Steps 也不得生成对应方法",
                result.stepsContent.contains("public void logon"));
        assertTrue("缺口步骤仍然生成 Glue，便于看出还差什么",
                result.glueContent.contains("I navigate to"));
        assertTrue("Steps 里记一笔来源，评审时能对上规则",
                result.stepsContent.contains("rule 'logon'"));
    }

    @Test
    public void unbalanced_placeholders_are_rejected_at_load_time() throws Exception {
        String broken = VOCAB_JSON.replace("\"args\": [\"const:O63_SIT1\", \"value:0\"]",
                "\"args\": [\"const:O63_SIT1\"]");
        Path file = vocab(broken);

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> StepVocabulary.load(file));
        assertTrue("错误必须指出占位符与实参不齐: " + error.getMessage(),
                error.getMessage().contains("placeholder"));
    }

    @Test
    public void missing_value_falls_back_to_the_recording_step() throws Exception {
        //  规则要吃 CLICK 的 url，而 CLICK 没有 url：值取不到就不抬升，回落为录制级步骤
        String unreachable = """
                {
                  "rules": [
                    {
                      "id": "needs-url",
                      "match": [{"action": "CLICK", "target": "css=#next"}],
                      "emit": {"keyword": "When", "phrase": "open portal {string}", "args": ["url:0"]}
                    }
                  ]
                }
                """;
        StepVocabulary vocabulary = StepVocabulary.load(vocab(unreachable));

        StepPlanCodegenAdapter.StepPlanCodegenResult result = StepPlanCodegenAdapter.toArtifacts(
                StepPlan.parse(PLAN_JSON), naming(), List.of(), vocabulary);

        assertFalse("取不到实参就不抬升：宁可留缺口，也不要生成一句参数为空的业务步骤",
                result.featureContent.contains("open portal"));
        assertTrue("应回落为点击动作", result.featureContent.contains("I click"));
    }

    @Test
    public void url_constraint_grounds_a_rule_to_its_own_page() throws Exception {
        //  "填两个框再点一下"这种东西每个页面都有。用 URL 把规则钉在登录页上，
        //  否则同一个动作序列在任何双字段表单上都会被抬成"登录"。
        String grounded = """
                {
                  "rules": [
                    {
                      "id": "logon-grounded",
                      "match": [
                        {"action": "NAVIGATE", "url": "/logon"},
                        {"action": "FILL"},
                        {"action": "FILL"},
                        {"action": "CLICK"}
                      ],
                      "emit": {"keyword": "Given", "phrase": "logon DBB {string} environment as user {string}",
                               "args": ["const:O63_SIT1", "value:1"]}
                    }
                  ]
                }
                """;
        StepVocabulary vocabulary = StepVocabulary.load(vocab(grounded));
        String plan = PLAN_JSON.replace("https://portal.example.com/logon", "https://portal.example.com/dashboard");

        StepPlanCodegenAdapter.StepPlanCodegenResult offPage = StepPlanCodegenAdapter.toArtifacts(
                StepPlan.parse(plan), naming(), List.of(), vocabulary);
        assertFalse("URL 不匹配就不该抬升，实际:\n" + offPage.featureContent,
                offPage.featureContent.contains("logon DBB"));

        StepPlanCodegenAdapter.StepPlanCodegenResult onPage = StepPlanCodegenAdapter.toArtifacts(
                StepPlan.parse(PLAN_JSON), naming(), List.of(), vocabulary);
        assertTrue("URL 匹配时四步压成一句", onPage.featureContent.contains("logon DBB"));
    }

    @Test
    public void url_constraint_on_a_non_navigate_action_is_rejected() throws Exception {
        String broken = """
                {
                  "rules": [
                    {
                      "id": "bad",
                      "match": [{"action": "CLICK", "url": "/logon"}],
                      "emit": {"keyword": "When", "phrase": "click it"}
                    }
                  ]
                }
                """;
        Path file = vocab(broken);

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> StepVocabulary.load(file));
        assertTrue("必须指出只有 NAVIGATE 带 url: " + error.getMessage(),
                error.getMessage().contains("only NAVIGATE"));
    }

    @Test
    public void empty_vocabulary_keeps_legacy_behaviour() {
        assertTrue(StepVocabulary.empty().isEmpty());

        StepPlanCodegenAdapter.StepPlanCodegenResult result = StepPlanCodegenAdapter.toArtifacts(
                StepPlan.parse(PLAN_JSON), naming(), List.of(), StepVocabulary.empty());

        assertTrue("无词表时与引入抬升前一致", result.featureContent.contains("I fill"));
        assertFalse(result.featureContent.contains("logon DBB"));
    }
}