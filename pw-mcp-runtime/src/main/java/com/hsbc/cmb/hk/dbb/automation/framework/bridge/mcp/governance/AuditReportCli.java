package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance;

import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;

/**
 * 审计汇总的离线 CLI：{@code audit-summary --file <audit.jsonl> [--json] [--top N]}。
 *
 * <h2>为什么是独立 CLI 而不是第 N 个 MCP 工具</h2>
 * <p>审计文件是<b>宿主侧</b>的合规证据，路径由服务端启动参数决定。把它做成 MCP 工具等于允许模型
 * 读取（并据此改写）自己的审计面，边界就没了。CLI 只读文件、只写 stdout/stderr，不触碰浏览器、
 * 不联网、不进 {@code tools/list}。
 *
 * <h2>退出码就是 CI 契约</h2>
 * <pre>
 *   0  报告已生成，且文件没有畸形行
 *   1  用法错误（未知参数 / 缺少 --file / --top 非法）
 *   2  输入不可读（文件不存在、无权限、不是文件）
 *   3  报告已生成，但存在畸形行、哈希链失败或 intent/result 缺口——数据面破损，需人工核查
 * </pre>
 *
 * <p>JSON 输出是稳定契约（见 {@link AuditSummary#toJson(int)}）；文本输出面向人读，措辞可改。
 */
public final class AuditReportCli {

    public static final int EXIT_OK = 0;
    public static final int EXIT_USAGE = 1;
    public static final int EXIT_INPUT = 2;
    public static final int EXIT_DIRTY = 3;

    static final int DEFAULT_TOP = 10;
    static final int MAX_TOP = 100;

    private static final DateTimeFormatter TS = DateTimeFormatter
            .ofPattern("yyyy-MM-dd HH:mm:ss'Z'")
            .withZone(ZoneOffset.UTC);

    private AuditReportCli() {
    }

    public static void main(String[] args) {
        PrintStream out = new PrintStream(new FileOutputStream(FileDescriptor.out), true, StandardCharsets.UTF_8);
        PrintStream err = new PrintStream(new FileOutputStream(FileDescriptor.err), true, StandardCharsets.UTF_8);
        System.exit(run(args, out, err));
    }

    /** 可测试入口：返回退出码而不杀进程（只有 {@code main} 调用 {@link System#exit}）。 */
    public static int run(String[] args, PrintStream out, PrintStream err) {
        Options opts;
        try {
            opts = Options.parse(args);
        } catch (IllegalArgumentException e) {
            err.println("invalid arguments: " + e.getMessage());
            printUsage(err);
            return EXIT_USAGE;
        }
        if (opts.help) {
            printUsage(out);
            return EXIT_OK;
        }
        if (opts.file == null) {
            err.println("invalid arguments: --file is required (audit JSONL path)");
            printUsage(err);
            return EXIT_USAGE;
        }

        String migrationHint = McpGovernanceConfig.auditChainKeyMigrationHint(opts.file);
        if (migrationHint != null) {
            err.println("note: " + migrationHint);
        }

        AuditSummary summary;
        try {
            summary = AuditSummary.read(opts.file);
        } catch (IOException e) {
            err.println("cannot read audit file " + opts.file + ": " + e);
            err.println("note: the path is configured by server-side -Dpw.mcp.governance.auditFile;"
                    + " when it is unset, audit events go to stderr only and this tool does not read stdin.");
            return EXIT_INPUT;
        }

        if (opts.json) {
            out.println(summary.toJson(opts.top));
        } else {
            printReport(summary, opts.file, opts.top, out);
        }

        if (!summary.clean()) {
            if (!summary.chainKeyPresent() && summary.chainFailures() > 0L) {
                //  密钥缺失与"链被改过"在指标上长得一样，但处置方向相反：
                //  先让读者排除"密钥文件丢了"这一最常见原因，再谈篡改。
                err.println("note: the audit chain key was not found; "
                        + summary.chainFailures() + " chain failures are most likely caused by the"
                        + " missing key, not by tampering. Restore the key file, then re-run this report"
                        + " before drawing any conclusion.");
            }
            if (summary.anchorUnverifiable()) {
                err.println("note: the chain anchor points before the retained audit window;"
                        + " the anchor could not be cross-verified (this is not a failure by itself).");
            }
            err.println("warning: " + summary.malformedLines()
                    + " malformed audit records were skipped without guessing a category; "
                    + summary.chainFailures() + " hash-chain verification failures; "
                    + summary.auditGaps() + " intents have no matching result.");
            err.println("      The summary may undercount calls; check whether the file was truncated,"
                    + " concatenated, had lines removed, or was manually edited.");
            return EXIT_DIRTY;
        }
        if (summary.totalEvents() == 0L) {
            err.println("note: the file contains no valid events (0 tool calls).");
        }
        return EXIT_OK;
    }

    // ------------------------------------------------------------------
    // 文本报告
    // ------------------------------------------------------------------

