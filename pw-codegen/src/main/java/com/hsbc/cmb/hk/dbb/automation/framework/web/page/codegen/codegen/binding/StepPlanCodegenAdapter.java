package com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.codegen.binding;

import com.hsbc.cmb.hk.dbb.automation.framework.agent.analysis.apicase.ApiCaseTable;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.Command;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.LocatorSpec;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.StepPlan;
import com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.codegen.CodegenMarkers;
import com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.codegen.binding.FeatureGlueGenerator.BindingStep;
import com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.codegen.binding.FeatureGlueGenerator.FeatureGluePlan;
import com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.codegen.binding.FeatureGlueGenerator.FeatureGlueResult;
import com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.codegen.binding.FeatureGlueGenerator.ParamType;
import com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.codegen.binding.FeatureGlueGenerator.Scenario;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * 路径 C 适配器：把已验证的 {@link StepPlan} 转成「{@code .feature} + 极薄 Glue + 配套 Steps 类」三件套，
 * 守 {@code Glue 只委托} 契约——Steps 类不含定位器/业务分支，仅声明与受控原语一一对应的方法，
 * 经 {@code StepPlanActionSink} 把执行推迟到测试运行时注入（编译/冒烟委托 CI 真实执行，I-02 红线）。
 *
 * <p>映射以每个动作的<b>规范参数名顺序</b>为单一事实源，同时驱动 Glue 的 {@code delegateForwarding}
 * 透传与 Steps 类的方法签名，确保两者始终一致（流水线另做 Glue/Steps 一致性校验）。</p>
 */
public final class StepPlanCodegenAdapter {

    public static final String DEFAULT_PACKAGE = "com.hsbc.cmb.hk.dbb.automation.generated.agent";
    public static final String SINK_PACKAGE =
            "com.hsbc.cmb.hk.dbb.automation.framework.agent.execution";

    private StepPlanCodegenAdapter() {
    }

    public static StepPlanCodegenResult toArtifacts(StepPlan plan) {
        return toArtifacts(plan, DEFAULT_PACKAGE);
    }

    public static StepPlanCodegenResult toArtifacts(StepPlan plan, String packageName) {
        return toArtifacts(plan, packageName, List.of());
    }

    /** 同上，但把接口案例表追加成独立 Scenario（草稿路径与按功能生成保持一致的口径）。 */
    public static StepPlanCodegenResult toArtifacts(StepPlan plan, String packageName,
                                                     List<ApiCaseTable> apiTables) {
        Objects.requireNonNull(plan, "plan");
        Objects.requireNonNull(packageName, "packageName");
        String featureName = plan.planId();
        return toArtifacts(plan, Naming.of(featureName, packageName), apiTables);
    }

    /**
     * 产物命名（功能维度的编排入口）。
     *
     * <p>默认命名由 {@code planId} 推导（{@code req-<hash>}），适合一次性草稿；但业务工程里产物要按功能
     * 组织（{@code login.v2.feature} / {@code LoginGlue.java}），因此调用方可以显式给出文件名、类名与包名。
     * 生成逻辑本身不变——变的只是"叫什么、在哪个包"。</p>
     *
     * @param featureName     Gherkin 里的 Feature 标题（人类可读，通常就是功能名）
     * @param featureFileName 显式文件名（{@code null} 时按 featureName 推导）
     * @param gluePackage     Glue 包名
     * @param glueClassName   Glue 类名（也是文件名，{@code <Class>.java}）
     * @param stepsPackage    Steps 包名（可与 Glue 不同：按角色分目录时必然不同）
     * @param stepsClassName  Steps 类名
     * @param tags            写在 Feature 上的标签（如 {@code @login @v2}），用于按功能/版本筛选执行
     */
    public record Naming(String featureName, String featureFileName,
                         String gluePackage, String glueClassName,
                         String stepsPackage, String stepsClassName,
                         String pagePackage, String pageClassName,
                         java.util.List<String> tags) {

        public Naming {
            Objects.requireNonNull(featureName, "featureName");
            Objects.requireNonNull(gluePackage, "gluePackage");
            Objects.requireNonNull(glueClassName, "glueClassName");
            Objects.requireNonNull(stepsPackage, "stepsPackage");
            Objects.requireNonNull(stepsClassName, "stepsClassName");
            Objects.requireNonNull(pagePackage, "pagePackage");
            Objects.requireNonNull(pageClassName, "pageClassName");
            tags = tags == null ? java.util.List.of() : java.util.List.copyOf(tags);
        }

        /** 不给页面对象命名时的默认：与 Steps 同包，类名 {@code <Feature>Page}。 */
        public Naming(String featureName, String featureFileName,
                      String gluePackage, String glueClassName,
                      String stepsPackage, String stepsClassName,
                      java.util.List<String> tags) {
            this(featureName, featureFileName, gluePackage, glueClassName,
                    stepsPackage, stepsClassName, stepsPackage, pascal(featureName) + "Page", tags);
        }

        /** 默认命名：Feature 名 = planId，Glue/Steps/Page 同包。 */
        static Naming of(String featureName, String packageName) {
            String cls = pascal(featureName);
            return new Naming(featureName, null, packageName, cls + "Glue",
                    packageName, cls + "Steps", packageName, cls + "Page", java.util.List.of());
        }
    }

