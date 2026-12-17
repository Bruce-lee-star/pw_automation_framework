package com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle;

/**
 * L2 用例句柄：{@code caseId} 供核心追踪，{@code nativeHandle} 供 L3 消费层保存自己的句柄。
 *
 * <p>核心不持有 {@code StepHandle} 等报告层类型；消费层在
 * {@link LifecycleEventSink#caseStarted(CaseIdentity)} 返回时把原生句柄放进来，
 * {@link LifecycleEventSink#caseFinished} 再取回，避免反向依赖。</p>
 */
public record CaseHandle(String caseId, Object nativeHandle) {

    public CaseHandle {
        if (caseId == null || caseId.isBlank()) {
            throw new IllegalArgumentException("caseId must not be blank");
        }
    }

    public static CaseHandle of(String caseId, Object nativeHandle) {
        return new CaseHandle(caseId, nativeHandle);
    }

    public boolean hasNativeHandle() {
        return nativeHandle != null;
    }
}
