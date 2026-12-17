package com.hsbc.cmb.hk.dbb.automation.framework.report.migration;

import com.hsbc.cmb.hk.dbb.automation.framework.common.config.ConfigRegistry;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.CaseKind;
import com.hsbc.cmb.hk.dbb.automation.framework.core.time.FrameworkClock;
import com.hsbc.cmb.hk.dbb.automation.framework.report.event.CaseFinishedEvent;
import com.hsbc.cmb.hk.dbb.automation.framework.report.event.CaseStartedEvent;
import com.hsbc.cmb.hk.dbb.automation.framework.report.event.ReportEvent;
import com.hsbc.cmb.hk.dbb.automation.framework.report.event.RunFinishedEvent;
import com.hsbc.cmb.hk.dbb.automation.framework.report.event.ReportBus;
import com.hsbc.cmb.hk.dbb.automation.framework.report.model.TestOutcome;
import com.hsbc.cmb.hk.dbb.automation.framework.report.sink.ReportSink;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 迁移报告的<b>运行级监听器</b>：从报告总线拿 run / case 的真实边界。
 *
 * <p>为什么要它：API 证据只知道"某次调用何时发出、何时返回"，不知道所属 scenario 的
 * 名称、feature、真实执行状态，也不知道这一轮什么时候开始——这些只有总线有。
 * 不接监听器时，sink 只能按证据流推出 {@code caseId="-" + 首末记录时间}，
 * 报告的 case 维度会退化成"一个匿名桶"。</p>
 *
 * <p>只读监听，不改任何测试行为：总线对每个 sink 单独 try/catch，这里抛什么都影响不到用例。</p>
 */
final class MigrationRunListener implements ReportSink {

    private final Map<String, CaseMeta> cases = new ConcurrentHashMap<>();
    private volatile String runStartedAt;
    private volatile String runFinishedAt;

    /** 仅当迁移开关打开且进程里真的有报告总线时才装配；否则返回 {@code null}。 */
    static MigrationRunListener installIfEnabled() {
        if (!ConfigRegistry.API_MIGRATION_ENABLED.booleanValue()) {
            return null;
        }
        ReportBus bus = ReportBus.installed();
        if (bus == null) {
            return null;
        }
        MigrationRunListener listener = new MigrationRunListener();
        bus.registerSink(listener);
        return listener;
    }

    @Override
    public String name() {
        return "migration-run";
    }

    @Override
    public void onRunStarted() {
        cases.clear();
        runStartedAt = FrameworkClock.instant().toString();
        runFinishedAt = null;
    }

    @Override
    public void accept(ReportEvent event) {
        if (event instanceof CaseStartedEvent started) {
            cases.put(started.outcomeId(), CaseMeta.started(
                    started.outcomeId(), started.feature(), started.scenario(),
                    started.kind(), started.engine()));
        } else if (event instanceof CaseFinishedEvent finished) {
            put(finished.outcome());
        } else if (event instanceof RunFinishedEvent run) {
            for (TestOutcome outcome : run.outcomes()) {
                put(outcome);
            }
            runFinishedAt = FrameworkClock.instant().toString();
        }
    }

    private void put(TestOutcome outcome) {
        if (outcome == null || outcome.getOutcomeId() == null) {
            return;
        }
        CaseMeta previous = cases.get(outcome.getOutcomeId());
        String feature = previous == null ? "" : previous.feature();
        String scenario = previous == null ? "" : previous.scenario();
        String kind = previous == null || previous.caseKind() == null ? "" : previous.caseKind();
        String engine = previous == null || previous.caseEngine() == null ? "" : previous.caseEngine();
        cases.put(outcome.getOutcomeId(), new CaseMeta(
                outcome.getOutcomeId(),
                feature,
                scenario.isBlank() ? outcome.getName() : scenario,
                outcome.getResult() == null ? "" : outcome.getResult().name(),
                outcome.getStartTime(),
                outcome.getEndTime(),
                outcome.getDuration(),
                kind,
                engine));
    }

    Map<String, CaseMeta> cases() {
        return new LinkedHashMap<>(cases);
    }

    String runStartedAt() {
        return runStartedAt;
    }

    String runFinishedAt() {
        return runFinishedAt;
    }

    /** 一条 case 的运行级事实；字段缺省为空串，报告侧按"未知"展示。 */
    record CaseMeta(String caseId, String feature, String scenario, String status,
                    String startedAt, String finishedAt, long durationMs,
                    String caseKind, String caseEngine) {

        static CaseMeta started(String caseId, String feature, String scenario,
                                CaseKind kind, String engine) {
            return new CaseMeta(caseId, feature == null ? "" : feature, scenario == null ? "" : scenario,
                    "RUNNING", FrameworkClock.instant().toString(), "", 0L,
                    kind == null ? "" : kind.name(), engine == null ? "" : engine);
        }
    }
}