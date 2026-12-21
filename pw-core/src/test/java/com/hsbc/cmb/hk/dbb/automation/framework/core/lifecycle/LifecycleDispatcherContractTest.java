package com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle;

import com.hsbc.cmb.hk.dbb.automation.framework.common.assertion.SoftAssertions;
import com.hsbc.cmb.hk.dbb.automation.framework.common.cleanstate.CleanStateRegistry;
import com.hsbc.cmb.hk.dbb.automation.framework.common.cleanstate.StateResolver;
import com.hsbc.cmb.hk.dbb.automation.framework.common.context.LanguageState;
import com.hsbc.cmb.hk.dbb.automation.framework.common.result.TestResult;
import com.hsbc.cmb.hk.dbb.automation.framework.core.context.ScenarioContext;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.time.Duration;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/** L2 生命周期契约：caseId 单一来源、TDD 也绑定、幂等与故障隔离。 */
public class LifecycleDispatcherContractTest {

    private static final ZonedDateTime FIXED_TIME = ZonedDateTime.of(
            2026, 11, 1, 11, 2, 3, 0, ZoneId.of("Asia/Shanghai"));

    private record ParamRecord(String key, int value) {
    }

    private RecordingSink sink;

    @Before
    public void setUp() {
        sink = new RecordingSink();
        CleanStateRegistry.clearResolvers();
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
        CleanStateRegistry.clearResolvers();
        LifecycleEventSinkRegistry.install(null);
    }

    @Test
    public void caseIdGeneratorKeepsLegacyDigestContract() {
        String bddId = CaseIdGenerator.bdd("file:///features/login.feature", 12,
                "User logs in with valid creds", FIXED_TIME);
        assertTrue(bddId.startsWith("20261101-110203-"));
        assertEquals(80, bddId.length());
        String tdd = CaseIdGenerator.tdd("LoginTest", "login", null, FIXED_TIME);
        assertTrue(tdd.startsWith("20261101-110203-"));
        assertEquals(80, tdd.length());
        assertEquals("login", CaseIdGenerator.featureBaseName("C:\\proj\\features\\login.feature"));
        assertEquals("user-logs-in", CaseIdGenerator.slug("User Logs In!!"));

        // 逻辑键跨轮稳定：时间戳变化不得改变配对键。
        assertEquals(CaseIdGenerator.logicalBdd("file:///features/login.feature", 12, "login"),
                CaseIdGenerator.logicalBdd("file:///features/login.feature", 12, "login"));
        assertEquals(CaseIdGenerator.logicalTdd("LoginTest", "login", "2"),
                CaseIdGenerator.logicalTdd("LoginTest", "login", "2"));
        assertEquals("BDD|features/login.feature|12|login",
                CaseIdGenerator.logicalBdd("file:///features/login.feature", 12, "login"));
        assertEquals("TDD|LoginTest|login|2",
                CaseIdGenerator.logicalTdd("LoginTest", "login", "2"));
        assertEquals("TDD|LoginTest|login|", CaseIdGenerator.logicalTdd("LoginTest", "login", null));
        assertNotEquals(CaseIdGenerator.logicalTdd("LoginTest", "login", "1"),
                CaseIdGenerator.logicalTdd("LoginTest", "login", "2"));
    }

    @Test
    public void stableParameterSuffixAvoidsCollisionAndLeakage() {
        String a = CaseIdGenerator.stableParameterSuffix(new Object[]{"a-b", "c"});
        String b = CaseIdGenerator.stableParameterSuffix(new Object[]{"a", "b-c"});
        String nullValue = CaseIdGenerator.stableParameterSuffix(new Object[]{null});
        String nullText = CaseIdGenerator.stableParameterSuffix(new Object[]{"null"});
        assertNotEquals(a, b);
        assertNotEquals(nullValue, nullText);

        String secret = "Bearer super-secret-token-value";
        String hashed = CaseIdGenerator.stableParameterSuffix(new Object[]{secret});
        assertFalse(hashed.contains(secret));
        assertEquals(17, hashed.length());
        assertEquals(hashed, CaseIdGenerator.stableParameterSuffix(new Object[]{secret}));

        // 未知对象只用类名：默认 toString 里的身份 hash 不得让跨轮 logicalKey 漂移。
        assertEquals(CaseIdGenerator.stableParameterSuffix(new Object[]{new Object()}),
                CaseIdGenerator.stableParameterSuffix(new Object[]{new Object()}));
    }

