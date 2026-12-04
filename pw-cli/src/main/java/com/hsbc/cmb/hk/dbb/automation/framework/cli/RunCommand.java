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
 * {@code pw run}：在指定用例工程上执行 Maven 测试，并把原始日志与汇总留在 run 目录。
 *
 * <h2>为什么是子进程</h2>
 * <p>用例由 Cucumber/Serenity 通过 Maven 生命周期跑（fork、classpath、报告插件都在那个进程里），
 * 在编排层"自己调 JUnit"会造出第二套执行语义，报告与 CI 都对不上。这里只启动 Maven、
 * 收集退出码与 surefire 汇总。</p>
 *
 * <h2>为什么日志落文件而不是转发到内存</h2>
 * <p>Maven 输出可能几十 MB，进程管道读慢会互相阻塞（典型表现是"卡住不动"）。直接重定向到文件，
 * 失败时只回显尾部若干行：既有现场，又不会把终端淹掉。</p>
 */
final class RunCommand implements PwCommand {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 失败时回显的日志行数：够看到第一个失败用例，又不至于刷屏。 */
    private static final int TAIL_LINES = 30;

    @Override
    public String name() {
        return "run";
    }

    @Override
    public String summary() {
        return "执行 Maven 用例（日志与 surefire 汇总落 run 目录）";
    }

    @Override
    public String usage() {
        return """
                用法：pw run [options]

                在用例工程上执行 `mvn test`，日志写入 target/pw-run/<runId>/run/mvn.log，
                surefire 汇总写入 run/summary.json。

                  --module <dir>   用例工程目录（含 pom.xml）；缺省 test-automation/，否则仓库根
                  --tags <expr>    标签过滤，等价于 -Dtags=<expr>（如 @smoke）
                  --offline        追加 -o（离线构建，仓库已预热时更快、更可复现）
                  --mvn <path>     mvn 可执行文件；缺省 Windows 用 mvn.cmd，其它用 mvn
                  --run-dir <dir>  复用既有 run 目录（pw flow 用）
                  --dry-run        只打印将执行的命令，不执行
                  --json           输出机器可读结果

                退出码：0 通过；1 参数非法；2 工程不可用；3 用例或构建失败；4 找不到 mvn
                """;
    }

    @Override
    public int run(CliOptions options, PrintStream out, PrintStream err) {
        options.requireOnly("module", "tags", "offline", "mvn", "dry-run", "json", "run-dir");
        boolean json = options.flag("json");
        Path root = ProjectRoot.locate();
        String tags = options.has("tags") ? options.require("tags", "标签表达式，例如 @smoke") : null;

        Path moduleDir = moduleDir(root, options);
        Path pom = moduleDir.resolve("pom.xml");
        if (!Files.isRegularFile(pom)) {
            err.println("找不到 Maven 工程：" + pom);
            err.println("提示：用 --module <dir> 指向包含 pom.xml 的用例工程目录。");
            return PwCli.EXIT_INPUT;
        }
        List<String> command = command(pom, tags, options);

        if (options.flag("dry-run")) {
            out.println("pw run —— 仅打印将执行的命令（未执行）");
            out.println("  工作目录：" + moduleDir);
            out.println("  命令    ：" + String.join(" ", command));
            return PwCli.EXIT_OK;
        }

        RunContext context;
        try {
            context = options.has("run-dir")
                    ? RunContext.at(ProjectRoot.resolve(root, options.require("run-dir", "run 目录")))
                    : RunContext.create(ProjectRoot.runRoot(root));
            Files.createDirectories(context.runDir());
        } catch (IOException e) {
            err.println("无法创建 run 目录：" + e.getMessage());
            return PwCli.EXIT_INPUT;
        }

        Path log = context.runDir().resolve("mvn.log");
        Process process;
        try {
            process = new ProcessBuilder(command)
                    .directory(moduleDir.toFile())
                    .redirectErrorStream(true)
                    .redirectOutput(log.toFile())
                    .start();
        } catch (IOException e) {
            err.println("无法启动 Maven：" + e.getMessage());
            err.println("提示：用 --mvn <全路径> 指定（Windows 通常是 mvn.cmd）。");
            return PwCli.EXIT_ENVIRONMENT;
        }

        int mvnExit;
        try {
            mvnExit = process.waitFor();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            err.println("执行被中断，Maven 子进程的退出码未知。");
            return PwCli.EXIT_FAILED;
        }

        Path reports = moduleDir.resolve("target").resolve("surefire-reports");
        SurefireSummary summary = null;
        String summaryProblem = null;
        try {
            summary = SurefireSummary.read(reports);
        } catch (IOException e) {
            summaryProblem = e.getMessage();
        }

        int exit = mvnExit == 0 ? PwCli.EXIT_OK : PwCli.EXIT_FAILED;
        ObjectNode report = toJson(context, mvnExit, exit, pom, reports, summary, summaryProblem, command);
        try {
            Files.writeString(context.runDir().resolve("summary.json"), GenCommand.pretty(report),
                    StandardCharsets.UTF_8);
        } catch (IOException e) {
            err.println("无法写入 run/summary.json：" + e.getMessage());
        }

        if (json) {
            out.println(GenCommand.pretty(report));
        } else {
            printText(context, log, mvnExit, exit, summary, summaryProblem, out, err);
        }
        return exit;
    }

