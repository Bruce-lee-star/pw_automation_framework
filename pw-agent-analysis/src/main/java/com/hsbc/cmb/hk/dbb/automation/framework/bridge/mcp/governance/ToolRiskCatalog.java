package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance;

import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolRisk;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.McpToolCatalog;

/** MCP 工具风险目录：与工具白名单同源，未知工具按最高风险处理。 */
public final class ToolRiskCatalog {

    private ToolRiskCatalog() {
    }

    public static ToolRisk riskOf(String tool) {
        if (tool == null) {
            return ToolRisk.CRITICAL;
        }
        return switch (tool) {
            case McpToolCatalog.PROMPT, McpToolCatalog.ANALYZE_REQUIREMENT,
                 McpToolCatalog.PLAN_REQUIREMENT, McpToolCatalog.VERIFY_PLAN,
                 McpToolCatalog.CLOSE_PAGE -> ToolRisk.LOW;
            case McpToolCatalog.CHECK, McpToolCatalog.OPEN_PAGE, McpToolCatalog.SNAPSHOT,
                 McpToolCatalog.LOCATE_ELEMENT -> ToolRisk.MEDIUM;
            case McpToolCatalog.PERFORM_ACTION, McpToolCatalog.RUN_PLAN -> ToolRisk.HIGH;
            default -> ToolRisk.CRITICAL;
        };
    }

    public static String sourceOf(String tool) {
        return McpToolCatalog.isBrowserTool(tool) ? "browser-host" : "local-cli";
    }
}
