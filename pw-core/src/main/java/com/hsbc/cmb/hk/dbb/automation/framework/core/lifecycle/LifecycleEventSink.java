package com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle;

import com.hsbc.cmb.hk.dbb.automation.framework.common.result.TestResult;

/**
 * L2 → L3 事件端口：核心只发身份与结果，不依赖任何报告实现。
 *
 * <p>默认方法均为 no-op：未装配报告模块时，生命周期照常绑定/清理，不产生副作用。</p>
 */
public interface LifecycleEventSink {

    /** 用例开始；返回可带回消费层原生句柄的 L2 句柄。 */
    default CaseHandle caseStarted(CaseIdentity identity) {
        return CaseHandle.of(identity.caseId(), null);
    }

    /** 用例结束；原生句柄由 {@link CaseHandle#nativeHandle()} 透传。 */
    default void caseFinished(CaseHandle handle, TestResult result, Throwable error, long durationMs) {
    }

    /**
     * 用例失败信号（进行中，不改变绑定）。
     *
     * <p>与 {@link #caseFinished} 的 {@code TestResult.FAILURE/ERROR} 结果不同，这是引擎在失败
     * 当时发出的事件级信号；默认 no-op，消费层按需实现，收尾仍由 {@code caseFinished} 负责。</p>
     */
    default void caseFailed(CaseHandle handle, Throwable error) {
    }

    /** 用例跳过信号（进行中，不改变绑定）；如 JUnit {@code AssumptionViolatedException}。 */
    default void caseSkipped(CaseHandle handle, Throwable reason) {
    }

    /**
     * 用例重试信号：同一逻辑用例开启第 {@code attempt} 次尝试（从 2 起）。
     *
     * <p>每次尝试仍是独立的 begin/finish 生命周期，本事件只补一条「为何又有一次」的关联信息；
     * {@code previousError} 可为 null（引擎只给出尝试序号时）。</p>
     */
    default void caseRetried(CaseHandle handle, int attempt, Throwable previousError) {
    }
}
