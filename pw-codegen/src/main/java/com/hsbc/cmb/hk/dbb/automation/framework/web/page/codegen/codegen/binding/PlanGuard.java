package com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.codegen.binding;

import com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.codegen.binding.FeatureGlueGenerator.BindingStep;
import com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.codegen.binding.FeatureGlueGenerator.FeatureGluePlan;
import com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.codegen.binding.FeatureGlueGenerator.Scenario;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 业务计划（{@link BindingPlanJson}）的<b>故事级</b>守卫：把"一个 Scenario 是一个业务故事"这条口径
 * 从注释变成生成前的硬校验。
 *
 * <p>为什么需要它：计划既可以由人写，也可以由<b>外部 LLM</b>按需求文本产出（框架内不内嵌模型）。
 * 模型很容易把录制层的东西直接写进场景——定位符、Scenario Outline、只有动作没有期望。
 * 这些产物语法上能编译，语义上却毁了 BDD：场景绑死在选择器上、或根本无法判断通过与否。
 * 因此校验放在生成之前，一次把全部问题报出来（不是遇到第一条就抛），让作者一轮改完。</p>
 *
 * <p>校验项：</p>
 * <ul>
 *   <li>短语里不得出现定位符（{@code role=} / {@code testid=} / {@code css=} / {@code xpath=} /
 *       {@code //} / {@code #id}）——定位属于页面对象，不属于故事；</li>
 *   <li>场景名不得以 {@code Scenario Outline} 形态表达（计划模型没有 Examples，出现即误用）；</li>
 *   <li>每个场景至少一条 {@code Given} 与一条 {@code Then}：只有 When 的场景无法判定结果；</li>
 *   <li>每个步骤必须给 {@code delegate}（或标记 {@code external}）：否则 Glue 会调用不存在的方法。</li>
 * </ul>
 */
final class PlanGuard {

    /** 场景里出现这些形态，说明录制层的定位被写进了故事。 */
    private static final List<Pattern> LOCATOR_TOKENS = List.of(
            Pattern.compile("(?i)\\b(role|testid|css|xpath|id)\\s*="),
            Pattern.compile("(^|[\\s\"'])(//|\\#)[A-Za-z\\[\\]]"));

    private static final Set<String> KEYWORDS = Set.of("Given", "When", "Then", "And", "But");

    private PlanGuard() {}

    /**
     * 校验计划的故事级口径。
     *
     * @throws IllegalArgumentException 存在任一违规；消息里逐条列出，便于一次改完
     */
    static void validate(FeatureGluePlan plan) {
        List<String> problems = new ArrayList<>();
        List<Scenario> scenarios = plan.scenarioList();
        if (scenarios.isEmpty()) {
            problems.add("plan has no scenario");
        }
        Set<String> titles = new java.util.LinkedHashSet<>();
        for (Scenario scenario : scenarios) {
            String name = scenario.name() == null ? "" : scenario.name().trim();
            if (name.isEmpty()) {
                problems.add("scenario without a title");
                continue;
            }
            if (!titles.add(name.toLowerCase(Locale.ROOT))) {
                problems.add("duplicate scenario title: " + name);
            }
            if (name.toLowerCase(Locale.ROOT).startsWith("scenario outline")
                    || name.toLowerCase(Locale.ROOT).contains("scenario outline:")) {
                problems.add("scenario outline is not supported (rerun counts scenarios, not rows): " + name);
            }
            List<BindingStep> steps = scenario.stepList();
            long given = count(steps, "Given");
            long then = count(steps, "Then");
            if (given == 0) {
                problems.add("scenario has no Given: " + name);
            }
            if (then == 0) {
                problems.add("scenario has no Then (nothing to assert): " + name);
            }
            for (BindingStep step : steps) {
                String keyword = step.keyword() == null ? "" : step.keyword().trim();
                if (!KEYWORDS.contains(keyword)) {
                    problems.add("unknown step keyword '" + keyword + "' in scenario: " + name);
                }
                String phrase = step.phrase() == null ? "" : step.phrase().trim();
                if (phrase.isEmpty()) {
                    problems.add("empty step text in scenario: " + name);
                    continue;
                }
                for (Pattern token : LOCATOR_TOKENS) {
                    if (token.matcher(phrase).find()) {
                        problems.add("step text carries a locator, keep locators in the page object: "
                                + phrase);
                        break;
                    }
                }
                if (step.delegateMethod() == null || step.delegateMethod().isBlank()) {
                    problems.add("step has no delegate method: " + phrase);
                } else if (!step.argList().isEmpty() && !step.forwardsParams()) {
                    //  数据给了却不透传，是最隐蔽的那种错：feature 里写着 "alice"，Steps 收到的是空气，
                    //  用例照样绿（点开登录页就算过），谁也不会发现断言的数据根本没进页面。
                    problems.add("step passes arguments but its delegate does not forward them "
                            + "(use delegateForwarding / \"forward\": true): " + phrase);
                }
            }
        }
        if (!problems.isEmpty()) {
            throw new IllegalArgumentException("business plan rejected: "
                    + String.join(" | ", problems));
        }
    }

    private static long count(List<BindingStep> steps, String keyword) {
        return steps.stream().filter(s -> keyword.equalsIgnoreCase(s.keyword())).count();
    }
}