    static void printReport(AuditSummary summary, Path file, int top, PrintStream out) {
        out.println("Audit summary  " + file.toAbsolutePath());
        out.println("  Window    : " + window(summary));
        out.println("  Events    : " + summary.totalEvents() + " (malformed " + summary.malformedLines()
                + " / blank " + summary.blankLines() + " / chain failures " + summary.chainFailures()
                + " / control " + summary.controlEvents() + " / sessions " + summary.sessionCount() + ")");
        out.println("  Decisions : " + flat(summary.decisionsInOrder()));
        out.println("  Execution : " + summary.executed() + " (succeeded " + summary.succeeded()
                + " / failed " + summary.failed() + " / timed out (unknown result) " + summary.timedOut() + ")");
        out.println("  Basis     : decisions/risks/sources/principals/tools count once per settled call; "
                + "CANCELLED/RESET/POLICY_CHANGE/OUTPUT_REJECTED/OUTPUT_DELIVERY_FAILED are listed separately as control-plane evidence and not counted as tool calls; "
                + "event lines also carry intent");
        out.println("  Gaps      : " + summary.auditGaps() + " (intent without a paired result; outcome unprovable)");
        String frameSplit = "result " + summary.outputRejectedResults()
                + " / error " + summary.outputRejectedErrors()
                + " / unclassified " + summary.outputRejectedUnclassified();
        String deliveryConsequence = summary.outputRejected() + summary.outputRejectedSuppressed() > 0L
                ? "; result frames may have executed without being delivered, error frames only lost the receipt"
                : "";
        if (summary.outputRejectedSuppressed() > 0L) {
            //  限流后明细条数小于真实丢失数：先给下界，再把折叠量单独交代，别把下界当精确值读。
            out.println("  Delivery  : response frames rejected by the output budget >= "
                    + (summary.outputRejected() + summary.outputRejectedSuppressed())
                    + " (detail " + summary.outputRejected()
                    + " + throttle-collapsed at least " + summary.outputRejectedSuppressed()
                    + ", summary rows " + summary.outputRejectedSummaryRows()
                    + " ; " + frameSplit + deliveryConsequence + ")");
        } else {
            out.println("  Delivery  : response frames rejected by the output budget " + summary.outputRejected()
                    + " (" + frameSplit + deliveryConsequence + ")");
        }
        out.println("  Approval  : requested " + summary.approvalRequested() + " / used " + summary.approvalUsed()
                + approvalGapNote(summary));
        out.println("  Risk      : " + flat(summary.risksInOrder()));
        out.println("  Source    : " + flat(summary.sourcesInOrder()));
        out.println("  Principal : " + flat(summary.principalsByCount()));

        out.println("  Tools     :");
        if (summary.tools().isEmpty()) {
            out.println("    (no tool calls)");
        }
        for (Map.Entry<String, AuditSummary.ToolCounts> entry : summary.toolsByCalls()) {
            AuditSummary.ToolCounts counts = entry.getValue();
            out.printf("    %-26s calls %-5d ok %-5d fail %-5d skipped %-5d timeout %-5d%n",
                    entry.getKey(), counts.calls(), counts.succeeded(), counts.failed(),
                    counts.notExecuted(), counts.timedOut());
        }

        printReasons(out, "failure reasons", summary.failureReasonsByCount(),
                summary.failureReasons().size(), top);
        printReasons(out, "deny reasons", summary.denyReasonsByCount(),
                summary.denyReasons().size(), top);

        out.println("  Traffic   : args " + humanBytes(summary.totalArgumentBytes())
                + " / results " + humanBytes(summary.totalResultBytes())
                + " / exec " + humanDuration(summary.totalDurationMillis())
                + " (max single " + humanDuration(summary.maxDurationMillis()) + ")");
        out.println("  Reading   : only ALLOW counts as executed; succeeded=false for ASK/DENY is not an execution failure; "
                + "TIMEOUT means unknown result (may have taken effect), never read it as blocked; "
                + "requested-used delta = approvals issued but never consumed.");
    }

    private static void printReasons(PrintStream out, String label,
                                     List<Map.Entry<String, Long>> ranked, int kinds, int top) {
        out.println("  " + label + " TOP " + top + " (" + kinds + " kinds, excluding the fixed ASK prompt):");
        if (ranked.isEmpty()) {
            out.println("    (none)");
            return;
        }
        for (Map.Entry<String, Long> entry : ranked.stream().limit(top).toList()) {
            out.println("    " + entry.getValue() + "  " + entry.getKey());
        }
    }

    private static String window(AuditSummary summary) {
        if (summary.totalEvents() == 0L || summary.firstTimestampMillis() <= 0L) {
            return "(no events, or events carry no timestamp)";
        }
        String first = TS.format(Instant.ofEpochMilli(summary.firstTimestampMillis()));
        String last = TS.format(Instant.ofEpochMilli(summary.lastTimestampMillis()));
        long spanMinutes = Math.max(0L, (summary.lastTimestampMillis() - summary.firstTimestampMillis()) / 60_000L);
        return first + " → " + last + "(span " + humanDuration(spanMinutes * 60_000L) + ")";
    }

