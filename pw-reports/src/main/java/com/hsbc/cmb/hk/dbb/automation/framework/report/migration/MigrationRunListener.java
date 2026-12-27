package com.hsbc.cmb.hk.dbb.automation.framework.report.migration;

import com.hsbc.cmb.hk.dbb.automation.framework.common.config.ApiCompareConfig;
import com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle.CaseKind;
import com.hsbc.cmb.hk.dbb.automation.framework.core.time.FrameworkClock;
import com.hsbc.cmb.hk.dbb.automation.framework.report.event.CaseFinishedEvent;
import com.hsbc.cmb.hk.dbb.automation.framework.report.event.CaseSignalEvent;
import com.hsbc.cmb.hk.dbb.automation.framework.report.event.CaseStartedEvent;
import com.hsbc.cmb.hk.dbb.automation.framework.report.event.ReportEvent;
import com.hsbc.cmb.hk.dbb.automation.framework.report.event.RunFinishedEvent;
import com.hsbc.cmb.hk.dbb.automation.framework.report.event.ReportBus;
import com.hsbc.cmb.hk.dbb.automation.framework.report.model.TestOutcome;
import com.hsbc.cmb.hk.dbb.automation.framework.report.sink.ReportSink;

import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 迁移报告的<b>运行级监听器</b>：从报告总线拿 run / case 的真实边界。
 *
 * <p>为什么要它：API 证据只知道"某次调用何时发出、何时返回"，不知道所属 scenario 的
 * 名称、feature、真实执行状态，也不知道这一轮什么时候开始——这些只有总线有。
 * 不接监听器时，sink 只能按证据流推出 {@code caseId="-" + 首末记录时间}，
 * 报告的 case 维度会退化成"一个匿名桶"。</p>
 *
 * <p><b>安装时机</b>：随 {@link ReportBus} 构造即注册，不依赖采集门控；否则门控晚开时
 * RunStarted 与首个 CaseStarted 已经过去，首例元数据永久缺失。
 * 总线与监听器用弱键注册表关联，避免 sink 侧再持有进程级静态单例。</p>
 *
 * <p><b>身份双轨</b>：{@code outcomeId} 是报告产物唯一键（同名冲突带 -2/-3），
 * {@code canonicalCaseId} 是证据侧执行 ID；两者都留在 CaseMeta，迁移层按 canonical 回查。</p>
 *
 * <p>只读监听，不改任何测试行为：总线对每个 sink 单独 try/catch，这里抛什么都影响不到用例。</p>
 */
public final class MigrationRunListener implements ReportSink {

    private static final Map<ReportBus, MigrationRunListener> INSTALLED =
            Collections.synchronizedMap(new WeakHashMap<>());

    private final Map<String, CaseMeta> cases = new ConcurrentHashMap<>();
    /** canonicalCaseId → 最近一次分配的 outcomeId；同秒冲突时保留最新一次尝试。 */
    private final Map<String, String> canonicalToOutcome = new ConcurrentHashMap<>();
    /** outcomeId → 真实 RETRIED 信号给出的最大 attempt（从 2 起）。 */
    private final Map<String, Integer> retryAttempts = new ConcurrentHashMap<>();
    private volatile String runStartedAt;
    private volatile String runFinishedAt;

    MigrationRunListener() {
    }

    /** 兼容旧调用方：从当前默认总线取/装监听器。 */
    static MigrationRunListener installIfEnabled() {
        return installIfEnabled(ReportBus.installed());
    }

    /** 开关条件满足时的兼容入口；条件不满足返回 {@code null}。 */
    public static MigrationRunListener installIfEnabled(ReportBus bus) {
        if (bus == null || !bus.isEnabled()
                || !ApiCompareConfig.captureActive()) {
            return null;
        }
        return install(bus);
    }

