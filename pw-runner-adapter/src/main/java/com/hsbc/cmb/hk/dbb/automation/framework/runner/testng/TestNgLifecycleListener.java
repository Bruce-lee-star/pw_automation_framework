package com.hsbc.cmb.hk.dbb.automation.framework.runner.testng;

import com.hsbc.cmb.hk.dbb.automation.framework.common.result.TestResult;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.CaseHandle;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.CaseIdGenerator;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.CaseIdentity;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.LifecycleDispatcher;
import com.hsbc.cmb.hk.dbb.automation.framework.core.time.FrameworkClock;
import org.testng.IClass;
import org.testng.ISuite;
import org.testng.ISuiteListener;
import org.testng.ITestListener;
import org.testng.ITestResult;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;

/**
 * TestNG TDD 用例的 L1 薄适配器：只把 {@link ITestListener} 回调翻译成 L2 契约调用，不含报告 / 证据逻辑。
 *
 * <p>注册：业务测试 {@code @Listeners(TestNgLifecycleListener.class)} 或 TestNG XML 的 listeners 段。
 * 每个 {@code onTestStart} → {@link LifecycleDispatcher#begin}，结果回调 → 失败/跳过信号 +
 * {@link LifecycleDispatcher#finish}。caseId / kind(TDD) / engine(TESTNG) 由 L2 的
 * {@link CaseIdentity#tdd} 生成，与 JUnit4 / JUnit5 / BDD 同口径（对拍一致）。</p>
 *
 * <p>重试：TestNG 7.x 对「失败且将被 IRetryAnalyzer 重试」的 attempt 回调 {@code onTestSkipped}
 * 并置 {@code wasRetried=true}，而不是回调 {@code onTestFailure}。本适配器把这种 SKIP 识别为
 * 失败重试 attempt，记录 previousFailure；下一次 {@code onTestStart} 仅在 attempt &gt; 1 且
 * previousFailure 非空时发 retry。常规数据提供者多行 / 参数化因 attemptKey 隔离不会误报重试。</p>
 *
 * <p>本类只依赖 L2 与 TestNG 监听接口；TestNG 依赖为 provided，guice/jcommander 等运行期依赖
 * 由真正运行 TestNG 的业务测试自行引入，API 核心不绑定任何测试框架。</p>
 */
public final class TestNgLifecycleListener implements ITestListener, ISuiteListener {

    /** 引擎标识，进入报告 caseEngine；对拍时以本常量为 TestNG 路身份。 */
    public static final String ENGINE = "TESTNG";

