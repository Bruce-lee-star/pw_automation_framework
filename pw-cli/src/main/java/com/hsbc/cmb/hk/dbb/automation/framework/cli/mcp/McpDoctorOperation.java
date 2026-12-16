package com.hsbc.cmb.hk.dbb.automation.framework.cli.mcp;

import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpDoctor;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpProjectHome;
import com.hsbc.cmb.hk.dbb.automation.framework.cli.PwCli;

import java.io.PrintStream;
import java.nio.file.Path;

/** {@code pw mcp doctor}：诊断结果走 stderr，stdout 只留一行摘要。 */
public final class McpDoctorOperation {

    private McpDoctorOperation() {
    }

    /** 执行诊断。 */
    public static int doctor(McpRequest request, PrintStream out, PrintStream err) {
        Path configPath = request.config() == null
                ? McpProjectHome.configFile(request.repoRoot())
                : request.config();
        McpDoctor.Report report = McpDoctor.check(request.repoRoot(), configPath,
                request.timeoutMs(), request.timeoutSource());
        report.print(err);
        long errors = report.checks().stream()
                .filter(check -> check.level() == McpDoctor.Level.ERROR).count();
        long warnings = report.checks().stream()
                .filter(check -> check.level() == McpDoctor.Level.WARN).count();
        out.println("mcp doctor: errors=" + errors + ", warnings=" + warnings);
        return errors == 0 ? PwCli.EXIT_OK : PwCli.EXIT_ENVIRONMENT;
    }
}
