package com.hsbc.cmb.hk.dbb.automation.framework.report.event;

import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.CaseKind;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.LifecycleRunSink;

import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * L2 run 级生命周期到 {@link ReportBus} 的 SPI 适配器。
 *
 * <p>run 开始时把总线绑定为一次 {@link BoundRun}：后续身份提升与 runFinished 都写回同一总线，
 * 避免运行期 {@code installDefault} 替换后 case 写旧总线、run 写新总线。回调携带单调 run token，
 * 身份更新/收口只在 token 与当前绑定一致时生效，过期 finish 不会误关后来启动的 run。rerun 语义
 * 完全由 {@code maven-failsafe-plugin} 的 {@code rerunFailingTestsCount} 决定：同一总线上的第二次
 * startRun 即重跑轮，不向业务暴露 run scope 配置。</p>
 */
public final class ReportBusLifecycleRunSink implements LifecycleRunSink {

    /** 核心链路用正数 token；测试/兼容直调用负数段，避免与核心 token 碰撞。 */
    private static final AtomicLong DIRECT_TOKEN = new AtomicLong(Long.MIN_VALUE);
    private static final AtomicReference<BoundRun> BOUND = new AtomicReference<>();

    @Override
    public void runStarted(CaseKind kind, String engine) {
        runStarted(DIRECT_TOKEN.incrementAndGet(), kind, engine);
    }

    @Override
    public void runStarted(long token, CaseKind kind, String engine) {
        ReportBus bus = ReportBus.getDefault();
        if (bus == null) {
            return;
        }
        BoundRun candidate = new BoundRun(token, bus);
        BoundRun current = BOUND.getAndSet(candidate);
        if (current != null && current.token() > token) {
            BOUND.compareAndSet(candidate, current);
            return;
        }
        bus.startRun();
        bus.markRunIdentity(kind, engine);
    }

    @Override
    public void runIdentityChanged(CaseKind kind, String engine) {
        BoundRun bound = BOUND.get();
        runIdentityChanged(bound == null ? 0L : bound.token(), kind, engine);
    }

    @Override
    public void runIdentityChanged(long token, CaseKind kind, String engine) {
        BoundRun bound = BOUND.get();
        if (bound == null || bound.token() != token) {
            return;
        }
        bound.bus().markRunIdentity(kind, engine);
    }

    @Override
    public void runFinished() {
        BoundRun bound = BOUND.get();
        runFinished(bound == null ? 0L : bound.token());
    }

    @Override
    public void runFinished(long token) {
        BoundRun bound = BOUND.get();
        if (bound == null || bound.token() != token) {
            return;
        }
        if (!BOUND.compareAndSet(bound, null)) {
            return;
        }
        bound.bus().finishRun();
    }

    /** 当前 run 绑定的总线；无 run 时回落默认总线。供 Cucumber 插件与 case 事件共用。 */
    public static ReportBus currentRunBus() {
        BoundRun bound = BOUND.get();
        return bound == null ? ReportBus.getDefault() : bound.bus();
    }

    /** 仅供测试复位绑定状态。 */
    public static void resetForTest() {
        BOUND.set(null);
    }

    private record BoundRun(long token, ReportBus bus) {
    }
}