    /**
     * 总线构造期无条件装配：采集门控可能在 run 开跑后才打开，
     * 只有先接上事件流，晚开时才能拿到之前发生的 RunStarted / CaseStarted。
     * 迁移未启用时该监听器只空转，不写任何产物。
     */
    public static MigrationRunListener install(ReportBus bus) {
        if (bus == null) {
            return null;
        }
        return INSTALLED.computeIfAbsent(bus, key -> {
            MigrationRunListener listener = new MigrationRunListener();
            key.registerSink(listener);
            return listener;
        });
    }

    /** 已安装到指定总线的监听器；未安装返回 {@code null}。 */
    static MigrationRunListener installed(ReportBus bus) {
        return bus == null ? null : INSTALLED.get(bus);
    }

    @Override
    public String name() {
        return "migration-run";
    }

    @Override
    public void onRunStarted() {
        onRunStarted(false);
    }

    @Override
    public void onRunStarted(boolean rerun) {
        // rerun 轮次必须保留首轮 case 元数据：未参与重跑的用例状态不能退化成 UNKNOWN。
        if (!rerun) {
            cases.clear();
            canonicalToOutcome.clear();
            retryAttempts.clear();
            runStartedAt = FrameworkClock.instant().toString();
        } else if (runStartedAt == null || runStartedAt.isEmpty()) {
            // rerun 保留首轮起点，报告时间窗才不会被最后一轮覆盖。
            runStartedAt = FrameworkClock.instant().toString();
        }
        runFinishedAt = null;
    }

    @Override
    public void accept(ReportEvent event) {
        if (event instanceof CaseStartedEvent started) {
            String outcomeId = started.outcomeId();
            if (outcomeId == null || outcomeId.isBlank()) {
                return;
            }
            String canonical = started.canonicalCaseId();
            cases.put(outcomeId, CaseMeta.started(
                    outcomeId, canonical, started.feature(), started.scenario(),
                    started.kind(), started.engine(), started.logicalCaseKey(),
                    attemptFor(outcomeId, canonical)));
            canonicalToOutcome.put(canonical, outcomeId);
        } else if (event instanceof CaseSignalEvent signal
                && signal.signal() == CaseSignalEvent.Signal.RETRIED) {
            // attempt 取真实重试信号，而不是按 canonical id 数量推断；信号可能晚于 CaseStarted。
            String id = signal.outcomeId();
            if (id != null && !id.isBlank()) {
                retryAttempts.merge(id, Math.max(1, signal.attempt()), Math::max);
                cases.computeIfPresent(id,
                        (key, meta) -> meta.withAttempts(attemptFor(key, meta.canonicalCaseId())));
                String mapped = canonicalToOutcome.get(id);
                if (mapped != null) {
                    cases.computeIfPresent(mapped,
                            (key, meta) -> meta.withAttempts(attemptFor(key, meta.canonicalCaseId())));
                }
            }
        } else if (event instanceof CaseFinishedEvent finished) {
            put(finished.outcome());
        } else if (event instanceof RunFinishedEvent run) {
            for (TestOutcome outcome : run.outcomes()) {
                put(outcome);
            }
            runFinishedAt = FrameworkClock.instant().toString();
        }
    }

    /** 真实重试信号优先；没有信号时按单次尝试计，不用 canonical id 数量推断。 */
    private int attemptFor(String outcomeId, String canonical) {
        int attempt = retryAttempts.getOrDefault(outcomeId, 1);
        if (canonical != null && !canonical.isBlank()) {
            attempt = Math.max(attempt, retryAttempts.getOrDefault(canonical, 1));
            String mapped = canonicalToOutcome.get(canonical);
            if (mapped != null) {
                attempt = Math.max(attempt, retryAttempts.getOrDefault(mapped, 1));
            }
        }
        return Math.max(1, attempt);
    }

