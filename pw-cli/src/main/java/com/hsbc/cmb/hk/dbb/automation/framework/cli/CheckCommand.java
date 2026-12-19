package com.hsbc.cmb.hk.dbb.automation.framework.cli;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * {@code pw check}：把"本该 CI 帮你看"的几件事收成一条本地命令。
 *
 * <h2>为什么需要它</h2>
 * <p>没有流水线时，门禁全靠自觉：Checkstyle / SpotBugs / 全量测试只在有人想起来时跑，
 * 覆盖率采了从不汇总，文档死链更是没人看。这条命令不制造新的能力，只是把已有的检查
 * 串起来、给出<b>一个</b>退出码，让"我这边是绿的"变成可复核的事实。</p>
 *
 * <h2>三个阶段的失败语义</h2>
 * <ul>
 *   <li><b>构建</b>：{@code mvn -B verify} 的退出码，非 0 即失败；</li>
 *   <li><b>覆盖率</b>：只在构建通过后汇总——构建失败时读到的报告是上一轮的，当成本轮结论就是撒谎，
 *       因此记为 skipped 并写明原因，而不是"0% 通过"；</li>
 *   <li><b>文档</b>：相对链接必须可达，死链即失败。</li>
 * </ul>
 *
 * <p>不做的事：不重试、不把失败降级为提醒、不在缺报告时编一个数字。</p>
 */
final class CheckCommand implements PwCommand {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Override
    public String name() {
        return "check";
    }

    @Override
    public String summary() {
        return "本地门禁：构建 + 覆盖率 + 文档死链";
    }

    @Override
    public String usage() {
        return """
                用法：pw check [options]

                按顺序做三件事，任一项失败则整体退出 3：
                  1) 构建    mvn -B verify（含 Checkstyle / SpotBugs / 全部测试）
                  2) 覆盖率  汇总各模块 target/site/jacoco/jacoco.xml
                  3) 文档    docs/**/*.md 与根 README 的相对链接是否可达

                  --skip-build      只做覆盖率与文档（读的是既有报告，可能是上一轮的）
                  --skip-coverage   跳过覆盖率汇总
                  --skip-docs       跳过文档死链检查
                  --min-line <n>    行覆盖率下限（0–100，默认 60）
                  --min-branch <n>  分支覆盖率下限（0–100，默认 50）
                  --offline         给 Maven 追加 -o（离线构建）
                  --mvn <path>      指定 mvn 可执行文件
                  --json            输出机器可读结果

                覆盖率按各模块报告总计判门禁；逐模块明细写入 tmp/pw-check/coverage.json。
                退出码：0 通过；1 参数非法；3 有检查失败；4 找不到 mvn
                """;
    }

    @Override
    public int run(CliOptions options, PrintStream out, PrintStream err) {
        options.requireOnly("skip-build", "skip-coverage", "skip-docs", "min-line", "min-branch",
                "offline", "mvn", "json");
        boolean skipBuild = options.flag("skip-build");
        boolean skipCoverage = options.flag("skip-coverage");
        boolean skipDocs = options.flag("skip-docs");
        boolean json = options.flag("json");
        CoverageGate gate = CoverageGate.from(options);
        if (skipBuild && skipCoverage && skipDocs) {
            err.println("参数错误：三项检查全被跳过，这条命令就没有意义了");
            err.println(usage());
            return PwCli.EXIT_USAGE;
        }

        Path root = ProjectRoot.locate();
        RunContext context;
        try {
            context = RunContext.create(root.resolve("tmp").resolve("pw-check"));
        } catch (IOException e) {
            err.println("无法创建检查报告目录：" + e.getMessage());
            return PwCli.EXIT_INPUT;
        }

        List<Stage> stages = new ArrayList<>();

        Stage build = skipBuild ? Stage.skipped("构建", "显式 --skip-build") : build(root, context, options, err);
        if (build.status().equals("unstartable")) {
            return PwCli.EXIT_ENVIRONMENT;
        }
        stages.add(build);

        boolean buildOk = build.status().equals("ok");
        Stage coverage;
        if (skipCoverage) {
            coverage = Stage.skipped("覆盖率", "显式 --skip-coverage");
        } else if (!skipBuild && !buildOk) {
            coverage = Stage.skipped("覆盖率", "构建未通过：此时读到的报告来自上一轮，不能当本轮结论");
        } else {
            coverage = coverage(root, gate, context, err);
        }
        stages.add(coverage);

        Stage docs = skipDocs ? Stage.skipped("文档", "显式 --skip-docs") : docs(root, err);
        stages.add(docs);

        boolean failed = stages.stream().anyMatch(stage -> stage.status().equals("failed"));
        int exit = failed ? PwCli.EXIT_FAILED : PwCli.EXIT_OK;

        ObjectNode report = toJson(context, stages, root, exit);
        try {
            Files.writeString(context.dir().resolve("check.json"), GenCommand.pretty(report),
                    StandardCharsets.UTF_8);
        } catch (IOException e) {
            err.println("无法写入检查报告：" + e.getMessage());
        }

        if (json) {
            out.println(GenCommand.pretty(report));
        } else {
            printText(context, stages, exit, out);
        }
        return exit;
    }

    // ------------------------------------------------------------------
    // 三个阶段
    // ------------------------------------------------------------------

