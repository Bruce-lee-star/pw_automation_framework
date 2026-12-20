package com.hsbc.cmb.hk.dbb.automation.framework.report.event;

import com.hsbc.cmb.hk.dbb.automation.framework.common.result.TestResult;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.CaseHandle;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.CaseIdentity;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.LifecycleEventSink;

import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.Supplier;

/**
 * L2 生命周期事件到 {@link ReportBus} 的适配器（SPI 实现）。
 *
 * <p>核心不认识报告层类型：{@link CaseHandle#nativeHandle()} 在这里放入
 * {@link BoundHandle}（当时的 {@link ReportBus} + {@link StepHandle}），结束时原样取回。
 * 总线在 begin/finish 之间被替换时仍收口到原总线，杜绝 start 记到 A、finish 记到 B 的
 * split-brain。总线的 `kind`/`engine` 由 L2 身份透传，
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
                .filter(tag -> tag != null && !tag.isBlank())
                .toList();
        StepHandle handle = bus.startCase(
                identity.caseId(), identity.feature(), identity.scenario(), tags, identity.featurePath(),
                identity.kind(), identity.engine(), identity.caseId(), identity.logicalKey());
        return CaseHandle.of(handle.outcomeId(), new BoundHandle(bus, handle));
    }

    @Override
    public void caseFinished(CaseHandle handle, TestResult result, Throwable error, long durationMs) {
        withBoundBus(handle, (bus, step) ->
                bus.finishCase(step, toReportResult(result), error, durationMs));
    }

    @Override
    public void caseFailed(CaseHandle handle, Throwable error) {
        withBoundBus(handle, (bus, step) -> bus.recordCaseFailure(step, error));
    }

    @Override
    public void caseSkipped(CaseHandle handle, Throwable reason) {
        withBoundBus(handle, (bus, step) -> bus.recordCaseSkipped(step, reason));
    }

    @Override
    public void caseRetried(CaseHandle handle, int attempt, Throwable previousError) {
        withBoundBus(handle, (bus, step) -> bus.recordCaseRetried(step, attempt, previousError));
    }

    /**
     * 所有生命周期信号都收口到 begin 时那一条总线；合成句柄仍按当前总线兜底。
     * 四类信号共用同一套解析，避免某个事件漏掉 split-brain 防护。
     */
    private void withBoundBus(CaseHandle handle, BiConsumer<ReportBus, StepHandle> action) {
        if (handle == null) {
            return;
        }
        ReportBus bus;
        StepHandle nativeHandle;
        if (handle.nativeHandle() instanceof BoundHandle bound) {
            bus = bound.bus;
            nativeHandle = bound.step;
        } else {
            bus = busProvider.get();
            nativeHandle = handle.nativeHandle() instanceof StepHandle step
                    ? step
                    : StepHandle.ofCase(handle.caseId());
        }
        if (bus != null) {
            action.accept(bus, nativeHandle);
        }
    }

    /** 句柄自带总线引用：生命周期是一对 begin/finish，不能各自重新解析全局单例。 */
    private static final class BoundHandle {
        private final ReportBus bus;
        private final StepHandle step;

        private BoundHandle(ReportBus bus, StepHandle step) {
            this.bus = bus;
            this.step = step;
        }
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
