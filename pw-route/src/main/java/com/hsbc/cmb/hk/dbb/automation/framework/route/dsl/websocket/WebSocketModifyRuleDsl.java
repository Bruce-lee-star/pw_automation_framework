package com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket;

import java.util.Arrays;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * 单个方向的 WebSocket MODIFY 规则语句构建器：先用 {@code when*} 选帧，再选择替换、丢弃或透传动作。
 */
public final class WebSocketModifyRuleDsl {

    private final WebSocketModifyDsl owner;
    private final boolean pageToServer;
    private Predicate<WebSocketFrameView> matcher = frame -> true;
    private String matcherDescription = "any frame";

    WebSocketModifyRuleDsl(WebSocketModifyDsl owner, boolean pageToServer) {
        this.owner = Objects.requireNonNull(owner, "owner");
        this.pageToServer = pageToServer;
    }

    /** 匹配任意帧（默认）。 */
    public WebSocketModifyRuleDsl whenAny() {
        this.matcher = frame -> true;
        this.matcherDescription = "any frame";
        return this;
    }

    /** 自定义帧谓词。 */
    public WebSocketModifyRuleDsl whenFrame(Predicate<WebSocketFrameView> matcher) {
        this.matcher = Objects.requireNonNull(matcher, "matcher");
        this.matcherDescription = "custom frame predicate";
        return this;
    }

    /** 文本帧内容精确匹配。 */
    public WebSocketModifyRuleDsl whenTextEquals(String expected) {
        Objects.requireNonNull(expected, "expected");
        this.matcher = frame -> !frame.isBinary() && expected.equals(frame.text());
        this.matcherDescription = "text equals \"" + expected + "\"";
        return this;
    }

    /** 文本帧内容包含匹配。 */
    public WebSocketModifyRuleDsl whenTextContains(String substring) {
        Objects.requireNonNull(substring, "substring");
        this.matcher = frame -> !frame.isBinary()
                && frame.text() != null && frame.text().contains(substring);
        this.matcherDescription = "text contains \"" + substring + "\"";
        return this;
    }

    /** 文本帧 Java 正则匹配（find 语义）。 */
    public WebSocketModifyRuleDsl whenTextRegex(String regex) {
        Objects.requireNonNull(regex, "regex");
        Pattern pattern = Pattern.compile(regex);
        this.matcher = frame -> !frame.isBinary()
                && frame.text() != null && pattern.matcher(frame.text()).find();
        this.matcherDescription = "text matches regex \"" + regex + "\"";
        return this;
    }

    /** 二进制帧字节精确匹配。 */
    public WebSocketModifyRuleDsl whenBinaryEquals(byte[] expected) {
        Objects.requireNonNull(expected, "expected");
        byte[] snapshot = expected.clone();
        this.matcher = frame -> frame.isBinary()
                && frame.binary() != null && Arrays.equals(snapshot, frame.binary());
        this.matcherDescription = "binary equals " + snapshot.length + " byte(s)";
        return this;
    }

    /** 命中后替换为固定文本帧；反向/目标端收到替换后的内容。 */
    public WebSocketModifyDsl replaceText(String replacement) {
        Objects.requireNonNull(replacement, "replacement");
        return addAction("replaceText(\"" + replacement + "\")",
                frame -> WebSocketFrameDecision.replace(WebSocketFrameView.text(frame.url(), replacement)));
    }

    /** 命中后按帧内容计算替换文本；返回 null 视为动作失败并 fail-open 透传原帧。 */
    public WebSocketModifyDsl replaceText(Function<WebSocketFrameView, String> replacement) {
        Objects.requireNonNull(replacement, "replacement");
        return addAction("replaceText(fn)", frame -> {
            String value = replacement.apply(frame);
            if (value == null) {
                throw new IllegalStateException("replaceText function returned null");
            }
            return WebSocketFrameDecision.replace(WebSocketFrameView.text(frame.url(), value));
        });
    }

    /** 命中后替换为固定二进制帧。 */
    public WebSocketModifyDsl replaceBinary(byte[] replacement) {
        Objects.requireNonNull(replacement, "replacement");
        byte[] snapshot = replacement.clone();
        return addAction("replaceBinary(" + snapshot.length + " byte(s))",
                frame -> WebSocketFrameDecision.replace(WebSocketFrameView.binary(frame.url(), snapshot)));
    }

    /** 命中后按帧内容计算替换二进制；返回 null 视为动作失败并 fail-open 透传原帧。 */
    public WebSocketModifyDsl replaceBinary(Function<WebSocketFrameView, byte[]> replacement) {
        Objects.requireNonNull(replacement, "replacement");
        return addAction("replaceBinary(fn)", frame -> {
            byte[] value = replacement.apply(frame);
            if (value == null) {
                throw new IllegalStateException("replaceBinary function returned null");
            }
            return WebSocketFrameDecision.replace(WebSocketFrameView.binary(frame.url(), value));
        });
    }

    /** 命中后丢弃本帧（不再转发到目标端）。 */
    public WebSocketModifyDsl drop() {
        return addAction("drop", frame -> WebSocketFrameDecision.DROP);
    }

    /** 命中后原样透传（显式 no-op，用于覆盖/占位）。 */
    public WebSocketModifyDsl forward() {
        return addAction("forward", frame -> WebSocketFrameDecision.FORWARD);
    }

    private WebSocketModifyDsl addAction(String actionDescription, WebSocketModifyAction action) {
        owner.addRule(pageToServer, new WebSocketModifyRule(matcher, action,
                matcherDescription + " -> " + actionDescription));
        return owner;
    }
}