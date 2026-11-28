package com.hsbc.cmb.hk.dbb.automation.framework.report.render;

import com.hsbc.cmb.hk.dbb.automation.framework.report.model.AttemptRecord;
import com.hsbc.cmb.hk.dbb.automation.framework.report.model.TestOutcome;
import com.hsbc.cmb.hk.dbb.automation.framework.report.model.TestResult;
import com.hsbc.cmb.hk.dbb.automation.framework.report.model.TestStep;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Feature 页 rerun 展示门禁：每轮 mini index、本 feature 精确分桶、顶栏精简、场景表 ×N 角标。 */
class FeatureRerunRenderTest {

    @Test
    @DisplayName("feature 页 Rerun tab 每轮展示 mini index，topbar 不再显示 rerun 文案")
    void featureShowsLocalRerunCardsAndCompactTopbar(@TempDir Path dir) throws Exception {
        List<Path> files = FeatureHtmlRenderer.writeFeatures(dir, List.of(
                plainOutcome(), rerunOutcome()));
        assertThat(files).hasSize(1);
        String html = Files.readString(files.get(0), StandardCharsets.UTF_8);

        assertThat(html)
                // 统计区拆成 Overview / Rerun，重跑明细按轮次 R2/R3 切换
                .contains("data-tab=\"rerun\"")
                .contains("data-tab=\"2\"")
                .contains("data-tab=\"3\"")
                .contains(">R2</button>")
                .contains(">R3</button>")
                // 原来的横向轮次图 / feature 卡片都已被 mini index 取代
                .doesNotContain("attempt-chart")
                .doesNotContain("Rerun rounds")
                .doesNotContain("class=\"rerun-card\"")
                // 每轮一份 mini index：KPI + Statistics + Feature overview
                .contains("class=\"rerun-dashboard\"")
                .contains("in this feature rerun round")
                .contains(">Statistics<")
                .contains(">Feature overview<")
                .contains("id=\"r2-fo-name\"")
                .contains("id=\"r3-fo-name\"")
                //  每轮 mini-index 的 Feature overview 指向该轮独立 feature 页
                .contains("href=\"feature-authentication-r2.html\"")
                .contains("href=\"feature-authentication-r3.html\"")
                // R2 失败、R3 通过的 Feature overview 行指标
                .contains("data-issues=\"1\"")
                .contains("data-rate=\"0\"")
                .contains("data-issues=\"0\"")
                .contains("data-rate=\"100\"")
                .contains("<h2 class=\"feature-title\">Authentication.feature</h2>")
                .contains("class=\"badge b-rerun\"")
                .contains("×3")
                .contains("First round ended")
                .contains(">Active<");

        // R2 失败、R3 通过 → 两轮各一份 mini index
        assertThat(countOccurrences(html, "class=\"rerun-dashboard\"")).isEqualTo(2);
        assertThat(countOccurrences(html, "in this feature rerun round")).isEqualTo(2);

        assertThat(html)
                .doesNotContain("rerun ×")
                .contains("Started " + SummaryHtmlRenderer.humanTs(
                        OffsetDateTime.parse("2026-11-11T10:00:00+08:00"),
                        com.hsbc.cmb.hk.dbb.automation.framework.report.config.PwReportsConfig.reportZone()))
                //  Ended 取首轮最晚结束（rerunOutcome 的 R1 = 10:05），不能被 R3 的 10:35 推后
                .contains("First round ended " + SummaryHtmlRenderer.humanTs(
                        OffsetDateTime.parse("2026-11-11T10:05:00+08:00"),
                        com.hsbc.cmb.hk.dbb.automation.framework.report.config.PwReportsConfig.reportZone()))
                .doesNotContain("First round ended " + SummaryHtmlRenderer.humanTs(
                        OffsetDateTime.parse("2026-11-11T10:35:10+08:00"),
                        com.hsbc.cmb.hk.dbb.automation.framework.report.config.PwReportsConfig.reportZone()));
    }

