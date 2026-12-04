package com.hsbc.cmb.hk.dbb.automation.framework.cli;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * {@code pw flow}：一次跑完 {@code gen → run → audit}，并把每一环的结果写进 {@code run.json} 台账。
 *
 * <h2>串联规则：任一步失败即停</h2>
 * <p>不"失败后继续跑下一步"：生成失败还去跑用例，等于拿上一轮的旧脚本冒充本轮结果；用例失败还去
 * 出审计，会让"审计干净"被误读成"这一轮没问题"。剩余步骤在台账里标 {@code skipped} 并写明原因。</p>
 *
 * <h2>三种"没执行"必须能区分</h2>
 * <p>{@code ok}（跑了且过）、{@code failed}（跑了且失败）、{@code skipped}（没跑，原因见 {@code reason}）。
 * 把跳过写成通过，是编排层最容易制造的假绿；把"审计文件不存在"写成失败，则会让从没用过 IDE 桥的人
 * 永远红着——所以它记成 {@code skipped} 并保留原因，而不是静默通过。</p>
 */
final class FlowCommand implements PwCommand {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Override
    public String name() {
        return "flow";
    }

    @Override
    public String summary() {
        return "串联 gen → run → audit，并写 run.json 台账";
    }

    @Override
    public String usage() {
        return """
                用法：pw flow (--text <需求文本> | --text-file <path>) [options]

                依次执行：pw gen → pw run → pw audit，产物与台账集中在 target/pw-run/<runId>/。
                任一步失败即停止，剩余步骤在 run.json 里记为 skipped 并写明原因。

                  --package <pkg>     生成代码包名
                  --module <dir>      用例工程目录（交给 pw run）
                  --tags <expr>       标签过滤（交给 pw run）
                  --offline           追加 -o（交给 pw run）
                  --mvn <path>        mvn 可执行文件（交给 pw run）
                  --audit-file <path> 审计 JSONL（交给 pw audit；缺省按治理配置推断）
                  --skip-run          显式跳过 run（台账记录原因）
                  --skip-audit        显式跳过 audit（台账记录原因）
                  --run-dir <dir>     复用既有 run 目录
                  --json              输出台账 JSON

                退出码：0 全绿；1 参数非法；2 输入不可读；3 任一环节失败；4 环境不就绪（找不到 mvn）
                """;
    }

    @Override
    public int run(CliOptions options, PrintStream out, PrintStream err) {
        options.requireOnly("text", "text-file", "package", "module", "tags", "offline", "mvn",
                "audit-file", "skip-run", "skip-audit", "run-dir", "json");
        boolean json = options.flag("json");
        Path root = ProjectRoot.locate();

        if (!options.has("text") && !options.has("text-file")) {
            err.println("参数错误：需要 --text 或 --text-file");
            err.println(usage());
            return PwCli.EXIT_USAGE;
        }
        if (options.has("text") && options.has("text-file")) {
            err.println("参数错误：--text 与 --text-file 只能给一个");
            err.println(usage());
            return PwCli.EXIT_USAGE;
        }

        RunContext context;
        try {
            context = options.has("run-dir")
                    ? RunContext.at(ProjectRoot.resolve(root, options.require("run-dir", "run 目录")))
                    : RunContext.create(ProjectRoot.runRoot(root));
            Files.createDirectories(context.dir());
        } catch (IOException e) {
            err.println("无法创建 run 目录：" + e.getMessage());
            return PwCli.EXIT_INPUT;
        }

        String startedAt = Instant.now().toString();
        List<StepResult> steps = new ArrayList<>();
        int exit = PwCli.EXIT_OK;

        StepResult gen = runStep(context, "gen", new GenCommand(), genArgs(options, context), out, err);
        steps.add(gen);
        writeLedger(context, startedAt, steps, gen.exitCode(), false, err);

        if (gen.exitCode() != PwCli.EXIT_OK) {
            exit = gen.exitCode();
            steps.add(StepResult.skipped("run", "上一步 gen 失败"));
            steps.add(StepResult.skipped("audit", "上一步 gen 失败"));
        } else {
            StepResult run;
            if (options.flag("skip-run")) {
                run = StepResult.skipped("run", "显式 --skip-run");
            } else {
                run = runStep(context, "run", new RunCommand(), runArgs(options, context), out, err);
            }
            steps.add(run);
            writeLedger(context, startedAt, steps, run.exitCode(), false, err);

            if (run.exitCode() != PwCli.EXIT_OK) {
                exit = run.exitCode();
                steps.add(StepResult.skipped("audit", "上一步 run 失败"));
            } else {
                StepResult audit = auditStep(options, root, context, out, err);
                steps.add(audit);
                if (audit.exitCode() != PwCli.EXIT_OK) {
                    exit = audit.exitCode();
                }
            }
        }

        writeLedger(context, startedAt, steps, exit, true, err);
        if (json) {
            out.println(GenCommand.pretty(ledger(context, startedAt, steps, exit, true)));
        } else {
            printText(context, steps, exit, out);
        }
        return exit;
    }

