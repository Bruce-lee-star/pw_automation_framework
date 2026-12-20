package com.hsbc.cmb.hk.dbb.automation.framework.report.event;

import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.CaseKind;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.LifecycleRunSink;

/** L2 run 级生命周期到 {@link ReportBus} 的 SPI 适配器。 */
public final class ReportBusLifecycleRunSink implements LifecycleRunSink {

    @Override
    public void runStarted(CaseKind kind, String engine) {
        ReportBus bus = ReportBus.getDefault();
        if (bus == null) {
            return;
        }
        bus.startRun(ReportBus.configuredRunScope());
        bus.markRunIdentity(kind, engine);
    }

    @Override
    public void runFinished() {
        ReportBus bus = ReportBus.getDefault();
        if (bus != null) {
            bus.finishRun();
        }
    }
}
