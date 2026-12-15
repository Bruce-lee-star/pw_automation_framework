package com.hsbc.cmb.hk.dbb.automation.framework.cli;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.analysis.apicase.ApiCaseTable;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.analysis.apicase.ApiCaseTableParser;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpProjectHome;
import com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.codegen.binding.AssetImpact;
import com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.codegen.binding.FeatureInventory;
import com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.codegen.binding.OrphanPruner;
import com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.codegen.binding.RequirementScriptService;
import com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.codegen.binding.StepRegistry;
import com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.codegen.binding.StepVocabulary;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * {@code pw gen}：需求文本 → 用例脚本。
 *
 * <p><b>两种落点，由 {@code --function} 决定</b>：
 * <ul>
 *   <li>给了 {@code --function}：产物落<b>用例工程的源码树</b>（路径由 {@code pw.artifacts.*} 配置，
 *       见 {@link ArtifactLayout}），需求文本默认取 {@code requirements/<function>/<version>/requirement.md}。
 *       这是正常路径——生成物要能编译、能 review、能提交，才谈得上"生成完就能跑"。</li>
 *   <li>没给 {@code --function}：产物落 {@code tmp/pw-run/<runId>/gen}，只作<b>预览草稿</b>。
 *       该目录不在任何编译路径上，{@code pw run} 看不到它。</li>
 * </ul>
 *
 * <p>能力本身仍全部来自 pw-codegen（{@link RequirementScriptService}）；本命令只做三件事：
 * 确定文本来源、按功能推导落点与包名、把「从哪段需求、哪个版本生成的」记进台账。</p>
 *
 * <p>编码提醒：{@code --text} 走命令行，Windows 下中文可能被控制台代码页破坏；
 * 用例文本请优先用 {@code --text-file} 或需求树。</p>
 */
final class GenCommand implements PwCommand {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 草稿模式的默认包名（与 pw-codegen 的默认值一致）。 */
    static final String DEFAULT_PACKAGE = "com.hsbc.cmb.hk.dbb.automation.generated.agent";

    private static final Pattern PACKAGE =
            Pattern.compile("[A-Za-z_$][A-Za-z0-9_$]*(\\.[A-Za-z_$][A-Za-z0-9_$]*)*");

    @Override
    public String name() {
        return "gen";
    }

    @Override
    public String summary() {
        return "需求文本 → 用例脚本（按功能落源码树；草稿落 target）";
    }

    @Override
    public String usage() {
        return """
                用法：pw gen (--function <name> [--version vN] | --text <文本> | --text-file <path>) [options]

                按功能生成（推荐）：产物落用例工程源码树，目录由 pw.artifacts.* 配置；
                需求默认读 <用例工程>/requirements/<function>/<version>/requirement.md。
                  --function <name>    功能名（小写包段，如 login）；同时决定目录、类名与标签
                  --version <vN>       需求版本，缺省 v1（需求树里的目录名）
                  --module <dir>       用例工程根（需求树与产物都相对它）；缺省是当前工作目录
                  --area <name>        功能分区（pre-logon / logon / homepage / 任一功能名）：
                                       产物收进一层目录，类名加前缀（logon + username_validation → LogonUsernameValidationGlue）
                  --check              只比对不写盘：仓里的脚本落后于需求时退出码 3（CI 门禁用）
                  --replace            整份覆盖已存在的产物（包括手写文件）；默认是增量合并
                  --prune-stale        删除已被需求剔除的场景（默认只打 @stale 标签，不删）
                  --prune-orphans      删除没有任何 feature 再引用的步骤定义与页面字段
                                       （默认只出 impact.md 报告；删除前整份归档到 ~/.pw/.../previous）
                  --locators <file>    外部补齐的定位 JSON（canonical → role/testid 形式），用于页面对象缺口
                  --augment            （兼容保留，默认已是增量）：目标已存在时合并而不是报冲突
                  --accept-changes     （兼容保留，默认已改写）：步骤变了时按新需求重写该场景
                  --draft              只预览：仍按功能取需求，但产物落 tmp/pw-run/<runId>/gen

                草稿模式（不给 --function）：产物落 tmp/pw-run/<runId>/gen，不在编译路径上。

                  --text <text>        内联需求文本（中文建议改用 --text-file，避免控制台编码问题）
                  --text-file <path>   从 UTF-8 文件读取需求文本（相对路径按仓库根目录展开）
                  --plan <path>        业务计划 JSON（需求 → 故事 → 短语）：由外部 LLM / 人产出，
                                       框架只做故事级校验、命名落点与收敛；只写 feature + glue，
                                       新步骤仍由作者补 Steps（不伪造方法体）
                  --brief              只读导出上下文包（本仓已注册 step 句式、该功能已有场景、
                                       页面对象字段、计划模板），落到 ~/.pw/.../briefs，供 LLM 写计划
                  --inventory          只读盘点仓里已有的测试资产：feature / glue / steps / pageObject
                                       四类路径各在不在标准落点、哪些自身有问题；报告落到 ~/.pw/.../inventory
                  --package <pkg>      草稿模式的包名，默认 com...generated.agent（按功能生成时包名由配置推导）
                  --run-dir <dir>      复用既有 run 目录（pw flow 用；缺省则新建 runId）
                  --steps-map <file>   业务步骤词表（本仓 requirements\\steps-map.json）：
                                       命中规则的录制动作序列压成一句已有业务步骤，且不再生成该句的 Glue
                  --json               输出机器可读结果

                退出码：0 通过；1 参数非法；2 需求不可读 / 落点不可写；3 生成或校验失败
                """;
    }

