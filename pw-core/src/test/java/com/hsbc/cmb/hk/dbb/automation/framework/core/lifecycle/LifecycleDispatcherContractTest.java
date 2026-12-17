package com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle;

import com.hsbc.cmb.hk.dbb.automation.framework.common.result.TestResult;
import com.hsbc.cmb.hk.dbb.automation.framework.core.context.ScenarioContext;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/** L2 生命周期契约：caseId 单一来源、TDD 也绑定、幂等与故障隔离。 */
public class LifecycleDispatcherContractTest {

    private static final ZonedDateTime FIXED_TIME = ZonedDateTime.of(
            2026, 11, 1, 11, 2, 3, 0, ZoneId.of("Asia/Shanghai"));

    private RecordingSink sink;

    @Before
    public void setUp() {
        sink = new RecordingSink();
        ScenarioContext.resetAll();
        LifecycleEventSinkRegistry.install(sink);
    }

    @After
    public void tearDown() {
        if (LifecycleDispatcher.isActive()) {
            String caseId = LifecycleDispatcher.currentCaseId();
            LifecycleDispatcher.finish(CaseHandle.of(caseId, null), TestResult.UNKNOWN, null, 0L);
        }
        ScenarioContext.resetAll();
        LifecycleEventSinkRegistry.install(null);
    }

    @Test
    public void caseIdGeneratorKeepsLegacyDigestContract() {
        assertEquals("20261101-110203-68cc79b4716900b47917a4f89587c721e03b00341289e78395e7910cf974e03b",
                CaseIdGenerator.bdd("file:///features/login.feature", 12,
                        "User logs in with valid creds", FIXED_TIME));
        String tdd = CaseIdGenerator.tdd("LoginTest", "login", null, FIXED_TIME);
        assertTrue(tdd.startsWith("20261101-110203-"));
        assertEquals(80, tdd.length());
        assertEquals("login", CaseIdGenerator.featureBaseName("C:\\proj\\features\\login.feature"));
        assertEquals("user-logs-in", CaseIdGenerator.slug("User Logs In!!"));
    }

    @Test
    public void identityFactoriesNormalizeAndFreezeInputs() {
        CaseIdentity bdd = CaseIdentity.bdd("CUCUMBER", "file:///features/login.feature", 12, "login",
                Arrays.asList("Given login", null, "  "), Arrays.asList("@smoke", null), FIXED_TIME);
        assertEquals(CaseIdGenerator.bdd("file:///features/login.feature", 12, "login", FIXED_TIME),
                bdd.caseId());
        assertEquals(CaseKind.BDD, bdd.kind());
        assertEquals("CUCUMBER", bdd.engine());
        assertEquals("login", bdd.feature());
        assertEquals("login", bdd.scenario());
        assertEquals(List.of("Given login"), bdd.steps());
        assertEquals(List.of("@smoke"), bdd.tags());
        assertThrows(UnsupportedOperationException.class, () -> bdd.tags().add("other"));

        CaseIdentity tdd = CaseIdentity.tdd("JUNIT5", "LoginTest", "login", "2", null, FIXED_TIME);
        assertEquals(CaseIdGenerator.tdd("LoginTest", "login", "2", FIXED_TIME), tdd.caseId());
        assertEquals(CaseKind.TDD, tdd.kind());
        assertEquals("LoginTest", tdd.feature());
        assertEquals("login", tdd.scenario());
        assertTrue(tdd.steps().isEmpty());
        assertEquals("UNKNOWN", CaseIdentity.tdd("", "T", "m", null).engine());
    }

    @Test
    public void tddIdentityIsEngineAgnosticForParityAcrossEngines() {
        // 三引擎对拍：caseId 由类名+方法名+参数+时间唯一决定，与 engine 无关；
        // 因此未来 JUnit5 / TestNG 的 L1 适配器无需改 L2 即可产出等价 caseId。
        CaseIdentity junit4 = CaseIdentity.tdd("JUNIT4", "LoginTest", "login", null, null, FIXED_TIME);
        CaseIdentity junit5 = CaseIdentity.tdd("JUNIT5", "LoginTest", "login", null, null, FIXED_TIME);
        CaseIdentity testng = CaseIdentity.tdd("TESTNG", "LoginTest", "login", null, null, FIXED_TIME);

        assertEquals(junit4.caseId(), junit5.caseId());
        assertEquals(junit4.caseId(), testng.caseId());
        assertEquals(CaseKind.TDD, junit4.kind());
        assertEquals(CaseKind.TDD, junit5.kind());
        assertEquals(CaseKind.TDD, testng.kind());
        assertEquals("JUNIT4", junit4.engine());
        assertEquals("JUNIT5", junit5.engine());
        assertEquals("TESTNG", testng.engine());
    }

