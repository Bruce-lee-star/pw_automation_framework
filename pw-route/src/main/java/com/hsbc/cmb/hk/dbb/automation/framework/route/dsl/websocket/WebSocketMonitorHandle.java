package com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket;

import com.hsbc.cmb.hk.dbb.automation.framework.core.time.FrameworkClock;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

/**
 * WebSocket MONITOR 逻辑句柄。
 *
 * <p>MONITOR 只观察：连接真实服务端、双向帧原样透传、证据照常入队，并在事件线程内做非阻塞匹配。
 * 断言等待由测试线程通过 {@link #awaitMatch()} / {@link #awaitConnection()} 完成，事件线程绝不阻塞。</p>
 *
 * <p>生命周期：{@link #close()} 只做逻辑注销（移出 context 注册表、置 {@code active=false}），
 * 不关闭连接、不调用 {@code unrouteAll()}。Playwright 没有单条 {@code unrouteWebSocket}，
 * 因此逻辑注销后原生 handler 仍在：残留帧仍按原方向转发，但不再记证据/匹配，避免把已关闭句柄
 * 变成丢帧黑洞。</p>
 */
public final class WebSocketMonitorHandle extends AbstractWebSocketPassThroughHandle {

    private static final int MAX_RETAINED_FRAMES = 128;

    private final WebSocketMonitorDsl.Config config;
    private final Object monitorLock = new Object();
    private final List<WebSocketFrameView> frames = new ArrayList<>();
    private int connectionCount;
    private int frameCount;
    private int matchedCount;
    private WebSocketFrameView lastMatch;
    private boolean autoStopRequested;
    private boolean logicalClosed;
    private int closedConnectionCount;

    WebSocketMonitorHandle(Object context, WebSocketMonitorDsl.Config config,
                           WebSocketEvidenceRegistry evidence, Object glob) {
        super(context,
                new WebSocketPassThroughOptions(config.captureEvidence(), config.connectPolicy()),
                evidence, glob);
        this.config = Objects.requireNonNull(config, "config");
    }

    /** 已观察到的连接数。 */
    public int connectionCount() {
        synchronized (monitorLock) {
            return connectionCount;
        }
    }

    /** 已观察到的连接关闭事件数。 */
    public int closedConnectionCount() {
        synchronized (monitorLock) {
            return closedConnectionCount;
        }
    }

    /** 已观察到的帧数（含关闭后透传的帧不计）。 */
    public int frameCount() {
        synchronized (monitorLock) {
            return frameCount;
        }
    }

    /** 已命中断言的次数。 */
    public int matchedCount() {
        synchronized (monitorLock) {
            return matchedCount;
        }
    }

    /** 最近一次命中的帧快照；尚未命中返回 null。 */
    public WebSocketFrameView lastMatch() {
        synchronized (monitorLock) {
            return lastMatch;
        }
    }

    /** 已保留的帧快照（最多 128 帧，不可变列表）。 */
    public List<WebSocketFrameView> frames() {
        synchronized (monitorLock) {
            return List.copyOf(frames);
        }
    }

    /** 等待首个连接建立（使用配置的 timeoutMs）。 */
    public void awaitConnection() {
        awaitConnection(config.timeoutMs());
    }

    /** 等待首个连接建立；超时或句柄提前关闭抛 {@link AssertionError}。 */
    public void awaitConnection(long timeoutMs) {
        long effectiveTimeoutMs = Math.max(0L, timeoutMs);
        long deadlineNs = FrameworkClock.nanoTime() + effectiveTimeoutMs * 1_000_000L;
        synchronized (monitorLock) {
            while (connectionCount < 1) {
                if (!isActive() || logicalClosed) {
                    throw new AssertionError("WebSocket monitor closed before any connection on " + globDisplay);
                }
                long remainingNs = deadlineNs - FrameworkClock.nanoTime();
                if (remainingNs <= 0L) {
                    throw new AssertionError("WebSocket monitor timed out after " + effectiveTimeoutMs
                            + "ms waiting for connection on " + globDisplay);
                }
                waitNanos(remainingNs);
            }
        }
    }

    /** 等待断言命中达到 {@code minMatches}（使用配置的 timeoutMs），返回最近一次命中的帧。 */
    public WebSocketFrameView awaitMatch() {
        return awaitMatch(config.timeoutMs());
    }

    /** 等待断言命中达到 {@code minMatches}；超时或句柄提前关闭抛 {@link AssertionError}。 */
    public WebSocketFrameView awaitMatch(long timeoutMs) {
        long effectiveTimeoutMs = Math.max(0L, timeoutMs);
        long deadlineNs = FrameworkClock.nanoTime() + effectiveTimeoutMs * 1_000_000L;
        synchronized (monitorLock) {
            while (matchedCount < config.minMatches()) {
                if (!isActive() || logicalClosed) {
                    throw new AssertionError("WebSocket monitor closed before " + config.minMatches()
                            + " match(es) of " + config.expectationDescription() + " on " + globDisplay);
                }
                long remainingNs = deadlineNs - FrameworkClock.nanoTime();
                if (remainingNs <= 0L) {
                    throw new AssertionError("WebSocket monitor timed out after " + effectiveTimeoutMs
                            + "ms waiting for " + config.minMatches() + " match(es) of "
                            + config.expectationDescription() + " on " + globDisplay);
                }
                waitNanos(remainingNs);
            }
            return lastMatch;
        }
    }

    private void waitNanos(long nanos) {
        long millis = TimeUnit.NANOSECONDS.toMillis(nanos);
        int remainderNanos = (int) (nanos - TimeUnit.MILLISECONDS.toNanos(millis));
        try {
            monitorLock.wait(millis, Math.max(0, remainderNanos));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("WebSocket monitor await interrupted on " + globDisplay, e);
        }
    }

    @Override
    protected void onLogicalClose() {
        WebSocketMonitorHandleRegistry.remove(context, this);
        synchronized (monitorLock) {
            logicalClosed = true;
            monitorLock.notifyAll();
        }
    }

    @Override
    protected void onConnected(WebSocketConnectionView connection) {
        synchronized (monitorLock) {
            connectionCount++;
            monitorLock.notifyAll();
        }
    }

    @Override
    protected void onFrame(WebSocketFrameView view, WebSocketDirection direction) {
        boolean matched = false;
        try {
            matched = config.direction().includes(direction) && config.matcher().test(view);
        } catch (Throwable t) {
            failOpen(view.url(), t);
        }
        synchronized (monitorLock) {
            if (!isActive()) {
                return;
            }
            frameCount++;
            if (frames.size() >= MAX_RETAINED_FRAMES) {
                frames.remove(0);
            }
            frames.add(view);
            if (matched) {
                matchedCount++;
                lastMatch = view;
                if (config.autoStopOnMatch() && matchedCount >= config.minMatches()) {
                    autoStopRequested = true;
                }
            }
            monitorLock.notifyAll();
        }
    }

    @Override
    protected void afterFrame(WebSocketFrameView frame, WebSocketDirection direction,
                              WebSocketFrameDecision decision) {
        boolean shouldStop;
        synchronized (monitorLock) {
            shouldStop = autoStopRequested && isActive();
        }
        if (shouldStop) {
            close();
        }
    }

    @Override
    protected void onClosed(WebSocketConnectionView connection, int code, String reason) {
        synchronized (monitorLock) {
            closedConnectionCount++;
            monitorLock.notifyAll();
        }
    }
}