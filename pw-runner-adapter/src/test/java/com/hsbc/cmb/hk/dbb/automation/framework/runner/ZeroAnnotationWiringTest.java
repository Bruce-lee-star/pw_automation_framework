package com.hsbc.cmb.hk.dbb.automation.framework.runner;

import com.hsbc.cmb.hk.dbb.automation.framework.common.result.TestResult;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.CaseHandle;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.CaseIdentity;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.CaseKind;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.LifecycleEventSink;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.LifecycleEventSinkRegistry;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.LifecycleRunDispatcher;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.LifecycleRunSink;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.LifecycleRunSinkRegistry;
import com.hsbc.cmb.hk.dbb.automation.framework.runner.junit4.PwTddJUnit4Base;
import com.hsbc.cmb.hk.dbb.automation.framework.runner.testng.PwTddTestNgBase;
import com.hsbc.cmb.hk.dbb.automation.framework.runner.testng.TestNgLifecycleListener;
import com.hsbc.cmb.hk.dbb.automation.framework.runner.testng.TestNgRunListener;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.platform.engine.discovery.DiscoverySelectors;
import org.junit.platform.launcher.Launcher;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;
import org.junit.platform.launcher.listeners.SummaryGeneratingListener;
import org.testng.annotations.Listeners;
import com.hsbc.cmb.hk.dbb.automation.framework.runner.junit5.TddLifecycleExtension;
import com.hsbc.cmb.hk.dbb.automation.framework.runner.junit5.TddTestExecutionListener;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/** TDD 零注解接线：JUnit5 Platform 自动监听、JUnit4/TestNG 基类自动装配。 */
public class ZeroAnnotationWiringTest {

    private final List<CaseIdentity> started = new ArrayList<>();
    private final List<TestResult> finished = new ArrayList<>();
    private final List<String> runStarted = new ArrayList<>();
    private final List<String> runFinished = new ArrayList<>();
    private LifecycleEventSink previousEventSink;
    private LifecycleRunSink previousRunSink;

    @Before
    public void setUp() {
        TddTestExecutionListener.resetForTest();
        LifecycleRunDispatcher.resetForTest();
        started.clear();
        finished.clear();
        runStarted.clear();
        runFinished.clear();
        previousEventSink = LifecycleEventSinkRegistry.get();
        previousRunSink = LifecycleRunSinkRegistry.get();
        LifecycleEventSinkRegistry.install(new LifecycleEventSink() {
            @Override
            public CaseHandle caseStarted(CaseIdentity identity) {
                started.add(identity);
                return CaseHandle.of(identity.caseId(), null);
            }

            @Override
            public void caseFinished(CaseHandle handle, TestResult result, Throwable error, long durationMs) {
                finished.add(result);
            }
        });
        LifecycleRunSinkRegistry.install(new LifecycleRunSink() {
            @Override
            public void runStarted(CaseKind kind, String engine) {
                runStarted.add(engine);
            }

            @Override
            public void runFinished() {
                runFinished.add("finished");
            }
        });
    }

    @After
    public void tearDown() {
        TestNgLifecycleListener.clearAllRuntimeState();
        LifecycleRunDispatcher.resetForTest();
        TddTestExecutionListener.resetForTest();
        LifecycleEventSinkRegistry.install(previousEventSink);
        LifecycleRunSinkRegistry.install(previousRunSink);
    }

    @Test
    public void junit4BaseClassWiresRunAndCaseLifecycleWithoutAnnotations() {
        org.junit.runner.Result result = org.junit.runner.JUnitCore.runClasses(Junit4ZeroSample.class);

        assertTrue(result.wasSuccessful());
        assertEquals(1, started.size());
        assertEquals("JUNIT4", started.get(0).engine());
        assertEquals(List.of(TestResult.SUCCESS), finished);
        assertEquals(List.of("JUNIT4"), runStarted);
        assertEquals(1, runFinished.size());
    }

    @Test
    public void junit5PlatformListenerWiresTestAndTemplatesWithoutExtension() {
        SummaryGeneratingListener summary = new SummaryGeneratingListener();
        Launcher launcher = LauncherFactory.create();
        launcher.execute(LauncherDiscoveryRequestBuilder.request()
                .selectors(DiscoverySelectors.selectClass(Junit5ZeroSample.class))
                .build(), summary);

        assertTrue(summary.getSummary().getFailures().isEmpty());
        assertEquals(5, started.size());
        assertTrue(started.stream().allMatch(identity -> "JUNIT5".equals(identity.engine())));
        assertEquals(5, finished.size());
        assertTrue(finished.stream().allMatch(result -> result == TestResult.SUCCESS));
        assertEquals(1, runStarted.size());
        assertEquals(1, runFinished.size());
    }

    @Test
    public void junit5ExplicitExtensionStillOwnsCaseWithoutDoubleOpen() {
        SummaryGeneratingListener summary = new SummaryGeneratingListener();
        Launcher launcher = LauncherFactory.create();
        launcher.execute(LauncherDiscoveryRequestBuilder.request()
                .selectors(DiscoverySelectors.selectClass(Junit5ExplicitSample.class))
                .build(), summary);

        assertTrue(summary.getSummary().getFailures().isEmpty());
        assertEquals(1, started.size());
        assertEquals(1, finished.size());
    }

    @Test
    public void testngBaseClassInheritsFrameworkListeners() {
        Listeners listeners = TestNgZeroSample.class.getAnnotation(Listeners.class);

        assertEquals("TESTNG", TestNgLifecycleListener.ENGINE);
        assertTrue(listeners != null);
        List<Class<?>> values = Arrays.asList(listeners.value());
        assertTrue(values.contains(TestNgRunListener.class));
        assertTrue(values.contains(TestNgLifecycleListener.class));
    }

    public static class Junit4ZeroSample extends PwTddJUnit4Base {
        @Test
        public void plain() {
        }
    }

    public static class Junit5ZeroSample {
        @org.junit.jupiter.api.Test
        void plain() {
        }

        @RepeatedTest(2)
        void repeated() {
        }

        @org.junit.jupiter.params.ParameterizedTest
        @org.junit.jupiter.params.provider.ValueSource(strings = {"alpha", "beta"})
        void parameterized(String value) {
            org.junit.jupiter.api.Assertions.assertNotNull(value);
        }
    }

    @ExtendWith(TddLifecycleExtension.class)
    public static class Junit5ExplicitSample {
        @org.junit.jupiter.api.Test
        void explicit() {
        }
    }

    public static class TestNgZeroSample extends PwTddTestNgBase {
        @org.testng.annotations.Test
        public void plain() {
        }
    }
}