    private static void printText(RunContext context, Path log, int mvnExit, int exit,
                                  SurefireSummary summary, String summaryProblem,
                                  PrintStream out, PrintStream err) {
        out.println("pw run —— Maven 用例执行");
        out.println("  运行目录：" + context.dir());
        out.println("  日志    ：" + log);
        out.println("  结果    ：" + (exit == PwCli.EXIT_OK ? "通过" : "失败（Maven 退出码 " + mvnExit + "）"));
        if (summary != null) {
            out.println("  用例    ：tests=" + summary.tests() + ", failures=" + summary.failures()
                    + ", errors=" + summary.errors() + ", skipped=" + summary.skipped());
        } else if (summaryProblem != null) {
            out.println("  用例    ：报告无法解析 —— " + summaryProblem);
        } else {
            out.println("  用例    ：未发现 surefire 报告（编译失败或未执行到测试阶段）");
        }
        if (exit == PwCli.EXIT_OK) {
            return;
        }
        err.println("  —— mvn.log 末尾 " + TAIL_LINES + " 行 ——");
        for (String line : tail(log, TAIL_LINES)) {
            err.println("  " + line);
        }
    }

    private static ObjectNode toJson(RunContext context, int mvnExit, int exit, Path pom, Path reports,
                                     SurefireSummary summary, String summaryProblem, List<String> command) {
        ObjectNode root = MAPPER.createObjectNode();
        root.put("exitCode", exit);
        root.put("mvnExitCode", mvnExit);
        root.put("runId", context.id());
        root.put("runDir", context.dir().toString());
        root.put("pom", pom.toString());
        root.put("log", context.runDir().resolve("mvn.log").toString());
        root.put("reports", reports.toString());
        ArrayNode argv = root.putArray("command");
        command.forEach(argv::add);
        if (summary == null) {
            root.putNull("summary");
            root.put("summaryProblem", summaryProblem);
        } else {
            ObjectNode node = root.putObject("summary");
            node.put("suites", summary.suites());
            node.put("tests", summary.tests());
            node.put("failures", summary.failures());
            node.put("errors", summary.errors());
            node.put("skipped", summary.skipped());
        }
        return root;
    }

    /** 用例工程：显式 {@code --module} 优先；否则 {@code test-automation/}，再否则仓库自身。 */
    private static Path moduleDir(Path root, CliOptions options) {
        if (options.has("module")) {
            return ProjectRoot.resolve(root, options.require("module", "用例工程目录"));
        }
        Path consumingProject = root.resolve("test-automation");
        return Files.isRegularFile(consumingProject.resolve("pom.xml")) ? consumingProject : root;
    }

    private static List<String> command(Path pom, String tags, CliOptions options) {
        List<String> command = new ArrayList<>();
        command.add(options.getOr("mvn", defaultMaven()));
        command.add("-B");
        if (options.flag("offline")) {
            command.add("-o");
        }
        command.add("-f");
        command.add(pom.toString());
        command.add("test");
        if (tags != null) {
            command.add("-Dtags=" + tags);
        }
        return List.copyOf(command);
    }

    private static String defaultMaven() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win") ? "mvn.cmd" : "mvn";
    }

    private static List<String> tail(Path log, int lines) {
        try {
            List<String> all = Files.readAllLines(log);
            return all.subList(Math.max(0, all.size() - lines), all.size());
        } catch (IOException e) {
            return List.of("（无法读取日志：" + e.getMessage() + "）");
        }
    }
}
