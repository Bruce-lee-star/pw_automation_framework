package com.hsbc.cmb.hk.dbb.automation.framework.report.render;

import com.hsbc.cmb.hk.dbb.automation.framework.report.model.AttemptRecord;
import com.hsbc.cmb.hk.dbb.automation.framework.report.model.TestOutcome;
import com.hsbc.cmb.hk.dbb.automation.framework.report.model.TestResult;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** 执行耗时汇总口径：Total 累加所有轮次、Clock 真实墙钟、Average 按执行次数（2026-11-21）。 */
class TimingsTest {

    @Test
    @DisplayName("rerun：Total 累加每轮 duration，Average 按总执行次数，Max/Min 跨轮次")
    void totalSumsAllAttempts() {
        TestOutcome a = new TestOutcome();
        a.setResult(TestResult.SUCCESS);
        a.setFirstStartTime("2026-11-21T10:00:00+08:00");
        a.setStartTime("2026-11-21T10:00:30+08:00"); // 最后一轮开始
        a.setEndTime("2026-11-21T10:00:40+08:00");
        a.setAttemptHistory(List.of(
                rec(1, 5_000),   // 首轮 5s
                rec(2, 10_000))); // 重跑 10s  → 该用例共 15s

        TestOutcome b = new TestOutcome();
        b.setResult(TestResult.SUCCESS);
        b.setFirstStartTime("2026-11-21T10:00:05+08:00");
        b.setStartTime("2026-11-21T10:00:05+08:00");
        b.setEndTime("2026-11-21T10:00:10+08:00");
        b.setAttemptHistory(List.of(rec(1, 5_000))); // 5s

        Map<String, Object> t = SummaryHtmlRenderer.timings(List.of(a, b));

        assertThat(t.get("total")).isEqualTo("20s");   // 5+10+5
        assertThat(t.get("avg")).isEqualTo("6.7s");    // 20s/3 次执行 ≈ 6.7s
        assertThat(t.get("max")).isEqualTo("10s");
        assertThat(t.get("min")).isEqualTo("5s");
        // Clock = 最早 firstStart(10:00:00) → 最晚 end(10:00:40) = 40s（含重跑间隔）
        assertThat(t.get("clock")).isEqualTo("40s");
    }

    @Test
    @DisplayName("feature Clock：只累计各轮真实执行跨度，不含跨 feature 重跑间隔")
    void featureClockUsesActiveExecutionSpans() {
        TestOutcome a = new TestOutcome();
        a.setResult(TestResult.FAILURE);
        a.setFirstStartTime("2026-11-21T10:00:00+08:00");
        a.setStartTime("2026-11-21T10:00:30+08:00");
        a.setEndTime("2026-11-21T10:00:40+08:00");
        a.setAttemptHistory(List.of(
                recWithWindow(1, "10:00:00", "10:00:05", 5_000),
                recWithWindow(2, "10:00:30", "10:00:40", 10_000)));

        TestOutcome b = new TestOutcome();
        b.setResult(TestResult.SUCCESS);
        b.setFirstStartTime("2026-11-21T10:00:05+08:00");
        b.setStartTime("2026-11-21T10:00:05+08:00");
        b.setEndTime("2026-11-21T10:00:10+08:00");
        b.setAttemptHistory(List.of(recWithWindow(1, "10:00:05", "10:00:10", 5_000)));

        assertThat(SummaryHtmlRenderer.timings(List.of(a, b), true).get("clock")).isEqualTo("20s");
        assertThat(SummaryHtmlRenderer.timings(List.of(a, b)).get("clock")).isEqualTo("40s");
    }

    @Test
    @DisplayName("旧 JSON 无 attemptHistory：回退为每个用例当前 duration 之和")
    void fallsBackToCurrentDurationWhenNoHistory() {
        TestOutcome a = new TestOutcome();
        a.setResult(TestResult.SUCCESS);
        a.setDuration(3_000);
        a.setFirstStartTime("2026-11-21T10:00:00+08:00");
        a.setStartTime("2026-11-21T10:00:00+08:00");
        a.setEndTime("2026-11-21T10:00:03+08:00");

        Map<String, Object> t = SummaryHtmlRenderer.timings(List.of(a));

        assertThat(t.get("total")).isEqualTo("3s");
        assertThat(t.get("clock")).isEqualTo("3s");
        assertThat(t.get("avg")).isEqualTo("3s");
    }

    private static AttemptRecord recWithWindow(int attempt, String start, String end, long durationMs) {
        AttemptRecord r = rec(attempt, durationMs);
        r.setStartTime("2026-11-21T" + start + "+08:00");
        r.setEndTime("2026-11-21T" + end + "+08:00");
        return r;
    }

    private static AttemptRecord rec(int attempt, long durationMs) {
        AttemptRecord r = new AttemptRecord();
        r.setAttempt(attempt);
        r.setResult(TestResult.FAILURE.name());
        r.setDuration(durationMs);
        return r;
    }
}
