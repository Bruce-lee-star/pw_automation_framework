package com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket;

import java.util.List;

/**
 * WebSocket 路由句柄的统一公共契约（MONITOR / MODIFY / DELAY / MOCK 共用）。
 *
 * <p>{@link #close()} 为<b>逻辑注销</b>且幂等：解除本句柄的能力（观察/改写/延迟/mock），并唤醒等待中的
 * MONITOR 断言；不关闭真实 WebSocket 连接，也不调用 {@code unrouteAll()}。Playwright 没有单条
 * {@code unrouteWebSocket} API，因此关闭后原生 handler 仍留在 context 上，但会退化为透明透传或 no-op。</p>
 *
 * <p>失败计数与摘要（{@link #failureCount()} / {@link #failures()} / {@link #assertNoFailures()}）
 * 在 {@link #close()} 后仍保留，方便 try-with-resources 收尾后再断言。</p>
 */
public interface WebSocketRouteHandle extends AutoCloseable {

    /** 句柄是否仍处于生效态。 */
    boolean isActive();

    /** 本句柄累计 fail-open 次数；close 后仍可查询。 */
    int failureCount();

    /** 最近失败摘要（已脱敏、不可变快照）；close 后仍可查询。 */
    List<String> failures();

    /** 断言本句柄没有发生任何 fail-open。 */
    void assertNoFailures();

    /** 逻辑注销（幂等）。 */
    @Override
    void close();
}