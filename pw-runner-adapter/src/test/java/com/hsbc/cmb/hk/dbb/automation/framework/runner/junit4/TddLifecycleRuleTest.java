package com.hsbc.cmb.hk.dbb.automation.framework.runner.junit4;

import com.hsbc.cmb.hk.dbb.automation.framework.common.result.TestResult;
import com.hsbc.cmb.hk.dbb.automation.framework.core.context.ScenarioContext;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.CaseHandle;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.CaseIdentity;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.CaseKind;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.LifecycleDispatcher;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.LifecycleEventSink;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.LifecycleEventSinkRegistry;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.Description;
import org.junit.runner.JUnitCore;
import org.junit.runner.Result;
import org.junit.runners.model.Statement;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

/**
 * TddLifecycleRule（JUnit4 L1）的对拍契约：测试体真实经 JUnit4 runner 执行，
 * 断言 L2 事件端口收到与 BDD / 手写 TDD 同口径的 CaseIdentity（kind / engine / caseId），
 * 且上下文在测试体执行期间绑定、结束后解绑，失败按 FAILURE、异常按 ERROR 归类。
 */
public class TddLifecycleRuleTest {

    private final List<CaseIdentity> started = new ArrayList<>();
    private final List<Finished> finished = new ArrayList<>();
    private final List<Throwable> failureSignals = new ArrayList<>();
    private final List<Throwable> skipSignals = new ArrayList<>();
    private LifecycleEventSink previous;

    private record Finished(String caseId, TestResult result, Throwable error, boolean boundAtFinish) {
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
                finished.add(new Finished(handle.caseId(), result, error, ScenarioContext.isBound()));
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
    public void junit4RuleDrivesL2WithTddIdentityAndCleansContext() {
        Result run = JUnitCore.runClasses(PassingCase.class);

        assertTrue("测试体应正常通过", run.wasSuccessful());
        assertEquals(1, started.size());
        CaseIdentity identity = started.get(0);
        assertEquals(CaseKind.TDD, identity.kind());
        assertEquals(TddLifecycleRule.ENGINE, identity.engine());
        assertEquals(PassingCase.class.getName(), identity.feature());
        assertEquals("passingTest", identity.scenario());
        assertTrue("caseId 应由 L2 生成（时间戳-哈希）",
                identity.caseId().matches("\\d{8}-\\d{6}-[0-9a-f]{64}"));

        assertEquals(1, finished.size());
        assertEquals(identity.caseId(), finished.get(0).caseId());
        assertEquals(TestResult.SUCCESS, finished.get(0).result());
        assertTrue("finish 时上下文仍归属本用例", finished.get(0).boundAtFinish());
        assertFalse("结束后上下文应解绑", ScenarioContext.isBound());
    }

    @Test
    public void assertionFailureIsClassifiedAsFailureAndRethrown() {
        Result run = JUnitCore.runClasses(FailingCase.class);

        assertEquals("断言失败仍应向 JUnit 报告失败", 1, run.getFailureCount());
        assertEquals(1, finished.size());
        assertEquals(TestResult.FAILURE, finished.get(0).result());
        assertNotNull(finished.get(0).error());
        assertEquals("失败当刻应发一次失败事件", 1, failureSignals.size());
        assertSame(finished.get(0).error(), failureSignals.get(0));
        assertTrue(skipSignals.isEmpty());
        assertFalse(ScenarioContext.isBound());
    }

    @Test
    public void unexpectedExceptionIsClassifiedAsError() {
        Result run = JUnitCore.runClasses(ErrorCase.class);

        assertEquals("异常仍应向 JUnit 报告失败", 1, run.getFailureCount());
        assertEquals(1, finished.size());
        assertEquals(TestResult.ERROR, finished.get(0).result());
        assertSame(finished.get(0).error(), failureSignals.get(0));
        assertFalse(ScenarioContext.isBound());
    }

    @Test
    public void assumptionViolationIsClassifiedAsSkippedNotError() {
        Result run = JUnitCore.runClasses(SkippedCase.class);

        assertEquals("JUnit 应把 Assume 失败当跳过而非失败", 0, run.getFailureCount());
        assertEquals("跳过仍应记为一次执行", 1, run.getRunCount());
        assertEquals(1, finished.size());
        assertEquals(TestResult.SKIPPED, finished.get(0).result());
        assertNotNull(finished.get(0).error());
        assertEquals("跳过应发跳过事件而非失败事件", 1, skipSignals.size());
        assertSame(finished.get(0).error(), skipSignals.get(0));
        assertTrue(failureSignals.isEmpty());
        assertFalse(ScenarioContext.isBound());
    }

    @Test
    public void appliesRuleDirectlyForParityCheck() throws Throwable {
        // 不经 runner 直接套用 Rule，验证 L1 只做「何时调契约」这一件事。
        TddLifecycleRule rule = new TddLifecycleRule();
        Description description = Description.createTestDescription("ParityClass", "parityMethod");
        boolean[] bodyRan = {false};
        Statement statement = new Statement() {
            @Override
            public void evaluate() {
                bodyRan[0] = true;
                assertEquals("测试体内应已绑定 L2 用例",
                        LifecycleDispatcher.currentCaseId(), started.get(0).caseId());
            }
        };

        rule.apply(statement, description).evaluate();

        assertTrue(bodyRan[0]);
        assertEquals(1, started.size());
        assertEquals("ParityClass", started.get(0).feature());
        assertEquals("parityMethod", started.get(0).scenario());
        assertEquals(TestResult.SUCCESS, finished.get(0).result());
    }

    /** 真实 JUnit4 测试体：经 @Rule 驱动 L2。 */
    public static class PassingCase {
        @org.junit.Rule
        public TddLifecycleRule lifecycle = new TddLifecycleRule();

        @Test
        public void passingTest() {
            assertTrue(true);
        }
    }

    public static class FailingCase {
        @org.junit.Rule
        public TddLifecycleRule lifecycle = new TddLifecycleRule();

        @Test
        public void failingTest() {
            org.junit.Assert.fail("intentional assertion failure");
        }
    }

    public static class ErrorCase {
        @org.junit.Rule
        public TddLifecycleRule lifecycle = new TddLifecycleRule();

        @Test
        public void errorTest() {
            throw new IllegalStateException("intentional error");
        }
    }

    public static class SkippedCase {
        @org.junit.Rule
        public TddLifecycleRule lifecycle = new TddLifecycleRule();

        @Test
        public void skippedTest() {
            org.junit.Assume.assumeTrue("intentional skip", false);
        }
    }
}