    private static StepResult auditStep(CliOptions options, Path root, RunContext context,
                                        PrintStream out, PrintStream err) {
        if (options.flag("skip-audit")) {
            return StepResult.skipped("audit", "显式 --skip-audit");
        }
        List<String> args = new ArrayList<>(List.of("--run-dir", context.dir().toString(), "--json"));
        if (options.has("audit-file")) {
            args.addAll(List.of("--file", options.require("audit-file", "审计 JSONL 路径")));
        } else if (!Files.isRegularFile(AuditCommand.defaultAuditFile(root))) {
            return StepResult.skipped("audit",
                    "审计文件不存在：" + AuditCommand.defaultAuditFile(root) + "（桥没被使用过；可用 --audit-file 指定）");
        }
        int exit = invoke(new AuditCommand(), args, out, err);
        return exit == PwCli.EXIT_OK
                ? StepResult.ok("audit", context)
                : StepResult.failed("audit", exit, context);
    }

    private static StepResult runStep(RunContext context, String name, PwCommand command,
                                      List<String> args, PrintStream out, PrintStream err) {
        int exit = invoke(command, args, out, err);
        return exit == PwCli.EXIT_OK
                ? StepResult.ok(name, context)
                : StepResult.failed(name, exit, context);
    }

    private static int invoke(PwCommand command, List<String> args, PrintStream out, PrintStream err) {
        try {
            return command.run(CliOptions.parse(args.toArray(new String[0]), 0), out, err);
        } catch (IllegalArgumentException e) {
            err.println("参数错误：" + e.getMessage());
            return PwCli.EXIT_USAGE;
        } catch (RuntimeException e) {
            err.println("执行失败：" + e.getMessage());
            return PwCli.EXIT_FAILED;
        }
    }

    private static List<String> genArgs(CliOptions options, RunContext context) {
        List<String> args = new ArrayList<>();
        if (options.has("text")) {
            args.addAll(List.of("--text", options.require("text", "需求文本")));
        } else {
            args.addAll(List.of("--text-file", options.require("text-file", "需求文本文件")));
        }
        if (options.has("package")) {
            args.addAll(List.of("--package", options.require("package", "生成包名")));
        }
        args.addAll(List.of("--run-dir", context.dir().toString()));
        return args;
    }

    private static List<String> runArgs(CliOptions options, RunContext context) {
        List<String> args = new ArrayList<>(List.of("--run-dir", context.dir().toString()));
        if (options.has("module")) {
            args.addAll(List.of("--module", options.require("module", "用例工程目录")));
        }
        if (options.has("tags")) {
            args.addAll(List.of("--tags", options.require("tags", "标签表达式")));
        }
        if (options.has("mvn")) {
            args.addAll(List.of("--mvn", options.require("mvn", "mvn 可执行文件")));
        }
        if (options.flag("offline")) {
            args.add("--offline");
        }
        return args;
    }

    private static void printText(RunContext context, List<StepResult> steps, int exit, PrintStream out) {
        out.println("pw flow —— 需求 → 脚本 → 用例 → 审计");
        out.println("  运行目录：" + context.dir());
        for (StepResult step : steps) {
            out.println("  [" + step.status().toUpperCase(Locale.ROOT) + "] " + step.name()
                    + (step.detail().isEmpty() ? "" : "：" + step.detail()));
        }
        out.println("  结果    ：" + (exit == PwCli.EXIT_OK ? "通过" : "失败（退出码 " + exit + "）"));
        out.println("  台账    ：" + context.ledger());
    }

    private static ObjectNode ledger(RunContext context, String startedAt, List<StepResult> steps,
                                     int exit, boolean complete) {
        ObjectNode root = MAPPER.createObjectNode();
        root.put("runId", context.id());
        root.put("runDir", context.dir().toString());
        root.put("startedAt", startedAt);
        root.put("finishedAt", Instant.now().toString());
        root.put("complete", complete);
        root.put("exitCode", exit);
        ArrayNode array = root.putArray("steps");
        for (StepResult step : steps) {
            ObjectNode node = array.addObject();
            node.put("name", step.name());
            node.put("status", step.status());
            node.put("exitCode", step.exitCode());
            if (!step.detail().isEmpty()) {
                node.put("detail", step.detail());
            }
        }
        ObjectNode artifacts = root.putObject("artifacts");
        artifacts.put("gen", context.genDir().toString());
        artifacts.put("run", context.runDir().toString());
        artifacts.put("audit", context.auditDir().toString());
        return root;
    }

    private static void writeLedger(RunContext context, String startedAt, List<StepResult> steps,
                                    int exit, boolean complete, PrintStream err) {
        try {
            Files.writeString(context.ledger(),
                    GenCommand.pretty(ledger(context, startedAt, steps, exit, complete)), StandardCharsets.UTF_8);
        } catch (IOException e) {
            err.println("无法写入台账 " + context.ledger() + "：" + e.getMessage());
        }
    }

    /** 单步结果：{@code status} 只取 ok / failed / skipped；{@code detail} 是产物位置或跳过原因。 */
    record StepResult(String name, String status, int exitCode, String detail) {

        static StepResult ok(String name, RunContext context) {
            return new StepResult(name, "ok", PwCli.EXIT_OK, artifactHint(name, context));
        }

        static StepResult failed(String name, int exitCode, RunContext context) {
            return new StepResult(name, "failed", exitCode, artifactHint(name, context));
        }

        static StepResult skipped(String name, String reason) {
            return new StepResult(name, "skipped", PwCli.EXIT_OK, reason);
        }

        private static String artifactHint(String name, RunContext context) {
            return switch (name) {
                case "gen" -> "见 " + context.genReport();
                case "run" -> "见 " + context.runDir().resolve("summary.json");
                default -> "见 " + context.auditDir().resolve("summary.json");
            };
        }
    }
}
