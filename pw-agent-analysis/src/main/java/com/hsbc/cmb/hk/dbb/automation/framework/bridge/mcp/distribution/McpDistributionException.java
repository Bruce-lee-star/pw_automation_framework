package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution;

/** 分发领域的失败，带可用于退出码映射的分类。 */
public final class McpDistributionException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final McpFailure failure;

    public McpDistributionException(McpFailure failure, String message) {
        super(message);
        this.failure = failure;
    }

    public McpDistributionException(McpFailure failure, String message, Throwable cause) {
        super(message, cause);
        this.failure = failure;
    }

    /** 失败分类。 */
    public McpFailure failure() {
        return failure;
    }

    /** 参数或配置错误。 */
    public static McpDistributionException usage(String message) {
        return new McpDistributionException(McpFailure.USAGE, message);
    }

    /** 输入/产物错误。 */
    public static McpDistributionException input(String message) {
        return new McpDistributionException(McpFailure.INPUT, message);
    }

    /** 冲突，需要 --force。 */
    public static McpDistributionException conflict(String message) {
        return new McpDistributionException(McpFailure.CONFLICT, message);
    }

    /** 本机环境不就绪。 */
    public static McpDistributionException environment(String message) {
        return new McpDistributionException(McpFailure.ENVIRONMENT, message);
    }

    /** 其它执行失败。 */
    public static McpDistributionException failed(String message, Throwable cause) {
        return new McpDistributionException(McpFailure.FAILED, message, cause);
    }
}
