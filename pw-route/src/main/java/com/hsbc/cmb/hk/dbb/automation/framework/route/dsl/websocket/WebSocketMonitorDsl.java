package com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket;

import java.util.Arrays;
import java.util.Objects;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * WebSocket MONITOR 规则构建器。
 *
 * <p>MONITOR 是<b>横切观测</b>：连接真实服务端，所有帧按原方向透传，只做证据记录、断言匹配和等待；
 * 不修改帧、不丢弃帧、不关闭连接。注册走 {@link WebSocketRouteDsl#monitor}，返回
 * {@link WebSocketMonitorHandle} 作为逻辑句柄。</p>
 */
public final class WebSocketMonitorDsl {

    private final WebSocketRouteDsl owner;
    private final Object glob;

    private Predicate<WebSocketFrameView> matcher = frame -> true;
    private String expectationDescription = "any frame";
    private WebSocketDirection direction = WebSocketDirection.ANY;
    private long timeoutMs = 10_000L;
    private int minMatches = 1;
    private boolean autoStopOnMatch;
    private boolean captureEvidence = true;
    private Predicate<String> connectPolicy = url -> true;

    WebSocketMonitorDsl(WebSocketRouteDsl owner, Object glob) {
        this.owner = Objects.requireNonNull(owner, "owner");
        this.glob = Objects.requireNonNull(glob, "glob");
    }

    /** 匹配任意方向的任意帧（默认）。 */
    public WebSocketMonitorDsl expectAnyFrame() {
        this.matcher = frame -> true;
        this.expectationDescription = "any frame";
        return this;
    }

    /** 自定义帧谓词（业务自定义判断，不接触原生帧对象）。 */
    public WebSocketMonitorDsl expectFrame(Predicate<WebSocketFrameView> matcher) {
        Objects.requireNonNull(matcher, "matcher");
        this.matcher = matcher;
        this.expectationDescription = "custom frame predicate";
        return this;
    }

    /** 文本帧内容精确匹配。 */
    public WebSocketMonitorDsl expectTextEquals(String expected) {
        Objects.requireNonNull(expected, "expected");
        this.matcher = frame -> !frame.isBinary() && expected.equals(frame.text());
        this.expectationDescription = "text equals \"" + expected + "\"";
        return this;
    }

    /** 文本帧内容包含匹配。 */
    public WebSocketMonitorDsl expectTextContains(String substring) {
        Objects.requireNonNull(substring, "substring");
        this.matcher = frame -> !frame.isBinary()
                && frame.text() != null && frame.text().contains(substring);
        this.expectationDescription = "text contains \"" + substring + "\"";
        return this;
    }

    /** 文本帧 Java 正则匹配（find 语义）。 */
    public WebSocketMonitorDsl expectTextRegex(String regex) {
        Objects.requireNonNull(regex, "regex");
        Pattern pattern = Pattern.compile(regex);
        this.matcher = frame -> !frame.isBinary()
                && frame.text() != null && pattern.matcher(frame.text()).find();
        this.expectationDescription = "text matches regex \"" + regex + "\"";
        return this;
    }

    /** 二进制帧字节精确匹配（防御性拷贝后比较）。 */
    public WebSocketMonitorDsl expectBinaryEquals(byte[] expected) {
        Objects.requireNonNull(expected, "expected");
        byte[] snapshot = expected.clone();
        this.matcher = frame -> frame.isBinary()
                && frame.binary() != null && Arrays.equals(snapshot, frame.binary());
        this.expectationDescription = "binary equals " + snapshot.length + " byte(s)";
        return this;
    }

    /** 只匹配指定方向的帧；证据仍记录双向帧。 */
    public WebSocketMonitorDsl direction(WebSocketDirection direction) {
        this.direction = Objects.requireNonNull(direction, "direction");
        return this;
    }

    /** 等待断言的总超时（毫秒，默认 10 秒；0 表示立即检查已到达帧）。 */
    public WebSocketMonitorDsl timeoutMs(long timeoutMs) {
        if (timeoutMs < 0L) {
            throw new IllegalArgumentException("timeoutMs must be >= 0, got: " + timeoutMs);
        }
        this.timeoutMs = timeoutMs;
        return this;
    }

    /** 至少命中多少次才视为满足（默认 1）。 */
    public WebSocketMonitorDsl minMatches(int minMatches) {
        if (minMatches < 1) {
            throw new IllegalArgumentException("minMatches must be >= 1, got: " + minMatches);
        }
        this.minMatches = minMatches;
        return this;
    }

    /** 达到 {@code minMatches} 后是否自动逻辑注销本句柄（默认 false）。 */
    public WebSocketMonitorDsl autoStopOnMatch(boolean autoStopOnMatch) {
        this.autoStopOnMatch = autoStopOnMatch;
        return this;
    }

    /** 是否记录 WebSocket 证据（默认 true）。 */
    public WebSocketMonitorDsl captureEvidence(boolean captureEvidence) {
        this.captureEvidence = captureEvidence;
        return this;
    }

    /** 连接真实服务端前的目标 URL 策略（默认放行）。 */
    public WebSocketMonitorDsl connectPolicy(Predicate<String> connectPolicy) {
        this.connectPolicy = Objects.requireNonNull(connectPolicy, "connectPolicy");
        return this;
    }

    /** 注册 MONITOR 规则并返回逻辑句柄。 */
    public WebSocketMonitorHandle register() {
        Config config = new Config(matcher, direction, timeoutMs, minMatches, autoStopOnMatch,
                captureEvidence, connectPolicy, expectationDescription);
        return owner.registerMonitor(glob, config);
    }

    /** 不可变配置快照（package-private，由 handle 消费）。 */
    record Config(Predicate<WebSocketFrameView> matcher,
                  WebSocketDirection direction,
                  long timeoutMs,
                  int minMatches,
                  boolean autoStopOnMatch,
                  boolean captureEvidence,
                  Predicate<String> connectPolicy,
                  String expectationDescription) {
    }
}