package com.hsbc.cmb.hk.dbb.automation.framework.report.render;

import com.hsbc.cmb.hk.dbb.automation.framework.report.model.AttemptRecord;
import com.hsbc.cmb.hk.dbb.automation.framework.report.model.TestOutcome;
import com.hsbc.cmb.hk.dbb.automation.framework.report.model.TestResult;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Feature 页 rerun 展示门禁：本 feature 精确分桶、顶栏精简、场景表 ×N 角标。 */
class FeatureRerunRenderTest {

    @Test
    @DisplayName("feature 页 Rerun tab 只看本 feature 在各轮重跑的 case，topbar 不再显示 rerun 文案")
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
                // 原来的横向轮次图已被卡片取代
                .doesNotContain("attempt-chart")
                .doesNotContain("Rerun rounds")
                // 每轮一张卡片（本 feature），卡片内是该轮重跑的那个 case
                .contains("class=\"rerun-card\"")
                .contains("1 case(s) rerun")
                .contains("Retryable scenario")
                .contains("badge b-FAILURE") // R2 仍失败
                .contains("badge b-PASS")    // R3 通过
                .contains("<h2 class=\"feature-title\">Authentication.feature</h2>")
                .contains("class=\"badge b-rerun\"")
                .contains("×3")
                .contains("First round ended")
                .contains(">Active<");

        // R2 失败、R3 通过 → 两张卡片各一个 case
        assertThat(countOccurrences(html, "class=\"rerun-card\"")).isEqualTo(2);
        assertThat(countOccurrences(html, "class=\"rerun-case ")).isEqualTo(2);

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
        o.setAttemptHistory(List.of(attempt(1, "10:02:00", "10:03:00", TestResult.SUCCESS)));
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
                attempt(1, "10:00:00", "10:05:00", TestResult.FAILURE),
                attempt(2, "10:20:00", "10:31:00", TestResult.FAILURE),
                attempt(3, "10:30:00", "10:35:10", TestResult.SUCCESS)));
        return o;
    }

    private static AttemptRecord attempt(int n, String start, String end, TestResult result) {
        AttemptRecord r = new AttemptRecord();
        r.setAttempt(n);
        r.setResult(result.name());
        r.setStartTime("2026-11-11T" + start + "+08:00");
        r.setEndTime("2026-11-11T" + end + "+08:00");
        r.setDuration(5_000L * n);
        return r;
    }
}