    private static String approvalGapNote(AuditSummary summary) {
        long unused = summary.approvalRequested() - summary.approvalUsed();
        if (unused > 0L) {
            return "(" + unused + " approvals issued but never consumed)";
        }
        if (unused < 0L) {
            return "(used > requested: the audit file may be concatenated from several runs; check the boundary)";
        }
        return "";
    }

    private static String flat(List<Map.Entry<String, Long>> counts) {
        if (counts.isEmpty()) {
            return "-";
        }
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, Long> entry : counts) {
            if (sb.length() > 0) {
                sb.append(" / ");
            }
            sb.append(entry.getKey()).append(' ').append(entry.getValue());
        }
        return sb.toString();
    }

    private static String humanBytes(long bytes) {
        if (bytes < 1024L) {
            return bytes + " B";
        }
        if (bytes < 1024L * 1024L) {
            return String.format(java.util.Locale.ROOT, "%.1f KB", bytes / 1024.0);
        }
        return String.format(java.util.Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024.0));
    }

    private static String humanDuration(long millis) {
        if (millis < 1000L) {
            return millis + " ms";
        }
        if (millis < 60_000L) {
            return String.format(java.util.Locale.ROOT, "%.1f s", millis / 1000.0);
        }
        long minutes = millis / 60_000L;
        long seconds = (millis % 60_000L) / 1000L;
        return minutes + "m " + seconds + "s";
    }

    private static void printUsage(PrintStream out) {
        out.println("Audit summary CLI (offline, read-only)");
        out.println();
        out.println("usage: audit-summary --file <audit.jsonl> [--json] [--top N]");
        out.println();
        out.println("  --file <path>  JSONL audit file (written by the server via -Dpw.mcp.governance.auditFile)");
        out.println("  --json        emit machine-readable JSON (more stable than text, for CI / reports)");
        out.println("  --top <N>     how many failure/deny reasons to keep, default " + DEFAULT_TOP + "，上限 " + MAX_TOP);
        out.println("  --help        show this help");
        out.println();
        out.println("exit codes: 0 ok / 1 usage error / 2 unreadable input / 3 report generated but contains malformed lines or chain failures");
    }

    // ------------------------------------------------------------------
    // 参数
    // ------------------------------------------------------------------

    /** 极简参数表：{@code --k v}、{@code --k=v}、裸 {@code --flag}。 */
    private static final class Options {
        private Path file;
        private boolean json;
        private boolean help;
        private int top = DEFAULT_TOP;

        static Options parse(String[] args) {
            Options o = new Options();
            if (args == null) {
                return o;
            }
            int i = 0;
            while (i < args.length) {
                String arg = args[i];
                if ("--help".equals(arg) || "-h".equals(arg)) {
                    o.help = true;
                    i++;
                    continue;
                }
                if (!arg.startsWith("--")) {
                    throw new IllegalArgumentException("unrecognized argument: " + arg + " (options must start with --)");
                }
                String key;
                String value;
                int eq = arg.indexOf('=');
                if (eq > 2) {
                    key = arg.substring(2, eq);
                    value = arg.substring(eq + 1);
                    i++;
                } else {
                    key = arg.substring(2);
                    if (key.isEmpty()) {
                        throw new IllegalArgumentException("empty option name: " + arg);
                    }
                    if (i + 1 < args.length && !args[i + 1].startsWith("--")) {
                        value = args[i + 1];
                        i += 2;
                    } else {
                        value = "true";
                        i++;
                    }
                }
                o.apply(key, value);
            }
            return o;
        }

        private void apply(String key, String value) {
            switch (key) {
                case "file":
                    file = Path.of(requireValue(key, value, "audit JSONL file path"));
                    break;
                case "json":
                    json = boolValue(key, value);
                    break;
                case "top":
                    top = topValue(requireValue(key, value, "how many failure reasons to keep"));
                    break;
                default:
                    throw new IllegalArgumentException("unknown option: --" + key);
            }
        }

        private static String requireValue(String key, String value, String description) {
            if (value == null || value.isBlank() || "true".equals(value)) {
                throw new IllegalArgumentException("--" + key + " requires a value: " + description);
            }
            return value.trim();
        }

        private static boolean boolValue(String key, String value) {
            switch (value == null ? "" : value.trim().toLowerCase(java.util.Locale.ROOT)) {
                case "", "true", "yes", "y", "1":
                    return true;
                case "false", "no", "n", "0":
                    return false;
                default:
                    throw new IllegalArgumentException("--" + key + " expects a boolean (true/false), got: " + value);
            }
        }

        private static int topValue(String raw) {
            int parsed;
            try {
                parsed = Integer.parseInt(raw);
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("--top expects an integer, got: " + raw);
            }
            if (parsed < 1 || parsed > MAX_TOP) {
                throw new IllegalArgumentException("--top must be between 1 and " + MAX_TOP + ", got: " + parsed);
            }
            return parsed;
        }
    }
}