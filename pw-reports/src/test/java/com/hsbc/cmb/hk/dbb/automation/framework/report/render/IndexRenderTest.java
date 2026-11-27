package com.hsbc.cmb.hk.dbb.automation.framework.report.render;

import com.hsbc.cmb.hk.dbb.automation.framework.report.config.PwReportsConfig;
import com.hsbc.cmb.hk.dbb.automation.framework.report.model.AttemptRecord;
import com.hsbc.cmb.hk.dbb.automation.framework.report.model.TestOutcome;
import com.hsbc.cmb.hk.dbb.automation.framework.report.model.TestResult;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * index.html 渲染门禁：footer 的 reportVersion 必须数据驱动（从用例取），
 * 不得硬编码字面量（历史缺陷：曾写死 "reportVersion 1" 导致 schema 演进两处漂移）。
 */
class IndexRenderTest {

    @Test
    @DisplayName("index footer 的 reportVersion 来自用例数据而非字面量")
    void footerReportVersionIsDataDriven() throws Exception {
        // 用非默认值（2）证明 footer 取的是用例数据而非模板字面量
        TestOutcome o = OutcomeFixtures.full();
        o.setReportVersion(2);
        String html = AggregateBuilder.renderIndexToString(List.of(o));
        assertThat(html)
                .contains("reportVersion 2")
                .doesNotContain("reportVersion 1</footer>")
                .contains("<footer>");
    }

    @Test
    @DisplayName("空用例列表时 footer 回退 reportVersion 1 且不抛异常")
    void footerFallsBackOnEmptyList() throws Exception {
        String html = AggregateBuilder.renderIndexToString(List.of());
        assertThat(html).contains("reportVersion 1");
    }

    @Test
    @DisplayName("rerun 后 index 顶栏 Started 取首轮首次开始；轮次改由横向条形图承载（2026-11-21）")
    void rerunWindowIsLabelledInTopbar() throws Exception {
        TestOutcome o = OutcomeFixtures.full();
        o.setFirstStartTime("2026-11-11T10:00:00+08:00"); // 首轮开始
        o.setStartTime("2026-11-11T10:30:00+08:00");      // 重跑时刻（已被覆盖）
        o.setEndTime("2026-11-11T10:35:00+08:00");
        o.setAttempt(2);
        // 显式构造两轮：R1 成功、R2 失败，确保横向条形图同时出现 green pass / red fail 段。
        AttemptRecord first = new AttemptRecord();
        first.setAttempt(1);
        first.setResult("SUCCESS");
        first.setDuration(3_000L);
        AttemptRecord second = new AttemptRecord();
        second.setAttempt(2);
        second.setResult("FAILURE");
        second.setDuration(2_000L);
        o.setAttemptHistory(List.of(first, second));

        String html = AggregateBuilder.renderIndexToString(List.of(o));

        //  期望值按本机报告时区换算（跨时区机器同样成立），并带 (UTC±hh:mm) 后缀
        String started = SummaryHtmlRenderer.humanTs(
                OffsetDateTime.parse("2026-11-11T10:00:00+08:00"), PwReportsConfig.reportZone());
        String ended = SummaryHtmlRenderer.humanTs(
                OffsetDateTime.parse("2026-11-11T10:35:00+08:00"), PwReportsConfig.reportZone());
        assertThat(html)
                .contains("Started " + started)
                .contains("Ended " + ended)
                // 轮次信息不再占顶栏，改由 Rerun rounds 横向条形图精确展示每轮成败
                .doesNotContain("rerun ×1")
                .contains("Rerun rounds")
                .contains("stat-block rerun-block short-rounds") // 轮次少于 5：放大条宽/行高
                .contains("attempt-chart")
                .contains("attempt-rows")     // 固定高度滚动容器（极限轮次不撑爆页面）
                .contains("attempt-track")    // 横向条形
                .contains("attempt-seg pass") // 条内标成功数
                .contains("attempt-seg fail") // 条内标失败数
                .contains("attempt-window")   // 条下显示该轮 start → end
                .contains("attempt-axis-row") // 横轴固定在滚动区下方，代表 case 个数
                .contains("attempt-axis-tick")
                .contains("total / cases")    // 右列主显示该轮 case 执行总时长，不是 avg / 墙钟
                .contains("<b>3s</b>")        // R1 sum
                .contains("<b>2s</b>")        // R2 sum
                .contains("R1")
                .contains("R2");
    }

