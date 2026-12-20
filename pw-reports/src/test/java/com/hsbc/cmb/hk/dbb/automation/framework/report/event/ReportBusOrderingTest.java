package com.hsbc.cmb.hk.dbb.automation.framework.report.event;

import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.CaseKind;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.LifecycleRunDispatcher;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.LifecycleRunSink;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.LifecycleRunSinkRegistry;
import com.hsbc.cmb.hk.dbb.automation.framework.report.config.PwReportsConfig;
import com.hsbc.cmb.hk.dbb.automation.framework.report.model.TestOutcome;
import com.hsbc.cmb.hk.dbb.automation.framework.report.model.TestResult;
import com.hsbc.cmb.hk.dbb.automation.framework.report.model.UserStory;
import com.hsbc.cmb.hk.dbb.automation.framework.report.sink.ReportSink;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 报告顺序确定化（{@link ReportBus#orderForReport}）——同 feature 聚合、feature 间与 feature 内均按
 * 执行时间（{@code startTime}），消除 {@code ConcurrentHashMap} hash 序导致的跨运行不稳定。
 *
 * <p>契约：输入列表不被修改；{@code startTime} 为 {@code null} 的兜底场景沉底；feature 名缺失归一为
 * {@code ""}（相邻聚合，按首场景时间参与排序）。
 */
class ReportBusOrderingTest {

    private static TestOutcome outcome(String id, String feature, String scenario, String startTime) {
        TestOutcome o = new TestOutcome();
        o.setOutcomeId(id);
        o.setName(scenario);
        o.setTitle(scenario);
        o.setUserStory(new UserStory(feature, feature, feature + ".feature"));
        o.setStartTime(startTime);
        return o;
    }

    @Test
    @DisplayName("同 feature 场景聚合：feature 间按首场景执行时间、feature 内按执行时间")
    void groupedByFeatureThenTime() {
        // 执行流（故意交错两个 feature）：F2.t1 → F1.t1 → F1.t3 → F2.t2
        List<TestOutcome> in = List.of(
                outcome("f1-3", "Feature One", "t3", "2026-10-19T10:00:03Z"),
                outcome("f2-1", "Feature Two", "t1", "2026-10-19T10:00:01Z"),
                outcome("f1-1", "Feature One", "t1", "2026-10-19T10:00:02Z"),
                outcome("f2-2", "Feature Two", "t2", "2026-10-19T10:00:04Z"));

        List<TestOutcome> ordered = ReportBus.orderForReport(in);

        // Feature Two 首场景 10:00:01 早于 Feature One 的 10:00:02 → Feature Two 整组在前，组内按时间
        assertThat(ordered).extracting(TestOutcome::getOutcomeId)
                .containsExactly("f2-1", "f2-2", "f1-1", "f1-3");
    }

    @Test
    @DisplayName("startTime 为 null 的兜底场景沉底；输入列表不被修改")
    void nullStartTimeSinksAndInputUntouched() {
        List<TestOutcome> in = new ArrayList<>();
        in.add(outcome("a", "F", "a", null));
        in.add(outcome("b", "F", "b", "2026-10-19T10:00:01Z"));
        in.add(outcome("c", "F", "c", "2026-10-19T10:00:02Z"));

        List<TestOutcome> ordered = ReportBus.orderForReport(in);

        assertThat(ordered).extracting(TestOutcome::getOutcomeId).containsExactly("b", "c", "a");
        assertThat(in).extracting(TestOutcome::getOutcomeId).containsExactly("a", "b", "c");
    }

    @Test
    @DisplayName("feature 名缺失归一为空键，相邻聚合并按首场景时间参与排序")
    void missingFeatureGrouped() {
        TestOutcome noStory = new TestOutcome();
        noStory.setOutcomeId("x");
        noStory.setName("x");
        noStory.setStartTime("2026-10-19T10:00:09Z");

        List<TestOutcome> in = List.of(noStory, outcome("y", "F", "y", "2026-10-19T10:00:01Z"));

        assertThat(ReportBus.orderForReport(in)).extracting(TestOutcome::getOutcomeId)
                .containsExactly("y", "x");
    }

    @Test
    @DisplayName("run 总线绑定：默认总线运行期替换后 case 与 run 仍写同一总线")
    void runSinkBindsBusAcrossDefaultReplacement(@TempDir Path dir) {
        ReportBus previousBus = ReportBus.getDefault();
        LifecycleRunSink previousSink = LifecycleRunSinkRegistry.get();
        ReportBus first = new ReportBus(PwReportsConfig.builder().enabled(true).outputDir(dir).build());
        ReportBus second = new ReportBus(PwReportsConfig.builder().enabled(true).outputDir(dir).build());
        try {
            ReportBus.installDefault(first);
            LifecycleRunSinkRegistry.install(new ReportBusLifecycleRunSink());
            LifecycleRunDispatcher.resetForTest();

            LifecycleRunDispatcher.startRun(CaseKind.TDD, "JUNIT5");
            ReportBus.installDefault(second);

            assertThat(ReportBusLifecycleRunSink.currentRunBus()).isSameAs(first);
            assertThat(first.currentRunScope()).isEqualTo(ReportBus.DEFAULT_RUN_SCOPE);

            LifecycleRunDispatcher.finishRun();
            assertThat(ReportBusLifecycleRunSink.currentRunBus()).isSameAs(second);
        } finally {
            LifecycleRunDispatcher.resetForTest();
            ReportBusLifecycleRunSink.resetForTest();
            LifecycleRunSinkRegistry.install(previousSink);
            ReportBus.installDefault(previousBus);
        }
    }

    @Test
    @DisplayName("L2 run 固定默认 scope：同一总线第二次 startRun 即 Failsafe rerun")
    void lifecycleSinkUsesDefaultScopeForFailsafeRerun(@TempDir Path dir) {
        ReportBus previousBus = ReportBus.getDefault();
        ReportBus bus = new ReportBus(PwReportsConfig.builder().enabled(true).outputDir(dir).build());
        try {
            ReportBus.installDefault(bus);
            ReportBusLifecycleRunSink sink = new ReportBusLifecycleRunSink();

            sink.runStarted(CaseKind.TDD, "JUNIT5");
            assertThat(bus.currentRunScope()).isEqualTo(ReportBus.DEFAULT_RUN_SCOPE);
            bus.startCase("c1", "f", "s", List.of(), "f.feature");
            bus.finishCase(bus.captureHandle(), TestResult.SUCCESS, null, 1);
            sink.runFinished();
            assertThat(bus.outcomeSnapshots()).extracting(TestOutcome::getOutcomeId)
                    .containsExactly("c1");

            sink.runStarted(CaseKind.TDD, "JUNIT5");
            assertThat(bus.currentRunScope()).isEqualTo(ReportBus.DEFAULT_RUN_SCOPE);
            assertThat(bus.outcomeSnapshots()).extracting(TestOutcome::getOutcomeId)
                    .containsExactly("c1");
            sink.runFinished();
        } finally {
            ReportBusLifecycleRunSink.resetForTest();
            ReportBus.installDefault(previousBus);
        }
    }

    @Test
    @DisplayName("部署约束：同 JVM 第二个 runner 复用默认总线时按 rerun 合并首轮会话")
    void sameBusSecondRunnerMergesAsRerun(@TempDir Path dir) {
        ReportBus previousBus = ReportBus.getDefault();
        LifecycleRunSink previousSink = LifecycleRunSinkRegistry.get();
        ReportBus bus = new ReportBus(PwReportsConfig.builder().enabled(true).outputDir(dir).build());
        try {
            ReportBus.installDefault(bus);
            LifecycleRunSinkRegistry.install(new ReportBusLifecycleRunSink());
            LifecycleRunDispatcher.resetForTest();

            LifecycleRunDispatcher.startRun(CaseKind.TDD, "JUNIT5");
            bus.startCase("c1", "f", "s", List.of(), "f.feature");
            bus.finishCase(bus.captureHandle(), TestResult.SUCCESS, null, 1);
            LifecycleRunDispatcher.finishRun();

            LifecycleRunDispatcher.startRun(CaseKind.TDD, "TESTNG");
            assertThat(bus.outcomeSnapshots()).extracting(TestOutcome::getOutcomeId)
                    .containsExactly("c1");
            LifecycleRunDispatcher.finishRun();
        } finally {
            LifecycleRunDispatcher.resetForTest();
            ReportBusLifecycleRunSink.resetForTest();
            LifecycleRunSinkRegistry.install(previousSink);
            ReportBus.installDefault(previousBus);
        }
    }

    @Test
    @DisplayName("不同 ReportBus 实例互不继承会话")
    void differentBusStartsClean(@TempDir Path dir) {
        ReportBus previousBus = ReportBus.getDefault();
        ReportBus first = new ReportBus(PwReportsConfig.builder().enabled(true).outputDir(dir).build());
        ReportBus second = new ReportBus(PwReportsConfig.builder().enabled(true).outputDir(dir).build());
        try {
            ReportBusLifecycleRunSink sink = new ReportBusLifecycleRunSink();

            ReportBus.installDefault(first);
            sink.runStarted(CaseKind.TDD, "JUNIT5");
            first.startCase("c1", "f", "s", List.of(), "f.feature");
            first.finishCase(first.captureHandle(), TestResult.SUCCESS, null, 1);
            sink.runFinished();

            ReportBus.installDefault(second);
            sink.runStarted(CaseKind.TDD, "JUNIT5");
            assertThat(second.outcomeSnapshots()).isEmpty();
            sink.runFinished();
        } finally {
            ReportBusLifecycleRunSink.resetForTest();
            ReportBus.installDefault(previousBus);
        }
    }

    @Test
    @DisplayName("run token 校验：过期 finish 不收口后来启动的 run")
    void staleRunFinishedDoesNotCloseLaterRun(@TempDir Path dir) {
        ReportBus previousBus = ReportBus.getDefault();
        ReportBus first = new ReportBus(PwReportsConfig.builder().enabled(true).outputDir(dir).build());
        ReportBus second = new ReportBus(PwReportsConfig.builder().enabled(true).outputDir(dir).build());
        AtomicInteger finishEvents = new AtomicInteger();
        try {
            ReportBus.installDefault(first);
            ReportBusLifecycleRunSink sink = new ReportBusLifecycleRunSink();
            second.registerSink(new ReportSink() {
                @Override
                public String name() {
                    return "stale-finish-test";
                }

                @Override
                public void accept(ReportEvent event) {
                    if (event instanceof RunFinishedEvent) {
                        finishEvents.incrementAndGet();
                    }
                }
            });

            sink.runStarted(1L, CaseKind.TDD, "JUNIT5");
            ReportBus.installDefault(second);
            sink.runStarted(2L, CaseKind.BDD, "CUCUMBER");
            sink.runFinished(1L);

            assertThat(finishEvents).hasValue(0);
            assertThat(second.runKind()).isEqualTo(CaseKind.BDD);

            sink.runFinished(2L);
            assertThat(finishEvents).hasValue(1);
        } finally {
            ReportBusLifecycleRunSink.resetForTest();
            ReportBus.installDefault(previousBus);
        }
    }

    @Test
    @DisplayName("run token 校验：过期身份更新不覆盖当前 run")
    void staleIdentityDoesNotOverrideCurrentRun(@TempDir Path dir) {
        ReportBus previousBus = ReportBus.getDefault();
        ReportBus first = new ReportBus(PwReportsConfig.builder().enabled(true).outputDir(dir).build());
        ReportBus second = new ReportBus(PwReportsConfig.builder().enabled(true).outputDir(dir).build());
        try {
            ReportBus.installDefault(first);
            ReportBusLifecycleRunSink sink = new ReportBusLifecycleRunSink();

            sink.runStarted(1L, CaseKind.TDD, "JUNIT5");
            ReportBus.installDefault(second);
            sink.runStarted(2L, CaseKind.BDD, "CUCUMBER");
            sink.runIdentityChanged(1L, CaseKind.TDD, "JUNIT5");

            assertThat(second.runKind()).isEqualTo(CaseKind.BDD);
            assertThat(second.runEngine()).isEqualTo("CUCUMBER");

            sink.runFinished(2L);
        } finally {
            ReportBusLifecycleRunSink.resetForTest();
            ReportBus.installDefault(previousBus);
        }
    }
}