    @Test
    public void complexParametersUseStructuralStableSuffix() {
        String array = CaseIdGenerator.stableParameterSuffix(new Object[]{new int[]{1, 2}});
        String list = CaseIdGenerator.stableParameterSuffix(new Object[]{List.of(1, 2)});
        String set = CaseIdGenerator.stableParameterSuffix(new Object[]{Set.of(1, 2)});
        String map = CaseIdGenerator.stableParameterSuffix(new Object[]{Map.of("k", 1)});
        String record = CaseIdGenerator.stableParameterSuffix(new Object[]{new ParamRecord("k", 1)});

        assertEquals(array, CaseIdGenerator.stableParameterSuffix(new Object[]{new int[]{1, 2}}));
        assertEquals(record, CaseIdGenerator.stableParameterSuffix(new Object[]{new ParamRecord("k", 1)}));
        assertNotEquals(array, list);
        assertNotEquals(list, set);
        assertNotEquals(map, record);
        assertFalse(record.contains("k"));
    }

    @Test
    public void nonReflectableJdkValuesKeepDistinctStableSuffixes() {
        String optionalA = CaseIdGenerator.stableParameterSuffix(new Object[]{Optional.of("a")});
        String optionalB = CaseIdGenerator.stableParameterSuffix(new Object[]{Optional.of("b")});
        String optionalEmpty = CaseIdGenerator.stableParameterSuffix(new Object[]{Optional.empty()});

        assertNotEquals(optionalA, optionalB);
        assertNotEquals(optionalA, optionalEmpty);
        assertEquals(optionalA, CaseIdGenerator.stableParameterSuffix(new Object[]{Optional.of("a")}));
        assertNotEquals(CaseIdGenerator.logicalTdd("LoginTest", "login", optionalA),
                CaseIdGenerator.logicalTdd("LoginTest", "login", optionalB));

        String oneSecond = CaseIdGenerator.stableParameterSuffix(new Object[]{Duration.ofSeconds(1)});
        String twoSeconds = CaseIdGenerator.stableParameterSuffix(new Object[]{Duration.ofSeconds(2)});

        assertNotEquals(oneSecond, twoSeconds);
        assertEquals(oneSecond, CaseIdGenerator.stableParameterSuffix(new Object[]{Duration.ofSeconds(1)}));
    }

    @Test
    public void bddLogicalKeyIncludesFullFeaturePath() {
        assertNotEquals(CaseIdGenerator.logicalBdd("features/a/login.feature", 12, "login"),
                CaseIdGenerator.logicalBdd("features/b/login.feature", 12, "login"));
    }

    @Test
    public void identityFactoriesNormalizeAndFreezeInputs() {
        CaseIdentity bdd = CaseIdentity.bdd("CUCUMBER", "file:///features/login.feature", 12, "login",
                Arrays.asList("Given login", null, "  "), Arrays.asList("@smoke", null), FIXED_TIME);
        assertEquals(CaseIdGenerator.bdd("file:///features/login.feature", 12, "login", FIXED_TIME),
                bdd.caseId());
        assertEquals("BDD|features/login.feature|12|login", bdd.logicalKey());
        assertEquals(CaseKind.BDD, bdd.kind());
        assertEquals("CUCUMBER", bdd.engine());
        assertEquals("login", bdd.feature());
        assertEquals("login", bdd.scenario());
        assertEquals(List.of("Given login"), bdd.steps());
        assertEquals(List.of("@smoke"), bdd.tags());
        assertThrows(UnsupportedOperationException.class, () -> bdd.tags().add("other"));

        CaseIdentity tdd = CaseIdentity.tdd("JUNIT5", "LoginTest", "login", "2", null, FIXED_TIME);
        assertEquals(CaseIdGenerator.tdd("LoginTest", "login", "2", FIXED_TIME), tdd.caseId());
        assertEquals("TDD|LoginTest|login|2", tdd.logicalKey());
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
        assertEquals("逻辑键不含 engine，三引擎对拍同键", junit4.logicalKey(), junit5.logicalKey());
        assertEquals(junit4.logicalKey(), testng.logicalKey());
        assertEquals(CaseKind.TDD, junit4.kind());
        assertEquals(CaseKind.TDD, junit5.kind());
        assertEquals(CaseKind.TDD, testng.kind());
        assertEquals("JUNIT4", junit4.engine());
        assertEquals("JUNIT5", junit5.engine());
        assertEquals("TESTNG", testng.engine());
    }