    @Override
    public int run(CliOptions options, PrintStream out, PrintStream err) {
        options.requireOnly("text", "text-file", "function", "version", "draft", "module",
                "package", "run-dir", "json", "steps-map", "area", "augment", "accept-changes",
                "check", "replace", "prune-stale", "locators", "plan", "brief", "inventory",
                "prune-orphans");
        boolean check = options.flag("check");
        boolean replace = options.flag("replace");
        boolean pruneStale = options.flag("prune-stale");
        boolean pruneOrphans = options.flag("prune-orphans");
        boolean json = options.flag("json");
        Path root = ProjectRoot.locate();
        //  需求树与产物落点属于「用例工程」，而运行目录/台账属于「框架根」：两者可能不是同一个地方
        //  （命令在框架仓库里执行、却要给另一个工程生成代码）。因此这里显式区分，不靠猜。
        Path projectRoot = options.has("module")
                ? resolveAgainstCwd(options.require("module", "用例工程目录"))
                : Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();

        if (options.has("text") && options.has("text-file")) {
            err.println("参数错误：--text 与 --text-file 只能给一个");
            return PwCli.EXIT_USAGE;
        }
        boolean planMode = options.has("plan");
        boolean brief = options.flag("brief");
        if (brief && (planMode || options.has("text") || options.has("text-file"))) {
            err.println("参数错误：--brief 只导出上下文包，与 --plan / --text / --text-file 互斥");
            return PwCli.EXIT_USAGE;
        }
        if (planMode && (options.has("text") || options.has("text-file"))) {
            err.println("参数错误：--plan 与 --text / --text-file 只能给一个（计划已含场景语义）");
            return PwCli.EXIT_USAGE;
        }

        //  盘点只读：看清仓里已有用例落在哪，再决定采用/合并/归档。它不生成、不搬文件，
        //  因此不需要 --function，也不接受任何写盘类开关。
        if (options.flag("inventory")) {
            if (planMode || brief || options.has("text") || options.has("text-file")
                    || check || replace || pruneStale || options.flag("draft")) {
                err.println("参数错误：--inventory 只读盘点，不与生成/预检开关组合");
                return PwCli.EXIT_USAGE;
            }
            try {
                GenInventory.write(ArtifactLayout.fromConfig(projectRoot), projectRoot, out);
                return PwCli.EXIT_OK;
            } catch (IllegalArgumentException e) {
                err.println("盘点不可用：" + e.getMessage());
                return PwCli.EXIT_INPUT;
            } catch (IOException e) {
                err.println("盘点报告写不进用户目录：" + e.getMessage());
                return PwCli.EXIT_INPUT;
            }
        }

        String function;
        String version;
        ArtifactLayout layout = null;
        ArtifactLayout.Targets targets = null;
        try {
            function = options.has("function")
                    ? ArtifactLayout.validateFunction(options.getOr("function", ""))
                    : null;
            version = options.has("version")
                    ? ArtifactLayout.validateVersion(options.getOr("version", ""))
                    : ArtifactLayout.DEFAULT_VERSION;
        } catch (IllegalArgumentException e) {
            err.println("参数错误：" + e.getMessage());
            return PwCli.EXIT_USAGE;
        }
        if (function == null && options.has("version")) {
            err.println("参数错误：--version 必须配合 --function 使用（版本是某个功能需求树的目录）");
            return PwCli.EXIT_USAGE;
        }

        //  给了 function 就得能算出落点与需求文件位置（即使 --draft，需求也来自需求树）
        if (function != null) {
            try {
                layout = ArtifactLayout.fromConfig(projectRoot);
                targets = layout.targets(function, version, options.getOr("area", ""));
            } catch (IllegalArgumentException e) {
                //  配置/落点问题不是用法问题：按"输入不可读 / 目标冲突"处理，避免与参数写错混淆
                err.println("生成落点不可用：" + e.getMessage());
                return PwCli.EXIT_INPUT;
            }
        }
        else if (options.has("area")) {
            err.println("参数错误：--area 只对按功能生成有意义（--function）；草稿模式的落点固定，分区无处可加");
            return PwCli.EXIT_USAGE;
        }
        boolean draft = options.flag("draft") || function == null;
        if (draft && (check || replace || pruneStale)) {
            err.println("参数错误：--check / --replace / --prune-stale 只对按功能生成有意义（--function）");
            return PwCli.EXIT_USAGE;
        }
        if (planMode && draft) {
            err.println("参数错误：--plan 不支持 --draft（计划的落点由功能分区决定，草稿目录无处安放 Glue 包名）");
            return PwCli.EXIT_USAGE;
        }
        if (brief && (draft || check || replace || pruneStale)) {
            err.println("参数错误：--brief 只读导出，不与 --draft / --check / --replace / --prune-stale 组合");
            return PwCli.EXIT_USAGE;
        }
        if (check && replace) {
            err.println("参数错误：--check 不写盘，与 --replace 互斥");
            return PwCli.EXIT_USAGE;
        }
        if (check && pruneOrphans) {
            err.println("参数错误：--check 不写盘，与 --prune-orphans 互斥（只看影响就够，删不删另跑一次）");
            return PwCli.EXIT_USAGE;
        }
        if (pruneOrphans && (planMode || draft || brief || options.has("inventory"))) {
            err.println("参数错误：--prune-orphans 只作用于按功能生成的产物，"
                    + "不与 --plan / --draft / --brief / --inventory 组合");
            return PwCli.EXIT_USAGE;
        }
        //  增量是默认口径：目标已存在就合并（谁写的都合并，只追加/按场景收敛，不整份覆盖）。
        //  这是"每次生成后仓里都是最新代码"的前提——靠人记得加开关的做法，迟早会漏一次。
        boolean augment = !draft && !replace;
        //  预检（--check）不写盘：把"改写"关掉，提示语才与实际情况一致（kept for review 而不是 rewritten）
        boolean acceptChanges = augment && !check;
        //  外部补齐的定位：AI 或人根据 PageSource 给出的 role/testid，写成一个 JSON 表传进来。
        //  框架里不内嵌模型——补定位是"谁看页面谁负责"，工具只负责把结果吃进来。
        Map<String, String> locatorOverrides = Map.of();
        if (options.has("locators")) {
            Path locFile = resolveAgainstCwd(options.getOr("locators", ""));
            if (!Files.isRegularFile(locFile)) {
                err.println("参数错误：--locators 指向的文件不存在：" + locFile);
                return PwCli.EXIT_INPUT;
            }
            try {
                locatorOverrides = GenArtifacts.readLocatorOverrides(locFile);
            } catch (IOException | RuntimeException e) {
                err.println("参数错误：--locators 不可读或不是 canonical → 定位 的 JSON 对象（" + e.getMessage() + "）");
                return PwCli.EXIT_INPUT;
            }
        }
        if (!draft && options.has("package")) {
            err.println("参数错误：按功能生成时包名由 pw.artifacts.* 推导（目录与包名必须同构），不接受 --package");
            return PwCli.EXIT_USAGE;
        }

        String packageName = options.getOr("package", DEFAULT_PACKAGE);
        if (!PACKAGE.matcher(packageName).matches()) {
            err.println("参数错误：--package 必须是合法的 Java 包名，实际：" + packageName);
            return PwCli.EXIT_USAGE;
        }

        //  业务步骤词表：给了就把录制动作抬升成本仓已有的业务句式。
        //  「文件不存在」按输入错误处理——静默退回录制级生成，会让人以为自己在用业务词汇。
        if (options.has("steps-map")) {
            Path mapFile = resolveAgainstCwd(options.getOr("steps-map", ""));
            if (!Files.isRegularFile(mapFile)) {
                err.println("参数错误：--steps-map 指向的文件不存在：" + mapFile);
                return PwCli.EXIT_INPUT;
            }
            System.setProperty(StepVocabulary.PROPERTY, mapFile.toAbsolutePath().normalize().toString());
        }

        if (brief) {
            if (function == null) {
                err.println("参数错误：--brief 必须配合 --function（要导出的是某个功能的上下文）");
                return PwCli.EXIT_USAGE;
            }
            try {
                GenBrief.write(layout, targets, options.getOr("area", ""), out);
                return PwCli.EXIT_OK;
            } catch (IOException e) {
                err.println("上下文包写不进用户目录：" + e.getMessage());
                return PwCli.EXIT_INPUT;
            }
        }

        boolean fromTree = !planMode && !options.has("text") && !options.has("text-file");
        if (planMode && function == null) {
            err.println("参数错误：--plan 必须配合 --function（计划只描述故事，落点仍由功能分区决定）");
            return PwCli.EXIT_USAGE;
        }
        if (fromTree && function == null) {
            err.println("参数错误：要么用 --function <name> 从需求树取文本，要么用 --text / --text-file 给文本");
            return PwCli.EXIT_USAGE;
        }

        String text;
        Path textFile = null;
        try {
            if (planMode) {
                textFile = resolveAgainstCwd(options.require("plan", "业务计划 JSON 文件路径"));
                text = Files.readString(textFile, StandardCharsets.UTF_8);
            } else if (fromTree) {
                textFile = layout.requirementFile(function, version);
                text = Files.readString(textFile, StandardCharsets.UTF_8);
            } else if (options.has("text-file")) {
                textFile = ProjectRoot.resolve(root, options.require("text-file", "需求文本文件路径"));
                text = Files.readString(textFile, StandardCharsets.UTF_8);
            } else {
                text = options.require("text", "需求文本；中文/多行建议用 --text-file");
            }
        } catch (IOException e) {
            err.println("需求文本不可读：" + textFile + "（" + e.getClass().getSimpleName() + "）");
            return PwCli.EXIT_INPUT;
        } catch (RuntimeException e) {
            err.println("需求文本不可读：" + textFile + "（" + e.getMessage() + "）");
            return PwCli.EXIT_INPUT;
        }

        //  接口案例表：与版本目录平级，一行一个案例 → 一条独立 Scenario
        List<ApiCaseTable> apiTables = List.of();
        List<Path> apiCaseFiles = List.of();
        if (fromTree) {
            try {
                ApiCases cases = readApiCaseTables(layout, function);
                apiTables = cases.tables();
                apiCaseFiles = cases.files();
            } catch (IOException | IllegalArgumentException e) {
                err.println("接口案例表不可读：" + e.getMessage());
                return PwCli.EXIT_INPUT;
            }
        }

        //  必须在生成器写盘之前取样：生成完后目标文件一定已存在，再判 NEW/UPDATE 永远是 UPDATE
        boolean featureExistedBefore = !draft && Files.isRegularFile(targets.featureFile());
        RunContext context;
        RequirementScriptService.Result result;
        try {
            context = options.has("run-dir")
                    ? RunContext.at(ProjectRoot.resolve(root, options.require("run-dir", "run 目录")))
                    : RunContext.create(ProjectRoot.runRoot(root));
            //  --check 预检一次盘都不写：连 gen 目录都不建（台账更不写）
            if (!check) {
                Files.createDirectories(context.genDir());
            }
            if (draft) {
                Files.createDirectories(context.featuresDir());
                Files.createDirectories(context.glueDir());
                result = RequirementScriptService.generate(text, context.featuresDir(), context.glueDir(),
                        packageName, apiTables);
            } else {
                Files.createDirectories(parentDir(targets.featureFile()));
                Files.createDirectories(parentDir(targets.glueFile()));
                Files.createDirectories(parentDir(targets.stepsFile()));
                //  本仓已注册句式：命中就不生成 Glue（重复注册会让整个套件起不来）。
                //  扫的是源码根，代价是一次目录遍历——比"生成完再撞车"便宜得多。
                StepRegistry known = StepRegistry.scan(layout.javaRoot());
                if (!known.isEmpty()) {
                    out.println("step registry: " + known.size() + " definitions scanned from " + layout.javaRoot());
                }
                result = planMode
                        ? RequirementScriptService.generateFromPlan(text, targetOf(targets),
                                new RequirementScriptService.Options(augment, acceptChanges, pruneStale,
                                        check, locatorOverrides))
                        : RequirementScriptService.generate(text, targetOf(targets), apiTables, known,
                                new RequirementScriptService.Options(augment, acceptChanges, pruneStale,
                                        check, locatorOverrides));
            }
        } catch (IOException e) {
            err.println("无法创建产物目录：" + e.getMessage());
            return PwCli.EXIT_INPUT;
        }

        //  变更报告落到用户目录：它说的是"这条用例的口径变了"，属于一次性判断材料，
        //  不该在业务仓里留下一份会过期的 markdown，也不该进 git 历史。
        //  被改写/删除的旧场景块也一起归档到同一处：覆盖不等于丢失，要能翻出来对照。
        Path previousDir = draft ? null
                : GenArtifacts.archivePrevious(projectRoot, targets.reportKey(), result.changes(), err);
        String reportBody = result.changeReport();
        if (previousDir != null && !reportBody.isBlank()) {
            reportBody = reportBody + "\nprevious blocks archived under: `" + previousDir + "`\n";
        }
        Path changeReport = null;
        //  草稿没有 targets，也就没有分区概念：绝不能写出 null.v1 这种报告名
        if (!reportBody.isBlank() && targets != null) {
            changeReport = writeChangeReport(projectRoot, targets.reportKey(), reportBody, err);
        }
        //  页面对象的定位缺口：生成不了 role/testid 的控件不进字段（伪造选择器比不生成更糟），
        //  只把缺口清单落到用户目录，交给 AI/人按 PageSource 补齐后用 --locators 回灌。
        Path gapFile = draft ? null
                : GenArtifacts.writeLocatorGaps(projectRoot, targets.reportKey(), result.pageGaps(), err);

        int exit = switch (result.exitCode()) {
            case RequirementScriptService.EXIT_OK -> PwCli.EXIT_OK;
            case RequirementScriptService.EXIT_INPUT_ERROR -> PwCli.EXIT_INPUT;
            default -> PwCli.EXIT_FAILED;
        };

        //  四类资产各是什么动作：feature 由变更报告给，glue/steps/page 由引用关系判定。
        //  生成不可信（校验/编译失败）时只出报告、不删代码；--check 预检一次盘都不写。
        ImpactOutcome impact = draft ? null
                : writeImpact(layout, projectRoot, targets, check, pruneOrphans, exit,
                        featureExistedBefore ? "UPDATE" : "NEW", err);
        if (impact != null && (impact.pruneFailed() || impact.reportFailed())) {
            exit = PwCli.EXIT_FAILED;
        }

        String digest = sha256(text);
        String report = pretty(toJson(layout, context, draft, function, version, packageName,
                digest, text.length(), textFile, apiTables, apiCaseFiles, result, changeReport,
                impact, exit));
        //  台账是写盘产物：--check 预检只给结论，不在磁盘留下任何东西
        if (!check) {
            try {
                Files.writeString(context.genReport(), report, StandardCharsets.UTF_8);
            } catch (IOException e) {
                err.println("无法写入生成台账 " + context.genReport() + "：" + e.getMessage());
                return PwCli.EXIT_INPUT;
            }
        }

        if (json) {
            out.println(report);
        } else {
            printText(layout, context, draft, function, version, digest, apiTables, result, changeReport,
                    gapFile, previousDir, impact, exit, check, err, out);
        }
        return exit;
    }

