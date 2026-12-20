package com.hsbc.cmb.hk.dbb.automation.framework.report.event;

import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.CaseKind;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.LifecycleRunSink;

/**
 * L2 run 级生命周期到 {@link ReportBus} 的 SPI 适配器。
 *
 * <p>run 开始时把总线绑定为一次 {@link BoundRun}：后续身份提升与 runFinished 都写回同一总线，
 * 避免运行期 {@code installDefault} 替换后 case 写旧总线、run 写新总线。rerun 语义完全由
 * {@code maven-failsafe-plugin} 的 {@code rerunFailingTestsCount} 决定：同一总线上的第二次
 * startRun 即重跑轮，不向业务暴露 run scope 配置。</p>
 */
public final class ReportBusLifecycleRunSink implements LifecycleRunSink {

    private static volatile BoundRun BOUND;

    @Override
    public void runStarted(CaseKind kind, String engine) {
        ReportBus bus = ReportBus.getDefault();
        if (bus == null) {
            return;
        }
        BoundRun bound = new BoundRun(bus);
        BOUND = bound;
        bus.startRun();
        bus.markRunIdentity(kind, engine);
    }

    @Override
    public void runIdentityChanged(CaseKind kind, String engine) {
        ReportBus bus = currentRunBus();
        if (bus != null) {
            bus.markRunIdentity(kind, engine);
        }
    }

    @Override
    public void runFinished() {
        BoundRun bound = BOUND;
        BOUND = null;
        ReportBus bus = bound == null ? ReportBus.getDefault() : bound.bus();
        if (bus != null) {
            bus.finishRun();
        }
    }

    /** 当前 run 绑定的总线；无 run 时回落默认总线。供 Cucumber 插件与 case 事件共用。 */
    public static ReportBus currentRunBus() {
        BoundRun bound = BOUND;
        return bound == null ? ReportBus.getDefault() : bound.bus();
    }

    /** 仅供测试复位绑定状态。 */
    public static void resetForTest() {
        BOUND = null;
    }

    private record BoundRun(ReportBus bus) {
    }
}
