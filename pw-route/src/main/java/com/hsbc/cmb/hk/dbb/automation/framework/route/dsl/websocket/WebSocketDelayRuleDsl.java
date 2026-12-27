package com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;

import java.util.Arrays;
import java.util.Objects;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * 单个方向的 WebSocket DELAY 规则语句构建器：先用 {@code when*} 选帧，再用 {@code delayMs(long)} 指定延迟。
 */
public final class WebSocketDelayRuleDsl {

    private final WebSocketDelayDsl owner;
    private final boolean pageToServer;
    private Predicate<WebSocketFrameView> matcher = frame -> true;
    private String matcherDescription = "any frame";

    WebSocketDelayRuleDsl(WebSocketDelayDsl owner, boolean pageToServer) {
        this.owner = Objects.requireNonNull(owner, "owner");
        this.pageToServer = pageToServer;
    }

    /** 匹配任意帧（默认）。 */
    public WebSocketDelayRuleDsl whenAny() {
        this.matcher = frame -> true;
        this.matcherDescription = "any frame";
        return this;
    }

    /** 自定义帧谓词。 */
    public WebSocketDelayRuleDsl whenFrame(Predicate<WebSocketFrameView> matcher) {
        this.matcher = Objects.requireNonNull(matcher, "matcher");
        this.matcherDescription = "custom frame predicate";
        return this;
    }

    /** 文本帧内容精确匹配。 */
    public WebSocketDelayRuleDsl whenTextEquals(String expected) {
        Objects.requireNonNull(expected, "expected");
        this.matcher = frame -> !frame.isBinary() && expected.equals(frame.text());
        this.matcherDescription = "text equals \"" + expected + "\"";
        return this;
    }

    /** 文本帧内容包含匹配。 */
    public WebSocketDelayRuleDsl whenTextContains(String substring) {
        Objects.requireNonNull(substring, "substring");
        this.matcher = frame -> !frame.isBinary()
                && frame.text() != null && frame.text().contains(substring);
        this.matcherDescription = "text contains \"" + substring + "\"";
        return this;
    }

    /** 文本帧 Java 正则匹配（find 语义）。 */
    public WebSocketDelayRuleDsl whenTextRegex(String regex) {
        Objects.requireNonNull(regex, "regex");
        Pattern pattern = Pattern.compile(regex);
        this.matcher = frame -> !frame.isBinary()
                && frame.text() != null && pattern.matcher(frame.text()).find();
        this.matcherDescription = "text matches regex \"" + regex + "\"";
        return this;
    }

    /** 二进制帧字节精确匹配。 */
    public WebSocketDelayRuleDsl whenBinaryEquals(byte[] expected) {
        Objects.requireNonNull(expected, "expected");
        byte[] snapshot = expected.clone();
        this.matcher = frame -> frame.isBinary()
                && frame.binary() != null && Arrays.equals(snapshot, frame.binary());
        this.matcherDescription = "binary equals " + snapshot.length + " byte(s)";
        return this;
    }

    /** 命中后延迟指定毫秒再转发到目标端；{@code 0} 表示不延迟。 */
    @SuppressFBWarnings(value = "EI_EXPOSE_REP", justification = "流式 DSL 故意返回 owner 供继续追加规则")
    public WebSocketDelayDsl delayMs(long delayMs) {
        if (delayMs < 0L) {
            throw new IllegalArgumentException("delayMs must be >= 0, got: " + delayMs);
        }
        owner.addRule(pageToServer, new WebSocketDelayRule(matcher, delayMs,
                matcherDescription + " -> delay " + delayMs + "ms"));
        return owner;
    }
}