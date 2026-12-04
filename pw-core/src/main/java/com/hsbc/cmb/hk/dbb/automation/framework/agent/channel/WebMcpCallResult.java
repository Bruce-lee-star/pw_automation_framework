package com.hsbc.cmb.hk.dbb.automation.framework.agent.channel;

/**
 * 一次 WebMCP 工具调用的结果（页面返回值已归一为有界文本）。
 *
 * <p>两类失败必须能区分，但都表现为 {@code isError=true}，绝不静默成功：</p>
 * <ul>
 *   <li>页面工具自己返回 {@code {isError: true}}（业务失败）；</li>
 *   <li>通道调用失败（工具未注册、页面脚本抛错、超时）——由实现层归一为同一形状。</li>
 * </ul>
 *
 * @param isError   是否失败
 * @param text      结果文本（JSON 或纯文本，已按 {@link WebMcpLimits#MAX_RESULT_CHARS} 截断）
 * @param truncated 结果是否被截断
 */
public record WebMcpCallResult(boolean isError, String text, boolean truncated) {

    public WebMcpCallResult {
        String raw = text == null ? "" : text;
        boolean cut = raw.length() > WebMcpLimits.MAX_RESULT_CHARS;
        text = WebMcpLimits.truncate(raw, WebMcpLimits.MAX_RESULT_CHARS);
        truncated = truncated || cut;
    }

    /** 成功结果。 */
    public static WebMcpCallResult ok(String text) {
        return new WebMcpCallResult(false, text, false);
    }

    /** 失败结果（页面返回的 {@code isError} 或通道侧异常，统一形状）。 */
    public static WebMcpCallResult failed(String text) {
        return new WebMcpCallResult(true, text, false);
    }
}
