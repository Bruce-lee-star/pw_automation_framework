package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution;

import java.util.regex.Pattern;

/** MCP Server 版本：同时作为目录名与配置字段，必须是安全的单段路径。 */
public final class McpVersion {

    private static final Pattern VERSION = Pattern.compile(
            "[0-9]+\\.[0-9]+\\.[0-9]+(?:[-+][0-9A-Za-z][0-9A-Za-z.-]*)?");

    private McpVersion() {
    }

    /** 校验并返回 trim 后的版本；非法版本一律拒绝，避免目录穿越。 */
    public static String validate(String raw) {
        String version = raw == null ? "" : raw.trim();
        if (!VERSION.matcher(version).matches()) {
            throw McpDistributionException.usage("version must be x.y.z (optional -/+ qualifier), got: "
                    + (version.isEmpty() ? "<empty>" : version));
        }
        return version;
    }
}