    /** 临时文件写完后原子替换：并发跑同一功能也不会读到半截 impact.md。 */
    private static void atomicWrite(Path file, String content) throws IOException {
        Path tmp = Files.createTempFile(
                java.util.Objects.requireNonNull(file.getParent(), "impact report has no parent"),
                ".impact-", ".tmp");
        try {
            Files.writeString(tmp, content, StandardCharsets.UTF_8);
            try {
                Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    /** 影响报告的落点、判定统计、删除三方对账；任一失败标志都会把本次生成判成失败。 */
    private record ImpactOutcome(Path file, AssetImpact.Report report, String pruneStatus,
                                 List<OrphanPruner.Pruned> pruned, List<OrphanPruner.Skipped> skipped,
                                 boolean pruneFailed, boolean reportFailed) {
    }

    /**
     * 写影响报告（四类资产各是什么动作），并在显式要求、且本次生成可信时删除孤儿。
     *
     * <p>生成校验/编译失败时这次判断不可信，报告仍出，但删除必须跳过；{@code --check} 预检
     * 一次盘都不写。删除失败不能被吞成"报告写不进"，必须通过 {@link #pruneFailed()} 抬退出码。</p>
     */
    private static ImpactOutcome writeImpact(ArtifactLayout layout, Path projectRoot,
                                             ArtifactLayout.Targets targets, boolean check,
                                             boolean pruneOrphans, int exit, String featureRole,
                                             PrintStream err) {
        if (check) {
            return new ImpactOutcome(null, null, null, List.of(), List.of(), false, false);
        }
        Path dir = McpProjectHome.of(projectRoot).resolve("changes");
        Path file = dir.resolve(targets.reportKey() + ".impact.md");
        try {
            AssetImpact.Report impact = AssetImpact.assess(featureRole,
                    FeatureInventory.rootOf(layout.featureBase()), targets.featureFile(), layout.javaRoot(),
                    targets.glueFile(), targets.stepsFile(), targets.pageFile());
            List<OrphanPruner.Pruned> pruned = List.of();
            List<OrphanPruner.Skipped> skipped = List.of();
            String pruneStatus = null;
            boolean pruneFailed = false;
            if (pruneOrphans && exit == PwCli.EXIT_OK) {
                Path archive = dir.resolve("previous").resolve(targets.reportKey());
                try {
                    OrphanPruner.PruneOutcome outcome = OrphanPruner.pruneWithOutcome(
                            impact.by(AssetImpact.Action.DELETE), archive, layout.javaRoot());
                    pruned = outcome.pruned();
                    skipped = outcome.skipped();
                    if (!skipped.isEmpty()) {
                        pruneFailed = true;
                        pruneStatus = "prune failed: " + skipped.size() + " of "
                                + outcome.requested() + " requested removals were skipped";
                        err.println("孤儿删除未完成（" + skipped.size() + "/" + outcome.requested()
                                + "）：" + file);
                    }
                } catch (IOException e) {
                    pruneFailed = true;
                    pruneStatus = "prune failed: " + e.getMessage();
                    err.println("孤儿删除失败（" + file + "）：" + e.getMessage());
                }
            } else if (pruneOrphans) {
                pruneStatus = "skipped: generation failed (exit=" + exit + ")";
            }
            StringBuilder body = new StringBuilder(impact.markdown());
            if (pruneOrphans) {
                body.append("\n## Pruned\n\n");
                if (pruneStatus != null) {
                    body.append(pruneStatus).append('\n');
                }
                if (pruned.isEmpty() && skipped.isEmpty() && pruneStatus == null) {
                    body.append("nothing was removed\n");
                }
                for (OrphanPruner.Pruned item : pruned) {
                    body.append("- ").append(item.file()).append(": ")
                            .append(String.join(", ", item.symbols())).append('\n');
                }
                for (OrphanPruner.Skipped item : skipped) {
                    body.append("- skipped ").append(item.file()).append(": ")
                            .append(item.symbol()).append(" (").append(item.reason()).append(")\n");
                }
            }
            Files.createDirectories(dir);
            atomicWrite(file, body.toString());
            return new ImpactOutcome(file, impact, pruneStatus, pruned, skipped, pruneFailed, false);
        } catch (IOException e) {
            err.println("影响报告写不进 " + file + "：" + e.getMessage());
            return new ImpactOutcome(null, null, null, List.of(), List.of(), false, true);
        }
    }

    /**
     * 把变更报告写进 {@code ~/.pw/projects/<repo>-<hash>/changes/}。
     *
     * <p>同一个功能同一版本只保留最新一份：报告是"这次生成的判断依据"，不是历史档案——
     * 历史由 run 目录里的 gen.json（需求摘要）串起来，重复留档只会让人分不清哪份作数。</p>
     *
     * @return 写成功的路径；写不进去返回 {@code null}（报告写不进去不该让生成本身失败）
     */
    private static Path writeChangeReport(Path projectRoot, String reportKey,
                                          String body, PrintStream err) {
        Path dir = McpProjectHome.of(projectRoot).resolve("changes");
        Path file = dir.resolve(reportKey + ".change-report.md");
        try {
            Files.createDirectories(dir);
            Files.writeString(file, body, StandardCharsets.UTF_8);
            return file;
        } catch (IOException e) {
            err.println("变更报告写不进 " + file + "：" + e.getMessage());
            return null;
        }
    }

    /**
     * 需求树里的命令行相对路径按<b>当前工作目录</b>展开：{@code --module ../biz} 是"我脚下往上找"的意思，
     * 不是"相对框架根"。调用者的手比工具的心智模型更可靠。
     */
    private static Path resolveAgainstCwd(String raw) {
        Path path = Path.of(raw.trim());
        Path cwd = Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();
        return (path.isAbsolute() ? path : cwd.resolve(path)).normalize().toAbsolutePath();
    }

    /** 读到的接口案例表 + 来源文件（台账要记来源，才能回溯"这条用例来自哪张表"）。 */
    private record ApiCases(List<ApiCaseTable> tables, List<Path> files) {
        ApiCases {
            tables = List.copyOf(tables);
            files = List.copyOf(files);
        }
    }

    /**
     * 读该功能的接口案例表：{@code requirements/<function>/api/*.md}。
     *
     * <p>目录不存在 = 这个功能没有接口案例表（不是错误）；目录存在但表格不合法 = 输入错误，
     * 必须让人看见原因（哪一行、哪一列不对），否则"生成出来的用例少了一条"极难排查。</p>
     *
     * <p>文件按<b>文件名排序</b>读取：同一批案例表的场景顺序因此可复现（否则不同机器上顺序不同，
     * 生成的 feature 会有无谓的 diff）。</p>
     */
    private static ApiCases readApiCaseTables(ArtifactLayout layout, String function) throws IOException {
        Path dir = layout.apiCaseDir(function);
        if (!Files.isDirectory(dir)) {
            return new ApiCases(List.of(), List.of());
        }
        List<Path> files = new ArrayList<>();
        try (Stream<Path> stream = Files.list(dir)) {
            stream.filter(p -> p.getFileName().toString().endsWith(".md"))
                    .sorted()
                    .forEach(files::add);
        }
        List<ApiCaseTable> tables = new ArrayList<>();
        for (Path file : files) {
            String markdown = Files.readString(file, StandardCharsets.UTF_8);
            try {
                tables.add(ApiCaseTableParser.parse(markdown, layout.display(file)));
            } catch (IllegalArgumentException e) {
                //  把文件路径补进原因：解析器的信息里只有文件名，调用者看到的是相对工程根的路径
                throw new IllegalArgumentException(e.getMessage(), e);
            }
        }
        return new ApiCases(tables, files);
    }

    /** 产物所在目录；没有父目录说明路径本身就不完整，直接报错而不是建出一个文件当目录。 */
    private static Path parentDir(Path file) {
        Path parent = file.getParent();
        if (parent == null) {
            throw new IllegalArgumentException("产物路径没有父目录，无法落盘：" + file);
        }
        return parent;
    }

    /**
     * 功能维度的生成目标：文件名带版本（一个功能一个版本一个 feature），
     * 标签带功能与版本，使 {@code pw run --tags "@login and @v2"} 能只跑一版。
     *
     * <p>标签名<b>不带 {@code @}</b>：生成器自己会补前缀，传 {@code @login} 会写出 {@code @@login}，
     * 那种标签既筛不出来也不像话。</p>
     */
    private static RequirementScriptService.Target targetOf(ArtifactLayout.Targets targets) {
        return new RequirementScriptService.Target(
                targets.featureFile(), targets.glueFile(), targets.stepsFile(), targets.pageFile(),
                targets.featureName(),
                targets.gluePackage(), targets.glueClassName(),
                targets.stepsPackage(), targets.stepsClassName(),
                targets.pagePackage(), targets.pageClassName(),
                List.of(targets.function(), targets.version()));
    }

    private static void printText(ArtifactLayout layout, RunContext context, boolean draft,
                                  String function, String version, String digest,
                                  List<ApiCaseTable> apiTables,
                                  RequirementScriptService.Result result, Path changeReport, Path gapFile, Path previousDir,
                                  ImpactOutcome impact, int exit, boolean check,
                                  PrintStream err, PrintStream out) {
        out.println("pw gen —— 需求 → 用例脚本");
        if (draft) {
            out.println("  模式    ：草稿（不在编译路径上，pw run 看不到）");
        } else {
            out.println("  模式    ：按功能落源码树（" + function + " / " + version + "）");
        }
        out.println("  运行目录：" + context.dir());
        out.println("  需求摘要：sha256:" + digest + "（" + result.writtenFiles().size() + " 个产物）");
        for (Path file : result.writtenFiles()) {
            out.println("    - " + (layout != null ? layout.display(file) : file.toString()));
        }
        int cases = apiTables.stream().mapToInt(ApiCaseTable::caseCount).sum();
        if (cases > 0) {
            out.println("  接口案例：" + cases + " 个（一行一个案例 → 一条独立 Scenario）");
        }
        out.println("  校验    ：" + result.verification().status());
        //  提醒不阻断生成：字段对不上只说明"这行取值没写进 UI"，用例本身仍然成立。
        //  但必须让人看见——否则会以为案例的输入已经进了页面。
        for (String warning : result.warnings()) {
            err.println("提醒：" + warning);
        }
        if (changeReport != null) {
            out.println("  变更报告：" + changeReport);
        }
        if (previousDir != null) {
            out.println("  旧场景块：" + previousDir + "（被改写前的原文，可对照）");
        }
        if (gapFile != null) {
            out.println("  定位缺口：" + gapFile + "（" + result.pageGaps().size()
                    + " 处；补齐后用 --locators 回灌）");
        }
        if (impact != null && impact.file() != null) {
            out.println("  资产影响：" + impact.file() + "（new / keep / delete 三类；删代码要 --prune-orphans）");
            AssetImpact.Report report = impact.report();
            out.println("    new " + report.count(AssetImpact.Action.NEW)
                    + " / keep " + report.count(AssetImpact.Action.KEEP)
                    + " / delete candidates " + report.count(AssetImpact.Action.DELETE));
            if (impact.pruneStatus() != null) {
                out.println("    prune: " + impact.pruneStatus());
            } else if (!impact.pruned().isEmpty()) {
                out.println("    pruned: " + impact.pruned().size() + " file(s)");
            }
        }
        if (exit == PwCli.EXIT_OK) {
            if (!check) {
                out.println("  台账    ：" + context.genReport());
            }
            if (draft) {
                out.println("  下一步  ：pw run --run-dir " + context.dir() + "（或 pw flow 一次跑完）");
            } else {
                out.println("  下一步  ：pw run --tags \"@" + function + " and @" + version + "\"");
            }
            return;
        }
        //  退出码被删除/报告失败抬高时，result.message() 还是"生成成功"那句，照抄会带偏排查方向
        if (impact != null && impact.pruneFailed()) {
            err.println("孤儿删除未完成："
                    + (impact.pruneStatus() == null ? "见影响报告的 ## Pruned" : impact.pruneStatus()));
            if (impact.file() != null) {
                err.println("  详情：" + impact.file() + " 的 ## Pruned");
            }
            return;
        }
        if (impact != null && impact.reportFailed()) {
            err.println("生成成功但状态报告未写全：原因见上面的影响报告写入错误");
            return;
        }
        err.println("生成失败：" + result.message());
        for (String issue : result.verification().issues()) {
            err.println("  - " + issue);
        }
        String compilerOutput = result.verification().compilerOutput();
        if (compilerOutput != null && !compilerOutput.isBlank()) {
            err.println("  javac: " + firstLine(compilerOutput));
        }
    }

    private static ObjectNode toJson(ArtifactLayout layout, RunContext context, boolean draft,
                                     String function, String version, String packageName,
                                     String digest, int chars, Path textFile,
                                     List<ApiCaseTable> apiTables, List<Path> apiCaseFiles,
                                     RequirementScriptService.Result result, Path changeReport,
                                     ImpactOutcome impact, int exit) {
        ObjectNode root = MAPPER.createObjectNode();
        root.put("exitCode", exit);
        root.put("mode", draft ? "draft" : "project");
        root.put("runId", context.id());
        root.put("runDir", context.dir().toString());
        root.put("package", packageName);
        if (function != null) {
            root.put("function", function);
            root.put("version", version);
        }
        if (textFile != null) {
            root.put("requirementFile", layout != null ? layout.display(textFile) : textFile.toString());
        }
        root.put("requirementSha256", digest);
        root.put("requirementChars", chars);
        root.put("message", result.message());
        ArrayNode files = root.putArray("files");
        result.writtenFiles().forEach(file ->
                files.add(layout != null ? layout.display(file) : file.toString()));
        //  接口案例表：来源文件与案例数都进台账，"这条用例来自哪张表"要能查
        ArrayNode apiFiles = root.putArray("apiCaseFiles");
        apiCaseFiles.forEach(file -> apiFiles.add(layout != null ? layout.display(file) : file.toString()));
        root.put("apiCases", apiTables.stream().mapToInt(ApiCaseTable::caseCount).sum());
        ArrayNode warnings = root.putArray("warnings");
        result.warnings().forEach(warnings::add);
        //  变更报告的位置进台账：谁在什么时候生成过、当时判定"这几条场景行为变了"要能回溯
        if (changeReport != null) {
            root.put("changeReport", changeReport.toString());
        }
        //  删除/报告失败机器可读：CI 不能靠 grep markdown 判断这次是否完整执行
        root.put("pruneFailed", impact != null && impact.pruneFailed());
        root.put("impactReportFailed", impact != null && impact.reportFailed());
        //  影响报告与删除明细进台账：删过哪些方法必须可回溯，而不是只藏在 markdown 里
        if (impact != null && impact.file() != null) {
            root.put("impactFile", impact.file().toString());
            if (impact.report() != null) {
                root.put("impactNew", impact.report().count(AssetImpact.Action.NEW));
                root.put("impactKeep", impact.report().count(AssetImpact.Action.KEEP));
                root.put("impactDeleteCandidates", impact.report().count(AssetImpact.Action.DELETE));
            }
            if (impact.pruneStatus() != null) {
                root.put("pruneStatus", impact.pruneStatus());
            }
            ArrayNode pruned = root.putArray("pruned");
            for (OrphanPruner.Pruned item : impact.pruned()) {
                ObjectNode entry = pruned.addObject();
                entry.put("file", item.file());
                ArrayNode symbols = entry.putArray("symbols");
                item.symbols().forEach(symbols::add);
            }
            ArrayNode skipped = root.putArray("pruneSkipped");
            for (OrphanPruner.Skipped item : impact.skipped()) {
                ObjectNode entry = skipped.addObject();
                entry.put("file", item.file());
                entry.put("symbol", item.symbol());
                entry.put("reason", item.reason());
            }
        }
        //  定位缺口进台账：缺了哪些控件、为什么缺，要与这次生成绑定（补完之后还能追溯当时的情况）
        ArrayNode gaps = root.putArray("locatorGaps");
        result.pageGaps().forEach(g -> {
            ObjectNode gap = gaps.addObject();
            gap.put("locator", g.canonical());
            gap.put("reason", g.reason());
        });
        ArrayNode changeList = root.putArray("changes");
        result.changes().forEach(c -> {
            ObjectNode change = changeList.addObject();
            change.put("kind", c.kind().name());
            change.put("title", c.title());
            change.put("applied", c.applied());
        });
        ObjectNode verification = root.putObject("verification");
        verification.put("status", result.verification().status());
        ArrayNode issues = verification.putArray("issues");
        result.verification().issues().forEach(issues::add);
        return root;
    }

    /** 需求文本摘要：同一段需求换行/空格不同也算不同版本，因此不做规范化，只做哈希。 */
    static String sha256(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JDK 必须提供 SHA-256", e);
        }
    }

    private static String firstLine(String text) {
        int newline = text.indexOf('\n');
        return newline < 0 ? text : text.substring(0, newline);
    }

    /** 统一 JSON 渲染：落盘与 stdout 必须是同一份字节，避免"文件里和屏幕上不一样"。 */
    static String pretty(ObjectNode node) {
        try {
            return MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(node);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("failed to render json", e);
        }
    }
}