    public static StepPlanCodegenResult toArtifacts(StepPlan plan, Naming naming) {
        return toArtifacts(plan, naming, List.of());
    }

    /**
     * 按显式目标生成，<b>并把接口案例表追加成独立 Scenario</b>。
     *
     * <p>接口案例表里的<b>一行 = 一条独立 Scenario</b>（不合成 Scenario Outline 的 Examples）：
     * 需求正文的 UI 步骤 + 这一行的字段取值。feature 里<b>没有 api 校验步骤</b>——
     * 路由能力（monitor / 断言 / mock / modify / delay）按业务需求在运行时动态编排，
     * 与业务仓既有做法一致；表格里的期望（status / code）落在生成的 Steps 类的
     * {@code API_EXPECTATIONS} 清单里，供运行时取用。</p>
     *
     * @param apiTables 接口案例表；为空时只生成需求正文那一条 Scenario（与旧行为一致）
     */
    public static StepPlanCodegenResult toArtifacts(StepPlan plan, Naming naming, List<ApiCaseTable> apiTables) {
        return toArtifacts(plan, naming, apiTables, StepVocabulary.configured());
    }

    /**
     * 带业务词表的生成：命中的动作序列抬升成<b>本仓已有的句式</b>，未命中的回落为录制级步骤。
     *
     * <p>抬升过的步骤不再生成 Glue 与 Steps 方法——它们由本仓自己的 step 类实现，
     * 生成器再写一遍就是重复定义。缺口（没有规则覆盖的动作）仍按低层步骤生成，
     * 这正是"生成物离交付还差什么"的可读报告。</p>
     *
     * @param vocabulary 业务词表；{@code null} 或空表等价于旧的录制级生成
     */
    public static StepPlanCodegenResult toArtifacts(StepPlan plan, Naming naming, List<ApiCaseTable> apiTables,
                                                    StepVocabulary vocabulary) {
        return toArtifacts(plan, naming, apiTables, vocabulary, StepRegistry.empty());
    }

    /**
     * 带业务词表与<b>本仓已注册句式</b>的生成。
     *
     * <p>{@code known} 里的句式不再生成 Glue：那句本仓已经有实现，再注册一遍会在 Cucumber
     * 注册阶段抛 {@code DuplicateStepDefinition}，整个套件起不来。这一条对录制级步骤和抬升后的
     * 业务步骤同样成立——所以按句型判定，而不是按"是不是抬升来的"。</p>
     *
     * @param known 本仓已有句式；{@code null} 等价于空表
     */
    public static StepPlanCodegenResult toArtifacts(StepPlan plan, Naming naming, List<ApiCaseTable> apiTables,
                                                    StepVocabulary vocabulary, StepRegistry known) {
        return toArtifacts(plan, naming, apiTables, vocabulary, known, java.util.Map.of());
    }

