package com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle;

import com.hsbc.cmb.hk.dbb.automation.framework.common.result.TestResult;
import com.hsbc.cmb.hk.dbb.automation.framework.core.context.ScenarioContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Objects;

/**
 * L2 生命周期唯一入口：把用例身份一次绑定到上下文、报告和证据三处。
 *
 * <p>固定动作：{@link ScenarioContext#begin(String)} 先于事件端口调用，因此 TDD 也一定
 * 有 {@code currentScenarioId()}，证据不再塌缩为 {@code "-"}。同一用例重复 begin 幂等；
 * 同一线程切换到另一个用例时先按未知结果收尾旧用例，避免上下文泄漏。</p>
 */
public final class LifecycleDispatcher {

    private static final Logger LOGGER = LoggerFactory.getLogger(LifecycleDispatcher.class);
    private static final ThreadLocal<ActiveCase> ACTIVE = new ThreadLocal<>();
    private static final ThreadLocal<CaseHandle> LAST_FINISHED = new ThreadLocal<>();

    private LifecycleDispatcher() {
    }

    /** 用例开始；返回句柄给调用方，结束时原样传回 {@link #finish}。 */
    public static CaseHandle begin(CaseIdentity identity) {
        Objects.requireNonNull(identity, "identity must not be null");
        ActiveCase active = ACTIVE.get();
        if (active != null && active.identity().caseId().equals(identity.caseId())) {
            return active.handle();
        }
        if (active != null) {
            LOGGER.warn("L2 case replaced without finish: {} -> {}",
                    active.identity().caseId(), identity.caseId());
            finish(active.handle(), TestResult.UNKNOWN,
                    new IllegalStateException("case replaced before finish"), 0L);
        }

        ScenarioContext.begin(identity.caseId());
        CaseHandle handle;
        try {
            handle = LifecycleEventSinkRegistry.get().caseStarted(identity);
            if (handle == null) {
                handle = CaseHandle.of(identity.caseId(), null);
            }
        } catch (Throwable t) {
            // 消费层故障不得改变被测用例：核心绑定已完成，继续返回可用句柄。
            LOGGER.warn("L2 caseStarted sink failed for {}: {}", identity.caseId(), t.toString());
            handle = CaseHandle.of(identity.caseId(), null);
        }
        ACTIVE.set(new ActiveCase(identity, handle));
        LAST_FINISHED.remove();
        return handle;
    }

    /** 用例结束；先通知消费层，再清理上下文，保证收尾期间的证据仍归属本用例。 */
    public static void finish(CaseHandle handle, TestResult result, Throwable error, long durationMs) {
        if (handle == null || handle.equals(LAST_FINISHED.get())) {
            return;
        }
        ActiveCase active = ACTIVE.get();
        if (active != null && !active.identity().caseId().equals(handle.caseId())) {
            LOGGER.warn("L2 finish ignored: handle {} does not match active case {}",
                    handle.caseId(), active.identity().caseId());
            return;
        }
        ACTIVE.remove();
        try {
            LifecycleEventSinkRegistry.get().caseFinished(
                    handle, result == null ? TestResult.UNKNOWN : result,
                    error, Math.max(0L, durationMs));
        } catch (Throwable t) {
            LOGGER.warn("L2 caseFinished sink failed for {}: {}", handle.caseId(), t.toString());
        } finally {
            try {
                ScenarioContext.end(handle.caseId());
            } catch (Throwable t) {
                LOGGER.warn("L2 context cleanup failed for {}: {}", handle.caseId(), t.toString());
            }
            LAST_FINISHED.set(handle);
        }
    }

    /** 当前线程是否仍有 L2 用例在飞行中（供适配器自检）。 */
    public static boolean isActive() {
        return ACTIVE.get() != null;
    }

    /** 当前线程的 L2 caseId；无绑定返回 {@code null}。 */
    public static String currentCaseId() {
        ActiveCase active = ACTIVE.get();
        return active == null ? null : active.identity().caseId();
    }

    private record ActiveCase(CaseIdentity identity, CaseHandle handle) {
    }
}
