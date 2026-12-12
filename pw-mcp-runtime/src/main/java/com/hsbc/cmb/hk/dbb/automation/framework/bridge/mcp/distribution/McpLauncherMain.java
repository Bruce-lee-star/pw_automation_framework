package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution;

import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.McpProtocol;

import java.io.IOException;

/** 分发包稳定入口：{@code pw-mcp serve --config .pw-mcp/config.json}。 */
public final class McpLauncherMain {

    private McpLauncherMain() {
    }

    public static void main(String[] args) {
        try {
            McpLauncher.serve(args);
        } catch (IllegalArgumentException | McpDistributionException e) {
            McpProtocol.diagError(e.getMessage());
            System.exit(exitCode(e));
        } catch (IOException e) {
            McpProtocol.diagError("startup failed: " + e.getMessage());
            System.exit(3);
        }
    }

    private static int exitCode(RuntimeException e) {
        if (e instanceof McpDistributionException distribution) {
            return switch (distribution.failure()) {
                case USAGE -> 1;
                case INPUT, CONFLICT -> 2;
                case ENVIRONMENT -> 4;
                case FAILED -> 3;
            };
        }
        return 1;
    }
}
