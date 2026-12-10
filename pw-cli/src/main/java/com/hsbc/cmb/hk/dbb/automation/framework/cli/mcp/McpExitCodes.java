package com.hsbc.cmb.hk.dbb.automation.framework.cli.mcp;

import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpDistributionException;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpFailure;
import com.hsbc.cmb.hk.dbb.automation.framework.cli.PwCli;

/** 把分发领域失败分类映射为 {@link PwCli} 的统一退出码。 */
public final class McpExitCodes {

    private McpExitCodes() {
    }

    /** 失败分类到退出码。 */
    public static int of(McpFailure failure) {
        return switch (failure) {
            case USAGE -> PwCli.EXIT_USAGE;
            case INPUT, CONFLICT -> PwCli.EXIT_INPUT;
            case FAILED -> PwCli.EXIT_FAILED;
            case ENVIRONMENT -> PwCli.EXIT_ENVIRONMENT;
        };
    }

    /** 异常到退出码。 */
    public static int of(McpDistributionException exception) {
        return of(exception.failure());
    }
}