    @Test
    @DisplayName("100 轮 rerun 渲染 100 行横向条形，保留滚动容器与轮数提示")
    void manyRerunRoundsStayScrollable() throws Exception {
        TestOutcome o = OutcomeFixtures.full();
        o.setAttempt(100);
        List<AttemptRecord> history = new ArrayList<>();
        for (int i = 1; i <= 100; i++) {
            AttemptRecord r = new AttemptRecord();
            r.setAttempt(i);
            r.setResult(i % 2 == 0 ? TestResult.SUCCESS.name() : TestResult.FAILURE.name());
            r.setDuration(1_000L);
            history.add(r);
        }
        o.setAttemptHistory(history);

        String html = AggregateBuilder.renderIndexToString(List.of(o));

        assertThat(countOccurrences(html, "class=\"attempt-row\"")).isEqualTo(100);
        assertThat(html)
                .contains("class=\"attempt-rows\"")
                .contains("100 rounds")
                .contains("R1")
                .contains("R100");
    }

    @Test
    @DisplayName("无 rerun 时不渲染 Rerun rounds 横向条形图（stats-grid 退回三列）")
    void noRerunBarChartWhenNoRerun() throws Exception {
        TestOutcome o = OutcomeFixtures.full(); // 默认 attempt=1，无重跑
        String html = AggregateBuilder.renderIndexToString(List.of(o));

        assertThat(html)
                .doesNotContain("Rerun rounds")
                .doesNotContain("attempt-chart")
                .doesNotContain("rerun-block")
                // 三块统计仍在
                .contains("Automated vs Manual")
                .contains("Result distribution")
                .contains("Duration distribution");
    }

    @Test
    @DisplayName("统计信息合并为一个模块：构成/结果/耗时同卡，耗时用直方图")
    void statisticsAreGroupedInOneModule() throws Exception {
        String html = AggregateBuilder.renderIndexToString(List.of(OutcomeFixtures.full()));

        assertThat(html)
                .contains("Statistics")
                .contains("stats-grid")
                .contains("Automated vs Manual")
                .contains("Result distribution")
                .contains("Duration distribution")
                .contains("hist2-bar");
        // 旧版“独立耗时卡 + flex 直方图”已移除
        assertThat(html).doesNotContain("class=\"hist\"").doesNotContain("hist-col");
    }

    @Test
    @DisplayName("统计卡底部含执行耗时汇总：Total / Clock / Average / Max / Min（2026-10-22 用户反馈）")
    void statisticsShowExecutionTimings() throws Exception {
        String html = AggregateBuilder.renderIndexToString(List.of(OutcomeFixtures.full()));

        assertThat(html)
                .contains("class=\"timing-row\"")
                .contains("class=\"timing-cell\"")
                .contains(">Total<")
                .contains(">Clock<")
                .contains(">Average / attempt<")
                .contains(">Max / attempt<")
                .contains(">Min / attempt<");
    }

    @Test
    @DisplayName("报告名三栏布局：与 per-case 同款 topbar-title（不再是 \"Test Report · name\"）")
    void topbarReportNameAlignsWithPerCase() throws Exception {
        String html = AggregateBuilder.renderIndexToString(List.of(OutcomeFixtures.full()));
        assertThat(html)
                .contains("class=\"topbar-title\">")
                .contains("class=\"topbar-side is-right\"");
        // 旧写法会把报告名拼成 "Test Report · <name>"，与 per-case 的居中标题不一致 —— 已移除
        assertThat(html).doesNotContain("<h1>Test Report");
    }

    @Test
    @DisplayName("顶栏时间信息放最右边；左侧为空占位（三栏结构保证报告名居中）")
    void topbarShowsRunWindowOnTheRight() throws Exception {
        String html = AggregateBuilder.renderIndexToString(List.of(OutcomeFixtures.full()));

        assertThat(html)
                .contains("Generated at ")
                .contains("Started ")
                .contains(" · Ended ");
        //  2026-10-22 用户要求"放在最右边"：右侧承载时间栈，左侧留空占位
        assertThat(html).contains("<div class=\"topbar-side\"></div>");
        assertThat(html).doesNotContain("<div class=\"topbar-side is-right\"></div>");
    }

