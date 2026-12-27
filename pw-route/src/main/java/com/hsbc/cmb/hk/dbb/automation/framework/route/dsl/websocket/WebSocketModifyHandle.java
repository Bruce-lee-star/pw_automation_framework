package com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * WebSocket MODIFY 逻辑句柄。
 *
 * <p>在真实连接上按方向执行首条命中规则：替换文本/二进制、丢弃、透传；未命中或动作失败时 fail-open
 * 透传原帧。{@link #close()} 只做逻辑注销：不关闭连接、不 unroute；注销后帧恢复原样透传。</p>
 */
public final class WebSocketModifyHandle extends AbstractWebSocketPassThroughHandle {

    private final WebSocketModifyDsl.Config config;
    private final AtomicInteger modifiedCount = new AtomicInteger(0);
    private final AtomicInteger droppedCount = new AtomicInteger(0);

    WebSocketModifyHandle(Object context, WebSocketModifyDsl.Config config,
                          WebSocketEvidenceRegistry evidence, Object glob) {
        super(context,
                new WebSocketPassThroughOptions(config.captureEvidence(), config.connectPolicy()),
                evidence, glob);
        this.config = Objects.requireNonNull(config, "config");
    }

    /** 已实际改写的帧数（替换动作命中次数；不含透传/丢弃）。 */
    public int modifiedCount() {
        return modifiedCount.get();
    }

    /** 已丢弃的帧数。 */
    public int droppedCount() {
        return droppedCount.get();
    }

    /** 当前配置的规则总数（双向合计）。 */
    public int ruleCount() {
        return config.pageRules().size() + config.serverRules().size();
    }

    @Override
    protected WebSocketFrameDecision decideFrame(WebSocketFrameView frame, WebSocketDirection direction) {
        List<WebSocketModifyRule> rules = direction == WebSocketDirection.PAGE_TO_SERVER
                ? config.pageRules() : config.serverRules();
        for (WebSocketModifyRule rule : rules) {
            if (!rule.matcher().test(frame)) {
                continue;
            }
            WebSocketFrameDecision decision = rule.action().apply(frame);
            if (decision == null) {
                return WebSocketFrameDecision.FORWARD;
            }
            if (decision.kind() == WebSocketFrameDecision.Kind.REPLACE) {
                modifiedCount.incrementAndGet();
            } else if (decision.kind() == WebSocketFrameDecision.Kind.DROP) {
                droppedCount.incrementAndGet();
            }
            return decision;
        }
        return WebSocketFrameDecision.FORWARD;
    }

    @Override
    protected void onLogicalClose() {
        WebSocketModifyHandleRegistry.remove(context, this);
    }
}