    @Test
    @DisplayName("每轮生成独立 feature / per-case 页，链接指向该轮页面")
    void rerunRoundsGenerateDedicatedPages(@TempDir Path dir) throws Exception {
        TestOutcome o = rerunOutcome();
        List<Path> pages = FeatureHtmlRenderer.writeRerunAttemptFeatures(dir, List.of(o));

        assertThat(pages).extracting(p -> p.getFileName().toString()).containsExactlyInAnyOrder(
                "feature-authentication-r1.html",
                "feature-authentication-r2.html",
                "feature-authentication-r3.html");
        String featureR2 = Files.readString(dir.resolve("feature-authentication-r2.html"), StandardCharsets.UTF_8);
        assertThat(featureR2)
                .contains("Round 2")
                .contains("href=\"rerun-1/rerun-1-r2.html\"");

        Path caseR2 = HtmlRenderer.renderAttemptOutcome(
                dir, o.getAttemptHistory().get(1).getOutcome(), 2);
        assertThat(caseR2.getFileName().toString()).isEqualTo("rerun-1-r2.html");
        String caseHtml = Files.readString(caseR2, StandardCharsets.UTF_8);
        assertThat(caseHtml)
                .contains("Round 2")
                .contains("round 2 step")
                .contains("href=\"../feature-authentication-r2.html\"")
                .doesNotContain("round 1 step");
    }

    @Test
    @DisplayName("feature 无 rerun 时不渲染 Rerun tab")
    void noRerunNoTab(@TempDir Path dir) throws Exception {
        List<Path> files = FeatureHtmlRenderer.writeFeatures(dir, List.of(OutcomeFixtures.full()));
        assertThat(files).hasSize(1);
        String html = Files.readString(files.get(0), StandardCharsets.UTF_8);

        assertThat(html)
                .doesNotContain("data-tab=\"rerun\"")
                .doesNotContain("class=\"tab-bar\"")
                .doesNotContain("rerun-card")
                .doesNotContain("b-rerun");
    }

    private static int countOccurrences(String haystack, String needle) {
        int n = 0;
        int i = haystack.indexOf(needle);
        while (i >= 0) {
            n++;
            i = haystack.indexOf(needle, i + needle.length());
        }
        return n;
    }

    private static TestOutcome plainOutcome() {
        TestOutcome o = new TestOutcome();
        o.setOutcomeId("plain-1");
        o.setName("Ordinary scenario");
        o.setUserStory(new com.hsbc.cmb.hk.dbb.automation.framework.report.model.UserStory(
                "Authentication", "Authentication.feature", "features/login.feature"));
        o.setResult(TestResult.SUCCESS);
        o.setStartTime("2026-11-11T10:02:00+08:00");
        o.setFirstStartTime("2026-11-11T10:02:00+08:00");
        o.setEndTime("2026-11-11T10:03:00+08:00");
        o.setAttempt(1);
        o.setDuration(60_000L);
        o.setAttemptHistory(List.of(attempt(o, 1, "10:02:00", "10:03:00", TestResult.SUCCESS)));
        return o;
    }

    private static TestOutcome rerunOutcome() {
        TestOutcome o = new TestOutcome();
        o.setOutcomeId("rerun-1");
        o.setName("Retryable scenario");
        o.setUserStory(new com.hsbc.cmb.hk.dbb.automation.framework.report.model.UserStory(
                "Authentication", "Authentication.feature", "features/login.feature"));
        o.setResult(TestResult.SUCCESS);
        o.setStartTime("2026-11-11T10:30:00+08:00");
        o.setFirstStartTime("2026-11-11T10:00:00+08:00");
        o.setEndTime("2026-11-11T10:35:10+08:00");
        o.setAttempt(3);
        o.setDuration(310_000L);
        o.setAttemptHistory(List.of(
                attempt(o, 1, "10:00:00", "10:05:00", TestResult.FAILURE),
                attempt(o, 2, "10:20:00", "10:31:00", TestResult.FAILURE),
                attempt(o, 3, "10:30:00", "10:35:10", TestResult.SUCCESS)));
        return o;
    }

    private static AttemptRecord attempt(TestOutcome source, int n, String start, String end,
                                         TestResult result) {
        AttemptRecord r = new AttemptRecord();
        r.setAttempt(n);
        r.setResult(result.name());
        r.setStartTime("2026-11-11T" + start + "+08:00");
        r.setEndTime("2026-11-11T" + end + "+08:00");
        r.setDuration(5_000L * n);

        TestOutcome snapshot = new TestOutcome();
        snapshot.setOutcomeId(source.getOutcomeId());
        snapshot.setName(source.getName());
        snapshot.setUserStory(source.getUserStory());
        snapshot.setResult(result);
        snapshot.setStartTime(r.getStartTime());
        snapshot.setFirstStartTime(r.getStartTime());
        snapshot.setEndTime(r.getEndTime());
        snapshot.setDuration(r.getDuration());
        snapshot.setAttempt(n);
        TestStep step = new TestStep();
        step.setStepId("s-r" + n);
        step.setDescription("round " + n + " step");
        step.setResult(result);
        step.getEvidence().add("round " + n + " evidence");
        snapshot.setTestSteps(List.of(step));
        r.setOutcome(snapshot);
        return r;
    }
}
