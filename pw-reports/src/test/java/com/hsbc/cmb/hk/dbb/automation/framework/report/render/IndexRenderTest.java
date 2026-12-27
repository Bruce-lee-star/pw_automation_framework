package com.hsbc.cmb.hk.dbb.automation.framework.report.render;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hsbc.cmb.hk.dbb.automation.framework.report.config.PwReportsConfig;
import com.hsbc.cmb.hk.dbb.automation.framework.report.model.AttemptRecord;
import com.hsbc.cmb.hk.dbb.automation.framework.report.model.TestOutcome;
import com.hsbc.cmb.hk.dbb.automation.framework.report.model.TestResult;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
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
    @DisplayName("Rerun 是页面级 tab：横向柱总览 + 轮次 tab + feature→case 下钻，不再嵌进 Statistics（2026-11-29）")
    void rerunIsPageLevelTab() throws Exception {
        TestOutcome o = OutcomeFixtures.full();
        o.setFirstStartTime("2026-11-11T10:00:00+08:00"); // 首轮开始
        o.setStartTime("2026-11-11T10:30:00+08:00");      // 重跑时刻（已被覆盖）
        o.setEndTime("2026-11-11T10:35:00+08:00");
        o.setAttempt(2);
        // 显式构造两轮：R1 成功、R2 失败（= 回归）。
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
                // 轮次信息不再占顶栏
                .doesNotContain("rerun ×")
                .doesNotContain("attempt-chart")
                // 页面级 tab：Overview / Rerun 与内容区同级，页面上只有这一层 tab
                .contains("class=\"page-tabs\"")
                .contains("data-tab=\"stats\"")
                .contains("data-tab=\"rerun\"")
                .doesNotContain("class=\"report-tabs\"")
                .doesNotContain("rr-rail")
                .doesNotContain("rerun-tabs")
                // 1. 总览：横向柱，一轮一行（含首跑 R1），条内绿=PASSED / 红=FAILED
                .contains("class=\"rr-bars\"")
                .contains("class=\"rr-bar-track\"")
                .contains("class=\"rr-bar-seg is-pass\"")
                .contains("class=\"rr-bar-seg is-fail\"")
                .contains(">R1<")
                .contains(">R2<")
                .contains("Execution attempts")
                .contains("attempts total")
                .contains("Baseline")
                .contains("rerun count starts at R2.")
                .doesNotContain("first run")
                // 时间与通过率写在条行内（用户口径），不再另开一张每轮汇总表；
                // 通过率/失败率按邮件报告口径写在条下方（不再压在条上），
                // 行内起止时刻与页面顶部 Started/Ended 同格式；横轴刻度随最长条动态变化
                .contains("class=\"rr-bar-sub\"")
                .contains("class=\"rr-rate is-pass\"")
                .contains("class=\"rr-rate is-fail\"")
                .contains("Pass rate ")
                .contains("Fail rate ")
                //  率与数量之间必须有可见分隔，否则会贴成 "76.2%16 / 21 passed"
                .contains("</b> · ")
                .doesNotContain("rr-bar-pct")
                .contains("class=\"rr-axis-scale\"")
                // 刻度用百分比落格（数量与具体格式由 ReportView.attemptAxisTicks 决定）
                .contains("<i style=\"left:")
                .doesNotContain("rr-bar-rate")
                .contains("class=\"rr-bar-dur\"")
                .contains("class=\"rr-bar-window\"")
                .doesNotContain("tbl rr-sum")
                // 2. 执行轮次 tab：R1 Baseline + R2 rerun；点条也能切到该轮
                .contains("class=\"rr-page\"")
                .contains("data-tab=\"rr-1\"")
                .contains("class=\"rr-baseline-tag\">Baseline</span>")
                .contains("data-tab=\"rr-2\"")
                .contains("data-tab-target=\"rr-2\"")
                .contains("data-tab-target=\"rr-1\"")
                .contains("title=\"Round 2 · ")
                // 3. 轮内与 Overview 同源：KPI 卡用 .kpis/.kpi，feature 列表复用 Overview 的 .tbl
                .contains("class=\"kpis rr-kpis\"")
                .contains("<div class=\"label\">Pass rate</div>")
                //  Duration 不再是独立卡片：挪到 Feature overview 的副标题里（2026-11-29 用户要求）
                .doesNotContain("<div class=\"label\">Duration</div>")
                .doesNotContain("rr-num-sm")
                .contains(" · Duration ")
                .contains("class=\"card\"")
                //  轮内 Feature overview 与 Overview 同一宏：同样 7 列表头 + 筛选行 + feature 行
                .contains("class=\"tbl fo-tbl\"")
                .contains("<th class=\"num-cell\">Scenarios</th>")
                .contains("<th class=\"num-cell\">Issues (runner)</th>")
                .contains("class=\"filter-row\"")
                .contains("id=\"r2-fo-name\"")
                .contains("class=\"bar-mini\"")
                .contains("Authentication.feature")
                .contains("href=\"feature-authentication-r2.html\"")
                //  旧的可展开 case 行与时间线 chip 已移除（用户明确"不需要折叠展开"）
                .doesNotContain("rr-feat-tbl")
                .doesNotContain("rr-expand")
                .doesNotContain("data-rr-cases")
                .doesNotContain("rr-chip")
                .doesNotContain(">Attempts<")
                //  结果只有 Passed / Failed：变化态（Fixed / regressed / still failing）不再出现在 UI
                .doesNotContain(">Fixed<")
                .doesNotContain(">Regressed<")
                .doesNotContain("regressed")
                .doesNotContain("still failing")
                .doesNotContain("is-current");

        //  重设计核心：KPI / 环境 / 构成环形图 / Feature overview 属运行级信息，
        //  只出现一次，不能随 rerun 轮次重复（旧版每轮复制一份整页）。
        assertThat(countOccurrences(html, "class=\"kpis\"")).isEqualTo(1);
        assertThat(countOccurrences(html, "class=\"env-band\"")).isEqualTo(1);
        //  Feature overview 表：Overview 一张 + R1 Baseline pane 一张 + 第 2 轮 pane 一张
        assertThat(countOccurrences(html, "class=\"tbl fo-tbl\"")).isEqualTo(3);
        assertThat(countOccurrences(html, "class=\"filter-row\"")).isEqualTo(3);
        assertThat(html)
                .doesNotContain("in this rerun round")
                .doesNotContain("class=\"rerun-dashboard\"");
    }

    @Test
    @DisplayName("Rerun 深链 #rerun-Rn：下钻页返回时打开 Rerun tab 并定位到那一轮")
    void rerunDeepLinkRestoresRound() throws Exception {
        String html = AggregateBuilder.renderIndexToString(List.of(OutcomeFixtures.full()));
        assertThat(html)
                //  从 hash 解析轮次号，而不是只打开 Rerun tab 让默认 R2 顶上
                .contains("function openFromHash()")
                .contains("location.hash")
                .contains("rerun(?:-R(")
                .contains("activate(top, 'rerun')")
                .contains("activate(roundGroup, 'rr-' + Number(match[1]))")
                //  页面加载和 hash 变化都要生效（返回时是整页加载，页内改 hash 是 change）
                .contains("window.addEventListener('hashchange', openFromHash)")
                .contains("openFromHash();");
    }

    @Test
    @DisplayName("总览条落在轮次 tab 组内：data-tab-target 靠 closest 解析所属组，放到组外会静默失效")
    void rerunBarTargetsLiveInsideRoundTabGroup() throws Exception {
        TestOutcome o = OutcomeFixtures.full();
        o.setAttempt(2);
        AttemptRecord first = new AttemptRecord();
        first.setAttempt(1);
        first.setResult("SUCCESS");
        AttemptRecord second = new AttemptRecord();
        second.setAttempt(2);
        second.setResult("FAILURE");
        o.setAttemptHistory(List.of(first, second));

        String html = AggregateBuilder.renderIndexToString(List.of(o));

        //  点的条必须先经过轮次 tab 组容器，才能命中本层的 pane；
        //  组外（例如挂在整张卡上）时 closest 会命中外层 Overview/Rerun 组，点击无任何反应。
        int group = html.indexOf("class=\"rr-page\"");
        int bar = html.indexOf("data-tab-target=\"rr-2\"");
        int pane = html.indexOf("id=\"rr-round-2\"");
        assertThat(group).isGreaterThan(-1);
        assertThat(bar).isGreaterThan(group);
        assertThat(bar).isLessThan(pane);
        //  首跑也有 Baseline Tab，柱状条可以切到对应 pane
        assertThat(html).contains("data-tab-target=\"rr-1\"")
                .contains("id=\"rr-round-1\"");
    }

    @Test
    @DisplayName("100 轮执行：100 根横条 + 100 个轮次 tab（R1 Baseline + R2…R100），一轮一张 Feature overview")
    void manyRerunRoundsStayReadable() throws Exception {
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

        // R1…R100 每轮一根横条；R1 Baseline + R2…R100 一轮一个 tab + pane
        assertThat(countOccurrences(html, "class=\"rr-bar-track\"")).isEqualTo(100);
        // rerun 次数按真实轮数显示（R1 baseline 不计入），100 轮 = 99 reruns，不做封顶
        assertThat(html).contains("99 reruns · 100 attempts total");
        // 横轴只画一根，不随轮次重复
        assertThat(countOccurrences(html, "class=\"rr-axis-scale\"")).isEqualTo(1);
        assertThat(countOccurrences(html, "data-tab=\"rr-")).isEqualTo(100 * 2);
        // 每轮一张 Feature overview（100 张）+ Overview 自己那张 = 101 张，
        // 每张带一份表头筛选（id 以轮次为前缀，互不冲突）
        assertThat(countOccurrences(html, "class=\"tbl fo-tbl\"")).isEqualTo(101);
        assertThat(countOccurrences(html, "class=\"filter-row\"")).isEqualTo(101);
        assertThat(html)
                .contains("id=\"rr-round-100\"")
                .contains(">R100<")
                .contains("id=\"r100-fo-name\"")
                //  用例链接仍落到该轮独立页面
                .contains("-r2.html")
                .doesNotContain("rr-feat-tbl")
                .doesNotContain("rr-expand")
                .doesNotContain("rr-cases");
    }

    @Test
    @DisplayName("无 rerun 时不渲染 Rerun tab（Overview 直接铺开，不出现空壳 tab 栏）")
    void noRerunTabWhenNoRerun() throws Exception {
        TestOutcome o = OutcomeFixtures.full(); // 默认 attempt=1，无重跑
        String html = AggregateBuilder.renderIndexToString(List.of(o));

        assertThat(html)
                .doesNotContain("data-tab=\"rerun\"")
                // 无重跑：保留 pane 容器（它本身不可见）但不渲染 tab 栏 —— 不能出现只有一个 tab 的空壳
                .doesNotContain("class=\"tab-bar\"")
                .doesNotContain("rr-bars")
                .doesNotContain("rr-feat")
                .doesNotContain("rr-rail")
                .doesNotContain("rerun-card")
                .doesNotContain("attempt-chart")
                // 三块统计仍在
                .doesNotContain("Automated vs Manual")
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
                .doesNotContain("Automated vs Manual")
                .contains("Result distribution")
                .contains("Duration distribution")
                .contains("hist2-bar")
                // 标题右上的 "composition · results · execution time" 与三块图表标题重复，已删除
                .doesNotContain("composition · results · execution time");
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
                .contains("Ended ")
                //  Started / Ended 分两行，不能再用单行中点连接
                .doesNotContain(" · Ended ");
        assertThat(html.indexOf("Started ")).isLessThan(html.indexOf("Ended "));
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
                .isLessThan(html.indexOf("class=\"stats-grid no-composition\""));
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
                .contains("All features / classes</option>")
                .contains("id=\"fo-reset\"")
                .doesNotContain("<input type=\"search\" id=\"fo-name\"");
    }

    @Test
    @DisplayName("Result distribution 用 dist-list 行 + stack-bar 进度条，不再显示 Automated vs Manual")
    void resultDistributionUsesDistListAndStackBar() throws Exception {
        String html = AggregateBuilder.renderIndexToString(List.of(OutcomeFixtures.full()));

        assertThat(html)
                .doesNotContain("class=\"legend\"")
                .doesNotContain("Automated vs Manual");
        assertThat(countOccurrences(html, "class=\"dist-list\"")).isEqualTo(1);
        assertThat(countOccurrences(html, "class=\"stack-bar\"")).isEqualTo(1);
    }

    @Test
    @DisplayName("Type 筛选将 Feature 与 Test class 合并为同一个筛选项")
    void typeFilterMergesFeatureAndClass() throws Exception {
        String html = AggregateBuilder.renderIndexToString(List.of(OutcomeFixtures.full()));

        assertThat(html)
                .contains("<option value=\"feature-class\">Feature / Test class</option>")
                .doesNotContain("<option value=\"feature\">Feature</option>")
                .doesNotContain("<option value=\"class\">Test class</option>")
                .doesNotContain("tv === 'feature'")
                .doesNotContain("tv === 'class'");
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

    @Test
    @DisplayName("同目录有迁移产物时 UI 统计图与 API 统计并列保留，不出迁移报告直达链接")
    void keepsUiStatisticsAndOmitsMigrationLinkWhenArtifactExists(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve(MigrationReportLink.HTML_FILE), "<html>migration</html>",
                StandardCharsets.UTF_8);
        Files.writeString(dir.resolve(MigrationReportLink.JSON_FILE),
                "{\"summary\":{\"verdict\":\"FAIL\",\"withError\":2,\"totalApis\":5,\"equal\":3}}",
                StandardCharsets.UTF_8);

        AggregateBuilder.writeIndex(dir, List.of(OutcomeFixtures.full()));
        String html = Files.readString(dir.resolve("index.html"), StandardCharsets.UTF_8);

        assertThat(html)
                .contains("class=\"stats-grid no-composition with-api-compare\"")
                .contains("class=\"donut-box\"")
                .contains("class=\"dist-list\"")
                .contains("class=\"stack-bar\"")
                .contains("data-section=\"api-compare-chart\"")
                .doesNotContain("api-compare-strip")
                .doesNotContain("<span class=\"k\">Result</span><span class=\"v\">")
                .doesNotContain("data-migration-link")
                .doesNotContain("View full migration comparison report")
                .doesNotContain("data-section=\"migration-entry\"");
        assertThat(countOccurrences(html, "class=\"kpi\"")).isEqualTo(6);
    }

    @Test
    @DisplayName("同目录无迁移产物时 index 零渲染迁移入口（页面结构与旧版一致）")
    void omitsMigrationEntryWhenArtifactAbsent(@TempDir Path dir) throws Exception {
        AggregateBuilder.writeIndex(dir, List.of(OutcomeFixtures.full()));
        String html = Files.readString(dir.resolve("index.html"), StandardCharsets.UTF_8);

        assertThat(html)
                .doesNotContain("data-migration-link")
                .doesNotContain("migration-report.html");
    }

    @Test
    @DisplayName("迁移产物落盘后刷新：从 per-case JSON 重建 outcomes，index 保留 UI 统计图并补充 API 统计，email 出现迁移摘要")
    void migrationArtifactRefreshRebuildsIndexAndEmail(@TempDir Path dir) throws Exception {
        TestOutcome outcome = OutcomeFixtures.full();
        Path caseDir = dir.resolve(outcome.getOutcomeId());
        Files.createDirectories(caseDir);
        Files.writeString(caseDir.resolve(outcome.getOutcomeId() + ".json"),
                new ObjectMapper().writeValueAsString(outcome), StandardCharsets.UTF_8);
        // 汇总文件不是 outcome；迁移报告 JSON 也不能被当成 case 读进渲染模型
        Files.writeString(dir.resolve("pw-summary.json"),
                "{\"outcomeId\":\"must-be-skipped-summary\"}", StandardCharsets.UTF_8);
        Files.writeString(dir.resolve(MigrationReportLink.HTML_FILE), "<html>migration</html>",
                StandardCharsets.UTF_8);
        Files.writeString(dir.resolve(MigrationReportLink.JSON_FILE),
                "{\"summary\":{\"verdict\":\"FAIL\",\"withError\":2,\"totalApis\":5,\"equal\":3}}",
                StandardCharsets.UTF_8);

        MigrationArtifactRefresh.refresh(dir);

        String index = Files.readString(dir.resolve("index.html"), StandardCharsets.UTF_8);
        String email = Files.readString(dir.resolve("email-report.html"), StandardCharsets.UTF_8);
        assertThat(index)
                .contains("class=\"stats-grid no-composition with-api-compare\"")
                .contains("data-section=\"api-compare-chart\"")
                .doesNotContain("api-compare-strip")
                .doesNotContain("<span class=\"k\">Result</span><span class=\"v\">")
                .doesNotContain("data-migration-link")
                .doesNotContain("View full migration comparison report")
                .doesNotContain("data-section=\"migration-entry\"")
                .doesNotContain("must-be-skipped-summary");
        assertThat(email)
                .contains("data-section=\"migration-summary\"")
                .contains("API comparison result:")
                .contains("2 mismatched calls")
                .doesNotContain("<script");
    }

    @Test
    @DisplayName("compare-only 输出根无 per-case JSON 但有 latest.json 指针时，index/email 仍接线迁移报告")
    void migrationArtifactRefreshWiresCompareOnlyRoot(@TempDir Path dir) throws Exception {
        Instant run = Instant.now().minusSeconds(120);
        String html = compareOnlyFixture(dir, runId(run),
                "http://legacy.example.test", runId(run.minusSeconds(60)),
                "http://target.example.test", runId(run));

        MigrationArtifactRefresh.refresh(dir);

        String index = Files.readString(dir.resolve("index.html"), StandardCharsets.UTF_8);
        String email = Files.readString(dir.resolve("email-report.html"), StandardCharsets.UTF_8);
        assertThat(index)
                .contains("class=\"stats-grid no-composition with-api-compare\"")
                .contains("class=\"donut-box\"")
                .contains("data-section=\"api-compare-chart\"")
                .contains("data-diff-category=\"BLOCKING\"")
                .contains("<b>3</b> <span class=\"pct2\">100%</span>")
                .doesNotContain(">Match<")
                .doesNotContain("api-compare-strip")
                .doesNotContain("http://legacy.example.test")
                .doesNotContain("http://target.example.test")
                .doesNotContain("data-migration-link")
                .doesNotContain("View full migration comparison report")
                .doesNotContain("data-section=\"migration-entry\"");
        assertThat(email)
                .contains("data-section=\"migration-summary\"")
                .contains("API comparison result:")
                .contains("Mismatch")
                .contains("http://legacy.example.test")
                .contains("http://target.example.test")
                .doesNotContain("Ignored fields (excluded from comparison):");
        assertThat(dir.resolve("assets/report-v2.css")).isRegularFile();
    }

    @Test
    @DisplayName("第二次运行指针指向新 runId 时，不覆盖已发布的 index/email")
    void migrationArtifactRefreshDoesNotOverwritePublishedIndex(@TempDir Path dir) throws Exception {
        Instant first = Instant.now().minusSeconds(120);
        Instant second = Instant.now();
        compareOnlyFixture(dir, runId(first),
                "http://legacy.example.test", runId(first.minusSeconds(60)),
                "http://target.example.test", runId(first));
        MigrationArtifactRefresh.refresh(dir);

        compareOnlyFixture(dir, runId(second),
                "http://legacy2.example.test", runId(second.minusSeconds(60)),
                "http://target2.example.test", runId(second));

        MigrationArtifactRefresh.refresh(dir);

        String index = Files.readString(dir.resolve("index.html"), StandardCharsets.UTF_8);
        assertThat(index)
                .contains("data-section=\"api-compare-chart\"")
                .doesNotContain("api-compare-strip")
                .doesNotContain("http://legacy.example.test")
                .doesNotContain("http://target.example.test")
                .doesNotContain("http://legacy2.example.test")
                .doesNotContain("http://target2.example.test");
    }

    @Test
    @DisplayName("index 将 Feature 与 Test class 合并为同级总览，KPI/Statistics 用 API 实测数据填充且不另设 Migration 卡")
    void indexWiresApiClassOverviewFromManifest(@TempDir Path dir) throws Exception {
        Instant run = Instant.now().minusSeconds(60);
        String html = compareOnlyFixture(dir, runId(run),
                "http://legacy.example.test", runId(run.minusSeconds(60)),
                "http://target.example.test", runId(run));
        Path compareDir = dir.resolve(html).getParent();
        Files.writeString(compareDir.resolve("class-EqualE2ETest.html"), "<html>class</html>",
                StandardCharsets.UTF_8);
        Files.writeString(compareDir.resolve("class-index.json"),
                "{\"classes\":[{\"className\":\"EqualE2ETest\",\"pageHref\":\"class-EqualE2ETest.html\","
                        + "\"cases\":\"2\",\"passedCases\":\"1\",\"failedCases\":\"1\",\"passPct\":\"50\","
                        + "\"occurrences\":\"3\",\"blockingApis\":\"1\",\"blocking\":\"1\","
                        + "\"mismatch\":\"1\",\"ignored\":\"2\","
                        + "\"worstVerdict\":\"FAIL\",\"worstVerdictLabel\":\"Mismatch\"}]}",
                StandardCharsets.UTF_8);

        MigrationArtifactRefresh.refresh(dir);

        String index = Files.readString(dir.resolve("index.html"), StandardCharsets.UTF_8);
        String classHref = html.replace("migration-report.html", "class-EqualE2ETest.html");
        assertThat(index)
                .contains("Feature / Test class overview")
                .contains("data-section=\"feature-class-overview\"")
                .contains("data-section=\"api-kpis\"")
                .contains("Test classes")
                .contains("href=\"" + classHref + "\"")
                .contains("EqualE2ETest")
                .contains("Mismatch")
                .contains("data-kind=\"class\"")
                .contains(">50%")
                .doesNotContain("data-migration-link")
                .doesNotContain("View full migration comparison report")
                .doesNotContain("data-section=\"migration-entry\"")
                .doesNotContain("API Migration");
        // KPI 共 7 张（Test result 轴 3 张 + Comparison result 轴 4 张），统计图并列保留
        assertThat(countOccurrences(index, "class=\"kpi\"")).isEqualTo(7);
        assertThat(index)
                .contains("data-section=\"test-result-axis\"")
                .contains("data-section=\"comparison-result-axis\"")
                .contains("data-section=\"api-comparison-kpis\"");
        assertThat(index).contains("class=\"stats-grid no-composition with-api-compare\"").contains("data-section=\"api-compare-chart\"");
        assertThat(index)
                .contains("<div class=\"label\">Test classes</div><div class=\"num\">1</div>")
                .contains("<div class=\"label\">Mismatch</div><div class=\"num\" style=\"color:var(--diff-mismatch)\">1</div>")
                .contains("<div class=\"label\">Missing field</div>")
                .contains("<div class=\"label\">Extra field</div>")
                .contains("<div class=\"label\">Ignored fields</div>")
                .doesNotContain(">Match<")
                .doesNotContain("</span>Test class overview<span");
    }

    @Test
    @DisplayName("compare-only 根的真实统计图：用例 Result distribution + API Comparison result 饼图 / 用例级耗时 / 两轮窗口")
    void compareOnlyChartsUseApiEvidence(@TempDir Path dir) throws Exception {
        Instant run = Instant.now().minusSeconds(60);
        String html = compareOnlyFixture(dir, runId(run),
                "http://legacy.example.test", runId(run.minusSeconds(60)),
                "http://target.example.test", runId(run));
        Path compareDir = dir.resolve(html).getParent();
        Files.writeString(compareDir.resolve("class-C.html"), "<html>class</html>",
                StandardCharsets.UTF_8);
        Files.writeString(compareDir.resolve("class-index.json"),
                "{\"classes\":[{\"className\":\"C\",\"pageHref\":\"class-C.html\","
                        + "\"cases\":2,\"passedCases\":1,\"failedCases\":1,"
                        + "\"outcomeAvailable\":true,\"occurrences\":4}]}",
                StandardCharsets.UTF_8);
        Files.writeString(compareDir.resolve("migration-report.json"),
                "{\"summary\":{\"verdict\":\"FAIL\",\"withError\":3,\"totalApis\":4,\"hardFailures\":2},"
                        + "\"runs\":{\"baseline\":{\"run\":{\"durationMs\":3105},"
                        + "\"cases\":[{\"logicalCaseKey\":\"C1\",\"durationMs\":200},"
                        + "{\"logicalCaseKey\":\"C2\",\"durationMs\":1500}]},"
                        + "\"candidate\":{\"run\":{\"durationMs\":4278},"
                        + "\"cases\":[{\"logicalCaseKey\":\"C1\",\"durationMs\":300},"
                        + "{\"logicalCaseKey\":\"C2\",\"durationMs\":1800}]}},"
                        + "\"apis\":["
                        + "{\"logicalCaseKey\":\"C1\",\"verdict\":\"EQUAL\",\"baseline\":{\"elapsedMs\":28},\"candidate\":{\"elapsedMs\":31}},"
                        + "{\"logicalCaseKey\":\"C1\",\"verdict\":\"FAIL\",\"baseline\":{\"elapsedMs\":150},\"candidate\":{\"elapsedMs\":160}},"
                        + "{\"logicalCaseKey\":\"C2\",\"verdict\":\"FAIL\",\"baseline\":{\"elapsedMs\":800},\"candidate\":{\"elapsedMs\":900},"
                        + "\"diffs\":["
                        + "{\"level\":\"ERROR\",\"type\":\"FIELD_MISMATCH\",\"diffClass\":\"MISMATCH\"},"
                        + "{\"level\":\"ERROR\",\"type\":\"FIELD_MISSING\",\"diffClass\":\"MISMATCH\"},"
                        + "{\"level\":\"ERROR\",\"type\":\"FIELD_EXTRA\",\"diffClass\":\"MISMATCH\"},"
                        + "{\"level\":\"IGNORE\",\"type\":\"IGNORED\",\"diffClass\":\"IGNORED\","
                        + "\"path\":\"response.headers.date\",\"policySource\":\"GLOBAL\"}]},"
                        + "{\"logicalCaseKey\":\"C2\",\"verdict\":\"FAIL\",\"baseline\":{\"elapsedMs\":1200},\"candidate\":{\"elapsedMs\":1500}}"
                        + "]}",
                StandardCharsets.UTF_8);

        MigrationArtifactRefresh.refresh(dir);

        String index = Files.readString(dir.resolve("index.html"), StandardCharsets.UTF_8);
        assertThat(index)
                .contains("class=\"stats-grid no-composition with-api-compare\"")
                .doesNotContain("Automated vs Manual")
                .contains("data-section=\"api-compare-chart\"")
                // Result distribution：用例级通过/失败，来自 class-index.json
                .contains(">Passed<span class=\"n\">1</span><span class=\"pct2\">50%</span>")
                .contains(">Failed<span class=\"n\">1</span><span class=\"pct2\">50%</span>")
                // Comparison result 饼图：只含实际参与比对的三类差异，不展示 Match / Ignored
                .contains("data-section=\"api-compare-chart\"")
                .contains("API comparison")
                .contains("<b>5</b><span>differences</span>")
                .contains(">Mismatch</td>")
                .contains("<b>3</b> <span class=\"pct2\">60%</span>")
                .contains(">Missing field</td>")
                .contains(">Extra field</td>")
                .doesNotContain("ignored field difference(s) excluded from comparison")
                .doesNotContain("data-diff-category=\"IGNORED\"")
                .doesNotContain(">Match<")
                .doesNotContain("Match with warnings")
                .doesNotContain("Incomplete evidence")
                // Field comparison：API comparison 位于 Result / Duration 之间，分类表只列 Category / Count；
                // 忽略字段路径清单只在明细页展示，index 不铺字段级细节，也不显示 Result/Baseline/Target 条
                .contains("data-section=\"api-compare-card\"")
                .contains("data-section=\"api-diff-breakdown\"")
                .contains("<th>Category</th><th class=\"num\">Count</th>")
                .contains("data-diff-category=\"BLOCKING\"")
                .contains("data-diff-category=\"MISSING\"")
                .contains("data-diff-category=\"EXTRA\"")
                .doesNotContain("data-section=\"api-compare-ignored-note\"")
                .doesNotContain("data-diff-category=\"IGNORED\"")
                .doesNotContain("data-section=\"ignored-fields\"")
                .doesNotContain("response.headers.date · GLOBAL")
                .doesNotContain("api-compare-strip")
                .doesNotContain("Definition")
                .doesNotContain("Dynamic")
                .doesNotContain("<span class=\"k\">Mismatched fields</span>")
                .doesNotContain("<span class=\"k\">Mismatched calls</span>")
                // API calls KPI：从 class-index.json occurrences 与 migration-report.json apis 同口径核对
                .contains("<div class=\"label\">API calls</div><div class=\"num\">4</div>")
                // Duration distribution：按测试用例计数（2 个用例，每例两轮合计），不再按 API 调用次数计数
                .contains("title=\"300ms-1s: 1 test case(s) · baseline + candidate\"")
                .contains("title=\"3-10s: 1 test case(s) · baseline + candidate\"")
                .contains("<span>2 test case(s) · baseline + candidate</span>")
                .contains("<span>&lt;100ms</span>")
                .doesNotContain("API call(s) · baseline + candidate")
                // Execution timing：两轮真实窗口之和 3105+4278=7383ms → 7.4s；用例耗时合计 3800ms → 3.8s
                .contains("Baseline + target")
                .contains(">Average / case<")
                .contains("7.4s")
                .contains(">3.8s</span>")
                .contains(">1.9s</span>")
                .contains(">500 ms</span>")
                .doesNotContain("data-migration-link");
        assertThat(countOccurrences(index, "class=\"kpi\"")).isEqualTo(7);
    }

    @Test
    @DisplayName("对比结果失败不等于用例失败：无真实 runner 结果时 index 不伪造通过率或失败用例数")
    void compareOnlyDoesNotFabricateCaseOutcomeFromDiffs(@TempDir Path dir) throws Exception {
        Instant run = Instant.now().minusSeconds(60);
        String html = compareOnlyFixture(dir, runId(run),
                "http://legacy.example.test", runId(run.minusSeconds(60)),
                "http://target.example.test", runId(run));
        Path compareDir = dir.resolve(html).getParent();
        Files.writeString(compareDir.resolve("class-C.html"), "<html>class</html>",
                StandardCharsets.UTF_8);
        Files.writeString(compareDir.resolve("class-index.json"),
                "{\"classes\":[{\"className\":\"C\",\"pageHref\":\"class-C.html\","
                        + "\"cases\":2,\"passedCases\":0,\"failedCases\":0,\"blocking\":2,"
                        + "\"outcomeAvailable\":false,\"occurrences\":3}]}",
                StandardCharsets.UTF_8);
        Files.writeString(compareDir.resolve("migration-report.json"),
                "{\"summary\":{\"verdict\":\"FAIL\",\"withError\":2,\"totalApis\":3,\"hardFailures\":0},"
                        + "\"apis\":["
                        + "{\"logicalCaseKey\":\"C1\",\"verdict\":\"FAIL\",\"baseline\":{\"elapsedMs\":28},\"candidate\":{\"elapsedMs\":31}},"
                        + "{\"logicalCaseKey\":\"C1\",\"verdict\":\"FAIL\",\"baseline\":{\"elapsedMs\":150},\"candidate\":{\"elapsedMs\":160}},"
                        + "{\"logicalCaseKey\":\"C2\",\"verdict\":\"FAIL\",\"baseline\":{\"elapsedMs\":800},\"candidate\":{\"elapsedMs\":900}}"
                        + "]}",
                StandardCharsets.UTF_8);

        MigrationArtifactRefresh.refresh(dir);

        String index = Files.readString(dir.resolve("index.html"), StandardCharsets.UTF_8);
        assertThat(index)
                .contains("data-section=\"runner-outcome-unavailable\"")
                .contains("runner outcome not recorded in this comparison")
                .contains("<div class=\"label\">Test cases</div><div class=\"num\">2</div>")
                // Feature / Test class overview 同口径：不伪造 0% 通过率，也不把比对差异当 Issues
                .contains("data-outcome-available=\"false\"")
                .contains("data-rate=\"na\"")
                .contains("data-issues=\"0\"")
                .contains("data-section=\"outcome-unavailable\"")
                .contains("data-section=\"api-compare-chart\"")
                .doesNotContain(">Passed<span class=\"n\">")
                .doesNotContain(">Failed<span class=\"n\">");
    }

    @Test
    @DisplayName("BLOCKED 在 index 横幅与总览中独立展示，不写成 mismatched calls")
    void compareOnlyBlockedBannerAndOverview(@TempDir Path dir) throws Exception {
        Instant run = Instant.now().minusSeconds(60);
        String html = compareOnlyFixture(dir, runId(run),
                "http://legacy.example.test", runId(run.minusSeconds(60)),
                "http://target.example.test", runId(run));
        Path compareDir = dir.resolve(html).getParent();
        Files.writeString(compareDir.resolve("class-C.html"), "<html>class C</html>",
                StandardCharsets.UTF_8);
        Files.writeString(compareDir.resolve("class-index.json"),
                "{\"classes\":[{\"className\":\"C\",\"pageHref\":\"class-C.html\","
                        + "\"cases\":1,\"passedCases\":0,\"failedCases\":0,"
                        + "\"outcomeAvailable\":false,\"occurrences\":1,"
                        + "\"blockedApis\":1,\"blocked\":1,\"blocking\":0,"
                        + "\"worstVerdict\":\"BLOCKED\",\"worstVerdictLabel\":\"Blocked\"}]}",
                StandardCharsets.UTF_8);
        Files.writeString(compareDir.resolve("migration-report.json"),
                "{\"summary\":{\"verdict\":\"BLOCKED\",\"withError\":0,\"totalApis\":1,"
                        + "\"hardFailures\":0,\"blockedApis\":1},"
                        + "\"apis\":[{\"verdict\":\"BLOCKED\",\"blocked\":true,\"diffs\":[]}]}",
                StandardCharsets.UTF_8);

        MigrationArtifactRefresh.refresh(dir);

        String index = Files.readString(dir.resolve("index.html"), StandardCharsets.UTF_8);
        assertThat(index)
                .contains("data-section=\"comparison-blocked\"")
                .contains("1 API call(s) blocked — status expectation check failed")
                .contains("data-section=\"outcome-unavailable\"")
                .contains("badge v-BLOCKED")
                .doesNotContain("status expectation violated")
                .doesNotContain(">Passed<span class=\"n\">");
    }

    @Test
    @DisplayName("混合 runner 结果时显式标注部分可用，不把部分样本当全量通过率")
    void compareOnlyPartiallyRecordedRunnerOutcomeIsNotFullPassRate(@TempDir Path dir) throws Exception {
        Instant run = Instant.now().minusSeconds(60);
        String html = compareOnlyFixture(dir, runId(run),
                "http://legacy.example.test", runId(run.minusSeconds(60)),
                "http://target.example.test", runId(run));
        Path compareDir = dir.resolve(html).getParent();
        Files.writeString(compareDir.resolve("class-A.html"), "<html>class A</html>",
                StandardCharsets.UTF_8);
        Files.writeString(compareDir.resolve("class-B.html"), "<html>class B</html>",
                StandardCharsets.UTF_8);
        Files.writeString(compareDir.resolve("class-index.json"),
                "{\"classes\":["
                        + "{\"className\":\"A\",\"pageHref\":\"class-A.html\",\"cases\":1,"
                        + "\"passedCases\":1,\"failedCases\":0,\"outcomeAvailable\":true,\"occurrences\":1},"
                        + "{\"className\":\"B\",\"pageHref\":\"class-B.html\",\"cases\":1,"
                        + "\"passedCases\":0,\"failedCases\":0,\"outcomeAvailable\":false,\"occurrences\":1}]}",
                StandardCharsets.UTF_8);
        Files.writeString(compareDir.resolve("migration-report.json"),
                "{\"summary\":{\"verdict\":\"FAIL\",\"withError\":1,\"totalApis\":2,\"hardFailures\":0},"
                        + "\"apis\":[{\"logicalCaseKey\":\"A\",\"verdict\":\"EQUAL\"},"
                        + "{\"logicalCaseKey\":\"B\",\"verdict\":\"FAIL\"}]}",
                StandardCharsets.UTF_8);

        MigrationArtifactRefresh.refresh(dir);

        String index = Files.readString(dir.resolve("index.html"), StandardCharsets.UTF_8);
        assertThat(index)
                .contains("runner outcome partially recorded")
                .contains("Test runner outcome partially recorded")
                .contains("data-outcome-available=\"false\"")
                .doesNotContain(">Passed<span class=\"n\">")
                .doesNotContain(">Failed<span class=\"n\">");
    }

    @Test
    @DisplayName("旧产物缺 runs.*.cases 时 Duration distribution 仍按 logicalCaseKey 聚合为用例，绝不按 API call 计数")
    void compareOnlyDurationFallsBackToCaseGrouping(@TempDir Path dir) throws Exception {
        Instant run = Instant.now().minusSeconds(60);
        String html = compareOnlyFixture(dir, runId(run),
                "http://legacy.example.test", runId(run.minusSeconds(60)),
                "http://target.example.test", runId(run));
        Path compareDir = dir.resolve(html).getParent();
        Files.writeString(compareDir.resolve("class-C.html"), "<html>class</html>",
                StandardCharsets.UTF_8);
        Files.writeString(compareDir.resolve("class-index.json"),
                "{\"classes\":[{\"className\":\"C\",\"pageHref\":\"class-C.html\","
                        + "\"cases\":2,\"passedCases\":1,\"failedCases\":1,\"occurrences\":3}]}",
                StandardCharsets.UTF_8);
        Files.writeString(compareDir.resolve("migration-report.json"),
                "{\"summary\":{\"verdict\":\"FAIL\",\"withError\":2,\"totalApis\":3,\"hardFailures\":0},"
                        + "\"apis\":["
                        + "{\"logicalCaseKey\":\"C1\",\"verdict\":\"EQUAL\",\"baseline\":{\"elapsedMs\":28},\"candidate\":{\"elapsedMs\":31}},"
                        + "{\"logicalCaseKey\":\"C1\",\"verdict\":\"FAIL\",\"baseline\":{\"elapsedMs\":150},\"candidate\":{\"elapsedMs\":160}},"
                        + "{\"logicalCaseKey\":\"C2\",\"verdict\":\"FAIL\",\"baseline\":{\"elapsedMs\":800},\"candidate\":{\"elapsedMs\":900}}"
                        + "]}",
                StandardCharsets.UTF_8);

        MigrationArtifactRefresh.refresh(dir);

        String index = Files.readString(dir.resolve("index.html"), StandardCharsets.UTF_8);
        assertThat(index)
                .contains("<div class=\"label\">API calls</div><div class=\"num\">3</div>")
                .contains("title=\"300ms-1s: 1 test case(s) · baseline + candidate\"")
                .contains("title=\"1-3s: 1 test case(s) · baseline + candidate\"")
                .contains("<span>2 test case(s) · baseline + candidate</span>")
                .doesNotContain("API call(s) · baseline + candidate");
    }

    /** 与 MigrationEvidenceSink / ReactorCompareCoordinator 一致的 yyyyMMdd-HHmmss-<pid> 标识格式。 */
    private static String runId(Instant instant) {
        return DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
                .withZone(ZoneId.systemDefault()).format(instant) + "-" + ProcessHandle.current().pid();
    }

    private static String compareOnlyFixture(Path dir, String comparisonId,
                                             String baseUri, String baseRunId,
                                             String targetUri, String targetRunId) throws Exception {
        String html = "api-compare/" + comparisonId + "/migration-report.html";
        String json = "api-compare/" + comparisonId + "/migration-report.json";
        Path compareDir = dir.resolve("api-compare").resolve(comparisonId);
        Files.createDirectories(compareDir);
        Files.writeString(compareDir.resolve("migration-report.html"), "<html>migration</html>",
                StandardCharsets.UTF_8);
        Files.writeString(compareDir.resolve("migration-report.json"),
                "{\"summary\":{\"verdict\":\"FAIL\",\"withError\":3,\"totalApis\":3,\"hardFailures\":0}}",
                StandardCharsets.UTF_8);
        Files.writeString(dir.resolve(MigrationReportLink.POINTER_FILE),
                "{\"status\":\"OK\",\"comparisonId\":\"" + comparisonId
                        + "\",\"reportHtml\":\"" + html + "\",\"reportJson\":\"" + json + "\","
                        + "\"summary\":{\"verdict\":\"FAIL\",\"withError\":3,\"totalApis\":3,"
                        + "\"hardFailures\":0},"
                        + "\"baseline\":{\"baseUri\":\"" + baseUri + "\",\"runId\":\"" + baseRunId + "\"},"
                        + "\"target\":{\"baseUri\":\"" + targetUri + "\",\"runId\":\"" + targetRunId + "\"}}",
                StandardCharsets.UTF_8);
        return html;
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
