package com.hsbc.cmb.hk.dbb.automation.framework.cli.mcp;

import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpDistributionException;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpDistributionPaths;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpInstallReceipt;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpLocalState;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpProjectConfig;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpProjectHome;
import com.hsbc.cmb.hk.dbb.automation.framework.cli.PwCli;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;

/** {@code pw mcp use}：切换本地当前版本并可同步业务仓版本锁定。 */
public final class McpUseOperation {



    private McpUseOperation() {
    }

    /** 切换版本。 */
    public static int use(McpRequest request, PrintStream out) throws IOException {
        if (request.version() == null || request.version().isBlank()) {
            throw McpDistributionException.usage("use requires <version>");
        }
        McpDistributionPaths paths = McpDistributionPaths.defaultPaths();
        McpLocalState.use(paths, request.version());
        McpInstallReceipt receipt = McpInstallReceipt.read(paths.receiptFile(request.version()));

        if (!request.localOnly()) {
            Path configPath = McpProjectHome.configFile(request.repoRoot());
            McpProjectConfig config = Files.isRegularFile(configPath)
                    ? McpProjectConfig.parse(configPath)
                    : McpProjectConfig.template(request.version(), receipt.archiveSha256());
            config.withVersion(request.version(), receipt.archiveSha256()).write(configPath);
            out.println("Repo version locked: " + configPath);
        }
        out.println("Current MCP server version: " + request.version());
        out.println("current=" + paths.currentVersionFile());
        return PwCli.EXIT_OK;
    }
}