    private static Stage build(Path root, RunContext context, CliOptions options, PrintStream err) {
        List<String> command = new ArrayList<>();
        command.add(options.getOr("mvn", MavenInvoker.defaultExecutable()));
        command.add("-B");
        if (options.flag("offline")) {
            command.add("-o");
        }
        command.add("verify");
        Path log = context.dir().resolve("mvn.log");
        MavenInvoker.Outcome outcome = MavenInvoker.invoke(root, command, log, err);
        if (!outcome.started()) {
            return new Stage("构建", "unstartable", "无法启动 Maven");
        }
        String detail = String.join(" ", command) + " → 退出码 " + outcome.exitCode()
                + "（" + seconds(outcome.durationMs()) + "，日志 " + log + "）";
        return new Stage("构建", outcome.exitCode() == 0 ? "ok" : "failed", detail);
    }

    private static Stage coverage(Path root, CoverageGate gate, RunContext context, PrintStream err) {
        CoverageReport report;
        try {
            report = CoverageReport.read(root);
        } catch (IOException e) {
            return new Stage("覆盖率", "failed", "jacoco 报告无法解析：" + e.getMessage());
        }
        if (report.isEmpty()) {
            return new Stage("覆盖率", "failed",
                    "未找到任何 target/site/jacoco/jacoco.xml：报告未生成（检查根 pom 的 jacoco report 执行）");
        }
        List<String> violations = gate.violations(report);
        writeCoverageReport(context, report, gate, violations, err);
        String detail = report.modules().size() + " 个模块，行 "
                + CoverageReport.formatPercent(report.linePercent())
                + "（覆盖 " + report.lineCovered() + " / " + (report.lineCovered() + report.lineMissed()) + "），分支 "
                + CoverageReport.formatPercent(report.branchPercent())
                + "；门禁 " + gate.describe();
        if (!violations.isEmpty()) {
            return new Stage("覆盖率", "failed", detail + "；未达标：" + String.join("；", violations));
        }
        return new Stage("覆盖率", "ok", detail);
    }

    /** 逐模块明细与门禁结论落盘；报告写失败只告警，不掩盖门禁本身的结论。 */
    private static void writeCoverageReport(RunContext context, CoverageReport report, CoverageGate gate,
                                            List<String> violations, PrintStream err) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("minLinePercent", gate.minLinePercent());
        node.put("minBranchPercent", gate.minBranchPercent());
        node.put("linePercent", report.linePercent());
        node.put("branchPercent", report.branchPercent());
        ArrayNode modules = node.putArray("modules");
        for (CoverageReport.Module module : report.modules()) {
            ObjectNode item = modules.addObject();
            item.put("name", module.name());
            item.put("lineCovered", module.lineCovered());
            item.put("lineMissed", module.lineMissed());
            item.put("linePercent", module.linePercent());
            item.put("branchCovered", module.branchCovered());
            item.put("branchMissed", module.branchMissed());
            item.put("branchPercent", module.branchPercent());
            item.put("methodCovered", module.methodCovered());
            item.put("methodMissed", module.methodMissed());
        }
        ArrayNode failed = node.putArray("violations");
        violations.forEach(failed::add);
        try {
            Files.writeString(context.dir().resolve("coverage.json"), GenCommand.pretty(node),
                    StandardCharsets.UTF_8);
        } catch (IOException e) {
            err.println("无法写入覆盖率明细：" + e.getMessage());
        }
    }

    private static Stage docs(Path root, PrintStream err) {
        DocLinks links;
        try {
            links = DocLinks.scan(root);
        } catch (IOException e) {
            return new Stage("文档", "failed", "无法扫描文档：" + e.getMessage());
        }
        if (links.dead().isEmpty()) {
            return new Stage("文档", "ok",
                    links.files() + " 个文件，" + links.links() + " 条相对链接，0 死链");
        }
        for (DocLinks.Dead dead : links.dead()) {
            err.println("  死链：" + dead.file() + " -> " + dead.target());
        }
        return new Stage("文档", "failed", links.dead().size() + " 条死链（见上方明细）");
    }

    // ------------------------------------------------------------------
    // 渲染
    // ------------------------------------------------------------------

    private static void printText(RunContext context, List<Stage> stages, int exit, PrintStream out) {
        out.println("pw check —— 本地门禁");
        out.println("  根目录：" + ProjectRoot.locate());
        for (Stage stage : stages) {
            out.println("  [" + stage.status().toUpperCase(Locale.ROOT) + "] " + stage.name()
                    + "：" + stage.detail());
        }
        out.println("  结论  ：" + (exit == PwCli.EXIT_OK ? "通过" : "有检查未通过"));
        boolean coverageRan = stages.stream()
                .anyMatch(stage -> stage.name().equals("覆盖率") && stage.status().equals("ok"));
        if (coverageRan) {
            out.println("  覆盖率：逐模块明细 " + context.dir().resolve("coverage.json")
                    + "（HTML 报告在各模块 target/site/jacoco/index.html）");
        }
        out.println("  报告  ：" + context.dir().resolve("check.json"));
    }

    private static ObjectNode toJson(RunContext context, List<Stage> stages, Path root, int exit) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("exitCode", exit);
        node.put("projectRoot", root.toString());
        node.put("reportDir", context.dir().toString());
        ArrayNode array = node.putArray("stages");
        for (Stage stage : stages) {
            ObjectNode item = array.addObject();
            item.put("name", stage.name());
            item.put("status", stage.status());
            item.put("detail", stage.detail());
        }
        return node;
    }

    private static String seconds(long millis) {
        return String.format(Locale.ROOT, "%.1fs", millis / 1000.0);
    }

    /** 单项检查结论：{@code ok} / {@code failed} / {@code skipped} / {@code unstartable}。 */
    record Stage(String name, String status, String detail) {

        static Stage skipped(String name, String detail) {
            return new Stage(name, "skipped", detail);
        }
    }
}
