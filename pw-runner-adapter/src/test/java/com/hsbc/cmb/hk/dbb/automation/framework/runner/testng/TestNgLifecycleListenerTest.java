package com.hsbc.cmb.hk.dbb.automation.framework.runner.testng;

import com.hsbc.cmb.hk.dbb.automation.framework.common.result.TestResult;
import com.hsbc.cmb.hk.dbb.automation.framework.core.context.ScenarioContext;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.CaseHandle;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.CaseIdentity;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.CaseKind;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.LifecycleDispatcher;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.LifecycleEventSink;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.LifecycleEventSinkRegistry;
import org.testng.IClass;
import org.testng.ITestNGMethod;
import org.testng.ITestResult;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** TestNG 薄适配器的对拍契约：监听回调翻译为 L2 的 begin/finish + failure/skip/retry 事件。 */
public class TestNgLifecycleListenerTest {

    private final List<CaseIdentity> started = new ArrayList<>();
    private final List<Finished> finished = new ArrayList<>();
    private final List<Throwable> failureSignals = new ArrayList<>();
    private final List<Throwable> skipSignals = new ArrayList<>();
    private final List<Retried> retrySignals = new ArrayList<>();
    private LifecycleEventSink previous;
    private TestNgLifecycleListener listener;

    private record Finished(CaseHandle handle, TestResult result, Throwable error, boolean boundAtFinish) {
    }

    private record Retried(int attempt, Throwable previousError) {
    }

    @Before
    public void installSink() {
        if (LifecycleDispatcher.isActive()) {
            LifecycleDispatcher.finish(CaseHandle.of(LifecycleDispatcher.currentCaseId(), null),
                    TestResult.UNKNOWN, null, 0L);
        }
        ScenarioContext.resetAll();
        started.clear();
        finished.clear();
        failureSignals.clear();
        skipSignals.clear();
        retrySignals.clear();
        previous = LifecycleEventSinkRegistry.get();
        LifecycleEventSinkRegistry.install(new LifecycleEventSink() {
            @Override
            public CaseHandle caseStarted(CaseIdentity identity) {
                started.add(identity);
                return LifecycleEventSink.super.caseStarted(identity);
            }

            @Override
            public void caseFinished(CaseHandle handle, TestResult result, Throwable error, long durationMs) {
                finished.add(new Finished(handle, result, error, ScenarioContext.isBound()));
            }

            @Override
            public void caseFailed(CaseHandle handle, Throwable error) {
                failureSignals.add(error);
            }

            @Override
            public void caseSkipped(CaseHandle handle, Throwable reason) {
                skipSignals.add(reason);
            }

            @Override
            public void caseRetried(CaseHandle handle, int attempt, Throwable previousError) {
                retrySignals.add(new Retried(attempt, previousError));
            }
        });
        listener = new TestNgLifecycleListener();
    }

    @After
    public void restoreSink() {
        if (LifecycleDispatcher.isActive()) {
            LifecycleDispatcher.finish(CaseHandle.of(LifecycleDispatcher.currentCaseId(), null),
                    TestResult.UNKNOWN, null, 0L);
        }
        LifecycleEventSinkRegistry.install(previous);
        ScenarioContext.resetAll();
    }

    @Test
    public void passingTestDrivesL2WithTestngTddIdentity() {
        ITestResult result = result("passing", null);
        listener.onTestStart(result);
        listener.onTestSuccess(result);

        assertEquals(1, started.size());
        CaseIdentity identity = started.get(0);
        assertEquals(CaseKind.TDD, identity.kind());
        assertEquals(TestNgLifecycleListener.ENGINE, identity.engine());
        assertEquals(Sample.class.getName(), identity.feature());
        assertEquals("passing", identity.scenario());
        assertTrue(identity.caseId().matches("\\d{8}-\\d{6}-[0-9a-f]{64}"));
        assertEquals(1, finished.size());
        assertEquals(TestResult.SUCCESS, finished.get(0).result());
        assertTrue(finished.get(0).boundAtFinish());
        assertFalse(ScenarioContext.isBound());
    }

    @Test
    public void failureAndSkipEmitDistinctSignals() {
        ITestResult failed = result("failing", new AssertionError("boom"));
        listener.onTestStart(failed);
        listener.onTestFailure(failed);
        assertEquals(TestResult.FAILURE, finished.get(0).result());
        assertEquals(1, failureSignals.size());
        assertTrue(skipSignals.isEmpty());

        ITestResult skipped = result("skipping", new IllegalStateException("skip"));
        listener.onTestStart(skipped);
        listener.onTestSkipped(skipped);
        assertEquals(TestResult.SKIPPED, finished.get(1).result());
        assertEquals(1, skipSignals.size());
    }

