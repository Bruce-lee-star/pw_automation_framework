package com.hsbc.cmb.hk.dbb.automation.framework.agent.channel;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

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
 * <p><b>frame 归属</b>：WebMCP 按 frame 注册，工具名只在该 frame 内唯一。因此每个工具都带
 * {@link #frame()}（{@value #MAIN_FRAME} 或 {@code frame-N}）与 {@link #frameUrl()}：
 * 跨 frame 的同名工具必须能被区分，调用时也要点名 frame，不能靠"猜一个能用的"。</p>
 *
 * @param name                工具名（frame 内唯一，按原样保留以匹配调用身份）；空白名或超长名不是合法工具，构造即拒绝
 * @param description         工具描述（可为空串）
 * @param inputSchemaJson     输入 schema 的 JSON 文本；页面未提供时为空串
 * @param inputSchemaTruncated schema 是否因超限被截断
 * @param hints               页面自述提示；{@code null} 归一为"全部未知"
 * @param frame               所属 frame 引用：{@value #MAIN_FRAME} 或实现层生成的 {@code frame-N}
 * @param frameUrl            frame 的 URL（仅作上下文展示，已截断）；主 frame 通常为页面 URL
 * @param frameUrlDigest      未截断 frame URL 的 SHA-256，供治理身份绑定；展示截断不得混淆实现身份
 * @param frameIdentity       frame 实例的稳定标识（实现层按 frame 对象派生）；同 URL 不同 frame 实例
 *                            借此区分，空白表示调用方未提供（兼容旧名单条目）
 */
public record WebMcpTool(String name, String description, String inputSchemaJson,
                         boolean inputSchemaTruncated, WebMcpToolHints hints,
                         String frame, String frameUrl, String frameUrlDigest,
                         String frameIdentity) {

    /** 主 frame 的固定引用（唯一稳定、无需解析的 frame 标识）。 */
    public static final String MAIN_FRAME = "main";

    /** 兼容旧调用：URL 摘要由原始 URL 计算，调用方无需传。 */
    public WebMcpTool(String name, String description, String inputSchemaJson,
                      boolean inputSchemaTruncated, WebMcpToolHints hints,
                      String frame, String frameUrl) {
        this(name, description, inputSchemaJson, inputSchemaTruncated, hints, frame, frameUrl, "", "");
    }

    /** 兼容带 URL 摘要但无 frame 实例标识的调用。 */
    public WebMcpTool(String name, String description, String inputSchemaJson,
                      boolean inputSchemaTruncated, WebMcpToolHints hints,
                      String frame, String frameUrl, String frameUrlDigest) {
        this(name, description, inputSchemaJson, inputSchemaTruncated, hints, frame, frameUrl,
                frameUrlDigest, "");
    }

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
        frame = frame == null || frame.isBlank() ? MAIN_FRAME : frame.trim();
        String rawUrl = frameUrl == null ? "" : frameUrl.trim();
        String expectedDigest = sha256Hex(rawUrl);
        if (frameUrlDigest == null || frameUrlDigest.isBlank()) {
            frameUrlDigest = expectedDigest;
        } else if (!expectedDigest.equals(frameUrlDigest.trim())) {
            throw new IllegalArgumentException("frameUrlDigest does not match frameUrl");
        }
        frameUrl = WebMcpLimits.truncate(rawUrl, WebMcpLimits.MAX_FRAME_URL_CHARS);
        frameIdentity = frameIdentity == null ? "" : frameIdentity.trim();
    }

    private static String sha256Hex(String value) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required by the WebMCP boundary", e);
        }
    }

    /** 便捷工厂（主 frame）：按边界自动计算 schema 截断标记。 */
    public static WebMcpTool of(String name, String description, String inputSchemaJson,
                                WebMcpToolHints hints) {
        return new WebMcpTool(name, description, inputSchemaJson, false, hints, MAIN_FRAME, "");
    }

    /** 便捷工厂（指定 frame 与 frame URL）。 */
    public static WebMcpTool of(String name, String description, String inputSchemaJson,
                                WebMcpToolHints hints, String frame, String frameUrl) {
        return new WebMcpTool(name, description, inputSchemaJson, false, hints, frame, frameUrl);
    }

    /** 便捷工厂（指定 frame、frame URL 与 frame 实例标识）。 */
    public static WebMcpTool of(String name, String description, String inputSchemaJson,
                                WebMcpToolHints hints, String frame, String frameUrl,
                                String frameIdentity) {
        return new WebMcpTool(name, description, inputSchemaJson, false, hints,
                frame, frameUrl, "", frameIdentity);
    }

    /** 是否主 frame 的工具。 */
    public boolean mainFrame() {
        return MAIN_FRAME.equals(frame);
    }

    /** 页面是否自述为只读工具；{@code null} = 未声明（不得当作 true）。 */
    public Boolean pageReadOnlyHint() {
        return hints == null ? null : hints.readOnly();
    }

    /** 调用身份：{@code frame + 名称}（跨 frame 同名工具靠它区分）。 */
    public String callKey() {
        return callKey(frame, name);
    }

    /** 调用身份的规范构造，供"最近一次列举"白名单比对。 */
    public static String callKey(String frame, String name) {
        String ref = frame == null || frame.isBlank() ? MAIN_FRAME : frame.trim();
        return ref + '\u0000' + (name == null ? "" : name);
    }
}
