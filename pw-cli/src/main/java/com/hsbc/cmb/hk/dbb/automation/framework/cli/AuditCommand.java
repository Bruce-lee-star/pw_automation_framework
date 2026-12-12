package com.hsbc.cmb.hk.dbb.automation.framework.cli;

import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.AuditReportCli;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.McpGovernanceConfig;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * {@code pw audit}：审计 JSONL 的离线汇总（装配 {@link AuditReportCli}，不改其语义）。
 *
 * <p>只做三件事：<b>找到文件</b>（缺省取治理配置里的路径）、<b>转发渲染</b>、<b>把 JSON 汇总落到 run 目录</b>。
 * 审计面本身仍然只读文件、不碰浏览器、不进 {@code tools/list}——编排层不能顺手把这条边界打开。</p>
 *
 * <p>退出码沿用 {@link AuditReportCli} 的 0/1/2/3：它们与 {@link PwCli} 的契约同值同义，
 * 重映射只会让"到底是谁判的"变得模糊。</p>
 */
final class AuditCommand implements PwCommand {

    private static final int DEFAULT_TOP = 10;

    @Override
    public String name() {
        return "audit";
    }

    @Override
    public String summary() {
        return "审计 JSONL 汇总（离线只读；含畸形行退出 3）";
    }

    @Override
    public String usage() {
        return "用法：pw audit [options]\n\n"
                + "读取宿主侧审计 JSONL，输出工具调用汇总。只读文件，不启动浏览器、不联网。\n\n"
                + "  --file <path>    审计 JSONL；缺省取 pw.mcp.governance.auditFile，再缺省 logs/"
                + McpGovernanceConfig.DEFAULT_AUDIT_FILE_NAME + "\n"
                + "  --top <n>        按工具取前 n 项（1–100，默认 10）\n"
                + "  --json           输出机器可读汇总\n"
                + "  --run-dir <dir>  复用 run 目录：JSON 汇总另存到 <dir>/audit/summary.json\n\n"
                + "退出码：0 干净；1 参数非法；2 审计文件不可读；3 报告已生成但含畸形行\n";
    }

    @Override
    public int run(CliOptions options, PrintStream out, PrintStream err) {
        options.requireOnly("file", "json", "top", "run-dir");
        boolean json = options.flag("json");
        Path root = ProjectRoot.locate();
        Path file = options.has("file")
                ? ProjectRoot.resolve(root, options.require("file", "审计 JSONL 路径"))
                : defaultAuditFile(root);
        int top = options.intValue("top", DEFAULT_TOP, 1, 100);

        List<String> args = new ArrayList<>(List.of("--file", file.toString(), "--top", Integer.toString(top)));
        if (json) {
            args.add("--json");
        }
        Captured captured = capture(args);
        if (!json) {
            out.println("pw audit —— 审计汇总：" + file);
        }
        out.print(captured.out);
        err.print(captured.err);

        if (options.has("run-dir")) {
            Path runDir = ProjectRoot.resolve(root, options.require("run-dir", "run 目录"));
            int written = writeSummary(runDir, file, top, json, captured, err);
            if (written != PwCli.EXIT_OK) {
                return written;
            }
        }
        return captured.exit;
    }

    /** @return 写入失败时的退出码；成功返回 0 */
    private static int writeSummary(Path runDir, Path file, int top, boolean json,
                                    Captured captured, PrintStream err) {
        // 只有"报告已生成"（0 或 3）才落盘：输入不可读时写一个空 JSON 等于伪造证据。
        if (captured.exit != AuditReportCli.EXIT_OK && captured.exit != AuditReportCli.EXIT_DIRTY) {
            return PwCli.EXIT_OK;
        }
        Captured asJson = json ? captured : capture(
                List.of("--file", file.toString(), "--top", Integer.toString(top), "--json"));
        Path dir = runDir.resolve("audit");
        Path target = dir.resolve("summary.json");
        try {
            Files.createDirectories(dir);
            Files.writeString(target, asJson.out, StandardCharsets.UTF_8);
        } catch (IOException e) {
            err.println("cannot write audit summary " + target + ": " + e.getMessage());
            return PwCli.EXIT_INPUT;
        }
        if (!json) {
            err.println("  audit summary: " + target);
        }
        return PwCli.EXIT_OK;
    }

    /** 缺省审计文件：先看治理配置（宿主真正在写的那份），再退回仓库约定路径。 */
    static Path defaultAuditFile(Path root) {
        Path configured = configuredAuditFile();
        if (configured != null) {
            return configured.toAbsolutePath().normalize();
        }
        return root.resolve("logs").resolve(McpGovernanceConfig.DEFAULT_AUDIT_FILE_NAME)
                .toAbsolutePath().normalize();
    }

    private static Path configuredAuditFile() {
        try {
            return McpGovernanceConfig.fromEnvironment().auditFile();
        } catch (RuntimeException e) {
            // 配置本身有问题时由 doctor 报告；这里退回约定路径，不把"看不了审计"升级成崩溃。
            return null;
        }
    }

    private static Captured capture(List<String> args) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int exit;
        try (PrintStream outStream = new PrintStream(out, true, StandardCharsets.UTF_8);
             PrintStream errStream = new PrintStream(err, true, StandardCharsets.UTF_8)) {
            exit = AuditReportCli.run(args.toArray(new String[0]), outStream, errStream);
        }
        return new Captured(exit, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }

    private record Captured(int exit, String out, String err) {
    }
}