    @Test
    public void retryAfterFailureEmitsRetriedSignalWithAttemptAndPreviousError() {
        AssertionError firstError = new AssertionError("first attempt");
        ITestResult first = result("retried", firstError);
        listener.onTestStart(first);
        listener.onTestFailure(first);

        ITestResult second = result("retried", null);
        when(second.wasRetried()).thenReturn(true);
        listener.onTestStart(second);
        listener.onTestSuccess(second);

        assertEquals("同一逻辑用例两次 begin（每次尝试独立生命周期）", 2, started.size());
        assertEquals(1, retrySignals.size());
        assertEquals(2, retrySignals.get(0).attempt());
        assertSame(firstError, retrySignals.get(0).previousError());
        assertEquals(2, finished.size());
    }

    @Test
    public void skippedRetryIsRecordedAsFailureAndEmitsRetryOnNextAttempt() {
        AssertionError firstError = new AssertionError("first attempt failed");
        ITestResult first = result("skipped-retry", firstError);
        when(first.wasRetried()).thenReturn(true);
        listener.onTestStart(first);
        listener.onTestSkipped(first);

        assertEquals(TestResult.FAILURE, finished.get(0).result());
        assertEquals(1, failureSignals.size());
        assertTrue(skipSignals.isEmpty());

        ITestResult second = result("skipped-retry", null);
        when(second.wasRetried()).thenReturn(true);
        listener.onTestStart(second);
        listener.onTestSuccess(second);

        assertEquals(1, retrySignals.size());
        assertEquals(2, retrySignals.get(0).attempt());
        assertSame(firstError, retrySignals.get(0).previousError());
    }

    @Test
    public void suiteFinishClearsAttemptState() {
        AssertionError firstError = new AssertionError("first suite failed");
        ITestResult first = result("cleanup", firstError);
        when(first.wasRetried()).thenReturn(true);
        listener.onTestStart(first);
        listener.onTestSkipped(first);

        ((org.testng.ISuiteListener) listener).onFinish(null);

        ITestResult next = result("cleanup", null);
        listener.onTestStart(next);
        listener.onTestSuccess(next);

        assertTrue(retrySignals.isEmpty());
        assertEquals(2, finished.size());
    }

    @Test
    public void reusedListenerStaysCoveredByGlobalCleanup() {
        AssertionError firstError = new AssertionError("first suite failed");
        ITestResult first = result("reuse-cleanup", firstError);
        when(first.wasRetried()).thenReturn(true);
        listener.onTestStart(first);
        listener.onTestSkipped(first);
        ((org.testng.ISuiteListener) listener).onFinish(null);

        AssertionError secondError = new AssertionError("second suite failed");
        ITestResult second = result("reuse-cleanup", secondError);
        when(second.wasRetried()).thenReturn(true);
        listener.onTestStart(second);
        listener.onTestSkipped(second);
        assertTrue(retrySignals.isEmpty());

        TestNgLifecycleListener.clearAllRuntimeState();

        ITestResult third = result("reuse-cleanup", null);
        listener.onTestStart(third);
        listener.onTestSuccess(third);

        assertTrue(retrySignals.isEmpty());
        assertEquals(3, finished.size());
    }

    @Test
    public void parameterizedTestUsesStableSuffixAndTags() {
        ITestResult result = result("param", null, "alpha", 2);
        when(result.getMethod().getGroups()).thenReturn(new String[]{"smoke"});

        listener.onTestStart(result);
        listener.onTestSuccess(result);

        String suffix = started.get(0).logicalKey().split("\\|")[3];
        assertEquals(17, suffix.length());
        assertFalse(started.get(0).logicalKey().contains("alpha"));
        assertEquals(List.of("smoke"), started.get(0).tags());
    }

    @Test
    public void duplicateDataRowsAreNotTreatedAsRetry() {
        AssertionError firstError = new AssertionError("row failed");
        ITestResult first = result("duplicate-rows", firstError, "same");
        when(first.getParameterIndex()).thenReturn(0);
        listener.onTestStart(first);
        listener.onTestFailure(first);

        ITestResult second = result("duplicate-rows", null, "same");
        when(second.getParameterIndex()).thenReturn(1);
        listener.onTestStart(second);
        listener.onTestSuccess(second);

        assertTrue(retrySignals.isEmpty());
        assertEquals(2, started.size());
    }

    private ITestResult result(String methodName, Throwable error, Object... parameters) {
        ITestResult result = mock(ITestResult.class);
        IClass testClass = mock(IClass.class);
        doReturn(Sample.class).when(testClass).getRealClass();
        ITestNGMethod method = mock(ITestNGMethod.class);
        when(method.getMethodName()).thenReturn(methodName);
        when(method.getGroups()).thenReturn(new String[0]);
        when(result.getTestClass()).thenReturn(testClass);
        when(result.getMethod()).thenReturn(method);
        when(result.getParameters()).thenReturn(parameters);
        when(result.getThrowable()).thenReturn(error);
        return result;
    }

    public static class Sample {
    }
}
