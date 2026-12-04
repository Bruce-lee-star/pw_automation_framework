package com.hsbc.cmb.hk.dbb.automation.framework.agent.channel;

/**
 * 页面通过 WebMCP 注册的单个工具（页面自述，<b>不可信</b>）。
 *
 * <p>只承载有界元数据：名称/描述/schema 文本都在构造期截断，截断事实由
 * {@link #inputSchemaTruncated()} 显式带出。schema 刻意保持<b>字符串</b>——不解析页面提供的
 * JSON，避免把不可信结构带进解析器，也避免深层嵌套的解析放大。</p>
 *
 * <p>这类工具<b>不会</b>进入 MCP 的 {@code tools/list}：它们只能经固定工具
 * {@code list_webmcp_tools} / {@code call_webmcp_tool} 访问，并被治理边界统一约束。</p>
 *
 * @param name                工具名（页面内唯一，按原样保留以匹配调用身份）；空白名或超长名不是合法工具，构造即拒绝
 * @param description         工具描述（可为空串）
 * @param inputSchemaJson     输入 schema 的 JSON 文本；页面未提供时为空串
 * @param inputSchemaTruncated schema 是否因超限被截断
 * @param hints               页面自述提示；{@code null} 归一为"全部未知"
 */
public record WebMcpTool(String name, String description, String inputSchemaJson,
                         boolean inputSchemaTruncated, WebMcpToolHints hints) {

    public WebMcpTool {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("webmcp tool name is required");
        }
        if (name.length() > WebMcpLimits.MAX_NAME_CHARS) {
            // 名称是调用身份：宁可拒绝，也不截断成"列得出、调不到"的假名字
            throw new IllegalArgumentException(
                    "webmcp tool name exceeds " + WebMcpLimits.MAX_NAME_CHARS + " characters");
        }
        description = WebMcpLimits.truncate(
                description == null ? "" : description.trim(), WebMcpLimits.MAX_DESCRIPTION_CHARS);
        String schema = inputSchemaJson == null ? "" : inputSchemaJson.trim();
        boolean schemaCut = schema.length() > WebMcpLimits.MAX_SCHEMA_CHARS;
        inputSchemaJson = WebMcpLimits.truncate(schema, WebMcpLimits.MAX_SCHEMA_CHARS);
        inputSchemaTruncated = inputSchemaTruncated || schemaCut;
        hints = hints == null ? WebMcpToolHints.unknown() : hints;
    }

    /** 便捷工厂：按边界自动计算 schema 截断标记。 */
    public static WebMcpTool of(String name, String description, String inputSchemaJson,
                                WebMcpToolHints hints) {
        return new WebMcpTool(name, description, inputSchemaJson, false, hints);
    }

    /** 页面是否自述为只读工具；{@code null} = 未声明（不得当作 true）。 */
    public Boolean pageReadOnlyHint() {
        return hints == null ? null : hints.readOnly();
    }
}
