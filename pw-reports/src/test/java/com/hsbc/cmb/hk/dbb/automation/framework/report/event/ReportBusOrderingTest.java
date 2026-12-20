package com.hsbc.cmb.hk.dbb.automation.framework.report.event;

import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.CaseKind;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.LifecycleRunDispatcher;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.LifecycleRunSink;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.LifecycleRunSinkRegistry;
import com.hsbc.cmb.hk.dbb.automation.framework.report.config.PwReportsConfig;
import com.hsbc.cmb.hk.dbb.automation.framework.report.model.TestOutcome;
import com.hsbc.cmb.hk.dbb.automation.framework.report.model.TestResult;
import com.hsbc.cmb.hk.dbb.automation.framework.report.model.UserStory;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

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
            assertThat(first.currentRunScope()).startsWith("auto:JUNIT5:");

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
    @DisplayName("自动 run scope 包含引擎与实例标识，独立 runner 不继承会话")
    void automaticRunScopeIsEngineAndInstanceSpecific(@TempDir Path dir) {
        String savedScope = System.getProperty(ReportBus.RUN_SCOPE_PROPERTY);
        ReportBus previousBus = ReportBus.getDefault();
        System.clearProperty(ReportBus.RUN_SCOPE_PROPERTY);
        ReportBus first = new ReportBus(PwReportsConfig.builder().enabled(true).outputDir(dir).build());
        ReportBus second = new ReportBus(PwReportsConfig.builder().enabled(true).outputDir(dir).build());
        try {
            ReportBusLifecycleRunSink sink = new ReportBusLifecycleRunSink();

            ReportBus.installDefault(first);
            sink.runStarted(CaseKind.TDD, "JUNIT5");
            String firstScope = first.currentRunScope();
            sink.runFinished();

            ReportBus.installDefault(second);
            sink.runStarted(CaseKind.BDD, "CUCUMBER");
            String secondScope = second.currentRunScope();
            sink.runFinished();

            assertThat(firstScope).startsWith("auto:JUNIT5:");
            assertThat(secondScope).startsWith("auto:CUCUMBER:");
            assertThat(firstScope).isNotEqualTo(secondScope);
        } finally {
            ReportBusLifecycleRunSink.resetForTest();
            ReportBus.installDefault(previousBus);
            if (savedScope == null) {
                System.clearProperty(ReportBus.RUN_SCOPE_PROPERTY);
            } else {
                System.setProperty(ReportBus.RUN_SCOPE_PROPERTY, savedScope);
            }
        }
    }

    @Test
    @DisplayName("run scope 决定 rerun：不同 runner 干净起步，同 scope 才继承首轮会话")
    void runScopeControlsRerunInheritance(@TempDir Path dir) {
        ReportBus bus = new ReportBus(PwReportsConfig.builder().enabled(true).outputDir(dir).build());
        bus.startRun("runner-a");
        bus.startCase("c1", "f", "s", List.of(), "f.feature");
        bus.finishCase(bus.captureHandle(), TestResult.SUCCESS, null, 1);
        bus.finishRun();

        bus.startRun("runner-b");
        assertThat(bus.currentRunScope()).isEqualTo("runner-b");
        assertThat(bus.outcomeSnapshots()).isEmpty();

        bus.startCase("c2", "f", "s2", List.of(), "f.feature");
        bus.finishCase(bus.captureHandle(), TestResult.SUCCESS, null, 1);
        bus.finishRun();

        bus.startRun("runner-b");
        assertThat(bus.outcomeSnapshots()).extracting(TestOutcome::getOutcomeId)
                .containsExactly("c2");
    }
}
