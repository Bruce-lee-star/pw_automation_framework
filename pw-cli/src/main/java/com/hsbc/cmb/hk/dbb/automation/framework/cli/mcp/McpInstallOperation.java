package com.hsbc.cmb.hk.dbb.automation.framework.cli.mcp;

import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpDistributionException;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpDistributionPaths;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpInstallReceipt;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpLocalState;
import com.hsbc.cmb.hk.dbb.automation.framework.cli.PwCli;

import java.io.IOException;
import java.io.PrintStream;

/** {@code pw mcp install}：只做装配与输出。 */
public final class McpInstallOperation {

    private McpInstallOperation() {
    }

    /** 安装版本化分发包。 */
    public static int install(McpRequest request, PrintStream out) throws IOException {
        if (request.version() == null || request.version().isBlank()) {
            throw McpDistributionException.usage("install 需要 <version>");
        }
        if (request.from() == null) {
            throw McpDistributionException.usage("install 需要 --from <zip>");
        }
        if (request.expectedSha256() == null || request.expectedSha256().isBlank()) {
            throw McpDistributionException.usage("install 需要 --expected-sha256 <sha>；禁止从待安装 zip 自算校验值");
        }
        McpDistributionPaths paths = McpDistributionPaths.defaultPaths();
        McpInstallReceipt receipt = McpLocalState.install(paths, request.from(),
                request.version(), request.expectedSha256(), request.force(), request.setCurrent());
        out.println("MCP Server 已安装：" + receipt.version());
        out.println("  archive=" + receipt.archiveSha256());
        out.println("  source=" + receipt.source());
        out.println("  home=" + paths.home());
        if (!request.setCurrent()) {
            out.println("next: pw mcp use " + receipt.version());
        }
        return PwCli.EXIT_OK;
    }
}
