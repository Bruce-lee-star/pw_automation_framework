package com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Predicate;

/**
 * WebSocket MODIFY 规则构建器。
 *
 * <p>MODIFY 在真实连接上按方向声明式改写帧：命中首条规则后执行替换/丢弃/透传，未命中则原样透传。
 * 与 MONITOR 共用同一套透传与关闭生命周期；不改写时保持透明。</p>
 *
 * <pre>{@code
 * WebSocketModifyHandle handle = WebSocketRouteDsl.on(context)
 *         .modify("wss://testbed/ws/**")
 *         .pageToServer()
 *             .whenTextContains("ping")
 *             .replaceText("pong")
 *         .serverToPage()
 *             .whenTextContains("secret")
 *             .replaceText(frame -> frame.text().replace("secret", "***"))
 *         .register();
 * }</pre>
 */
public final class WebSocketModifyDsl {

    private final WebSocketRouteDsl owner;
    private final Object glob;
    private final List<WebSocketModifyRule> pageRules = new ArrayList<>();
    private final List<WebSocketModifyRule> serverRules = new ArrayList<>();
    private boolean captureEvidence = true;
    private Predicate<String> connectPolicy = url -> true;

    WebSocketModifyDsl(WebSocketRouteDsl owner, Object glob) {
        this.owner = Objects.requireNonNull(owner, "owner");
        this.glob = Objects.requireNonNull(glob, "glob");
    }

    /** 配置页面 → 服务端方向的改写规则。 */
    public WebSocketModifyRuleDsl pageToServer() {
        return new WebSocketModifyRuleDsl(this, true);
    }

    /** 配置服务端 → 页面方向的改写规则。 */
    public WebSocketModifyRuleDsl serverToPage() {
        return new WebSocketModifyRuleDsl(this, false);
    }

    /** 是否记录 WebSocket 证据（默认 true；记录原始入站帧）。 */
    public WebSocketModifyDsl captureEvidence(boolean captureEvidence) {
        this.captureEvidence = captureEvidence;
        return this;
    }

    /** 连接真实服务端前的目标 URL 策略（默认放行）。 */
    public WebSocketModifyDsl connectPolicy(Predicate<String> connectPolicy) {
        this.connectPolicy = Objects.requireNonNull(connectPolicy, "connectPolicy");
        return this;
    }

    /** 注册 MODIFY 规则并返回逻辑句柄。 */
    public WebSocketModifyHandle register() {
        if (pageRules.isEmpty() && serverRules.isEmpty()) {
            throw new IllegalStateException("WebSocket MODIFY requires at least one rule");
        }
        Config config = new Config(List.copyOf(pageRules), List.copyOf(serverRules),
                captureEvidence, connectPolicy);
        return owner.registerModify(glob, config);
    }

    /** 内部规则追加入口。 */
    void addRule(boolean pageToServer, WebSocketModifyRule rule) {
        (pageToServer ? pageRules : serverRules).add(Objects.requireNonNull(rule, "rule"));
    }

    /** 不可变配置快照（package-private，由 handle 消费）。 */
    record Config(List<WebSocketModifyRule> pageRules,
                  List<WebSocketModifyRule> serverRules,
                  boolean captureEvidence,
                  Predicate<String> connectPolicy) {
    }
}