    /**
     * 同上，并接受<b>外部补齐的定位</b>（canonical → role/testid 形式的 canonical）。
     *
     * <p>页面对象的定位来自录制；录制里抓不到 role/testid 的（{@code css=}、{@code xpath=}）会进缺口清单。
     * 当有人（或 AI 看过页面无障碍树之后）把这些缺口补成 role/testid，就通过这里注入——
     * 生成器不改自己的判定口径，只接受"更稳的那一档"。</p>
     */
    public static StepPlanCodegenResult toArtifacts(StepPlan plan, Naming naming, List<ApiCaseTable> apiTables,
                                                    StepVocabulary vocabulary, StepRegistry known,
                                                    java.util.Map<String, String> locatorOverrides) {
        Objects.requireNonNull(naming, "naming");
        List<Command> cmds = plan.steps();
        if (cmds.isEmpty()) {
            throw new IllegalArgumentException("StepPlan 不含任何步骤，无法生成 BDD 资产");
        }
        StepVocabulary words = vocabulary == null ? StepVocabulary.empty() : vocabulary;
        StepRegistry registry = known == null ? StepRegistry.empty() : known;
        List<Planned> planned = reuse(planMappings(cmds, words), registry);
        FeatureGluePlan fplan = FeatureGluePlan.named(naming.featureName())
                .gluePackage(naming.gluePackage())
                .glueClass(naming.glueClassName())
                .steps(naming.stepsPackage(), naming.stepsClassName());
        if (naming.featureFileName() != null && !naming.featureFileName().isBlank()) {
            fplan.featureFileName(naming.featureFileName());
        }
        if (!naming.tags().isEmpty()) {
            fplan.tags(naming.tags().toArray(new String[0]));
        }
        Scenario scenario = Scenario.named(naming.featureName() + " scenario");
        for (Planned entry : planned) {
            scenario.step(toBindingStep(entry));
        }
        fplan.scenario(scenario);

        ApiCaseScenarioGenerator.Generated apiCases =
                ApiCaseScenarioGenerator.generate(naming.featureName(), cmds, apiTables);
        apiCases.scenarios().forEach(fplan::scenario);

        FeatureGlueResult gen = FeatureGlueGenerator.generate(fplan);
        String stepsSource = generateStepsClass(naming.stepsPackage(), naming.stepsClassName(), planned,
                apiCases.expectationsSource(), naming.featureName());
        PageObjectGenerator.Result page = PageObjectGenerator.generate(
                naming.pagePackage(), naming.pageClassName(), naming.featureName(), cmds, locatorOverrides);
        java.util.List<String> warnings = new java.util.ArrayList<>(apiCases.warnings());
        warnings.addAll(page.warnings());
        return new StepPlanCodegenResult(
                naming.featureName(),
                gen.featureFileName, gen.featureContent,
                gen.glueFileName, gen.glueContent,
                naming.stepsClassName() + ".java", stepsSource,
                page.fileName(), page.content(), page.gaps(),
                plan.planDigest(), warnings);
    }

    /**
     * 把命令序列规划成步骤：命中规则的一段命令压成一句业务步骤，其余逐条映射为录制级步骤。
     *
     * @return 规划结果，顺序与命令顺序一致（抬升会吸收多条命令）
     */
    static List<Planned> planMappings(List<Command> cmds, StepVocabulary vocabulary) {
        List<Planned> planned = new ArrayList<>();
        int index = 0;
        while (index < cmds.size()) {
            var lifted = vocabulary.lift(cmds, index);
            if (lifted.isPresent()) {
                StepVocabulary.Lifted step = lifted.get();
                //  参数名只是占位：Glue 不生成，feature 里的值来自词表实参。
                //  但 BindingStep 要求「占位符数 = 参数数」，否则在拼 feature 时就报错。
                List<String> names = new ArrayList<>();
                for (int i = 0; i < step.args().size(); i++) {
                    names.add("arg" + i);
                }
                planned.add(new Planned(new StepMapping(step.keyword(), step.phrase(), names, step.args(), null),
                        step.alreadyDefined(), step.ruleId()));
                index += step.consumed();
                continue;
            }
            planned.add(new Planned(mappingOf(cmds.get(index)), false, null));
            index++;
        }
        return planned;
    }

    /** 规划结果：映射本身 + 是否"本仓已有实现" + 来源规则（缺口为 {@code null}）。 */
    record Planned(StepMapping mapping, boolean external, String ruleId) {
    }

    /** 本仓已注册的句式改为"已有实现"：只写 feature，不生成 Glue/Steps。 */
    static List<Planned> reuse(List<Planned> planned, StepRegistry registry) {
        if (registry.isEmpty()) {
            return planned;
        }
        List<Planned> out = new ArrayList<>(planned.size());
        for (Planned entry : planned) {
            if (entry.external()) {
                out.add(entry);
                continue;
            }
            String definedBy = registry.definedBy(entry.mapping().phrase());
            out.add(definedBy == null ? entry : new Planned(entry.mapping(), true, definedBy));
        }
        return out;
    }