    @Test
    @DisplayName("feature 统计并入顶部 KPI 卡（新增 Features 卡），Feature overview 下不再有统计卡")
    void featureStatsLiveInKpiRowNotUnderFeatureOverview() throws Exception {
        String html = AggregateBuilder.renderIndexToString(List.of(OutcomeFixtures.full()));

        //  KPI 行第一张即 Features 卡（6 卡：Features / Scenarios / Automated / Manual / Pass rate / Failed）
        assertThat(html)
                .contains("<div class=\"label\">Features</div>")
                .contains("<div class=\"pct\">executed in this run</div>");
        //  Feature overview 卡内不再有 fo-stats 统计磁贴（2026-10-22 用户要求"去除"）
        assertThat(html).doesNotContain("class=\"fo-stats\"");
    }

    @Test
    @DisplayName("Environment 为 Statistics 卡内首行全宽横带（图表之前）")
    void environmentIsFullWidthBandAboveCharts() throws Exception {
        String html = AggregateBuilder.renderIndexToString(List.of(OutcomeFixtures.full()));

        //  2026-11-22：环境信息移到统计卡第一行，图表排在其后
        assertThat(html)
                .contains("class=\"env-band\"")
                .contains("class=\"env-items\"")
                .contains("class=\"env-item\"");
        assertThat(html.indexOf("class=\"env-band\""))
                .isLessThan(html.indexOf("class=\"stats-grid\""));
        //  不再是统计栅格里的第四列，也不是独立卡片
        assertThat(html).doesNotContain("<div class=\"stat-title\">Environment</div>");
        assertThat(html).doesNotContain("<h3><span class=\"icon\"></span>Environment</h3>");
        //  有浏览器数据时才把 Browsers 作为环境行末项（单测环境无浏览器数据，故条件断言）
        if (html.contains("browser-bar")) {
            assertThat(html).contains("class=\"env-item-browsers\"");
        }
    }

    @Test
    @DisplayName("不再展示 All scenarios 明细表；Feature overview 提供名称/问题/类型/通过率筛选")
    void featureOverviewReplacesAllScenariosAndIsFilterable() throws Exception {
        String html = AggregateBuilder.renderIndexToString(List.of(OutcomeFixtures.full()));

        // case 多时 All scenarios 信息密度过低（2026-10-22 用户要求移除）
        assertThat(html)
                .doesNotContain("All scenarios (")
                .doesNotContain("id=\"sc-body\"");
        // Feature overview 承担唯一定位入口 → 必须有筛选控件与行级数据属性
        assertThat(html)
                .contains("id=\"fo-body\"")
                .contains("id=\"fo-name\"")
                .contains("id=\"fo-issues\"")
                .contains("id=\"fo-type\"")
                .contains("id=\"fo-rate\"")
                .contains("class=\"filter-row\"")
                .contains("class=\"fo-row clickable\"")
                .contains("data-issues=")
                .contains("data-manual=")
                .contains("data-rate=");
        // Feature 筛选是「列出全部 feature 名字供选择」的下拉，不是输入框；并提供 Reset
        assertThat(html)
                .contains("<select id=\"fo-name\"")
                .contains("All features</option>")
                .contains("id=\"fo-reset\"")
                .doesNotContain("<input type=\"search\" id=\"fo-name\"");
    }

    @Test
    @DisplayName("Automated vs Manual 与 Result distribution 同排版：dist-list 行 + stack-bar 进度条")
    void automatedVsManualMatchesResultDistribution() throws Exception {
        String html = AggregateBuilder.renderIndexToString(List.of(OutcomeFixtures.full()));

        // 两块都必须用 dist-list + stack-bar（此前 Automated vs Manual 用 legend 且无进度条）
        assertThat(html).doesNotContain("class=\"legend\"");
        int distLists = countOccurrences(html, "class=\"dist-list\"");
        int stackBars = countOccurrences(html, "class=\"stack-bar\"");
        assertThat(distLists).isEqualTo(2);
        assertThat(stackBars).isEqualTo(2);
    }

    @Test
    @DisplayName("Feature overview 显示完整文件名，链接仍由 storyName 生成 feature-login.html")
    void featureGroupShowsFileNameButKeepsSlugLink() throws Exception {
        String html = AggregateBuilder.renderIndexToString(List.of(OutcomeFixtures.full()));

        assertThat(html)
                .contains(">Authentication.feature</span>")
                .contains("<option value=\"Authentication\">Authentication.feature</option>")
                .contains("data-name=\"Authentication\"")
                .contains("href=\"feature-authentication.html\"");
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
}
