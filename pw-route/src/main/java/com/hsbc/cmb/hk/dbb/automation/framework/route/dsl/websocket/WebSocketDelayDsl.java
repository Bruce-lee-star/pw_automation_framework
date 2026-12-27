package com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Predicate;

/**
 * WebSocket DELAY 规则构建器。
 *
 * <p>DELAY 在真实连接上按方向延迟转发匹配帧；未命中规则原样透传。延迟任务由句柄级单线程调度器承载，
 * 同一连接内按到期时间顺序发送；逻辑关闭或连接关闭会取消待发送帧，队列超限 fail-open 立即透传。</p>
 *
 * <pre>{@code
 * WebSocketDelayHandle handle = WebSocketRouteDsl.on(context)
 *         .delay("wss://testbed/ws/**")
 *         .pageToServer()
 *             .whenTextContains("slow")
 *             .delayMs(500)
 *         .serverToPage()
 *             .whenAny()
 *             .delayMs(100)
 *         .maxPendingFrames(64)
 *         .register();
 * }</pre>
 */
public final class WebSocketDelayDsl {

    private final WebSocketRouteDsl owner;
    private final Object glob;
    private final List<WebSocketDelayRule> pageRules = new ArrayList<>();
    private final List<WebSocketDelayRule> serverRules = new ArrayList<>();
    private boolean captureEvidence = true;
    private Predicate<String> connectPolicy = url -> true;
    private int maxPendingFrames = 256;

    WebSocketDelayDsl(WebSocketRouteDsl owner, Object glob) {
        this.owner = Objects.requireNonNull(owner, "owner");
        this.glob = Objects.requireNonNull(glob, "glob");
    }

    /** 配置页面 → 服务端方向的延迟规则。 */
    public WebSocketDelayRuleDsl pageToServer() {
        return new WebSocketDelayRuleDsl(this, true);
    }

    /** 配置服务端 → 页面方向的延迟规则。 */
    public WebSocketDelayRuleDsl serverToPage() {
        return new WebSocketDelayRuleDsl(this, false);
    }

    /** 延迟队列上限（默认 256）；超过后本帧 fail-open 立即透传并记失败。 */
    public WebSocketDelayDsl maxPendingFrames(int maxPendingFrames) {
        if (maxPendingFrames < 1) {
            throw new IllegalArgumentException("maxPendingFrames must be >= 1, got: " + maxPendingFrames);
        }
        this.maxPendingFrames = maxPendingFrames;
        return this;
    }

    /** 是否记录 WebSocket 证据（默认 true；记录原始入站帧）。 */
    public WebSocketDelayDsl captureEvidence(boolean captureEvidence) {
        this.captureEvidence = captureEvidence;
        return this;
    }

    /** 连接真实服务端前的目标 URL 策略（默认放行）。 */
    public WebSocketDelayDsl connectPolicy(Predicate<String> connectPolicy) {
        this.connectPolicy = Objects.requireNonNull(connectPolicy, "connectPolicy");
        return this;
    }

    /** 注册 DELAY 规则并返回逻辑句柄。 */
    public WebSocketDelayHandle register() {
        if (pageRules.isEmpty() && serverRules.isEmpty()) {
            throw new IllegalStateException("WebSocket DELAY requires at least one rule");
        }
        Config config = new Config(List.copyOf(pageRules), List.copyOf(serverRules),
                captureEvidence, connectPolicy, maxPendingFrames);
        return owner.registerDelay(glob, config);
    }

    /** 内部规则追加入口。 */
    void addRule(boolean pageToServer, WebSocketDelayRule rule) {
        (pageToServer ? pageRules : serverRules).add(Objects.requireNonNull(rule, "rule"));
    }

    /** 不可变配置快照（package-private，由 handle 消费）。 */
    record Config(List<WebSocketDelayRule> pageRules,
                  List<WebSocketDelayRule> serverRules,
                  boolean captureEvidence,
                  Predicate<String> connectPolicy,
                  int maxPendingFrames) {
    }
}