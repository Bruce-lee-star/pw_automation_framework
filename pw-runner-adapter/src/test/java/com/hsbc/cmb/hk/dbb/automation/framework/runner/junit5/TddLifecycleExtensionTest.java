package com.hsbc.cmb.hk.dbb.automation.framework.runner.junit5;

import com.hsbc.cmb.hk.dbb.automation.framework.common.result.TestResult;
import com.hsbc.cmb.hk.dbb.automation.framework.core.context.ScenarioContext;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.CaseHandle;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.CaseIdentity;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.CaseKind;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.LifecycleDispatcher;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.LifecycleEventSink;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.LifecycleEventSinkRegistry;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.InvocationInterceptor;
import org.junit.jupiter.api.extension.ReflectiveInvocationContext;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.platform.engine.discovery.DiscoverySelectors;
import org.junit.platform.launcher.Launcher;
import org.junit.platform.launcher.LauncherDiscoveryRequest;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;
import org.junit.platform.launcher.listeners.SummaryGeneratingListener;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.opentest4j.TestAbortedException;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** JUnit5 薄适配器的对拍契约：方法调用翻译为 L2 的 begin/finish + failure/skip 事件。 */
public class TddLifecycleExtensionTest {

    private final List<CaseIdentity> started = new ArrayList<>();
    private final List<Finished> finished = new ArrayList<>();
    private final List<Throwable> failureSignals = new ArrayList<>();
    private final List<Throwable> skipSignals = new ArrayList<>();
    private LifecycleEventSink previous;