    /**
     * 仍可复用的监听器：suite 正常结束只清状态、不摘注册，异常终止时
     * {@link #clearAllRuntimeState()} 才能覆盖到后续 suite 复用的同一实例。
     * 弱键避免不再被引用的实例被静态集合长期持有。
     */
    private static final Set<TestNgLifecycleListener> ACTIVE =
            Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));

    private final Map<ITestResult, CaseHandle> handles = new ConcurrentHashMap<>();
    private final Map<String, AttemptState> attempts = new ConcurrentHashMap<>();
    private final Map<ITestResult, Long> startedNanos = new ConcurrentHashMap<>();
    private final Map<ITestResult, String> attemptKeys = new ConcurrentHashMap<>();

    public TestNgLifecycleListener() {
        ACTIVE.add(this);
    }

    @Override
    public void onTestStart(ITestResult result) {
        String className = className(result);
        String methodName = result.getMethod() == null ? null : result.getMethod().getMethodName();
        if (className == null || className.isBlank() || methodName == null || methodName.isBlank()) {
            return;
        }

        String paramSuffix = parameterSuffix(result.getParameters());
        List<String> tags = result.getMethod() == null || result.getMethod().getGroups() == null
                ? List.of()
                : Arrays.asList(result.getMethod().getGroups());
        CaseIdentity identity = CaseIdentity.tdd(ENGINE, className, methodName,
                paramSuffix.isEmpty() ? null : paramSuffix, tags);
        CaseHandle handle = LifecycleDispatcher.begin(identity);
        handles.put(result, handle);
        startedNanos.put(result, FrameworkClock.nanoTime());

        String key = attemptKey(result, className, methodName, paramSuffix);
        attemptKeys.put(result, key);
        AttemptState state = attempts.computeIfAbsent(key, ignored -> new AttemptState());
        AttemptBegin begin = state.begin();
        // 上次失败由 onTestFailure / onTestSkipped(wasRetried) 记录；wasRetried 在当前 attempt
        // 的 onTestStart 上不可靠（TestNG 7.x 把失败 attempt 回调成 SKIP），因此不再读它。
        if (begin.attempt() > 1 && begin.previousFailure() != null) {
            LifecycleDispatcher.retried(handle, begin.attempt(), begin.previousFailure());
        }
    }

    @Override
    public void onTestSuccess(ITestResult result) {
        complete(result, TestResult.SUCCESS, null, false);
    }

    @Override
    public void onTestFailure(ITestResult result) {
        Throwable error = result.getThrowable();
        LifecycleDispatcher.failure(handleOf(result), error);
        complete(result, TestResult.FAILURE, error, true);
    }

    @Override
    public void onTestSkipped(ITestResult result) {
        Throwable reason = result.getThrowable();
        // TestNG 7.12：失败且将被重试的 attempt 以 SKIP + wasRetried=true 回调，必须按失败处理，
        // 否则 previousFailure 永远为空，下一次 attempt 不会发出 retry 信号。
        if (result.wasRetried()) {
            Throwable failure = reason == null
                    ? new AssertionError("retried attempt failed without throwable") : reason;
            LifecycleDispatcher.failure(handleOf(result), failure);
            complete(result, TestResult.FAILURE, failure, true);
            return;
        }
        LifecycleDispatcher.skipped(handleOf(result), reason);
        complete(result, TestResult.SKIPPED, reason, false);
    }

    @Override
    public void onTestFailedWithTimeout(ITestResult result) {
        Throwable error = result.getThrowable();
        LifecycleDispatcher.failure(handleOf(result), error);
        complete(result, TestResult.FAILURE, error, true);
    }

    @Override
    public void onTestFailedButWithinSuccessPercentage(ITestResult result) {
        Throwable error = result.getThrowable();
        LifecycleDispatcher.failure(handleOf(result), error);
        complete(result, TestResult.FAILURE, error, true);
    }

    @Override
    public void onFinish(ISuite suite) {
        // 只清运行态，不摘 ACTIVE：同一实例可被后续 suite / runner 复用，
        // 异常终止时仍需被全局兜底清理覆盖。
        clearRuntimeState();
    }

    /** suite 异常终止时由 run listener 兜底清理，避免长跑 / 同 JVM 多 suite 状态串扰。 */
    public static void clearAllRuntimeState() {
        List<TestNgLifecycleListener> listeners;
        synchronized (ACTIVE) {
            listeners = List.copyOf(ACTIVE);
        }
        for (TestNgLifecycleListener listener : listeners) {
            listener.clearRuntimeState();
        }
        // 不 ACTIVE.clear()：复用实例必须持续可发现；弱键集合自行回收不再被引用的实例。
    }

    private void clearRuntimeState() {
        handles.clear();
        attempts.clear();
        startedNanos.clear();
        attemptKeys.clear();
    }

    /** 统一收尾：从 map 摘除本结果的句柄并释放上下文，避免重复回调导致双 finish。 */
    private void complete(ITestResult result, TestResult outcome, Throwable error, boolean failed) {
        CaseHandle handle = handles.remove(result);
        if (handle == null) {
            return; // 未 start 或已收尾：guard 之外的幂等保护
        }
        Long started = startedNanos.remove(result);
        String key = attemptKeys.remove(result);
        long durationMs = started == null ? 0L : (FrameworkClock.nanoTime() - started) / 1_000_000L;
        if (failed && key != null) {
            AttemptState state = attempts.get(key);
            if (state != null) {
                state.recordFailure(error);
            }
        }
        LifecycleDispatcher.finish(handle, outcome, error, durationMs);
    }

    private CaseHandle handleOf(ITestResult result) {
        CaseHandle handle = handles.get(result);
        return handle == null ? CaseHandle.of("unknown", null) : handle;
    }

    private static String className(ITestResult result) {
        IClass testClass = result.getTestClass();
        if (testClass == null) {
            return null;
        }
        Class<?> real = testClass.getRealClass();
        return real == null ? testClass.getName() : real.getName();
    }

    private static String parameterSuffix(Object[] parameters) {
        return CaseIdGenerator.stableParameterSuffix(parameters);
    }

    /**
     * 尝试维度以数据提供者参数下标为准；没有下标时退回稳定参数摘要。
     * 这样相同参数的不同数据行不会共用同一 attempt 计数。
     */
    private static String attemptKey(ITestResult result, String className, String methodName,
                                     String paramSuffix) {
        int index = result.getParameterIndex();
        String invocation = index >= 0 ? "idx-" + index : "params-" + paramSuffix;
        return className + '#' + methodName + '#' + invocation;
    }

    /** 同一逻辑用例的尝试计数与上一次失败原因；begin 与 failure 写入都加锁，消除判定竞态。 */
    private static final class AttemptState {
        private int count;
        private Throwable previousFailure;

        synchronized AttemptBegin begin() {
            return new AttemptBegin(++count, previousFailure);
        }

        synchronized void recordFailure(Throwable error) {
            this.previousFailure = error;
        }
    }

    private record AttemptBegin(int attempt, Throwable previousFailure) {
    }
}
