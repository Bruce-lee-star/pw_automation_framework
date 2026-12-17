package com.hsbc.cmb.hk.dbb.automation.framework.report.event;

import com.hsbc.cmb.hk.dbb.automation.framework.common.result.TestResult;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.CaseHandle;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.CaseIdentity;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.LifecycleEventSink;

import java.util.List;
import java.util.function.Supplier;

/**
 * L2 生命周期事件到 {@link ReportBus} 的适配器（SPI 实现）。
 *
 * <p>核心不认识报告层类型：{@link CaseHandle#nativeHandle()} 在这里放入
 * {@link StepHandle}，结束时原样取回。总线的 `kind`/`engine` 由 L2 身份透传，
 * 报告不再把“范式”和“引擎”混在一个 source 字段里。</p>
 */
public final class ReportBusLifecycleEventSink implements LifecycleEventSink {

    private final Supplier<ReportBus> busProvider;

    public ReportBusLifecycleEventSink() {
        this(ReportBus::getDefault);
    }

    /** 测试注入点；生产 SPI 走无参构造器。 */
    ReportBusLifecycleEventSink(Supplier<ReportBus> busProvider) {
        this.busProvider = busProvider == null ? ReportBus::getDefault : busProvider;
    }

    @Override
    public CaseHandle caseStarted(CaseIdentity identity) {
        if (identity == null) {
            return CaseHandle.of("unknown", null);
        }
        ReportBus bus = busProvider.get();
        if (bus == null || !bus.isEnabled()) {
            return CaseHandle.of(identity.caseId(), StepHandle.NOOP);
        }
        List<String> tags = identity.tags().stream()
                .map(tag -> tag.startsWith("@") ? tag.substring(1) : tag)
                .filter(tag -> !tag.isBlank())
                .toList();
        StepHandle handle = bus.startCase(
                identity.caseId(), identity.feature(), identity.scenario(), tags, null,
                identity.kind(), identity.engine());
        return CaseHandle.of(handle.outcomeId(), handle);
    }

    @Override
    public void caseFinished(CaseHandle handle, TestResult result, Throwable error, long durationMs) {
        if (handle == null) {
            return;
        }
        ReportBus bus = busProvider.get();
        if (bus == null) {
            return;
        }
        StepHandle nativeHandle = handle.nativeHandle() instanceof StepHandle step
                ? step
                : StepHandle.ofCase(handle.caseId());
        bus.finishCase(nativeHandle, toReportResult(result), error, durationMs);
    }

    private static com.hsbc.cmb.hk.dbb.automation.framework.report.model.TestResult toReportResult(
            TestResult result) {
        if (result == null) {
            return com.hsbc.cmb.hk.dbb.automation.framework.report.model.TestResult.UNDEFINED;
        }
        return switch (result) {
            case SUCCESS -> com.hsbc.cmb.hk.dbb.automation.framework.report.model.TestResult.SUCCESS;
            case FAILURE -> com.hsbc.cmb.hk.dbb.automation.framework.report.model.TestResult.FAILURE;
            case ERROR -> com.hsbc.cmb.hk.dbb.automation.framework.report.model.TestResult.ERROR;
            case PENDING -> com.hsbc.cmb.hk.dbb.automation.framework.report.model.TestResult.PENDING;
            case SKIPPED -> com.hsbc.cmb.hk.dbb.automation.framework.report.model.TestResult.SKIPPED;
            case UNKNOWN -> com.hsbc.cmb.hk.dbb.automation.framework.report.model.TestResult.UNDEFINED;
        };
    }
}
