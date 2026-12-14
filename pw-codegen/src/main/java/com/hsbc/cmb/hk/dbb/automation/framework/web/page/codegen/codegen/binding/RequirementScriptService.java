package com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.codegen.binding;

import com.hsbc.cmb.hk.dbb.automation.framework.agent.analysis.apicase.ApiCaseTable;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.analysis.requirement.RequirementPlanService;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.analysis.requirement.RequirementTextAnalysis;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.analysis.requirement.RequirementTextSource;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.StepPlan;
import com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.codegen.CodegenFileWriter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 需求文本 → 脚本文件 → 确定性验证的一站式服务（无浏览器、无 LLM、无网络）。
 *
 * <p>产物是草稿脚本：菜单/字段角色由需求解析保守推定，验证只保证结构自洽与可编译，
 * 业务逻辑仍需评审或接真实浏览器回归。</p>
 */
public final class RequirementScriptService {

    public static final int EXIT_OK = 0;
    public static final int EXIT_INPUT_ERROR = 1;
    public static final int EXIT_CONFLICT = 2;

    private static final String DEFAULT_PACKAGE = "com.hsbc.cmb.hk.dbb.automation.generated.agent";

    private static final java.util.regex.Pattern SCENARIO =
            java.util.regex.Pattern.compile("(?m)^  (Scenario|Scenario Outline):\\s*(.+)$");

    /**
     * 手写的 Glue/Steps：只追加缺口成员。
     *
     * <p>自己生成的（首行带生成标记）按契约可以覆盖；手写的一份只追加，
     * 追加内容由 {@link ArtifactAugmenter} 保证不碰已有方法体。</p>
     */
    private static String augmentJava(Path file, String desired, boolean glue, String featureName,
                                      List<String> notes) throws IOException {
        if (!Files.isRegularFile(file) || CodegenFileWriter.isGenerated(file)) {
            return desired;
        }
        String existing = Files.readString(file, StandardCharsets.UTF_8);
        String banner = "appended by pw gen: " + featureName;
        ArtifactAugmenter.Merge merge = glue
                ? ArtifactAugmenter.mergeGlue(existing, desired, banner)
                : ArtifactAugmenter.mergeSteps(existing, desired, banner);
        notes.add(file.getFileName() + ": "
                + (merge.changed() ? "appended " + merge.added() : "nothing to append")
                + (merge.skipped().isEmpty() ? "" : "; already present " + merge.skipped()));
        return merge.changed() ? merge.content() : existing;
    }

    /**
     * 手写的 feature：按场景标题追加新场景，已有场景一行不改。
     *
     * <p>增强一个已有功能时，最怕的是把别人写的场景覆盖掉——那等于把历史用例删了还没人知道。
     * 所以这里只做"标题不存在才追加"。</p>
     */
    private static String augmentFeature(Path file, String desired, List<String> notes) throws IOException {
        if (!Files.isRegularFile(file) || CodegenFileWriter.isGenerated(file)) {
            return desired;
        }
        String existing = Files.readString(file, StandardCharsets.UTF_8);
        List<String> known = new ArrayList<>();
        var existingMatcher = SCENARIO.matcher(existing);
        while (existingMatcher.find()) {
            known.add(existingMatcher.group(2).trim());
        }
        List<String> blocks = new ArrayList<>();
        var desiredMatcher = SCENARIO.matcher(desired);
        List<int[]> spans = new ArrayList<>();
        List<String> titles = new ArrayList<>();
        while (desiredMatcher.find()) {
            spans.add(new int[] {desiredMatcher.start(), desiredMatcher.end()});
            titles.add(desiredMatcher.group(2).trim());
        }
        for (int i = 0; i < spans.size(); i++) {
            int from = spans.get(i)[0];
            int to = i + 1 < spans.size() ? spans.get(i + 1)[0] : desired.length();
            if (known.contains(titles.get(i))) {
                notes.add(file.getFileName() + ": scenario exists, skipped: " + titles.get(i));
                continue;
            }
            blocks.add(desired.substring(from, to).stripTrailing());
            notes.add(file.getFileName() + ": scenario appended: " + titles.get(i));
        }
        if (blocks.isEmpty()) {
            return existing;
        }
        StringBuilder out = new StringBuilder(existing.stripTrailing());
        out.append('\n');
        for (String block : blocks) {
            out.append('\n').append(block).append('\n');
        }
        return out.toString();
    }

    private RequirementScriptService() {
    }

    public record Result(int exitCode, String message, String planJson,
                         List<Path> writtenFiles, ScriptVerifier.Verification verification,
                         List<String> warnings) {
        public Result {
            writtenFiles = List.copyOf(writtenFiles);
            warnings = warnings == null ? List.of() : List.copyOf(warnings);
        }
    }

    public static Result generate(String requirementText, Path featureDir, Path glueDir) {
        return generate(requirementText, featureDir, glueDir, DEFAULT_PACKAGE);
    }

