package com.hsbc.cmb.hk.dbb.automation.framework.cli.mcp;

import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpDistributionException;
import com.hsbc.cmb.hk.dbb.automation.framework.cli.PwCli;

import java.io.IOException;
import java.io.PrintStream;

/** 二级命令分发与异常到退出码的统一映射。 */
public final class McpOperations {

    private McpOperations() {
    }

    /** 执行请求。 */
    public static int run(McpRequest request, PrintStream out, PrintStream err) {
        try {
            return switch (request.operation()) {
                case "install" -> McpInstallOperation.install(request, out);
                case "use" -> McpUseOperation.use(request, out);
                case "init" -> McpInitOperation.init(request, out);
                case "setup" -> McpSetupOperation.setup(request, out, err);
                case "browser" -> McpBrowserOperation.enable(request, out);
                case "print" -> McpPrintOperation.print(request, out, err);
                case "doctor" -> McpDoctorOperation.doctor(request, out, err);
                default -> throw McpDistributionException.usage("unsupported mcp operation: " + request.operation());
            };
        } catch (McpDistributionException e) {
            err.println("mcp: " + e.getMessage());
            return McpExitCodes.of(e);
        } catch (IOException e) {
            err.println("mcp: I/O failed: " + e.getMessage());
            return PwCli.EXIT_INPUT;
        }
    }
}