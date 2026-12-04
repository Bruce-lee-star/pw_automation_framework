package com.hsbc.cmb.hk.dbb.automation.framework.web.agent;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.WebMcpCallResult;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.WebMcpLimits;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.WebMcpListing;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.WebMcpTool;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.WebMcpToolHints;
import com.microsoft.playwright.options.WebMCPTool;
import com.microsoft.playwright.options.WebMCPToolAnnotations;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Playwright WebMCP 类型 → pw-core 有界契约的映射。
 *
 * <p>映射只做三件事：丢弃无名工具、按边界截断元数据、把任意页面返回值归一为有界文本。
 * 页面自述内容一律不可信，本类不做任何"信任升级"（例如不把 {@code readOnly} 当作放行依据）。</p>
 */
final class WebMcpMapper {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private WebMcpMapper() {
    }

    /** Playwright 工具列表 → 有界不可变列表（超限标记 truncated，不静默丢弃）。 */
    static WebMcpListing toListing(List<WebMCPTool> raw) {
        if (raw == null || raw.isEmpty()) {
            return WebMcpListing.of(List.of(), false);
        }
        List<WebMcpTool> tools = new ArrayList<>();
        boolean truncated = false;
        for (WebMCPTool tool : raw) {
            if (tool == null || tool.name == null || tool.name.isBlank()) {
                continue;
            }
            if (tool.name.length() > WebMcpLimits.MAX_NAME_CHARS) {
                // 名称是调用身份，截断会得到"列得出、调不到"的假名字：整体不展示并标记 truncated
                truncated = true;
                continue;
            }
            if (tools.size() >= WebMcpLimits.MAX_TOOLS) {
                truncated = true;
                break;
            }
            tools.add(WebMcpTool.of(tool.name, tool.description, schemaText(tool.inputSchema),
                    hintsOf(tool.annotations)));
        }
        return WebMcpListing.of(tools, truncated);
    }

    /**
     * 页面返回值 → 有界结果。
     *
     * <p>页面工具的正常返回形如 {@code {content:[...], isError?:false}}；带 {@code isError:true}
     * 的返回按失败透传（内容保持原样，便于模型读取页面给出的诊断）。</p>
     */
    static WebMcpCallResult toCallResult(Object raw) {
        if (raw == null) {
            return WebMcpCallResult.ok("null");
        }
        if (raw instanceof String text) {
            return WebMcpCallResult.ok(text);
        }
        boolean pageError = raw instanceof Map<?, ?> map && Boolean.TRUE.equals(map.get("isError"));
        String text;
        try {
            text = MAPPER.writeValueAsString(raw);
        } catch (JsonProcessingException | RuntimeException e) {
            // 页面返回了不可序列化的对象图：退化为 toString，仍然有界且不静默
            text = String.valueOf(raw);
        }
        return pageError ? WebMcpCallResult.failed(text) : WebMcpCallResult.ok(text);
    }

    /** 异常 → 单行有界原因（Playwright 报错常是多行堆栈）。 */
    static String describe(Throwable e) {
        String message = e == null ? "" : e.getMessage();
        String firstLine = message == null || message.isBlank()
                ? "" : message.trim().lines().findFirst().orElse("");
        String text = (e == null ? "error" : e.getClass().getSimpleName())
                + (firstLine.isEmpty() ? "" : ": " + firstLine);
        return WebMcpLimits.truncate(text, WebMcpLimits.MAX_REASON_CHARS);
    }

    private static String schemaText(Object schema) {
        if (schema == null) {
            return "";
        }
        if (schema instanceof String text) {
            return text;
        }
        try {
            return MAPPER.writeValueAsString(schema);
        } catch (JsonProcessingException | RuntimeException e) {
            return String.valueOf(schema);
        }
    }

    private static WebMcpToolHints hintsOf(WebMCPToolAnnotations annotations) {
        if (annotations == null) {
            return WebMcpToolHints.unknown();
        }
        return new WebMcpToolHints(
                annotations.readOnly, annotations.untrustedContent, annotations.consequential);
    }
}
