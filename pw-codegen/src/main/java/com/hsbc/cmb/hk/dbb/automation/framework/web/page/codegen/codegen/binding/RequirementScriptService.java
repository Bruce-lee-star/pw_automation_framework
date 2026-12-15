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
     * 手写的 feature：按场景增量合并，并把仓里收敛到需求最新状态。
     *
     * <p>默认<b>改写</b>步骤变了的场景（旧块由调用方归档、差异进报告），因为仓里的脚本必须追得上需求；
     * {@code rewriteChanged=false} 只用于预检（{@code --check}），此时保留原场景并以冲突退出。</p>
     */
    private static FeatureChangeAnalyzer.Outcome mergeFeature(Path file, String desired,
                                                              boolean rewriteChanged, boolean pruneStale)
            throws IOException {
        if (!Files.isRegularFile(file) || CodegenFileWriter.isGenerated(file)) {
            return new FeatureChangeAnalyzer.Outcome(desired, new FeatureChangeAnalyzer.Analysis(
                    List.of(), List.of(), 0));
        }
        String existing = Files.readString(file, StandardCharsets.UTF_8);
        return FeatureChangeAnalyzer.apply(existing, desired, rewriteChanged, pruneStale);
    }

    private RequirementScriptService() {
    }

    /**
     * 一次生成的策略。
     *
     * @param augment          目标已存在时增量合并（{@code false} = 照旧：自己的覆盖、手写的报冲突）
     * @param rewriteChanged   步骤变了就按新需求改写（{@code false} = 保留并阻断，供预检）
     * @param pruneStale       删除已被需求剔除的场景（默认不删，只打 {@code @stale}）
     * @param dryRun           只比对不写盘（{@code --check}）
     * @param locatorOverrides 外部补齐的定位（canonical → role/testid 形式）
     */
    public record Options(boolean augment, boolean rewriteChanged, boolean pruneStale,
                          boolean dryRun, Map<String, String> locatorOverrides) {

        public Options {
            locatorOverrides = locatorOverrides == null ? Map.of() : Map.copyOf(locatorOverrides);
        }

        /** 默认口径：增量 + 收敛 + 落盘。 */
        public static Options defaults() {
            return new Options(true, true, false, false, Map.of());
        }
    }

    /**
     * 生成结果。
     *
     * @param changeReport 与仓里已有 feature 的比对报告（Markdown）；没有比对过时为空串，
     *                     由调用方落到用户目录（{@code ~/.pw}），不写进工程
     */
    public record Result(int exitCode, String message, String planJson,
                         List<Path> writtenFiles, ScriptVerifier.Verification verification,
                         List<String> warnings, String changeReport,
                         List<FeatureChangeAnalyzer.Change> changes,
                         List<PageObjectGenerator.Gap> pageGaps) {
        public Result {
            writtenFiles = List.copyOf(writtenFiles);
            warnings = warnings == null ? List.of() : List.copyOf(warnings);
            changeReport = changeReport == null ? "" : changeReport;
            changes = changes == null ? List.of() : List.copyOf(changes);
            pageGaps = pageGaps == null ? List.of() : List.copyOf(pageGaps);
        }

        /** 旧构造形态（不带变更清单与定位缺口）：草稿路径与错误返回用。 */
        public Result(int exitCode, String message, String planJson,
                      List<Path> writtenFiles, ScriptVerifier.Verification verification,
                      List<String> warnings, String changeReport) {
            this(exitCode, message, planJson, writtenFiles, verification, warnings, changeReport,
                    List.of(), List.of());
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
    public record Target(Path featureFile, Path glueFile, Path stepsFile, Path pageFile,
                         String featureName, String gluePackage, String glueClassName,
                         String stepsPackage, String stepsClassName,
                         String pagePackage, String pageClassName, List<String> tags) {

        public Target {
            Objects.requireNonNull(featureFile, "featureFile");
            Objects.requireNonNull(glueFile, "glueFile");
            Objects.requireNonNull(stepsFile, "stepsFile");
            Objects.requireNonNull(pageFile, "pageFile");
            Objects.requireNonNull(featureName, "featureName");
            Objects.requireNonNull(gluePackage, "gluePackage");
            Objects.requireNonNull(glueClassName, "glueClassName");
            Objects.requireNonNull(stepsPackage, "stepsPackage");
            Objects.requireNonNull(stepsClassName, "stepsClassName");
            Objects.requireNonNull(pagePackage, "pagePackage");
            Objects.requireNonNull(pageClassName, "pageClassName");
            tags = tags == null ? List.of() : List.copyOf(tags);
        }

        /** 不给页面对象落点的旧调用：页面对象与 Glue 同目录，类名去掉 {@code Glue} 换成 {@code Page}。 */
        public Target(Path featureFile, Path glueFile, Path stepsFile,
                      String featureName, String gluePackage, String glueClassName,
                      String stepsPackage, String stepsClassName, List<String> tags) {
            this(featureFile, glueFile, stepsFile,
                    glueFile.resolveSibling(pageClassOf(glueClassName) + ".java"),
                    featureName, gluePackage, glueClassName, stepsPackage, stepsClassName,
                    gluePackage, pageClassOf(glueClassName), tags);
        }

        private static String pageClassOf(String glueClassName) {
            String stem = glueClassName.endsWith("Glue")
                    ? glueClassName.substring(0, glueClassName.length() - "Glue".length()) : glueClassName;
            return stem + "Page";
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
        return generate(requirementText, target, apiTables, known,
                new Options(augment, false, false, false, Map.of()));
    }

    /**
     * 同上，并决定"行为变更"是否按新需求落地。
     *
     * @param acceptChanges 步骤变了时是否按新需求改写那一条；{@code false} 保留并阻断（预检口径）
     */
    public static Result generate(String requirementText, Target target, List<ApiCaseTable> apiTables,
                                  StepRegistry known, boolean augment, boolean acceptChanges) {
        return generate(requirementText, target, apiTables, known,
                new Options(augment, acceptChanges, false, false, Map.of()));
    }

    /**
     * 完整口径的生成。
     *
     * <p>{@code dryRun} 时只比对、不写盘：用于 {@code --check}——CI 里问一句"仓里的脚本还追得上需求吗"，
     * 追不上就红，而不是等生成动作把文件改了才算数。</p>
     */
    public static Result generate(String requirementText, Target target, List<ApiCaseTable> apiTables,
                                  StepRegistry known, Options options) {
        Options opts = options == null ? Options.defaults() : options;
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
                            target.stepsPackage(), target.stepsClassName(),
                            target.pagePackage(), target.pageClassName(), target.tags()),
                    apiTables, StepVocabulary.configured(), known, opts.locatorOverrides());

            List<String> notes = new ArrayList<>();
            Map<Path, String> outputs = new LinkedHashMap<>();
            String changeReport = "";
            int changedScenarios = 0;
            int outOfSync = 0;
            List<FeatureChangeAnalyzer.Change> changes = List.of();
            if (opts.augment()) {
                FeatureChangeAnalyzer.Outcome feature = mergeFeature(target.featureFile(),
                        artifacts.featureContent, opts.rewriteChanged(), opts.pruneStale());
                outputs.put(target.featureFile(), feature.content());
                changeReport = FeatureChangeAnalyzer.report(artifacts.featureName,
                        target.featureFile().toString(), feature.analysis(), "");
                changedScenarios = feature.analysis().blocking();
                outOfSync = feature.analysis().outOfSync();
                changes = feature.analysis().changes();
                notes.addAll(featureNotes(feature.analysis()));
                outputs.put(target.glueFile(),
                        augmentJava(target.glueFile(), artifacts.glueContent, true, artifacts.featureName, notes));
                outputs.put(target.stepsFile(),
                        augmentJava(target.stepsFile(), artifacts.stepsContent, false, artifacts.featureName, notes));
                outputs.put(target.pageFile(),
                        augmentPage(target.pageFile(), artifacts.pageContent, artifacts.featureName, notes));
            } else {
                outputs.put(target.featureFile(), artifacts.featureContent);
                outputs.put(target.glueFile(), artifacts.glueContent);
                outputs.put(target.stepsFile(), artifacts.stepsContent);
                outputs.put(target.pageFile(), artifacts.pageContent);
            }

            List<Path> written = List.of(target.featureFile(), target.glueFile(),
                    target.stepsFile(), target.pageFile());
            if (opts.dryRun()) {
                //  预检不写盘，也不做编译验证：验证对象是磁盘上的产物，没写就没有可验证的东西
                List<String> warnings = new ArrayList<>(artifacts.warnings);
                warnings.addAll(notes);
                int exit = outOfSync > 0 ? EXIT_CONFLICT : EXIT_OK;
                return new Result(exit,
                        outOfSync > 0
                                ? outOfSync + " artifact(s) behind the requirement; re-run without --check to update"
                                : "artifacts are up to date with the requirement",
                        planJson, written,
                        new ScriptVerifier.Verification("NOT_RUN", List.of(), ""), warnings,
                        changeReport, changes, artifacts.pageGaps);
            }
            if (opts.augment()) {
                for (Map.Entry<Path, String> e : outputs.entrySet()) {
                    Path parent = e.getKey().getParent();
                    if (parent != null) {
                        Files.createDirectories(parent);
                    }
                    //  内容没变就不碰文件：无谓的写入会改 mtime，让 IDE 与增量编译白忙一轮
                    if (!sameContent(e.getKey(), e.getValue())) {
                        Files.writeString(e.getKey(), e.getValue(), StandardCharsets.UTF_8);
                    }
                }
            } else {
                CodegenFileWriter.writeAllGenerated(outputs);
            }

            ScriptVerifier.Verification verification = ScriptVerifier.verify(planJson, artifacts, written);
            int exitCode = "FAIL".equals(verification.status()) ? EXIT_CONFLICT : EXIT_OK;
            String message = exitCode == EXIT_OK
                    ? "generated " + written.size() + " files; verification=" + verification.status()
                    : "verification failed: " + String.join("; ", verification.issues());
            if (changedScenarios > 0) {
                //  只有"保留不改"的口径才会走到这里（--check）：需求变了、脚本还是老的，必须红。
                exitCode = EXIT_CONFLICT;
                message = changedScenarios + " scenario(s) changed behavior; kept as-is, review the change report";
            }
            List<String> warnings = new ArrayList<>(artifacts.warnings);
            warnings.addAll(notes);
            return new Result(exitCode, message, planJson, written, verification, warnings,
                    changeReport, changes, artifacts.pageGaps);
        } catch (IllegalArgumentException e) {
            return new Result(EXIT_INPUT_ERROR, e.getMessage(), "", List.of(),
                    new ScriptVerifier.Verification("NOT_RUN", List.of(e.getMessage()), ""), List.of(), "");
        } catch (IOException | RuntimeException e) {
            return new Result(EXIT_CONFLICT, "script generation failed: " + e.getMessage(), "", List.of(),
                    new ScriptVerifier.Verification("NOT_RUN", List.of(e.getMessage()), ""), List.of(), "");
        }
    }

    /**
     * 按<b>业务计划</b>生成 Feature + Glue（需求语义由外部 LLM / 人给出，框架只做校验与收敛）。
     *
     * <p>为什么需要这条入口：需求文本解析只能识别"一行一动作"的模板，
     * 而一个真实场景是一个故事（背景、多组数据、期望），靠模板猜不出来。计划文件把
     * "需求 → 故事 → 短语"的语义交给 LLM 或人，框架负责四件确定性的事：</p>
     * <ol>
     *   <li><b>故事级校验</b>（{@link PlanGuard}）：短语里不许有定位符、不许 Scenario Outline、
     *       每个场景必须有 Given 与 Then、每步必须有委托方法；</li>
     *   <li><b>命名与落点</b>取 CLI 目标（{@code --function}/{@code --version}/{@code --area}），
     *       计划文件里的文件名/包名只作参考，避免 LLM 决定工程布局；</li>
     *   <li><b>收敛</b>：feature 走与录制链路同一套 {@link FeatureChangeAnalyzer}（默认改写、
     *       归档旧块、重复不追加、未覆盖打 {@code @stale}）；</li>
     *   <li><b>不生成 Steps / 页面对象</b>：计划只描述"用哪些已有步骤"，新步骤是独立的代码任务，
     *       框架不替作者伪造方法体。</li>
     * </ol>
     */
    public static Result generateFromPlan(String planJson, Target target, Options options) {
        Options opts = options == null ? Options.defaults() : options;
        try {
            Objects.requireNonNull(planJson, "planJson");
            Objects.requireNonNull(target, "target");
            FeatureGlueGenerator.FeatureGluePlan plan = BindingPlanJson.parse(planJson);
            PlanGuard.validate(plan);
            Path featureFileName = target.featureFile().getFileName();
            if (featureFileName == null) {
                throw new IllegalArgumentException("feature 文件路径没有文件名：" + target.featureFile());
            }
            plan.featureFileName(featureFileName.toString())
                    .gluePackage(target.gluePackage())
                    .glueClass(target.glueClassName())
                    .steps(target.stepsPackage(), target.stepsClassName());
            if (plan.tagNames().isEmpty()) {
                for (String tag : target.tags()) {
                    plan.tags(tag);
                }
            }
            FeatureGlueGenerator.FeatureGlueResult generated = FeatureGlueGenerator.generate(plan);

            List<String> notes = new ArrayList<>();
            String changeReport = "";
            int changedScenarios = 0;
            int outOfSync = 0;
            List<FeatureChangeAnalyzer.Change> changes = List.of();
            String featureContent = generated.featureContent;
            String glueContent = generated.glueContent;
            if (opts.augment()) {
                FeatureChangeAnalyzer.Outcome feature = mergeFeature(target.featureFile(), featureContent,
                        opts.rewriteChanged(), opts.pruneStale());
                featureContent = feature.content();
                changeReport = FeatureChangeAnalyzer.report(plan.featureName(),
                        target.featureFile().toString(), feature.analysis(), "");
                changedScenarios = feature.analysis().blocking();
                outOfSync = feature.analysis().outOfSync();
                changes = feature.analysis().changes();
                notes.addAll(featureNotes(feature.analysis()));
                glueContent = augmentJava(target.glueFile(), glueContent, true, plan.featureName(), notes);
            }

            List<Path> written = List.of(target.featureFile(), target.glueFile());
            if (opts.dryRun()) {
                int exit = outOfSync > 0 ? EXIT_CONFLICT : EXIT_OK;
                return new Result(exit,
                        outOfSync > 0
                                ? outOfSync + " artifact(s) behind the requirement; re-run without --check to update"
                                : "artifacts are up to date with the requirement",
                        planJson, written,
                        new ScriptVerifier.Verification("NOT_RUN", List.of(), ""), notes,
                        changeReport, changes, List.of());
            }
            for (Map.Entry<Path, String> e : Map.of(target.featureFile(), featureContent,
                    target.glueFile(), glueContent).entrySet()) {
                Path parent = e.getKey().getParent();
                if (parent != null) {
                    Files.createDirectories(parent);
                }
                if (!sameContent(e.getKey(), e.getValue())) {
                    Files.writeString(e.getKey(), e.getValue(), StandardCharsets.UTF_8);
                }
            }
            int exitCode = changedScenarios > 0 ? EXIT_CONFLICT : EXIT_OK;
            String message = changedScenarios > 0
                    ? changedScenarios + " scenario(s) changed behavior; kept as-is, review the change report"
                    : "generated " + written.size() + " files from the business plan";
            return new Result(exitCode, message, planJson, written,
                    new ScriptVerifier.Verification("NOT_RUN", List.of(), ""), notes,
                    changeReport, changes, List.of());
        } catch (IllegalArgumentException e) {
            return new Result(EXIT_INPUT_ERROR, e.getMessage(), "", List.of(),
                    new ScriptVerifier.Verification("NOT_RUN", List.of(e.getMessage()), ""), List.of(), "");
        } catch (IOException | RuntimeException e) {
            return new Result(EXIT_CONFLICT, "script generation failed: " + e.getMessage(), "", List.of(),
                    new ScriptVerifier.Verification("NOT_RUN", List.of(e.getMessage()), ""), List.of(), "");
        }
    }

    /** 手写的页面对象：按字段名只补缺口，已有字段（含人补的 {@code visible} / {@code key}）一字不改。 */
    private static String augmentPage(Path file, String desired, String featureName, List<String> notes)
            throws IOException {
        if (!Files.isRegularFile(file) || CodegenFileWriter.isGenerated(file)) {
            return desired;
        }
        String existing = Files.readString(file, StandardCharsets.UTF_8);
        ArtifactAugmenter.Merge merge =
                ArtifactAugmenter.mergeFields(existing, desired, "appended by pw gen: " + featureName);
        notes.add(file.getFileName() + ": "
                + (merge.changed() ? "fields appended " + merge.added() : "no new element field")
                + (merge.skipped().isEmpty() ? "" : "; already declared " + merge.skipped()));
        return merge.changed() ? merge.content() : existing;
    }

    /** 一次生成一句话的变更摘要（写进 warnings，stdout 会逐条打印）。 */
    private static List<String> featureNotes(FeatureChangeAnalyzer.Analysis analysis) {
        List<String> notes = new ArrayList<>();
        for (FeatureChangeAnalyzer.Kind kind : List.of(
                FeatureChangeAnalyzer.Kind.BEHAVIOR_CHANGED,
                FeatureChangeAnalyzer.Kind.APPENDED,
                FeatureChangeAnalyzer.Kind.DUPLICATE,
                FeatureChangeAnalyzer.Kind.OVERLAP)) {
            for (FeatureChangeAnalyzer.Change change : analysis.of(kind)) {
                notes.add(switch (kind) {
                    case BEHAVIOR_CHANGED -> "scenario " + (change.applied() ? "rewritten" : "kept for review")
                            + " (behavior changed): " + change.title();
                    case APPENDED -> "scenario appended: " + change.title();
                    case DUPLICATE -> "scenario skipped (duplicate of '" + change.otherTitle() + "'): "
                            + change.title();
                    default -> "scenario overlaps '" + change.otherTitle() + "' (same given and then): "
                            + change.title();
                });
            }
        }
        for (String title : analysis.stale()) {
            notes.add("scenario in repo not covered by this requirement (kept): " + title);
        }
        return notes;
    }

    /** 写盘前比一下内容：同内容不写，避免无意义的 mtime 变化。 */
    private static boolean sameContent(Path file, String desired) throws IOException {
        return Files.isRegularFile(file) && Files.readString(file, StandardCharsets.UTF_8).equals(desired);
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
            return new Result(exitCode, message, planJson, written, verification, artifacts.warnings, "");
        } catch (IllegalArgumentException e) {
            return new Result(EXIT_INPUT_ERROR, e.getMessage(), "", List.of(),
                    new ScriptVerifier.Verification("NOT_RUN", List.of(e.getMessage()), ""), List.of(), "");
        } catch (IOException | RuntimeException e) {
            return new Result(EXIT_CONFLICT, "script generation failed: " + e.getMessage(), "", List.of(),
                    new ScriptVerifier.Verification("NOT_RUN", List.of(e.getMessage()), ""), List.of(), "");
        }
    }
}