    @Test
    public void beginIsIdempotentAndFinishUnbindsBothTrackers() {
        CaseIdentity id = CaseIdentity.tdd("JUNIT5", "LoginTest", "login", null, null, FIXED_TIME);

        CaseHandle first = LifecycleDispatcher.begin(id);
        CaseHandle second = LifecycleDispatcher.begin(id);

        assertSame(first, second);
        assertEquals(1, sink.starts.size());
        assertEquals(id.caseId(), ScenarioContext.currentScenarioId());
        assertEquals(id.caseId(), LifecycleDispatcher.currentCaseId());
        assertTrue(LifecycleDispatcher.isActive());

        LifecycleDispatcher.finish(first, TestResult.SUCCESS, null, 12L);

        assertEquals(1, sink.finishes.size());
        assertSame(first, sink.finishes.get(0).handle());
        assertEquals(TestResult.SUCCESS, sink.finishes.get(0).result());
        assertEquals(12L, sink.finishes.get(0).durationMs());
        assertNull(ScenarioContext.currentScenarioId());
        assertFalse(LifecycleDispatcher.isActive());

        LifecycleDispatcher.finish(first, TestResult.SUCCESS, null, 12L);
        assertEquals("finish 必须幂等", 1, sink.finishes.size());
    }

    @Test
    public void sameThreadReentryClosesPreviousCaseBeforeBindingNext() {
        CaseIdentity firstId = CaseIdentity.tdd("JUNIT5", "T", "one", null, null, FIXED_TIME);
        CaseIdentity secondId = CaseIdentity.tdd("JUNIT5", "T", "two", null, null, FIXED_TIME);

        LifecycleDispatcher.begin(firstId);
        CaseHandle second = LifecycleDispatcher.begin(secondId);

        assertEquals(2, sink.starts.size());
        assertEquals(1, sink.finishes.size());
        assertEquals(firstId.caseId(), sink.finishes.get(0).handle().caseId());
        assertEquals(secondId.caseId(), ScenarioContext.currentScenarioId());

        LifecycleDispatcher.finish(second, TestResult.SUCCESS, null, 0L);
        assertEquals(2, sink.finishes.size());
        assertNull(ScenarioContext.currentScenarioId());
    }

    @Test
    public void sinkFailureDoesNotBreakBindingOrCleanup() {
        LifecycleEventSinkRegistry.install(new LifecycleEventSink() {
            @Override
            public CaseHandle caseStarted(CaseIdentity identity) {
                throw new IllegalStateException("start sink down");
            }

            @Override
            public void caseFinished(CaseHandle handle, TestResult result, Throwable error, long durationMs) {
                throw new IllegalStateException("finish sink down");
            }
        });
        CaseIdentity id = CaseIdentity.tdd("JUNIT5", "T", "sink-failure", null, null, FIXED_TIME);

        CaseHandle handle = LifecycleDispatcher.begin(id);
        assertNotNull(handle);
        assertEquals(id.caseId(), ScenarioContext.currentScenarioId());

        LifecycleDispatcher.finish(handle, TestResult.FAILURE, null, 1L);
        assertNull("消费层异常不得泄漏上下文", ScenarioContext.currentScenarioId());
        assertFalse(LifecycleDispatcher.isActive());
    }

    private static final class RecordingSink implements LifecycleEventSink {

        private final List<CaseIdentity> starts = new ArrayList<>();
        private final List<Finish> finishes = new ArrayList<>();

        @Override
        public CaseHandle caseStarted(CaseIdentity identity) {
            starts.add(identity);
            return CaseHandle.of(identity.caseId(), "native-" + identity.caseId());
        }

        @Override
        public void caseFinished(CaseHandle handle, TestResult result, Throwable error, long durationMs) {
            finishes.add(new Finish(handle, result, error, durationMs));
        }
    }

    private record Finish(CaseHandle handle, TestResult result, Throwable error, long durationMs) {
    }
}