    /**
     * 生成目标的显式描述（按功能维度编排时使用）。
     *
     * <p>与 {@code (featureDir, glueDir, packageName)} 的区别：这里由调用方决定<b>每一份产物叫什么、
     * 落在哪、属于哪个包</b>。Glue 与 Steps 因此可以分属不同包（{@code .glue} / {@code .steps}），
     * Feature 也可以带上版本文件名（{@code login.v2.feature}）——草稿路径下这三者被强制同包同目录，
     * 那是"临时预览"的取舍，不该成为业务工程的长期布局。</p>
     */
    public record Target(Path featureFile, Path glueFile, Path stepsFile,
                         String featureName, String gluePackage, String glueClassName,
                         String stepsPackage, String stepsClassName, List<String> tags) {

        public Target {
            Objects.requireNonNull(featureFile, "featureFile");
            Objects.requireNonNull(glueFile, "glueFile");
            Objects.requireNonNull(stepsFile, "stepsFile");
            Objects.requireNonNull(featureName, "featureName");
            Objects.requireNonNull(gluePackage, "gluePackage");
            Objects.requireNonNull(glueClassName, "glueClassName");
            Objects.requireNonNull(stepsPackage, "stepsPackage");
            Objects.requireNonNull(stepsClassName, "stepsClassName");
            tags = tags == null ? List.of() : List.copyOf(tags);
        }
    }

    /** 按显式目标生成：内容仍由 StepPlan 决定，路径与命名由调用方决定。 */
    public static Result generate(String requirementText, Target target) {
        return generate(requirementText, target, List.of());
    }

    /**
     * 按显式目标生成，<b>并把接口案例表追加成独立 Scenario</b>。
     *
     * <p>接口案例表里<b>一行 = 一条独立 Scenario</b>（不合成 Scenario Outline 的 Examples）：
     * 需求正文的 UI 步骤 + 这一行的字段取值。feature 里<b>没有 api 校验步骤</b>——
     * 路由能力（monitor / 断言 / mock / modify / delay）按业务需求在运行时动态编排；
     * 表格里的期望（status / code）落在生成的 Steps 类的 {@code API_EXPECTATIONS} 清单里。</p>
     *
     * @param apiTables 接口案例表；为空时只生成需求正文那一条 Scenario
     */
    public static Result generate(String requirementText, Target target, List<ApiCaseTable> apiTables) {
        return generate(requirementText, target, apiTables, StepRegistry.empty(), false);
    }

    /**
     * 按显式目标生成，可<b>增量更新已存在的产物</b>。
     *
     * <p>两种模式的区别只在"目标已存在"时：</p>
     * <ul>
     *   <li>默认（{@code augment=false}）：自己生成的可以覆盖，手写的直接拒绝并报冲突——不碰别人的代码。</li>
     *   <li>{@code augment=true}：手写的 Glue/Steps <b>只追加缺口成员</b>，已有方法一字不改；
     *       页面对象已存在时不改动（页面提升还没实现，改写页面对象等于替人重写选择器）。</li>
     * </ul>
     *
     * <p>{@code known} 是本仓已注册句式：命中就不生成 Glue，否则重复注册会让整个套件起不来。
     * 它与 {@code augment} 是两件事——前者防重复注册，后者防冲掉人工修正。</p>
     */
    public static Result generate(String requirementText, Target target, List<ApiCaseTable> apiTables,
                                  StepRegistry known, boolean augment) {
        try {
            Objects.requireNonNull(requirementText, "requirementText");
            Objects.requireNonNull(target, "target");
            RequirementTextAnalysis analysis = new RequirementTextSource().parseAnalysis(requirementText);
            StepPlan plan = RequirementPlanService.toStepPlan(analysis, target.featureName());
            String planJson = RequirementPlanService.toJson(plan, analysis);
            Path featureName = target.featureFile().getFileName();
            if (featureName == null) {
                //  根路径没有文件名：这不是"能生成"的目标，报错比生成一个无名文件诚实
                throw new IllegalArgumentException("feature 文件路径没有文件名：" + target.featureFile());
            }
            StepPlanCodegenAdapter.StepPlanCodegenResult artifacts = StepPlanCodegenAdapter.toArtifacts(
                    plan, new StepPlanCodegenAdapter.Naming(
                            target.featureName(), featureName.toString(),
                            target.gluePackage(), target.glueClassName(),
                            target.stepsPackage(), target.stepsClassName(), target.tags()),
                    apiTables, StepVocabulary.configured(), known);

            List<String> notes = new ArrayList<>();
            Map<Path, String> outputs = new LinkedHashMap<>();
            if (augment) {
                outputs.put(target.featureFile(),
                        augmentFeature(target.featureFile(), artifacts.featureContent, notes));
                outputs.put(target.glueFile(),
                        augmentJava(target.glueFile(), artifacts.glueContent, true, artifacts.featureName, notes));
                outputs.put(target.stepsFile(),
                        augmentJava(target.stepsFile(), artifacts.stepsContent, false, artifacts.featureName, notes));
            } else {
                outputs.put(target.featureFile(), artifacts.featureContent);
                outputs.put(target.glueFile(), artifacts.glueContent);
                outputs.put(target.stepsFile(), artifacts.stepsContent);
            }
            if (augment) {
                for (Map.Entry<Path, String> e : outputs.entrySet()) {
                    Path parent = e.getKey().getParent();
                    if (parent != null) {
                        Files.createDirectories(parent);
                    }
                    Files.writeString(e.getKey(), e.getValue(), StandardCharsets.UTF_8);
                }
            } else {
                CodegenFileWriter.writeAllGenerated(outputs);
            }

            List<Path> written = List.of(target.featureFile(), target.glueFile(), target.stepsFile());
            ScriptVerifier.Verification verification = ScriptVerifier.verify(planJson, artifacts, written);
            int exitCode = "FAIL".equals(verification.status()) ? EXIT_CONFLICT : EXIT_OK;
            String message = exitCode == EXIT_OK
                    ? "generated " + written.size() + " files; verification=" + verification.status()
                    : "verification failed: " + String.join("; ", verification.issues());
            List<String> warnings = new ArrayList<>(artifacts.warnings);
            warnings.addAll(notes);
            return new Result(exitCode, message, planJson, written, verification, warnings);
        } catch (IllegalArgumentException e) {
            return new Result(EXIT_INPUT_ERROR, e.getMessage(), "", List.of(),
                    new ScriptVerifier.Verification("NOT_RUN", List.of(e.getMessage()), ""), List.of());
        } catch (IOException | RuntimeException e) {
            return new Result(EXIT_CONFLICT, "script generation failed: " + e.getMessage(), "", List.of(),
                    new ScriptVerifier.Verification("NOT_RUN", List.of(e.getMessage()), ""), List.of());
        }
    }

