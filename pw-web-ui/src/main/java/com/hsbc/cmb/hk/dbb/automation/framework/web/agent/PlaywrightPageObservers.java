package com.hsbc.cmb.hk.dbb.automation.framework.web.agent;

import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.Page;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.function.Consumer;

/**
 * MCP 通道自己的页面诊断订阅策略。
 *
 * <p>这里只保留 MCP 既有证据面：console error 与 requestFailed；4xx 响应默认关闭。
 * 业务 {@code PageEventMonitor}/{@code PageInteractionMonitor} 依赖业务上下文与报告缓冲，
 * MCP 不默认复用，避免把业务监控器语义带进独立会话。</p>
 */
final class PlaywrightPageObservers {

    /** 是否采集 console / requestFailed 事件；默认开启，{@code -Dpw.mcp.diagnostics.events=false} 可整体关闭。 */
    static final String EVENT_DIAGNOSTICS_PROPERTY = "pw.mcp.diagnostics.events";
    /** 打开 4xx 响应采集的系统属性名；默认关闭。 */
    static final String RESPONSE_DIAGNOSTICS_PROPERTY = "pw.mcp.diagnostics.response";

    private final boolean eventDiagnostics;
    private final boolean responseDiagnostics;
    /** 已挂过 console 监听的页面（按对象身份判重，避免同一 popup 被反复注册）。 */
    private final Set<Page> diagnosticPages = Collections.synchronizedSet(
            Collections.newSetFromMap(new IdentityHashMap<>()));

    PlaywrightPageObservers() {
        this(eventDiagnosticsEnabled(), Boolean.getBoolean(RESPONSE_DIAGNOSTICS_PROPERTY));
    }

    PlaywrightPageObservers(boolean eventDiagnostics, boolean responseDiagnostics) {
        this.eventDiagnostics = eventDiagnostics;
        this.responseDiagnostics = responseDiagnostics;
    }

    /**
     * context 级订阅：requestFailed 与可选 4xx 响应。page 级注册会打断 window.open 的 popup 事件派发，
     * 所以失败请求必须留在 context 级。
     */
    void attachTo(BrowserContext context, Consumer<String> failedRequestSink) {
        if (responseDiagnostics) {
            context.onResponse(response -> {
                if (response.status() >= 400) {
                    failedRequestSink.accept(response.status() + " "
                            + response.request().method() + " " + response.url());
                }
            });
        }
        if (eventDiagnostics) {
            context.onRequestFailed(request -> failedRequestSink.accept(
                    request.method() + " " + request.url() + " -> " + request.failure()));
        }
    }

    /** page 级 console error 订阅；同一页面只注册一次。 */
    void attachTo(Page page, Consumer<String> consoleErrorSink) {
        if (!eventDiagnostics || !diagnosticPages.add(page)) {
            return;
        }
        page.onConsoleMessage(message -> {
            if ("error".equalsIgnoreCase(message.type())) {
                consoleErrorSink.accept(message.type() + ": " + message.text());
            }
        });
    }

    private static boolean eventDiagnosticsEnabled() {
        return !"false".equalsIgnoreCase(System.getProperty(EVENT_DIAGNOSTICS_PROPERTY, "true"));
    }
}