    @Test
    public void suffixedOutcomeIdHandleStillFinishesAndUnbindsBoundIdentity() {
        CaseIdentity id = CaseIdentity.tdd("JUNIT4", "LoginTest", "retry", null, null, FIXED_TIME);
        final int[] finishes = {0};
        final CaseIdentity[] seenAtFinish = {null};
        // 模拟 ReportBus.placeSession 对同名用例加 -2 后缀：sink 返回带后缀 outcomeId 的句柄。
        LifecycleEventSinkRegistry.install(new LifecycleEventSink() {
            @Override
            public CaseHandle caseStarted(CaseIdentity identity) {
                return CaseHandle.of(identity.caseId() + "-2", "native");
            }

            @Override
            public void caseFinished(CaseHandle handle, TestResult result, Throwable error, long durationMs) {
                finishes[0]++;
                seenAtFinish[0] = LifecycleDispatcher.currentIdentity();
            }
        });

        CaseHandle handle = LifecycleDispatcher.begin(id);
        assertEquals(id.caseId(), ScenarioContext.currentScenarioId());

        LifecycleDispatcher.finish(handle, TestResult.SUCCESS, null, 5L);

        assertEquals("带后缀句柄不得被 finish 判等逻辑跳过", 1, finishes[0]);
        assertSame("sink 回调内仍应能读到当前身份", id, seenAtFinish[0]);
        assertNull("收尾必须用绑定 id 解绑，而非带后缀 outcomeId", ScenarioContext.currentScenarioId());
        assertFalse(LifecycleDispatcher.isActive());
    }

