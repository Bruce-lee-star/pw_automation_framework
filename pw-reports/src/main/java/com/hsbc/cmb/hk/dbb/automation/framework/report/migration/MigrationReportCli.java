package com.hsbc.cmb.hk.dbb.automation.framework.report.migration;

import com.hsbc.cmb.hk.dbb.automation.framework.common.config.MigrationConfig;

import java.io.IOException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 迁移比对离线入口（{@code main}）。
 *
 * <pre>
 * java ... MigrationReportCli --baseline &lt;dir&gt; --candidate &lt;dir&gt; --out &lt;dir&gt;
 *                              [--mode COMPARE|ENFORCE]
 * </pre>
 *
 * <p>纯离线、可直接 {@code exec:java} 调用，不经过 MCP。退出码矩阵见设计文档 §11.2：
 * {@code COMPARE} 一律 0；{@code ENFORCE} 对 {@code FAIL} 与 {@code INCONCLUSIVE} 非零退出
 * （后者是"禁止假绿"的硬要求——同 Host、证据不完整、正文超限都不许放行）。</p>
 */
public final class MigrationReportCli {

    /** ENFORCE 模式下存在 ERROR 或不可比时的退出码。 */
    public static final int EXIT_GATE_FAILED = 2;

    /** 参数错误。 */
    public static final int EXIT_USAGE = 3;

    private MigrationReportCli() {
    }

    public static void main(String[] args) {
        int code;
        try {
            code = run(args);
        } catch (IOException ex) {
            System.err.println("[migration] compare failed: " + ex);
            code = EXIT_GATE_FAILED;
        }
        System.exit(code);
    }

    /**
     * 执行一次比对并返回退出码（不调用 {@code System.exit}，便于单测直接断言）。
     *
     * @param args 命令行参数
     */
    public static int run(String[] args) throws IOException {
        Map<String, String> options = parse(args);
        String baseline = options.get("baseline");
        String candidate = options.get("candidate");
        String out = options.get("out");
        if (baseline == null || candidate == null || out == null) {
            System.err.println("usage: --baseline <dir> --candidate <dir> --out <dir> [--mode COMPARE|ENFORCE]");
            return EXIT_USAGE;
        }
        String mode = options.get("mode");
        if (mode != null) {
            System.setProperty("api.migration.mode", mode);
        }

        MigrationComparator.Result result = new MigrationComparator()
                .compare(Path.of(baseline), Path.of(candidate), Path.of(out));
        String verdict = result.report().path("summary").path("verdict").asText("INCONCLUSIVE");
        System.out.println("[migration] verdict=" + verdict
                + " apis=" + result.report().path("summary").path("totalApis").asText("0")
                + " json=" + result.jsonPath()
                + " html=" + result.htmlPath());

        if (MigrationConfig.mode() != MigrationConfig.Mode.ENFORCE) {
            return 0;
        }
        return switch (result.verdict()) {
            case EQUAL, PASS_WITH_WARN -> 0;
            case FAIL, INCONCLUSIVE -> EXIT_GATE_FAILED;
        };
    }

    private static Map<String, String> parse(String[] args) {
        Map<String, String> options = new LinkedHashMap<>();
        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            if (!arg.startsWith("--")) {
                continue;
            }
            String name = arg.substring(2);
            int eq = name.indexOf('=');
            if (eq > 0) {
                options.put(name.substring(0, eq), name.substring(eq + 1));
                continue;
            }
            if (i + 1 < args.length && !args[i + 1].startsWith("--")) {
                options.put(name, args[++i]);
            } else {
                options.put(name, "");
            }
        }
        return options;
    }
}