package com.hsbc.cmb.hk.dbb.automation.framework.report.event;

import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.CaseKind;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.LifecycleRunSink;

import java.util.concurrent.atomic.AtomicLong;

/**
 * L2 run 级生命周期到 {@link ReportBus} 的 SPI 适配器。
 *
 * <p>run 开始时把总线与 scope 绑定为一次 {@link BoundRun}：后续身份提升与 runFinished 都写回
 * 同一总线，避免运行期 {@code installDefault} 替换后 case 写旧总线、run 写新总线。未显式配置
 * {@code pw.report.run-scope} 时自动生成含引擎与总线实例标识的 scope，使同 JVM 多个独立 runner
 * 互不继承；显式 scope 仍保留 Surefire rerun 继承语义。</p>
 */
public final class ReportBusLifecycleRunSink implements LifecycleRunSink {

    private static final AtomicLong RUN_SEQ = new AtomicLong();
    private static volatile BoundRun BOUND;

    @Override
    public void runStarted(CaseKind kind, String engine) {
        ReportBus bus = ReportBus.getDefault();
        if (bus == null) {
            return;
        }
        BoundRun bound = new BoundRun(bus, scopeFor(bus, kind, engine));
        BOUND = bound;
        bus.startRun(bound.scope());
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

    private static String scopeFor(ReportBus bus, CaseKind kind, String engine) {
        String explicit = ReportBus.explicitRunScope();
        if (explicit != null) {
            return explicit;
        }
        String safeEngine = engine == null || engine.isBlank()
                ? kind.name()
                : engine.replaceAll("[^A-Za-z0-9_.-]", "_");
        return "auto:" + safeEngine + ":" + System.identityHashCode(bus) + ":" + RUN_SEQ.incrementAndGet();
    }

    private record BoundRun(ReportBus bus, String scope) {
    }
}
