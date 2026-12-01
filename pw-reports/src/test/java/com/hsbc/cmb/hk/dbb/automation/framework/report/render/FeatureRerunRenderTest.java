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
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Feature 页 rerun 展示门禁：横向柱总览、轮次 tab、feature → case 下钻、本 feature 精确分桶、顶栏精简。 */
class FeatureRerunRenderTest {

    @Test
    @DisplayName("feature 页 Rerun tab：轮次胶囊 + 用例时间线（只列本 feature），topbar 不含 rerun 文案")
    void featureShowsLocalRerunCardsAndCompactTopbar(@TempDir Path dir) throws Exception {
        List<Path> files = FeatureHtmlRenderer.writeFeatures(dir, List.of(
                plainOutcome(), rerunOutcome()));
        assertThat(files).hasSize(1);
        String html = Files.readString(files.get(0), StandardCharsets.UTF_8);

        assertThat(html)
                // 页面级 tab：Overview / Rerun 同级，不再嵌在 Statistics 卡里
                .contains("class=\"page-tabs\"")
                .contains("data-tab=\"rerun\"")
                .contains("class=\"tab-count\">2<")
                // 旧的横向轮次图 / feature 卡片 / 每轮 mini index / 胶囊条都已移除
                .doesNotContain("attempt-chart")
                .doesNotContain("Rerun rounds")
                .doesNotContain("class=\"rerun-card\"")
                .doesNotContain("class=\"rerun-dashboard\"")
                .doesNotContain("class=\"report-tabs\"")
                .doesNotContain("rr-rail")
                // 1. 总览横条：本 feature 三轮各一根条（R1 首跑 + R2/R3 重跑）
                .contains("class=\"rr-bars\"")
                .contains("class=\"rr-bar-track\"")
                .contains("class=\"rr-bar-seg is-pass\"")
                .contains("class=\"rr-bar-seg is-fail\"")
                //  通过率/失败率按邮件报告口径写在条下方（条内不再压百分比标签），
                //  横轴刻度跟着本 feature 最长条走（不用 index 的口径）
                .contains("class=\"rr-bar-sub\"")
                .contains("class=\"rr-rate is-pass\"")
                .contains("class=\"rr-rate is-fail\"")
                .contains("Pass rate ")
                .contains("Fail rate ")
                //  率与数量之间必须有可见分隔，否则会贴成 "76.2%16 / 21 passed"
                .contains("</b> · ")
                .contains("class=\"rr-axis-scale\"")
                .doesNotContain("rr-bar-pct")
                .doesNotContain("rr-bar-rate")
                .contains("Execution attempts")
                .contains("2 reruns · 3 attempts total")
                .contains("Baseline")
                .contains("rerun count starts at R2.")
                .doesNotContain("first run")
                // 2. 执行轮次 tab：R1 Baseline + R2 / R3 rerun，点条同样能切到该轮
                .contains("class=\"rr-page\"")
                .contains("data-tab=\"rr-1\"")
                .contains("class=\"rr-baseline-tag\">Baseline</span>")
                .contains("data-tab=\"rr-2\"")
                .contains("data-tab=\"rr-3\"")
                .contains("data-tab-target=\"rr-3\"")
                .contains("data-tab-target=\"rr-1\"")
                // 3. 轮内与 Overview 同源：KPI 卡 + Feature overview 表（与 index 同一宏，只列 feature 行）
                .contains("class=\"kpis rr-kpis\"")
                .contains("class=\"tbl fo-tbl\"")
                .contains("class=\"filter-row\"")
                .contains("href=\"feature-authentication-r2.html\"")
                .contains("<h2 class=\"feature-title\">Authentication.feature</h2>")
                //  普通 feature 页不带具体轮次徽章；轮次徽章只在 R2/R3 独立页出现
                .doesNotContain("class=\"badge b-rerun\"")
                .contains("×3")
                .contains("First round ended")
                .contains(">Active<");
        // feature 名只出现在轮内 feature 行（case 行不再重复 feature 名）
        assertThat(html).doesNotContain("rr-case-feature");

        // 横条 3 根、执行轮次 tab 3 个（R1 Baseline / R2 / R3）、feature 表 3 张
        assertThat(countOccurrences(html, "class=\"rr-bar-track\"")).isEqualTo(3);
        // 横轴只有一根（跟着整张 Execution attempts 卡），刻度 0 / 中点 / 上限共 3 个
        assertThat(countOccurrences(html, "class=\"rr-axis-scale\"")).isEqualTo(1);
        assertThat(countOccurrences(html, "<i style=\"left:")).isEqualTo(3);
        assertThat(countOccurrences(html, "data-tab=\"rr-")).isEqualTo(3 * 2);
        //  每轮一张 Feature overview：R1 Baseline 也能看该轮 case 成败
        assertThat(countOccurrences(html, "class=\"tbl fo-tbl\"")).isEqualTo(3);
        //  3 张 Feature overview 各一份筛选行 + Overview 的 Scenarios 表自己那份 = 4
        assertThat(countOccurrences(html, "class=\"filter-row\"")).isEqualTo(4);
        assertThat(html)
                .contains("id=\"r1-fo-body\"")
                .contains("id=\"r2-fo-body\"")
                .contains("id=\"r3-fo-body\"")
                //  旧的可展开 case 行（rr-cases / rr-expand / 时间线 chip）已彻底移除
                .doesNotContain("rr-feat-tbl")
                .doesNotContain("rr-expand")
                .doesNotContain("<tr class=\"rr-cases")
                .doesNotContain("rr-chip")
                .doesNotContain("rr-state")
                //  新的 Attempts chip 用的是 .att-chip.is-current，和旧的 rr-chip 不是一回事
                .contains("class=\"att-chip is-pass is-current\"")
                .contains("class=\"att-track\"")
                .contains("class=\"att-link\"")
                .contains(">Attempts <span class=\"sub\">· outlined = this round</span>")
                .contains("class=\"result-mark\"")
                .contains("class=\"att-total\" title=\"3 executions including reruns\">×3<")
                .contains("b-PASS\">Passed</span>")
                //  Attempts 保留表头筛选；选项/行数据都来自 attemptHistory，不写死档位。
                //  Outcome 与 Result 重复：表头、筛选、行属性都必须消失。
                .contains("id=\"flt-attempts\"")
                .contains("aria-label=\"Filter by attempts\"")
                .contains("value=\"3\">3 attempts</option>")
                .contains("data-attempts=\"3\"")
                .doesNotContain(">Outcome</th>")
                .doesNotContain("id=\"flt-outcome\"")
                .doesNotContain("aria-label=\"Filter by outcome\"")
                .doesNotContain("data-outcome=")
                .doesNotContain(">Fixed<")
                .doesNotContain(">Regressed<")
                .doesNotContain("still failing");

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
    @DisplayName("每轮生成独立 feature / per-case 页，链接指向该轮页面，返回也回到该轮")
    void rerunRoundsGenerateDedicatedPages(@TempDir Path dir) throws Exception {
        TestOutcome o = rerunOutcome();
        List<Path> pages = FeatureHtmlRenderer.writeRerunAttemptFeatures(dir, List.of(o));

        assertThat(pages).extracting(p -> p.getFileName().toString()).containsExactlyInAnyOrder(
                "feature-authentication-r1.html",
                "feature-authentication-r2.html",
                "feature-authentication-r3.html");
        String featureR1 = Files.readString(dir.resolve("feature-authentication-r1.html"), StandardCharsets.UTF_8);
        assertThat(featureR1)
                //  首跑没有轮次 tab，仍按普通 feature 页回 Overview
                .contains("← back to overview")
                .doesNotContain("back to rerun R");
        String featureR2 = Files.readString(dir.resolve("feature-authentication-r2.html"), StandardCharsets.UTF_8);
        assertThat(featureR2)
                .contains("Round 2")
                .contains("class=\"badge b-rerun\"")
                .contains("href=\"rerun-1/rerun-1-r2.html\"")
                //  从 R2 下钻：顶栏与面包屑都回 index 的 Rerun → R2
                .contains("href=\"index.html#rerun-R2\">← back to rerun R2</a>")
                .contains("href=\"index.html#rerun-R2\">Rerun R2</a>")
                .doesNotContain("← back to overview")
                //  Attempts 列来自原始用例的全部三轮，R2 的 chip 描边；Result 只看 R2 成败
                .contains("outlined = this round")
                .contains("class=\"att-chip is-fail is-current\"")
                .contains(">2</span>")
                .contains("class=\"result-mark\"")
                .contains("b-FAILURE\">Failed</span>")
                .doesNotContain("data-outcome=")
                .doesNotContain(">Outcome</th>");
        String featureR3 = Files.readString(dir.resolve("feature-authentication-r3.html"), StandardCharsets.UTF_8);
        assertThat(featureR3)
                .contains("href=\"index.html#rerun-R3\"")
                .contains("class=\"att-chip is-pass is-current\"")
                .contains("b-PASS\">Passed</span>");

        Path caseR2 = HtmlRenderer.renderAttemptOutcome(
                dir, o.getAttemptHistory().get(1).getOutcome(), 2);
        assertThat(caseR2.getFileName().toString()).isEqualTo("rerun-1-r2.html");
        String caseHtml = Files.readString(caseR2, StandardCharsets.UTF_8);
        assertThat(caseHtml)
                .contains("Round 2")
                .contains("round 2 step")
                .contains("href=\"../feature-authentication-r2.html\"")
                //  per-case 页同样回到该轮，而不是只回 Overview
                .contains("href=\"../index.html#rerun-R2\">← back to rerun R2</a>")
                .contains("href=\"../index.html#rerun-R2\">Rerun R2</a>")
                .doesNotContain("← back to overview")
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
                // 无重跑：pane 容器本身不可见，可以留着；但不能渲染 tab 栏（空壳 tab）
                .doesNotContain("class=\"tab-bar\"")
                .doesNotContain("rr-bars")
                .doesNotContain("rr-feat")
                .doesNotContain("rerun-card")
                .doesNotContain("b-rerun");
    }

    @Test
    @DisplayName("Attempts 长过 ±5 才出箭头：只画窗口内 chip，翻页数据压缩在 data-att-history")
    void attemptsTimelinePagesWithArrows(@TempDir Path dir) throws Exception {
        TestOutcome o = rerunOutcome();
        List<AttemptRecord> history = new ArrayList<>();
        for (int i = 1; i <= 20; i++) {
            history.add(attempt(o, i, "10:00:00", "10:01:00",
                    i < 20 ? TestResult.FAILURE : TestResult.SUCCESS));
        }
        o.setAttempt(20);
        o.setAttemptHistory(history);

        List<Path> files = FeatureHtmlRenderer.writeFeatures(dir, List.of(o));
        String html = Files.readString(files.get(0), StandardCharsets.UTF_8);

        assertThat(html)
                .contains("data-att-track")
                .contains("data-att-anchor=\"20\"")
                .contains("data-att-radius=\"5\"")
                .contains("data-att-total=\"20\"")
                // 全量历史都在，箭头翻页不依赖服务端；筛选仍读 data-attempts = 20
                .contains("data-att-history=\"1:F|2:F|")
                .contains("data-attempts=\"20\"")
                .contains("class=\"att-nav is-prev\"")
                .contains("class=\"att-nav is-next\"")
                .contains("R1–R14 omitted · 20 attempts total");
        // 窗口内只有 R15…R20 六个 chip + 一个省略 chip，前 14 轮不逐个画
        // （带上类名后的空格，避免把 .att-chips 容器也算进来）
        assertThat(countOccurrences(html, "class=\"att-chip ")).isEqualTo(7);
        // 筛选档位取真实总轮次，不能被窗口里的 6 个 chip 带偏
        assertThat(html).contains("<option value=\"20\">20 attempts</option>")
                .doesNotContain("<option value=\"6\">");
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
