package com.hsbc.cmb.hk.dbb.automation.framework.report.event;

import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.CaseHandle;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.LifecycleEventSink;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.LifecycleEventSinkRegistry;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.LifecycleRunDispatcher;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.LifecycleRunSink;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.LifecycleRunSinkRegistry;
import com.hsbc.cmb.hk.dbb.automation.framework.report.config.PwReportsConfig;
import com.hsbc.cmb.hk.dbb.automation.framework.runner.junit4.TddLifecycleRule;
import com.hsbc.cmb.hk.dbb.automation.framework.runner.junit4.TddRunListener;
import com.hsbc.cmb.hk.dbb.automation.framework.runner.junit5.TddLifecycleExtension;
import com.hsbc.cmb.hk.dbb.automation.framework.runner.testng.TestNgLifecycleListener;
import com.hsbc.cmb.hk.dbb.automation.framework.runner.testng.TestNgRunListener;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.platform.engine.discovery.DiscoverySelectors;
import org.junit.platform.launcher.Launcher;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;
import org.testng.IRetryAnalyzer;
import org.testng.ITestResult;
import org.testng.TestNG;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/** TDD 三引擎单跑必须经 run 级生命周期生成完整聚合报告。 */
class TddRunLifecycleE2ETest {

    @TempDir
    Path dir;

    private ReportBus previousBus;
    private LifecycleEventSink previousEventSink;
    private LifecycleRunSink previousRunSink;

    @BeforeEach
    void setUp() {
        previousBus = ReportBus.getDefault();
        ReportBus.installDefault(new ReportBus(PwReportsConfig.builder().outputDir(dir).build()));
        previousEventSink = LifecycleEventSinkRegistry.get();
        previousRunSink = LifecycleRunSinkRegistry.get();
        LifecycleEventSinkRegistry.install(new ReportBusLifecycleEventSink());
        LifecycleRunSinkRegistry.install(new ReportBusLifecycleRunSink());
        LifecycleRunDispatcher.resetForTest();
    }

    @AfterEach
    void tearDown() {
        LifecycleRunDispatcher.resetForTest();
        LifecycleEventSinkRegistry.install(previousEventSink);
        LifecycleRunSinkRegistry.install(previousRunSink);
        ReportBus.installDefault(previousBus);
    }

    @Test
    void junit4SingleRunWritesAggregatedReport() {
        org.junit.runner.JUnitCore core = new org.junit.runner.JUnitCore();
        core.addListener(new TddRunListener());

        core.run(JUnit4Sample.class);

        assertAggregatedReport();
    }

    @Test
    void junit5SingleRunWritesAggregatedReport() {
        Launcher launcher = LauncherFactory.create();
        launcher.execute(LauncherDiscoveryRequestBuilder.request()
                .selectors(DiscoverySelectors.selectClass(JUnit5Sample.class))
                .build());

        assertAggregatedReport();
    }

    @Test
    void testngSingleRunWritesAggregatedReport() {
        TestNG testng = new TestNG();
        testng.setUseDefaultListeners(false);
        testng.setVerbose(0);
        testng.addListener(new TestNgRunListener());
        testng.addListener(new TestNgLifecycleListener());
        testng.setTestClasses(new Class<?>[]{TestNgSample.class});

        testng.run();

        assertAggregatedReport();
    }

    @Test
    void testngRealRetryAnalyzerEmitsRetriedSignal() {
        AtomicInteger retries = new AtomicInteger();
        LifecycleEventSink before = LifecycleEventSinkRegistry.get();
        LifecycleEventSinkRegistry.install(new LifecycleEventSink() {
            @Override
            public void caseRetried(CaseHandle handle, int attempt, Throwable previousError) {
                retries.incrementAndGet();
            }
        });
        try {
            TestNgRetrySample.ATTEMPTS.set(0);
            TestNG testng = new TestNG();
            testng.setUseDefaultListeners(false);
            testng.setVerbose(0);
            testng.addListener(new TestNgRunListener());
            testng.addListener(new TestNgLifecycleListener());
            testng.setTestClasses(new Class<?>[]{TestNgRetrySample.class});

            testng.run();

            assertThat(retries.get()).isEqualTo(1);
        } finally {
            LifecycleEventSinkRegistry.install(before);
        }
    }

    private void assertAggregatedReport() {
        assertThat(dir.resolve("index.html")).exists();
        assertThat(dir.resolve("pw-summary.json")).exists();
        assertThat(perCaseJson()).isTrue();
    }

    private boolean perCaseJson() {
        try (Stream<Path> paths = Files.walk(dir)) {
            return paths.anyMatch(path -> path.getFileName().toString().endsWith(".json")
                    && !"pw-summary.json".equals(path.getFileName().toString()));
        } catch (IOException e) {
            throw new IllegalStateException("cannot scan report dir", e);
        }
    }

    public static class JUnit4Sample {
        @org.junit.Rule
        public TddLifecycleRule lifecycle = new TddLifecycleRule();

        @org.junit.Test
        public void tddCase() {
        }
    }

    @org.junit.jupiter.api.extension.ExtendWith(TddLifecycleExtension.class)
    public static class JUnit5Sample {
        @org.junit.jupiter.api.Test
        void tddCase() {
        }
    }

    public static class TestNgSample {
        @org.testng.annotations.Test
        public void tddCase() {
        }
    }

    public static class TestNgRetrySample {
        static final AtomicInteger ATTEMPTS = new AtomicInteger();

        @org.testng.annotations.Test(retryAnalyzer = OnceRetryAnalyzer.class)
        public void flakyCase() {
            if (ATTEMPTS.getAndIncrement() == 0) {
                throw new AssertionError("first attempt failed");
            }
        }
    }

    public static class OnceRetryAnalyzer implements IRetryAnalyzer {
        private int count;

        @Override
        public boolean retry(ITestResult result) {
            return count++ == 0;
        }
    }
}