    private void put(TestOutcome outcome) {
        if (outcome == null || outcome.getOutcomeId() == null) {
            return;
        }
        String outcomeId = outcome.getOutcomeId();
        CaseMeta previous = cases.get(outcomeId);
        String feature = previous == null ? "" : previous.feature();
        String scenario = previous == null ? "" : previous.scenario();
        String kind = previous == null || previous.caseKind() == null ? "" : previous.caseKind();
        String engine = previous == null || previous.caseEngine() == null ? "" : previous.caseEngine();
        String logicalKey = previous == null ? "" : previous.logicalCaseKey();
        String canonical = previous == null || previous.canonicalCaseId().isEmpty()
                ? outcomeId : previous.canonicalCaseId();
        canonicalToOutcome.put(canonical, outcomeId);
        int attempts = attemptFor(outcomeId, canonical);
        if (outcome.getAttempt() > attempts) {
            attempts = outcome.getAttempt();
        }
        if (outcome.getAttemptHistory() != null) {
            attempts = Math.max(attempts, outcome.getAttemptHistory().size());
        }
        cases.put(outcomeId, new CaseMeta(
                outcomeId,
                canonical,
                feature,
                scenario.isBlank() ? outcome.getName() : scenario,
                outcome.getResult() == null ? "" : outcome.getResult().name(),
                outcome.getStartTime(),
                outcome.getEndTime(),
                outcome.getDuration(),
                kind,
                engine,
                logicalKey,
                attempts,
                outcome.getTestFailureSummary() == null ? "" : outcome.getTestFailureSummary()));
    }

    Map<String, CaseMeta> cases() {
        Map<String, CaseMeta> ordered = new LinkedHashMap<>();
        cases.values().stream()
                .sorted(Comparator.comparing((CaseMeta m) -> m.startedAt() == null ? "" : m.startedAt())
                        .thenComparing(m -> m.outcomeId() == null ? "" : m.outcomeId()))
                .forEach(meta -> ordered.put(meta.outcomeId(), meta));
        return ordered;
    }

    /**
     * 先按 canonicalCaseId 回查（同秒冲突取最近一次尝试），再按产物 id 精确匹配。
     *
     * <p>canonical 与首个 outcomeId 常常同形；证据侧传来的正是 canonical，
     * 若先精确匹配就会永远命中第一次尝试，rerun 的元数据反而被忽略。</p>
     */
    CaseMeta lookup(String id) {
        if (id == null || id.isBlank()) {
            return null;
        }
        String outcomeId = canonicalToOutcome.get(id);
        if (outcomeId != null) {
            CaseMeta canonical = cases.get(outcomeId);
            if (canonical != null) {
                return canonical;
            }
        }
        return cases.get(id);
    }

    String runStartedAt() {
        return runStartedAt;
    }

    String runFinishedAt() {
        return runFinishedAt;
    }

    /** 一条 case 的运行级事实；字段缺省为空串，报告侧按"未知"展示。 */
    record CaseMeta(String outcomeId, String canonicalCaseId, String feature, String scenario,
                    String status, String startedAt, String finishedAt, long durationMs,
                    String caseKind, String caseEngine, String logicalCaseKey, int attempts,
                    String failureStack) {

        static CaseMeta started(String outcomeId, String canonicalCaseId, String feature, String scenario,
                                CaseKind kind, String engine, String logicalCaseKey, int attempts) {
            return new CaseMeta(outcomeId, canonicalCaseId,
                    feature == null ? "" : feature, scenario == null ? "" : scenario,
                    "RUNNING", FrameworkClock.instant().toString(), "", 0L,
                    kind == null ? "" : kind.name(), engine == null ? "" : engine,
                    logicalCaseKey == null ? "" : logicalCaseKey, Math.max(1, attempts), "");
        }

        CaseMeta withAttempts(int attempts) {
            int normalized = Math.max(1, attempts);
            return normalized == this.attempts ? this
                    : new CaseMeta(outcomeId, canonicalCaseId, feature, scenario, status,
                            startedAt, finishedAt, durationMs, caseKind, caseEngine,
                            logicalCaseKey, normalized, failureStack);
        }
    }
}
