package com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * WebSocket DELAY 逻辑句柄。
 *
 * <p>首条命中的方向规则生效：延迟指定毫秒后转发到对端；未命中或 {@code delayMs=0} 立即透传。
 * 队列超限时 fail-open 立即透传并记录失败。逻辑关闭会取消全部待发送帧并关闭调度器，之后帧立即透传。</p>
 */
public final class WebSocketDelayHandle extends AbstractWebSocketPassThroughHandle {

    private final WebSocketDelayDsl.Config config;
    private final AtomicInteger delayedCount = new AtomicInteger(0);

    WebSocketDelayHandle(Object context, WebSocketDelayDsl.Config config,
                         WebSocketEvidenceRegistry evidence, Object glob) {
        super(context,
                new WebSocketPassThroughOptions(config.captureEvidence(), config.connectPolicy(),
                        config.maxPendingFrames()),
                evidence, glob);
        this.config = Objects.requireNonNull(config, "config");
    }

    /** 命中延迟规则并进入延迟调度的帧数（含队列溢出后即时透传的帧）。 */
    public int delayedCount() {
        return delayedCount.get();
    }

    /** 当前配置的规则总数（双向合计）。 */
    public int ruleCount() {
        return config.pageRules().size() + config.serverRules().size();
    }

    @Override
    protected WebSocketFrameDecision decideFrame(WebSocketFrameView frame, WebSocketDirection direction) {
        List<WebSocketDelayRule> rules = direction == WebSocketDirection.PAGE_TO_SERVER
                ? config.pageRules() : config.serverRules();
        for (WebSocketDelayRule rule : rules) {
            if (!rule.matcher().test(frame)) {
                continue;
            }
            if (rule.delayMs() <= 0L) {
                return WebSocketFrameDecision.FORWARD;
            }
            delayedCount.incrementAndGet();
            return delay(rule.delayMs(), frame);
        }
        return WebSocketFrameDecision.FORWARD;
    }

    @Override
    protected void onLogicalClose() {
        WebSocketDelayHandleRegistry.remove(context, this);
    }
}