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
}
