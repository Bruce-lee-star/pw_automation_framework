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
                 McpToolCatalog.CLOSE_PAGE, McpToolCatalog.NLS -> ToolRisk.LOW;
            //  排障快照虽然只读，但会把页面文本/截图带进模型上下文，与 snapshot 同级。
            case McpToolCatalog.CHECK, McpToolCatalog.OPEN_PAGE, McpToolCatalog.SNAPSHOT,
                 McpToolCatalog.LOCATE_ELEMENT, McpToolCatalog.PAGE_DIAGNOSTICS -> ToolRisk.MEDIUM;
            // 列举本身只读，但会把页面自述的不可信元数据带进模型上下文。
            // 与 McpToolCatalog 的 readOnlyHint 不矛盾：那个注解只说"不改环境"，这里说"输出不可信"；
            // 审批与审计一律以本分级为准，注解不能当放行凭据。
            case McpToolCatalog.LIST_WEBMCP_TOOLS -> ToolRisk.MEDIUM;
            // 页面脚本可执行任意页面侧动作，风险按浏览器写动作同等对待（默认 ASK）
            case McpToolCatalog.PERFORM_ACTION, McpToolCatalog.HANDLE_DIALOG,
                 McpToolCatalog.WAIT_FOR_DOWNLOAD,
                 McpToolCatalog.FILL_CONFIGURED_PASSWORD,
                 McpToolCatalog.RUN_PLAN,
                 McpToolCatalog.CALL_WEBMCP_TOOL -> ToolRisk.HIGH;
            case McpToolCatalog.CALL_API -> ToolRisk.HIGH;
            default -> ToolRisk.CRITICAL;
        };
    }

    /**
     * 工具来源：{@code page} = 页面通过 WebMCP 自述的能力，{@code browser-host} = 宿主提供的浏览器原语，
     * {@code local-cli} = 纯本地文本工具。审计按来源区分"谁提供的能力面"。
     */
    public static String sourceOf(String tool) {
        if (McpToolCatalog.isWebMcpTool(tool)) {
            return "page";
        }
        if (McpToolCatalog.CALL_API.equals(tool)) {
            return "business-api";
        }
        return McpToolCatalog.isBrowserTool(tool) ? "browser-host" : "local-cli";
    }
}
