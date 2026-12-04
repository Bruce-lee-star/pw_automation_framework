package com.hsbc.cmb.hk.dbb.automation.framework.agent.channel;

/**
 * 页面对 WebMCP 工具的自述提示（{@code annotations}）。
 *
 * <p><b>不可信</b>：三项都来自页面脚本，只用于向模型展示与人工判断，
 * 绝不参与治理决策（治理只认工具名、风险目录与服务端策略）。
 * {@code null} 表示页面未声明，调用方必须保留"未知"而不是当作 {@code false}。</p>
 */
public record WebMcpToolHints(Boolean readOnly, Boolean untrustedContent, Boolean consequential) {

    private static final WebMcpToolHints UNKNOWN = new WebMcpToolHints(null, null, null);

    /** 页面未提供任何提示。 */
    public static WebMcpToolHints unknown() {
        return UNKNOWN;
    }

    /** 是否三项都未声明。 */
    public boolean isEmpty() {
        return readOnly == null && untrustedContent == null && consequential == null;
    }
}
