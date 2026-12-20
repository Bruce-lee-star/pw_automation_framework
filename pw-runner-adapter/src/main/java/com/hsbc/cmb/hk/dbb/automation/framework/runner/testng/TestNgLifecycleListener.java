package com.hsbc.cmb.hk.dbb.automation.framework.runner.testng;

import com.hsbc.cmb.hk.dbb.automation.framework.common.result.TestResult;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.CaseHandle;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.CaseIdGenerator;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.CaseIdentity;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.LifecycleDispatcher;
import com.hsbc.cmb.hk.dbb.automation.framework.core.time.FrameworkClock;
import org.testng.IClass;
import org.testng.ITestListener;
import org.testng.ITestResult;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * TestNG TDD 用例的 L1 薄适配器：只把 {@link ITestListener} 回调翻译成 L2 契约调用，不含报告 / 证据逻辑。
 *
 * <p>注册：业务测试 {@code @Listeners(TestNgLifecycleListener.class)} 或 TestNG XML 的 listeners 段。
 * 每个 {@code onTestStart} → {@link LifecycleDispatcher#begin}，结果回调 → 失败/跳过信号 +
 * {@link LifecycleDispatcher#finish}。caseId / kind(TDD) / engine(TESTNG) 由 L2 的
 * {@link CaseIdentity#tdd} 生成，与 JUnit4 / JUnit5 / BDD 同口径（对拍一致）。</p>
 *
 * <p>重试：TestNG 的 {@code IRetryAnalyzer} 重跑会再次触发 {@code onTestStart}。本适配器按
 * 「类名#方法名#参数」统计同一用例的进入次数，仅当上一次以失败收尾时才把本次标为重试
 * （attempt 从 2 起，携带上次失败原因）。因此常规的数据提供者多行 / 参数化不会误报重试。</p>
 *
 * <p>本类只依赖 L2 与 TestNG 监听接口；TestNG 依赖为 provided，guice/jcommander 等运行期依赖
 * 由真正运行 TestNG 的业务测试自行引入，API 核心不绑定任何测试框架。</p>
 */
public final class TestNgLifecycleListener implements ITestListener {

    /** 引擎标识，进入报告 caseEngine；对拍时以本常量为 TestNG 路身份。 */
    public static final String ENGINE = "TESTNG";

    private final Map<ITestResult, CaseHandle> handles = new ConcurrentHashMap<>();
    private final Map<String, AttemptState> attempts = new ConcurrentHashMap<>();
    private final Map<ITestResult, Long> startedNanos = new ConcurrentHashMap<>();
    private final Map<ITestResult, String> attemptKeys = new ConcurrentHashMap<>();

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
        // TestNG 的 wasRetried() 才是"这次是重试"的权威信号；相同参数的不同数据行
        // 因 parameterIndex 不同而落在不同 key，不会误报 retry。
        if (begin.attempt() > 1 && result.wasRetried() && begin.previousFailure() != null) {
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