    /** 单条命令的录制级映射（API 用例表按行替换命令后走这条路，不参与抬升）。 */
    static BindingStep toBindingStep(Command cmd) {
        return toBindingStep(new Planned(mappingOf(cmd), false, null));
    }

    static BindingStep toBindingStep(Planned entry) {
        StepMapping m = entry.mapping();
        BindingStep bs = switch (m.keyword) {
            case "Given" -> BindingStep.given(m.phrase);
            case "When" -> BindingStep.when(m.phrase);
            case "And" -> BindingStep.of("And", m.phrase);
            case "But" -> BindingStep.of("But", m.phrase);
            default -> BindingStep.then(m.phrase);
        };
        for (String p : m.paramNames) {
            bs.param(p, ParamType.STRING);
        }
        for (String a : m.literalArgs) {
            bs.args(a);
        }
        if (entry.external()) {
            return bs.external();
        }
        if (m.paramNames.isEmpty()) {
            bs.delegate(m.delegate);
        } else {
            bs.delegateForwarding(m.delegate);
        }
        return bs;
    }

    private record StepMapping(String keyword, String phrase, List<String> paramNames,
                               List<String> literalArgs, String delegate) {
    }

    private static StepMapping mappingOf(Command cmd) {
        Command.ActionType a = cmd.action();
        LocatorSpec target = cmd.target();
        var params = cmd.params();
        return switch (a) {
            case NAVIGATE -> new StepMapping("Given", "I navigate to {string}",
                    List.of("url"), List.of(str(params.get("url"))), "navigateTo");
            case CLICK -> new StepMapping("When", "I click {string}",
                    List.of("target"), List.of(locatorArg(target)), "clickOn");
            case FILL -> new StepMapping("When", "I fill {string} with {string}",
                    List.of("target", "value"),
                    List.of(locatorArg(target), str(params.get("value"))), "fillWith");
            case SELECT -> new StepMapping("When", "I select {string} with option {string}",
                    List.of("target", "option"),
                    List.of(locatorArg(target), str(params.get("option"))), "selectIn");
            case CHECK -> new StepMapping("When", "I check {string}",
                    List.of("target"), List.of(locatorArg(target)), "check");
            case UNCHECK -> new StepMapping("When", "I uncheck {string}",
                    List.of("target"), List.of(locatorArg(target)), "uncheck");
            case WAIT -> new StepMapping("When", "I wait for {string}",
                    List.of("target"), List.of(locatorArg(target)), "waitFor");
            case ASSERT_VISIBLE -> new StepMapping("Then", "I expect {string} to be visible",
                    List.of("target"), List.of(locatorArg(target)), "expectVisible");
            case ASSERT_TEXT -> new StepMapping("Then", "I expect {string} to have text",
                    List.of("target"), List.of(locatorArg(target)), "expectText");
            case SWITCH_TO_POPUP -> new StepMapping("When", "I switch to the popup window",
                    List.of(), List.of(), "switchToPopup");
        };
    }

    private static String str(String s) {
        return s == null ? "" : s;
    }

    private static String locatorArg(LocatorSpec t) {
        return t == null ? "page" : t.canonical();
    }

