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
        out.println("审计汇总  " + file.toAbsolutePath());
        out.println("  时间窗  : " + window(summary));
        out.println("  事件    : " + summary.totalEvents() + " 条（畸形 " + summary.malformedLines()
                + " / 空行 " + summary.blankLines() + " / 链失败 " + summary.chainFailures()
                + " / 控制面 " + summary.controlEvents() + " / 会话 " + summary.sessionCount() + "）");
        out.println("  决策    : " + flat(summary.decisionsInOrder()));
        out.println("  执行    : " + summary.executed() + "（成功 " + summary.succeeded()
                + " / 失败 " + summary.failed() + " / 超时结果未知 " + summary.timedOut() + "）");
        out.println("  口径    : 决策/风险/来源/主体/工具按每次结算调用计数；"
                + "CANCELLED/RESET/POLICY_CHANGE/OUTPUT_REJECTED 仅单列为控制面证据，不计入工具调用；"
                + "事件行另含 intent");
        out.println("  缺口    : " + summary.auditGaps() + "（有 intent 但没有配对 result，结果无法证明）");
        String frameSplit = "result " + summary.outputRejectedResults()
                + " / error " + summary.outputRejectedErrors()
                + " / 未标注 " + summary.outputRejectedUnclassified();
        String deliveryConsequence = summary.outputRejected() + summary.outputRejectedSuppressed() > 0L
                ? "；result 类可能已执行未交付，error 类仅回执丢失"
                : "";
        if (summary.outputRejectedSuppressed() > 0L) {
            //  限流后明细条数小于真实丢失数：先给下界，再把折叠量单独交代，别把下界当精确值读。
            out.println("  交付    : 响应帧被输出预算拒绝 ≥ "
                    + (summary.outputRejected() + summary.outputRejectedSuppressed())
                    + "（明细 " + summary.outputRejected()
                    + " + 限流折叠至少 " + summary.outputRejectedSuppressed()
                    + "，汇总行 " + summary.outputRejectedSummaryRows()
                    + " 条；" + frameSplit + deliveryConsequence + "）");
        } else {
            out.println("  交付    : 响应帧被输出预算拒绝 " + summary.outputRejected()
                    + "（" + frameSplit + deliveryConsequence + "）");
        }
        out.println("  审批    : 签发 " + summary.approvalRequested() + " / 使用 " + summary.approvalUsed()
                + approvalGapNote(summary));
        out.println("  风险    : " + flat(summary.risksInOrder()));
        out.println("  来源    : " + flat(summary.sourcesInOrder()));
        out.println("  主体    : " + flat(summary.principalsByCount()));

        out.println("  工具    :");
        if (summary.tools().isEmpty()) {
            out.println("    （没有工具调用）");
        }
        for (Map.Entry<String, AuditSummary.ToolCounts> entry : summary.toolsByCalls()) {
            AuditSummary.ToolCounts counts = entry.getValue();
            out.printf("    %-26s 调用 %-5d 成功 %-5d 失败 %-5d 未执行 %-5d 超时 %-5d%n",
                    entry.getKey(), counts.calls(), counts.succeeded(), counts.failed(),
                    counts.notExecuted(), counts.timedOut());
        }

        printReasons(out, "执行失败原因", summary.failureReasonsByCount(),
                summary.failureReasons().size(), top);
        printReasons(out, "未执行拒绝原因", summary.denyReasonsByCount(),
                summary.denyReasons().size(), top);

        out.println("  流量    : 参数 " + humanBytes(summary.totalArgumentBytes())
                + " / 结果 " + humanBytes(summary.totalResultBytes())
                + " / 执行 " + humanDuration(summary.totalDurationMillis())
                + "（单次最长 " + humanDuration(summary.maxDurationMillis()) + "）");
        out.println("  判读    : ALLOW 才算执行；ASK/DENY 的 succeeded=false 不是执行失败；"
                + "TIMEOUT 是结果未知（可能已生效），不能读成“已拦住”；"
                + "「签发-使用」差值 = 审批签发后未消费。");
    }

    private static void printReasons(PrintStream out, String label,
                                     List<Map.Entry<String, Long>> ranked, int kinds, int top) {
        out.println("  " + label + " TOP " + top + "（共 " + kinds + " 类，不含 ASK 的固定提示语）：");
        if (ranked.isEmpty()) {
            out.println("    （无）");
            return;
        }
        for (Map.Entry<String, Long> entry : ranked.stream().limit(top).toList()) {
            out.println("    " + entry.getValue() + "  " + entry.getKey());
        }
    }

    private static String window(AuditSummary summary) {
        if (summary.totalEvents() == 0L || summary.firstTimestampMillis() <= 0L) {
            return "（无事件，或事件缺少时间戳）";
        }
        String first = TS.format(Instant.ofEpochMilli(summary.firstTimestampMillis()));
        String last = TS.format(Instant.ofEpochMilli(summary.lastTimestampMillis()));
        long spanMinutes = Math.max(0L, (summary.lastTimestampMillis() - summary.firstTimestampMillis()) / 60_000L);
        return first + " → " + last + "（跨度 " + humanDuration(spanMinutes * 60_000L) + "）";
    }

    private static String approvalGapNote(AuditSummary summary) {
        long unused = summary.approvalRequested() - summary.approvalUsed();
        if (unused > 0L) {
            return "（" + unused + " 个审批签发后未消费）";
        }
        if (unused < 0L) {
            return "（使用数 > 签发数：审计文件可能是多次运行拼接，需核查边界）";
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
        out.println("审计汇总 CLI（离线只读）");
        out.println();
        out.println("用法： audit-summary --file <audit.jsonl> [--json] [--top N]");
        out.println();
        out.println("  --file <path>  JSONL 审计文件（服务端 -Dpw.mcp.governance.auditFile 写出的文件）");
        out.println("  --json        输出机器可读 JSON（比文本更稳定，供 CI / 报表消费）");
        out.println("  --top <N>     失败/拒绝原因保留条数，默认 " + DEFAULT_TOP + "，上限 " + MAX_TOP);
        out.println("  --help        显示本帮助");
        out.println();
        out.println("退出码： 0 成功 / 1 用法错误 / 2 输入不可读 / 3 报告已生成但含畸形行或链失败");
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
                    throw new IllegalArgumentException("无法识别的参数：" + arg + "（选项须以 -- 开头）");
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
                        throw new IllegalArgumentException("空选项名：" + arg);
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
                    file = Path.of(requireValue(key, value, "审计 JSONL 文件路径"));
                    break;
                case "json":
                    json = boolValue(key, value);
                    break;
                case "top":
                    top = topValue(requireValue(key, value, "失败原因保留条数"));
                    break;
                default:
                    throw new IllegalArgumentException("未知选项：--" + key);
            }
        }

        private static String requireValue(String key, String value, String description) {
            if (value == null || value.isBlank() || "true".equals(value)) {
                throw new IllegalArgumentException("--" + key + " 缺少取值：" + description);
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
                    throw new IllegalArgumentException("--" + key + " 需要布尔值（true/false），实际：" + value);
            }
        }

        private static int topValue(String raw) {
            int parsed;
            try {
                parsed = Integer.parseInt(raw);
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("--top 需要整数，实际：" + raw);
            }
            if (parsed < 1 || parsed > MAX_TOP) {
                throw new IllegalArgumentException("--top 取值范围 1–" + MAX_TOP + "，实际：" + parsed);
            }
            return parsed;
        }
    }
}