    private record Finished(CaseHandle handle, TestResult result, Throwable error, boolean boundAtFinish) {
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
        });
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
    public void passingMethodDrivesL2WithJunit5TddIdentity() throws Throwable {
        run(() -> {
        });

        assertEquals(1, started.size());
        CaseIdentity identity = started.get(0);
        assertEquals(CaseKind.TDD, identity.kind());
        assertEquals(TddLifecycleExtension.ENGINE, identity.engine());
        assertEquals(Sample.class.getName(), identity.feature());
        assertEquals("passing", identity.scenario());
        assertTrue(identity.caseId().matches("\\d{8}-\\d{6}-[0-9a-f]{64}"));

        assertEquals(1, finished.size());
        assertEquals(TestResult.SUCCESS, finished.get(0).result());
        assertTrue("finish 时上下文仍绑定", finished.get(0).boundAtFinish());
        assertFalse(ScenarioContext.isBound());
        assertTrue(failureSignals.isEmpty());
        assertTrue(skipSignals.isEmpty());
    }

    @Test
    public void assertionErrorIsFailureAndRethrown() throws Throwable {
        AssertionError error = new AssertionError("boom");
        try {
            run(() -> {
                throw error;
            });
            fail("断言异常应重抛");
        } catch (AssertionError actual) {
            assertSame(error, actual);
        }
        assertEquals(TestResult.FAILURE, finished.get(0).result());
        assertEquals(1, failureSignals.size());
        assertSame(error, failureSignals.get(0));
        assertTrue(skipSignals.isEmpty());
    }

    @Test
    public void unexpectedExceptionIsError() throws Throwable {
        try {
            run(() -> {
                throw new IllegalStateException("error");
            });
            fail("异常应重抛");
        } catch (IllegalStateException expected) {
            // expected
        }
        assertEquals(TestResult.ERROR, finished.get(0).result());
        assertEquals(1, failureSignals.size());
    }

    @Test
    public void testAbortedIsSkippedNotError() throws Throwable {
        TestAbortedException aborted = new TestAbortedException("skip me");
        try {
            run(() -> {
                throw aborted;
            });
            fail("跳过异常应重抛");
        } catch (TestAbortedException actual) {
            assertSame(aborted, actual);
        }
        assertEquals(TestResult.SKIPPED, finished.get(0).result());
        assertEquals(1, skipSignals.size());
        assertSame(aborted, skipSignals.get(0));
        assertTrue(failureSignals.isEmpty());
    }

    @Test
    public void parameterizedMethodUsesStableArgumentSuffix() throws Throwable {
        runWithArguments(() -> {
        }, "alpha", 2);

        assertEquals(1, started.size());
        String suffix = started.get(0).logicalKey().split("\\|")[3];
        assertEquals(17, suffix.length());
        assertFalse(started.get(0).logicalKey().contains("alpha"));
    }

    @Test
    public void parameterizedTestThroughRealEngineDrivesL2Events() {
        executeJunit5(ParameterizedSample.class, "parameterized", "java.lang.String");

        assertEquals(2, started.size());
        assertEquals(2, finished.size());
        assertTrue(started.get(0).logicalKey().split("\\|")[3].startsWith("invocation-1-"));
        assertTrue(started.get(1).logicalKey().split("\\|")[3].startsWith("invocation-2-"));
        for (CaseIdentity identity : started) {
            assertTrue(identity.caseId().matches("\\d{8}-\\d{6}-[0-9a-f]{64}"));
            assertEquals(CaseKind.TDD, identity.kind());
            assertEquals(TddLifecycleExtension.ENGINE, identity.engine());
        }
        assertFalse(ScenarioContext.isBound());
    }

    @Test
    public void repeatedTestThroughRealEngineDrivesL2Events() {
        executeJunit5(RepeatedSample.class, "repeated", "");

        assertEquals(2, started.size());
        assertEquals(2, finished.size());
        assertEquals("invocation-1", started.get(0).logicalKey().split("\\|")[3]);
        assertEquals("invocation-2", started.get(1).logicalKey().split("\\|")[3]);
        assertFalse(ScenarioContext.isBound());
    }

    private void executeJunit5(Class<?> testClass, String methodName, String parameterTypes) {
        LauncherDiscoveryRequest request = LauncherDiscoveryRequestBuilder.request()
                .selectors(DiscoverySelectors.selectMethod(testClass, methodName, parameterTypes))
                .build();
        Launcher launcher = LauncherFactory.create();
        SummaryGeneratingListener listener = new SummaryGeneratingListener();
        launcher.execute(request, listener);
        StringWriter failures = new StringWriter();
        listener.getSummary().printFailuresTo(new PrintWriter(failures));
        assertTrue("JUnit5 执行失败: " + failures,
                listener.getSummary().getFailures().isEmpty());
    }

    /** 直接驱动 InvocationInterceptor，避免依赖 JUnit5 引擎；body 抛出的异常原样由 proceed 传出。 */
    private void run(ThrowingBody body) throws Throwable {
        runWithArguments(body);
    }

    @SuppressWarnings("unchecked")
    private void runWithArguments(ThrowingBody body, Object... arguments) throws Throwable {
        Method method = Sample.class.getMethod("passing");

        ReflectiveInvocationContext<Method> ctx = mock(ReflectiveInvocationContext.class);
        doReturn(Sample.class).when(ctx).getTargetClass();
        when(ctx.getExecutable()).thenReturn(method);
        when(ctx.getArguments()).thenReturn(List.of(arguments));

        ExtensionContext extensionContext = mock(ExtensionContext.class);
        doReturn(Sample.class).when(extensionContext).getRequiredTestClass();
        when(extensionContext.getTags()).thenReturn(new LinkedHashSet<>());

        InvocationInterceptor.Invocation<Void> invocation = () -> {
            body.run();
            return null;
        };
        new TddLifecycleExtension().interceptTestMethod(invocation, ctx, extensionContext);
    }

    @FunctionalInterface
    private interface ThrowingBody {
        void run() throws Throwable;
    }

    public static class Sample {
        public void passing() {
        }
    }

    @ExtendWith(TddLifecycleExtension.class)
    public static class ParameterizedSample {
        @ParameterizedTest
        @ValueSource(strings = {"alpha", "beta"})
        public void parameterized(String value) {
            org.junit.jupiter.api.Assertions.assertNotNull(value);
        }
    }

    @ExtendWith(TddLifecycleExtension.class)
    public static class RepeatedSample {
        @RepeatedTest(2)
        public void repeated() {
        }
    }
}