    private static String generateStepsClass(String pkg, String className, List<Planned> planned,
                                             String expectationsSource, String featureName) {
        Set<String> emitted = new java.util.HashSet<>();
        StringBuilder methods = new StringBuilder();
        StringBuilder gaps = new StringBuilder();
        for (Planned entry : planned) {
            StepMapping m = entry.mapping();
            if (entry.external()) {
                //  本仓已有实现的句子：不生成方法，只记一笔来源，便于评审时核对"这句话谁实现"
                gaps.append("//           ").append(m.phrase).append("  ← rule '").append(entry.ruleId()).append("'\n");
                continue;
            }
            if (m.delegate == null || !emitted.add(m.delegate)) {
                continue;
            }
            String params = joinTyped(m.paramNames);
            methods.append("    public void ").append(m.delegate).append("(").append(params).append(") {\n");
            methods.append("        sink().").append(m.delegate)
                    .append("(").append(String.join(", ", m.paramNames)).append(");\n");
            methods.append("    }\n\n");
        }
        boolean withExpectations = expectationsSource != null && !expectationsSource.isBlank();
        return new StringBuilder()
                //  首行必须带规范生成标记：覆盖守卫（CodegenFileWriter）据此判断"这是生成物，可以覆盖"。
                //  少了它，第二次生成会被当成"要覆盖手写代码"而拒绝——生成 → 改需求 → 再生成这条
                //  主流程就断了。
                .append("// ").append(CodegenMarkers.GENERATED_MARKER)
                .append(" — pw-agent StepPlanCodegenAdapter（路径 C 闭环）\n")
                .append("package ").append(pkg).append(";\n\n")
                .append("import ").append(SINK_PACKAGE).append(".StepPlanActionSink;\n")
                .append("import ").append(SINK_PACKAGE).append(".StepPlanActionSinks;\n")
                .append("\n")
                .append("/**\n")
                .append(" * 路径 C 生成的 Steps 类：由 agent StepPlan 转换，委托 StepPlanActionSink 执行。\n")
                .append(" * 服务于 feature ").append(featureName == null ? "(unknown)" : featureName).append("。\n")
                .append(" * 不含定位器与业务分支；执行由测试运行时经 StepPlanActionSinks 注入的 sink 提供（CI/agent 装配）。\n")
                .append(" *\n")
                .append(" * <p><b>sink 是按需取的，不在构造期取</b>：sink 只在语义 Agent 启用时才有\n")
                .append(" * （{@code -Dpw.agent.semantic.enabled=true}）。若在字段初始化里取，一个还没到执行阶段的\n")
                .append(" * 草稿 feature 就会在 Glue 构造时抛异常 —— Cucumber 的 ObjectFactory 随之失败，\n")
                .append(" * 结果是<b>整个套件起不来</b>（连与它无关的用例也一起报错），而不是那一条用例失败。</p>\n")
                .append(" */\n")
                .append("public class ").append(className).append(" {\n\n")
                .append("    private StepPlanActionSink sink() {\n")
                .append("        return StepPlanActionSinks.requireCurrent();\n")
                .append("    }\n\n")
                .append(gaps.length() == 0 ? "" : "    // 本仓已有实现的步骤（本类不再生成）：\n" + gaps + "\n")
                .append(methods)
                .append(withExpectations ? expectationsSource : "")
                .append("}\n")
                .toString();
    }

    private static String joinTyped(List<String> names) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < names.size(); i++) {
            if (i > 0) {
                sb.append(", ");
            }
            sb.append("String ").append(names.get(i));
        }
        return sb.toString();
    }

    private static String pascal(String s) {
        StringBuilder sb = new StringBuilder();
        boolean upper = true;
        for (char c : s.toCharArray()) {
            if (Character.isLetterOrDigit(c)) {
                sb.append(upper ? Character.toUpperCase(c) : c);
                upper = false;
            } else {
                upper = true;
            }
        }
        String r = sb.toString();
        return r.isEmpty() ? "Generated" : r;
    }

    /** 三件套产物 + 溯源指纹（供落库与一致性校验）+ 生成期提醒。 */
    public static final class StepPlanCodegenResult {
        public final String featureName;
        public final String featureFileName;
        public final String featureContent;
        public final String glueFileName;
        public final String glueContent;
        public final String stepsFileName;
        public final String stepsContent;
        public final String pageFileName;
        public final String pageContent;
        /** 补不上的定位（已写进页面对象的 TODO 注释，同时外传成清单）。 */
        public final java.util.List<PageObjectGenerator.Gap> pageGaps;
        public final String planDigest;
        /** 生成期提醒（如案例表的字段在需求正文里没有对应输入项）。 */
        public final java.util.List<String> warnings;

        StepPlanCodegenResult(String featureName, String featureFileName, String featureContent,
                              String glueFileName, String glueContent, String stepsFileName,
                              String stepsContent, String pageFileName, String pageContent,
                              java.util.List<PageObjectGenerator.Gap> pageGaps,
                              String planDigest, java.util.List<String> warnings) {
            this.featureName = featureName;
            this.featureFileName = featureFileName;
            this.featureContent = featureContent;
            this.glueFileName = glueFileName;
            this.glueContent = glueContent;
            this.stepsFileName = stepsFileName;
            this.stepsContent = stepsContent;
            this.pageFileName = pageFileName;
            this.pageContent = pageContent;
            this.pageGaps = pageGaps == null ? java.util.List.of() : java.util.List.copyOf(pageGaps);
            this.planDigest = planDigest;
            this.warnings = warnings == null ? java.util.List.of() : java.util.List.copyOf(warnings);
        }
    }
}
