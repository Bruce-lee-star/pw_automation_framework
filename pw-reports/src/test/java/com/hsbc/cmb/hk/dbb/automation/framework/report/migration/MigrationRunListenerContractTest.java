package com.hsbc.cmb.hk.dbb.automation.framework.report.migration;

import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.CaseKind;
import com.hsbc.cmb.hk.dbb.automation.framework.report.config.PwReportsConfig;
import com.hsbc.cmb.hk.dbb.automation.framework.report.event.CaseSignalEvent;
import com.hsbc.cmb.hk.dbb.automation.framework.report.event.CaseStartedEvent;
import com.hsbc.cmb.hk.dbb.automation.framework.report.event.ReportBus;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** 运行级监听器必须把 L2 的 kind/engine 与 canonical/outcome 双身份带到迁移快照。 */
class MigrationRunListenerContractTest {

    @Test
    @DisplayName("CaseStartedEvent 的 kind/engine 写入 CaseMeta")
    void caseMetaCarriesL2Identity() {
        MigrationRunListener listener = new MigrationRunListener();
        listener.onRunStarted();

        listener.accept(new CaseStartedEvent("case-1", "login", "TDD case", CaseKind.TDD, "JUNIT5"));
        listener.accept(new CaseStartedEvent("legacy-case", "login", "BDD case"));

        MigrationRunListener.CaseMeta l2 = listener.cases().get("case-1");
        assertThat(l2).isNotNull();
        assertThat(l2.caseKind()).isEqualTo("TDD");
        assertThat(l2.caseEngine()).isEqualTo("JUNIT5");
        assertThat(l2.canonicalCaseId()).isEqualTo("case-1");

        MigrationRunListener.CaseMeta legacy = listener.cases().get("legacy-case");
        assertThat(legacy).isNotNull();
        assertThat(legacy.caseKind()).isEmpty();
        assertThat(legacy.caseEngine()).isEmpty();
    }

    @Test
    @DisplayName("同秒冲突：canonicalCaseId 可回查最近一次带后缀的 outcomeId")
    void canonicalLookupUsesLatestOutcome() {
        MigrationRunListener listener = new MigrationRunListener();
        listener.onRunStarted();
        listener.accept(new CaseStartedEvent("case-1", "f", "TDD case", CaseKind.TDD, "JUNIT5", "case-1"));
        listener.accept(new CaseStartedEvent("case-1-2", "f", "TDD case", CaseKind.TDD, "JUNIT5", "case-1"));

        MigrationRunListener.CaseMeta meta = listener.lookup("case-1");
        assertThat(meta).isNotNull();
        assertThat(meta.outcomeId()).isEqualTo("case-1-2");
        assertThat(listener.lookup("case-1-2")).isSameAs(meta);
    }

    @Test
    @DisplayName("rerun 不清空首轮 case 元数据，按 outcomeId 覆盖更新")
    void rerunKeepsFirstRoundCases() {
        MigrationRunListener listener = new MigrationRunListener();
        listener.onRunStarted(false);
        listener.accept(new CaseStartedEvent("case-a", "f", "first", CaseKind.TDD, "JUNIT5"));
        listener.onRunStarted(true);
        listener.accept(new CaseStartedEvent("case-b", "f", "retried", CaseKind.TDD, "JUNIT5"));

        assertThat(listener.cases()).containsKeys("case-a", "case-b");
    }

    @Test
    @DisplayName("rerun 保留首轮 runStartedAt，cases 按 startedAt/outcomeId 稳定排序")
    void rerunKeepsFirstStartTimeAndCasesAreOrdered() throws Exception {
        MigrationRunListener listener = new MigrationRunListener();
        listener.onRunStarted(false);
        Field started = MigrationRunListener.class.getDeclaredField("runStartedAt");
        started.setAccessible(true);
        started.set(listener, "FIRST-RUN");

        listener.onRunStarted(true);
        assertThat(listener.runStartedAt()).isEqualTo("FIRST-RUN");

        listener.accept(new CaseStartedEvent("z-case", "f", "z", CaseKind.TDD, "JUNIT5"));
        listener.accept(new CaseStartedEvent("a-case", "f", "a", CaseKind.TDD, "JUNIT5"));

        List<String> keys = new ArrayList<>(listener.cases().keySet());
        List<String> expected = new ArrayList<>(keys);
        expected.sort(Comparator
                .comparing((String id) -> listener.cases().get(id).startedAt())
                .thenComparing(id -> id));
        assertThat(keys).isEqualTo(expected);
    }

    @Test
    @DisplayName("监听器随 ReportBus 构造安装，不等首条 API 证据")
    void listenerInstalledWithBus() {
        String previousEnabled = System.getProperty("api.compare.target.base-uri");
        ReportBus previous = ReportBus.installed();
        System.setProperty("api.compare.target.base-uri", "https://target.example");
        ReportBus bus = new ReportBus(PwReportsConfig.builder().build());
        try {
            ReportBus.installDefault(bus);
            MigrationRunListener listener = MigrationRunListener.installed(bus);
            assertThat(listener).isNotNull();

            bus.startRun();
            bus.startCase("case-1", "f", "s", List.of());

            assertThat(listener.runStartedAt()).isNotBlank();
            assertThat(listener.lookup("case-1")).isNotNull();
        } finally {
            bus.finishRun();
            ReportBus.installDefault(previous);
            if (previousEnabled == null) {
                System.clearProperty("api.compare.target.base-uri");
            } else {
                System.setProperty("api.compare.target.base-uri", previousEnabled);
            }
        }
    }

    @Test
    @DisplayName("RETRIED 信号写入真实 attempts，不按 canonical caseId 数量推断")
    void retrySignalSetsAttemptsOnCaseMeta() {
        MigrationRunListener listener = new MigrationRunListener();
        listener.onRunStarted();
        listener.accept(new CaseStartedEvent("case-1", "f", "s", CaseKind.TDD, "JUNIT5", "case-1"));
        listener.accept(new CaseSignalEvent("case-1", CaseSignalEvent.Signal.RETRIED, 2, "boom"));

        assertThat(listener.lookup("case-1").attempts()).isEqualTo(2);
    }

    @Test
    @DisplayName("迁移开关晚开：总线构造期的监听器仍保留开关打开前的 run/case 元数据")
    void lateEnableKeepsEarlierRunAndCaseEvents() {
        String previousEnabled = System.getProperty("api.compare.target.base-uri");
        ReportBus previous = ReportBus.installed();
        System.clearProperty("api.compare.target.base-uri");
        ReportBus bus = new ReportBus(PwReportsConfig.builder().build());
        try {
            ReportBus.installDefault(bus);
            MigrationRunListener listener = MigrationRunListener.installed(bus);
            assertThat(listener).isNotNull();

            bus.startRun();
            bus.startCase("late-case", "late-feature", "late scenario", List.of());
            System.setProperty("api.compare.target.base-uri", "https://target.example");

            assertThat(MigrationRunListener.installIfEnabled(bus)).isSameAs(listener);
            assertThat(listener.runStartedAt()).isNotBlank();
            assertThat(listener.lookup("late-case")).isNotNull();
            assertThat(listener.lookup("late-case").feature()).isEqualTo("late-feature");
        } finally {
            bus.finishRun();
            ReportBus.installDefault(previous);
            if (previousEnabled == null) {
                System.clearProperty("api.compare.target.base-uri");
            } else {
                System.setProperty("api.compare.target.base-uri", previousEnabled);
            }
        }
    }
}
