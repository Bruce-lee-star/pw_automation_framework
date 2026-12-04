package com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.codegen.binding;

import com.hsbc.cmb.hk.dbb.automation.framework.agent.analysis.apicase.ApiCaseTable;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.analysis.requirement.RequirementPlanService;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.analysis.requirement.RequirementTextAnalysis;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.analysis.requirement.RequirementTextSource;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.StepPlan;
import com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.codegen.CodegenFileWriter;

import java.io.IOException;
import java.nio.file.Path;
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
                    apiTables);

            Map<Path, String> outputs = new LinkedHashMap<>();
            outputs.put(target.featureFile(), artifacts.featureContent);
            outputs.put(target.glueFile(), artifacts.glueContent);
            outputs.put(target.stepsFile(), artifacts.stepsContent);
            CodegenFileWriter.writeAllGenerated(outputs);

            List<Path> written = List.of(target.featureFile(), target.glueFile(), target.stepsFile());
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
