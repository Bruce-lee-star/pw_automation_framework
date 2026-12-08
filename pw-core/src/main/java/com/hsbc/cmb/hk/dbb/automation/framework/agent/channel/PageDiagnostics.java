package com.hsbc.cmb.hk.dbb.automation.framework.agent.channel;

import java.util.List;

/**
 * 页面排障快照：一次调用同时带回 URL/标题、可视区截图与有界的 console / 网络失败摘要。
 *
 * <p>这是<b>展示层</b>诊断信息，不进 {@link Snapshot} 结构指纹，也不参与断言。所有列表都有界，
 * 超限通过 {@code truncated} 显式声明；截图默认只取可视区（{@code fullPage=false}），
 * 防止一次排障把整页长图塞进模型上下文。</p>
 *
 * @param url              当前页面 URL
 * @param title            当前页面标题
 * @param screenshotBase64 PNG 截图的 base64；没有截图能力或超限时为 {@code null}
 * @param screenshotReason 没给截图时的原因（便于模型知道是"没能力"还是"超限"）
 * @param consoleErrors    最近若干条 console error（已脱敏、已截断）
 * @param failedRequests    最近若干条失败请求 / HTTP 4xx-5xx（已脱敏、已截断）
 * @param truncated        列表或截图是否被裁剪
 */
public record PageDiagnostics(String url, String title, String screenshotBase64,
                              String screenshotReason, List<String> consoleErrors,
                              List<String> failedRequests, boolean truncated) {
    public PageDiagnostics {
        consoleErrors = consoleErrors == null ? List.of() : List.copyOf(consoleErrors);
        failedRequests = failedRequests == null ? List.of() : List.copyOf(failedRequests);
    }

    /** 通道不支持诊断时明确说明原因，不伪装成"页面一切正常"。 */
    public static PageDiagnostics unsupported(String reason) {
        return new PageDiagnostics("", "", null,
                reason == null || reason.isBlank() ? "diagnostics are not available" : reason,
                List.of(), List.of(), false);
    }
}