    @Test
    public void sameCaseIdDifferentEnginesProduceIndependentEvents() {
        CaseIdentity junit4 = CaseIdentity.tdd("JUNIT4", "LoginTest", "parity", null, null, FIXED_TIME);
        CaseIdentity junit5 = CaseIdentity.tdd("JUNIT5", "LoginTest", "parity", null, null, FIXED_TIME);
        assertEquals(junit4.caseId(), junit5.caseId());

        CaseHandle h1 = LifecycleDispatcher.begin(junit4);
        LifecycleDispatcher.finish(h1, TestResult.SUCCESS, null, 0L);
        CaseHandle h2 = LifecycleDispatcher.begin(junit5);
        LifecycleDispatcher.finish(h2, TestResult.SUCCESS, null, 0L);

        assertEquals("三引擎对拍：同 caseId 不同 engine 各产出一份事件", 2, sink.starts.size());
        assertEquals(2, sink.finishes.size());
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
        assertEquals(id.logicalKey(), ScenarioContext.currentLogicalCaseKey());
        assertEquals(id.logicalKey(), LifecycleDispatcher.currentLogicalCaseKey());
        assertSame(id, LifecycleDispatcher.currentIdentity());
        assertTrue(LifecycleDispatcher.isActive());

        LifecycleDispatcher.finish(first, TestResult.SUCCESS, null, 12L);

        assertEquals(1, sink.finishes.size());
        assertSame(first, sink.finishes.get(0).handle());
        assertEquals(TestResult.SUCCESS, sink.finishes.get(0).result());
        assertEquals(12L, sink.finishes.get(0).durationMs());
        assertNull(ScenarioContext.currentScenarioId());
        assertNull("finish 后逻辑键必须解绑", ScenarioContext.currentLogicalCaseKey());
        assertNull(LifecycleDispatcher.currentLogicalCaseKey());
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
    public void finishFromForeignThreadIsIgnoredAndOwnerCanStillFinish() throws Exception {
        CaseIdentity id = CaseIdentity.tdd("JUNIT5", "T", "owner-thread", null, null, FIXED_TIME);
        CaseHandle handle = LifecycleDispatcher.begin(id);

        Thread foreign = new Thread(() ->
                LifecycleDispatcher.finish(handle, TestResult.SUCCESS, null, 0L), "foreign-finisher");
        foreign.start();
        foreign.join();

        assertEquals("外部线程 finish 不得通知消费层", 0, sink.finishes.size());
        assertTrue("外部线程 finish 不得解绑归属线程的上下文", ScenarioContext.isBound());
        assertTrue(LifecycleDispatcher.isActive());

        LifecycleDispatcher.finish(handle, TestResult.SUCCESS, null, 0L);

        assertEquals(1, sink.finishes.size());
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

    @Test
    public void scenarioContextLegacyBeginKeepsLogicalKeyEqualToExecutionId() {
        ScenarioContext.begin("legacy-case");

        assertEquals("未走 L2 时逻辑键回退执行 ID", "legacy-case",
                ScenarioContext.currentLogicalCaseKey());

        ScenarioContext.end("legacy-case");
        assertNull(ScenarioContext.currentLogicalCaseKey());
    }

    @Test
    public void inFlightSignalsReachSinkWithBoundHandleWithoutUnbinding() {
        CaseIdentity id = CaseIdentity.tdd("JUNIT5", "T", "signals", null, null, FIXED_TIME);
        CaseHandle handle = LifecycleDispatcher.begin(id);
        AssertionError failure = new AssertionError("boom");
        IllegalStateException skipped = new IllegalStateException("skip");
        IllegalStateException previous = new IllegalStateException("prev attempt");

        LifecycleDispatcher.failure(handle, failure);
        LifecycleDispatcher.skipped(handle, skipped);
        LifecycleDispatcher.retried(handle, 2, previous);

        assertEquals(1, sink.failures.size());
        assertSame(handle, sink.failures.get(0).handle());
        assertSame(failure, sink.failures.get(0).error());
        assertEquals(1, sink.skips.size());
        assertSame(skipped, sink.skips.get(0).reason());
        assertEquals(1, sink.retries.size());
        assertEquals(2, sink.retries.get(0).attempt());
        assertSame(previous, sink.retries.get(0).previousError());
        assertTrue("进行中事件不得解绑上下文", ScenarioContext.isBound());
        assertTrue(LifecycleDispatcher.isActive());

        LifecycleDispatcher.finish(handle, TestResult.SUCCESS, null, 0L);
        assertNull(ScenarioContext.currentScenarioId());
    }

    @Test
    public void signalsFromForeignThreadOrWrongHandleAreIgnored() throws Exception {
        CaseIdentity id = CaseIdentity.tdd("JUNIT5", "T", "signal-guard", null, null, FIXED_TIME);
        CaseHandle handle = LifecycleDispatcher.begin(id);
        CaseHandle wrong = CaseHandle.of(id.caseId() + "-other", null);

        LifecycleDispatcher.failure(wrong, new AssertionError("wrong handle"));
        Thread foreign = new Thread(() ->
                LifecycleDispatcher.failure(handle, new AssertionError("foreign")), "foreign-signal");
        foreign.start();
        foreign.join();

        assertEquals("错句柄与外部线程的信号都不得送达", 0, sink.failures.size());
        assertTrue(LifecycleDispatcher.isActive());
        LifecycleDispatcher.finish(handle, TestResult.SUCCESS, null, 0L);
    }

    @Test
    public void signalAfterFinishIsNoOpAndSinkFailureIsIsolated() {
        LifecycleEventSinkRegistry.install(new LifecycleEventSink() {
            @Override
            public void caseFailed(CaseHandle handle, Throwable error) {
                throw new IllegalStateException("signal sink down");
            }
        });
        CaseIdentity id = CaseIdentity.tdd("JUNIT5", "T", "signal-failure", null, null, FIXED_TIME);
        CaseHandle handle = LifecycleDispatcher.begin(id);

        LifecycleDispatcher.failure(handle, new AssertionError("sink will throw"));
        LifecycleDispatcher.finish(handle, TestResult.FAILURE, null, 1L);
        assertNull("信号 sink 异常不得泄漏上下文", ScenarioContext.currentScenarioId());

        // 收尾后再发信号：ACTIVE 已清除，必须是 no-op，不抛异常也不重复送达。
        LifecycleDispatcher.failure(handle, new AssertionError("late"));
        LifecycleDispatcher.skipped(handle, null);
        assertFalse(LifecycleDispatcher.isActive());
    }

    @Test
    public void cleanStateIsResetBetweenCasesOnSameThread() {
        MutableResolver resolver = new MutableResolver();
        CleanStateRegistry.register(resolver);

        CaseHandle first = LifecycleDispatcher.begin(
                CaseIdentity.tdd("JUNIT5", "IsolationTest", "first", List.of()));
        resolver.value = "first-case";
        LifecycleDispatcher.finish(first, TestResult.SUCCESS, null, 1L);
        assertEquals("baseline", resolver.value);
        assertTrue(resolver.resetCount.get() >= 1);

        CaseHandle second = LifecycleDispatcher.begin(
                CaseIdentity.tdd("JUNIT5", "IsolationTest", "second", List.of()));
        assertEquals("baseline", resolver.value);
        resolver.value = "second-case";
        LifecycleDispatcher.finish(second, TestResult.SUCCESS, null, 1L);
        assertEquals("baseline", resolver.value);
    }

    @Test
    public void frameworkLanguageAndSoftAssertionsAreResetAtCaseBoundary() {
        CaseHandle first = LifecycleDispatcher.begin(
                CaseIdentity.tdd("JUNIT5", "FrameworkCleanup", "first", List.of()));
        LanguageState.setLanguage("en-US");
        SoftAssertions.assertTrue(false, "unreported soft failure");
        assertEquals("en-US", LanguageState.getLanguage());
        assertTrue(SoftAssertions.hasFailures());

        LifecycleDispatcher.finish(first, TestResult.SUCCESS, null, 1L);

        assertNull("语言状态必须由 core 内置 resolver 复位", LanguageState.getLanguage());
        assertFalse("软断言必须由 core 内置 resolver 复位", SoftAssertions.hasFailures());

        CaseHandle second = LifecycleDispatcher.begin(
                CaseIdentity.tdd("JUNIT5", "FrameworkCleanup", "second", List.of()));
        assertNull(LanguageState.getLanguage());
        assertFalse(SoftAssertions.hasFailures());
        LifecycleDispatcher.finish(second, TestResult.SUCCESS, null, 1L);
    }

    @Test
    public void strictCleanStateFailsOnlyAfterCleanupCompleted() {
        System.setProperty("framework.cleanstate.strict", "true");
        try {
            CaseHandle handle = LifecycleDispatcher.begin(
                    CaseIdentity.tdd("JUNIT5", "FrameworkCleanup", "strict", List.of()));
            LanguageState.setLanguage("en-US");
            SoftAssertions.assertTrue(false, "strict residue");

            assertThrows(IllegalStateException.class,
                    () -> LifecycleDispatcher.finish(handle, TestResult.SUCCESS, null, 1L));

            assertNull("严格模式也必须完成复位", LanguageState.getLanguage());
            assertFalse("严格模式也必须完成软断言复位", SoftAssertions.hasFailures());
            assertFalse("严格模式也必须解绑活跃用例", LifecycleDispatcher.isActive());
        } finally {
            System.clearProperty("framework.cleanstate.strict");
        }
    }

    private static final class MutableResolver implements StateResolver {
        private volatile String value = "baseline";
        private final AtomicInteger resetCount = new AtomicInteger();

        @Override
        public String name() {
            return "test-mutable-state";
        }

        @Override
        public void reset() {
            value = "baseline";
            resetCount.incrementAndGet();
        }

        @Override
        public boolean isDirty() {
            return !"baseline".equals(value);
        }
    }

    private static final class RecordingSink implements LifecycleEventSink {

        private final List<CaseIdentity> starts = new ArrayList<>();
        private final List<Finish> finishes = new ArrayList<>();
        private final List<Failure> failures = new ArrayList<>();
        private final List<Skipped> skips = new ArrayList<>();
        private final List<Retried> retries = new ArrayList<>();

        @Override
        public CaseHandle caseStarted(CaseIdentity identity) {
            starts.add(identity);
            return CaseHandle.of(identity.caseId(), "native-" + identity.caseId());
        }

        @Override
        public void caseFinished(CaseHandle handle, TestResult result, Throwable error, long durationMs) {
            finishes.add(new Finish(handle, result, error, durationMs));
        }

        @Override
        public void caseFailed(CaseHandle handle, Throwable error) {
            failures.add(new Failure(handle, error));
        }

        @Override
        public void caseSkipped(CaseHandle handle, Throwable reason) {
            skips.add(new Skipped(handle, reason));
        }

        @Override
        public void caseRetried(CaseHandle handle, int attempt, Throwable previousError) {
            retries.add(new Retried(handle, attempt, previousError));
        }
    }

    private record Finish(CaseHandle handle, TestResult result, Throwable error, long durationMs) {
    }

    private record Failure(CaseHandle handle, Throwable error) {
    }

    private record Skipped(CaseHandle handle, Throwable reason) {
    }

    private record Retried(CaseHandle handle, int attempt, Throwable previousError) {
    }
}