    public static Result generate(String requirementText, Path featureDir, Path glueDir, String packageName) {
        return generate(requirementText, featureDir, glueDir, packageName, List.of());
    }

    /**
     * 草稿路径生成（同一包同目录），<b>并把接口案例表追加成独立 Scenario</b>。
     *
     * <p>与 {@link #generate(String, Target, List)} 的差别只是落点：这里 feature/glue/steps 同包同目录，
     * 文件名由 planId 推导；案例表的口径（独立 Scenario、期望落在清单）两者完全一致，
     * 否则"先草稿看一眼再落源码树"会看到两套不同的用例。</p>
     */
    public static Result generate(String requirementText, Path featureDir, Path glueDir, String packageName,
                                  List<ApiCaseTable> apiTables) {
        try {
            Objects.requireNonNull(featureDir, "featureDir");
            Objects.requireNonNull(glueDir, "glueDir");
            RequirementTextAnalysis analysis = new RequirementTextSource().parseAnalysis(requirementText);
            StepPlan plan = RequirementPlanService.toStepPlan(analysis);
            String planJson = RequirementPlanService.toJson(plan, analysis);
            StepPlanCodegenAdapter.StepPlanCodegenResult artifacts =
                    StepPlanCodegenAdapter.toArtifacts(plan, packageName == null ? DEFAULT_PACKAGE : packageName,
                            apiTables);

            Path featureFile = featureDir.resolve(artifacts.featureFileName);
            Path glueFile = glueDir.resolve(artifacts.glueFileName);
            Path stepsFile = glueDir.resolve(artifacts.stepsFileName);
            Map<Path, String> outputs = new LinkedHashMap<>();
            outputs.put(featureFile, artifacts.featureContent);
            outputs.put(glueFile, artifacts.glueContent);
            outputs.put(stepsFile, artifacts.stepsContent);
            CodegenFileWriter.writeAllGenerated(outputs);

            List<Path> written = List.of(featureFile, glueFile, stepsFile);
            ScriptVerifier.Verification verification = ScriptVerifier.verify(planJson, artifacts, written);
            int exitCode = "FAIL".equals(verification.status()) ? EXIT_CONFLICT : EXIT_OK;
            String message = exitCode == EXIT_OK
                    ? "generated " + written.size() + " files; verification=" + verification.status()
                    : "verification failed: " + String.join("; ", verification.issues());
            return new Result(exitCode, message, planJson, written, verification, artifacts.warnings);
        } catch (IllegalArgumentException e) {
            return new Result(EXIT_INPUT_ERROR, e.getMessage(), "", List.of(),
                    new ScriptVerifier.Verification("NOT_RUN", List.of(e.getMessage()), ""), List.of());
        } catch (IOException | RuntimeException e) {
            return new Result(EXIT_CONFLICT, "script generation failed: " + e.getMessage(), "", List.of(),
                    new ScriptVerifier.Verification("NOT_RUN", List.of(e.getMessage()), ""), List.of());
        }
    }
}
