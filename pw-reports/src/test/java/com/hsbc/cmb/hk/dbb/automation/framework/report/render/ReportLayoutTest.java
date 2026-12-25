package com.hsbc.cmb.hk.dbb.automation.framework.report.render;

import com.hsbc.cmb.hk.dbb.automation.framework.report.config.PwReportsConfig;
import com.hsbc.cmb.hk.dbb.automation.framework.report.model.AttemptRecord;
import com.hsbc.cmb.hk.dbb.automation.framework.report.model.TestOutcome;
import com.hsbc.cmb.hk.dbb.automation.framework.report.model.TestResult;
import com.hsbc.cmb.hk.dbb.automation.framework.report.model.UserStory;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 报告信息架构门禁：
 * <ul>
 *   <li>Feature 页与总览页一致，统计区含“耗时直方图”（此前 feature 页缺失）；</li>
 *   <li>per-scenario 页提供回到所属 Feature 的链接与面包屑（此前只能回 Overview）。</li>
 * </ul>
 */
class ReportLayoutTest {

    @Test
    @DisplayName("Feature 页含统计模块与耗时直方图，并可回总览")
    void featurePageHasStatisticsAndHistogram(@TempDir Path dir) throws Exception {
        List<Path> pages = FeatureHtmlRenderer.writeFeatures(dir, List.of(OutcomeFixtures.full()));
        assertThat(pages).isNotEmpty();

        String html = Files.readString(pages.get(0), StandardCharsets.UTF_8);
        assertThat(html)
                .contains("Statistics")
                .contains("stats-grid")
                .contains("Duration distribution")
                .contains("hist2-bar")
                .contains("href=\"index.html\"")
                //  页面标题 / h2 / 面包屑展示完整 feature 文件名，链接文件名仍走稳定 slug
                .contains("<title>Authentication.feature · Feature</title>")
                .contains("<h2 class=\"feature-title\">Authentication.feature</h2>")
                .contains("class=\"crumbs\"")
                .contains("<b>Authentication.feature</b>");
        // Feature 页的耗时桶必须是本 feature 自己的（模板变量存在即渲染）
        assertThat(html).contains("Execution time");
    }

    @Test
    @DisplayName("Feature 页报告名三栏布局，与 overview / per-case 一致")
    void featureTopbarAlignsWithOverviewAndPerCase(@TempDir Path dir) throws Exception {
        List<Path> pages = FeatureHtmlRenderer.writeFeatures(dir, List.of(OutcomeFixtures.full()));
        String html = Files.readString(pages.get(0), StandardCharsets.UTF_8);

        assertThat(html)
                .contains("class=\"topbar-title\">")
                .contains("class=\"topbar-side is-right\"")
                .contains("← back to overview");
        // 旧写法：h1 写死 "Feature"、报告名被塞进右侧 meta —— 与 per-case 不一致
        assertThat(html).doesNotContain("<h1>Feature");
    }

    @Test
    @DisplayName("Feature 页 Duration 可排序，行上带 data-duration 数值")
    void featureDurationColumnIsSortable(@TempDir Path dir) throws Exception {
        List<Path> pages = FeatureHtmlRenderer.writeFeatures(dir, List.of(OutcomeFixtures.full()));
        String html = Files.readString(pages.get(0), StandardCharsets.UTF_8);

        assertThat(html)
                .contains("id=\"sort-duration\"")
                .contains("data-duration=\"")
                .contains("querySelectorAll('tr.sc-row')");
    }

    @Test
    @DisplayName("Feature 页筛选移到表头：Result / Scenario / Type 三列各带控件")
    void featureFiltersLiveInTableHeader(@TempDir Path dir) throws Exception {
        List<Path> pages = FeatureHtmlRenderer.writeFeatures(dir, List.of(OutcomeFixtures.full()));
        String html = Files.readString(pages.get(0), StandardCharsets.UTF_8);

        assertThat(html)
                .contains("class=\"filter-row\"")
                .contains("id=\"flt-result\"")
                .contains("id=\"flt-scenario\"")
                .contains("id=\"flt-type\"")
                .contains("data-name=\"");
        //  Scenario 与 index 的 Feature 一致：列出全部名字的下拉（非输入框），并带 Reset
        assertThat(html)
                .contains("<select id=\"flt-scenario\"")
                .contains("All scenarios</option>")
                .contains("id=\"flt-reset\"")
                .doesNotContain("id=\"flt-scenario\" placeholder");
        //  与表格脱节、且缺 Scenario 维度的上方工具栏已移除
        assertThat(html).doesNotContain("class=\"toolbar\"");
    }

    @Test
    @DisplayName("截图画廊支持左右箭头切图，序号 active / focus 状态同步")
    void screenshotGallerySupportsPrevNextNavigation() throws Exception {
        String html = HtmlRenderer.renderToString(OutcomeFixtures.full());

        assertThat(html)
                .contains("class=\"shot-nav shot-prev\"")
                .contains("class=\"shot-nav shot-next\"")
                .contains("id=\"shot-prev\"")
                .contains("id=\"shot-next\"")
                .contains("aria-label=\"Previous screenshot\"")
                .contains("aria-label=\"Next screenshot\"")
                // 序号按钮的键盘焦点必须可见（用户特别提到"注意序号的 focus"）
                .contains(".shot-pick:focus-visible")
                .contains("t.setAttribute('aria-pressed', on ? 'true' : 'false')")
                // 键盘左右切图
                .contains("e.key === 'ArrowLeft'")
                .contains("e.key === 'ArrowRight'");
    }

    @Test
    @DisplayName("per-case 的 started chip 用统一人读格式（首次开始），不再吐原始 ISO 串")
    void caseChipUsesHumanReadableFirstStart() throws Exception {
        TestOutcome o = OutcomeFixtures.full();
        o.setFirstStartTime("2026-11-11T10:00:00+08:00"); // 首轮开始
        o.setStartTime("2026-11-11T10:30:00+08:00");      // 重跑时刻
        o.setEndTime("2026-11-11T10:35:00+08:00");
        o.setAttempt(2);
        //  attemptHistory 与顶层时间同步（生产数据由 finish()/inheritRunHistory() 保证一致）
        AttemptRecord r1 = new AttemptRecord();
        r1.setAttempt(1);
        r1.setResult(TestResult.FAILURE.name());
        r1.setStartTime(o.getFirstStartTime());
        r1.setEndTime("2026-11-11T10:05:00+08:00");
        AttemptRecord r2 = new AttemptRecord();
        r2.setAttempt(2);
        r2.setResult(TestResult.FAILURE.name());
        r2.setStartTime(o.getStartTime());
        r2.setEndTime(o.getEndTime());
        o.setAttemptHistory(List.of(r1, r2));

        String html = HtmlRenderer.renderToString(o);

        String started = SummaryHtmlRenderer.humanTs(
                OffsetDateTime.parse("2026-11-11T10:00:00+08:00"), PwReportsConfig.reportZone());
        assertThat(html)
                .contains("started " + started)
                //  轮次信息不再占顶栏（改由 index 柱状图承载），但 duration chip 仍标注最后一次执行
                .doesNotContain("attempt 2")
                .doesNotContain("last run ")
                .contains("1.3s · last attempt")
                // 原先 chip 直接渲染 startTime 原始 ISO 串（带 T 与 offset）
                .doesNotContain("started 2026-11-11T10:30:00+08:00");
    }

    @Test
    @DisplayName("截图画廊序号连续（1/2），不随步骤号跳号（1/4）")
    void screenshotBadgesAreContiguousNotStepNumbers() throws Exception {
        //  用户反馈"截图序号是 1，3，5"：序号只能对「真有截图的步骤」递增。
        //  OutcomeFixtures.full() 的截图落在步骤 1 与步骤 4（步骤 2/3/5 无截图），
        //  故 badge 必须是 1、2，而 index 仍为真实步骤号 1、4（供 tooltip 定位）。
        List<Map<String, Object>> shots = HtmlRenderer.collectScreenshots(OutcomeFixtures.full());

        assertThat(shots).hasSize(2);
        assertThat(shots.get(0)).containsEntry("badge", "1").containsEntry("index", 1);
        assertThat(shots.get(1)).containsEntry("badge", "2").containsEntry("index", 4);

        String html = HtmlRenderer.renderToString(OutcomeFixtures.full());
        assertThat(html)
                .contains("data-badge=\"2\"")
                .contains("<span class=\"shot-pick-num\">2</span>")
                .doesNotContain("<span class=\"shot-pick-num\">4</span>");
    }

    @Test
    @DisplayName("Feature 页不再显示 Automated vs Manual：Result distribution 用 dist-list + stack-bar 各一份")
    void featureResultDistributionUsesDistListAndStackBar(@TempDir Path dir) throws Exception {
        List<Path> pages = FeatureHtmlRenderer.writeFeatures(dir, List.of(OutcomeFixtures.full()));
        String html = Files.readString(pages.get(0), StandardCharsets.UTF_8);

        assertThat(html)
                .doesNotContain("class=\"legend\"")
                .doesNotContain("Automated vs Manual");
        assertThat(count(html, "class=\"dist-list\"")).isEqualTo(1);
        assertThat(count(html, "class=\"stack-bar\"")).isEqualTo(1);
    }

    private static int count(String haystack, String needle) {
        int n = 0;
        int i = haystack.indexOf(needle);
        while (i >= 0) {
            n++;
            i = haystack.indexOf(needle, i + needle.length());
        }
        return n;
    }

    @Test
    @DisplayName("所有报告顶栏都不再显示 reportVersion（版本只留页脚）")
    void topbarsDoNotShowReportVersion(@TempDir Path dir) throws Exception {
        String index = AggregateBuilder.renderIndexToString(List.of(OutcomeFixtures.full()));
        String feature = Files.readString(
                FeatureHtmlRenderer.writeFeatures(dir, List.of(OutcomeFixtures.full())).get(0),
                StandardCharsets.UTF_8);
        String perCase = HtmlRenderer.renderToString(OutcomeFixtures.full());

        for (String html : List.of(index, feature, perCase)) {
            assertThat(html)
                    .as("顶栏区不得出现 reportVersion")
                    .doesNotContain("topbar-ver\">reportVersion");
        }
        //  页脚仍保留版本（诊断/追溯用），证明不是把版本信息整个删掉
        assertThat(perCase).contains("<footer>Scenario page · reportVersion");
        //  三栏结构保留（空右侧占位），报告名仍居中
        assertThat(perCase).contains("class=\"topbar-title\">");
        assertThat(feature).contains("class=\"topbar-title\">");
        assertThat(index).contains("class=\"topbar-title\">");
    }

    @Test
    @DisplayName("三份报告顶栏都显示运行窗口（生成/开始/结束），per-case 用自身执行窗口")
    void topbarsShowRunWindow(@TempDir Path dir) throws Exception {
        String index = AggregateBuilder.renderIndexToString(List.of(OutcomeFixtures.full()));
        String feature = Files.readString(
                FeatureHtmlRenderer.writeFeatures(dir, List.of(OutcomeFixtures.full())).get(0),
                StandardCharsets.UTF_8);
        String perCase = HtmlRenderer.renderToString(OutcomeFixtures.full());

        for (String html : List.of(index, feature, perCase)) {
            assertThat(html)
                    .as("顶栏应含运行窗口（Generated / Started / end）")
                    .contains("class=\"topbar-stack\"")
                    .contains("Generated at ")
                    .contains("Started ");
        }
        assertThat(index).contains("Ended ").doesNotContain(" · Ended ");
        assertThat(feature).contains("First round ended");   // feature 不含跨 feature 重跑间隔
        //  per-case 与 index 一致：Started / Ended 各占一行（2026-11-28 用户要求）
        assertThat(perCase)
                .contains("topbar-ver\">Started ")
                .contains("topbar-ver\">Ended ")
                .doesNotContain(" · Ended ");
        //  per-case 的窗口来自用例自身时间（fixture：2026-10-15T10:15:30.123+08:00 → 报告时区人读格式）
        assertThat(perCase).contains("Started " + ts("2026-10-15T10:15:30.123+08:00"));
    }

    @Test
    @DisplayName("时间窗口口径按页分工：index=整个运行、feature=该 feature、per-case=该用例")
    void runWindowScopeIsPerPage(@TempDir Path dir) throws Exception {
        //  fixture 用例：2026-10-15T10:15:30.123+08:00 → 10:15:31.456+08:00（Authentication）
        TestOutcome auth = OutcomeFixtures.full();
        TestOutcome checkout = new TestOutcome();
        checkout.setOutcomeId("checkout-1-user-checks-out");
        checkout.setName("User checks out");
        checkout.setUserStory(new UserStory("Checkout", "Checkout.feature", "features/checkout.feature"));
        checkout.setResult(TestResult.SUCCESS);
        checkout.setStartTime("2026-10-15T11:00:00.000+08:00");
        checkout.setEndTime("2026-10-15T11:05:00.000+08:00");
        checkout.setDuration(300000);
        List<TestOutcome> outcomes = List.of(auth, checkout);

        //  index：整个运行（最早开始 → 最晚结束）；时间按报告时区换算并带 (UTC±hh:mm) 后缀
        String index = AggregateBuilder.renderIndexToString(outcomes);
        assertThat(index)
                .contains("Started " + ts("2026-10-15T10:15:30.123+08:00"))
                .contains("Ended " + ts("2026-10-15T11:05:00.000+08:00"))
                .doesNotContain(" · Ended ");

        //  feature 页：各自的窗口，不再与 index 相同（2026-10-22 用户核对发现两者一模一样）
        List<Path> pages = FeatureHtmlRenderer.writeFeatures(dir, outcomes);
        assertThat(pages).isNotEmpty();
        List<String> featurePages = new ArrayList<>();
        for (Path p : pages) {
            featurePages.add(Files.readString(p, StandardCharsets.UTF_8));
        }
        assertThat(featurePages)
                .as("Authentication feature 页应显示该 feature 自己的首轮窗口")
                .anySatisfy(h -> assertThat(h)
                        .contains("Started " + ts("2026-10-15T10:15:30.123+08:00"))
                        .contains("First round ended " + ts("2026-10-15T10:15:31.456+08:00")))
                .as("Checkout feature 页应显示该 feature 自己的首轮窗口")
                .anySatisfy(h -> assertThat(h)
                        .contains("Started " + ts("2026-10-15T11:00:00.000+08:00"))
                        .contains("First round ended " + ts("2026-10-15T11:05:00.000+08:00")));
        //  Started / Ended 分两行：各自独立的 topbar-ver，不再拼成一行（2026-11-28 用户要求）
        assertThat(featurePages).allSatisfy(h -> assertThat(h)
                .contains("topbar-ver\">Started ")
                .contains("topbar-ver\">First round ended ")
                .doesNotContain(" · First round ended "));
        //  两个 feature 页都不是 index 的全量窗口
        assertThat(featurePages)
                .noneSatisfy(h -> assertThat(h)
                        .contains("Started " + ts("2026-10-15T10:15:30.123+08:00"))
                        .contains("First round ended " + ts("2026-10-15T11:05:00.000+08:00")));
    }

    @Test
    @DisplayName("Feature 头部改用 KPI 磁贴条，不再是大号通过率 + chips")
    void featureHeaderUsesKpiStrip(@TempDir Path dir) throws Exception {
        List<Path> pages = FeatureHtmlRenderer.writeFeatures(dir, List.of(OutcomeFixtures.full()));
        String html = Files.readString(pages.get(0), StandardCharsets.UTF_8);

        assertThat(html)
                .contains("class=\"kpis kpis-4\"")
                .contains("class=\"feature-title\"")
                .doesNotContain("class=\"feature-head\"")
                //  旧的「右侧大号通过率」块（.sub + 24px 数字）已移除
                .doesNotContain("<div class=\"sub\">Pass rate</div>");
        //  KPI 四块：Scenarios / Passed / Issues / Pass rate
        assertThat(count(html, "class=\"kpi\"")).isEqualTo(4);
    }

    @Test
    @DisplayName("统计栅格用 minmax(0,1fr)：列可收缩，不会互相溢叠")
    void statsGridCannotOverflowIntoNeighbours(@TempDir Path dir) throws Exception {
        String index = AggregateBuilder.renderIndexToString(List.of(OutcomeFixtures.full()));
        //  规则在共享样式表里（页面只 <link> 它），故直接读资源内容断言
        String css;
        try (var in = ReportLayoutTest.class.getClassLoader()
                .getResourceAsStream("assets/report-v2.css")) {
            assertThat(in).isNotNull();
            css = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        //  2026-11-29：Rerun 已移出统计栅格（独立 tab + 轮次胶囊 + 用例时间线），
        //  统计区回到「第一行三块 4/4/4 + 第二行 Execution timing 独占整行」。
        assertThat(css)
                .contains(".stats-grid { display:grid; grid-template-columns:repeat(12,minmax(0,1fr)); gap:22px 20px")
                .contains(".stats-grid > .composition-block { grid-row:1; grid-column:1 / span 4; }")
                .contains(".stats-grid > .duration-block { grid-row:1; grid-column:9 / span 4; }")
                .contains(".stats-grid > .timing-block { grid-row:2; grid-column:1 / span 12; }")
                .contains(".stats-grid > .timing-block .timing-row {")
                .contains(".wrap { max-width:1680px;")
                .contains(".stat-block > .donut-box { flex:1; align-items:center; }")
                .contains(".stat-block > .hist2 { flex:1; align-items:flex-start; }")
                .contains(".stat-block > .hist2-axis { margin-top:auto; }")
                .contains(".hist2-tracks { display:flex; gap:10px; height:128px;")
                .contains(".env-band {")
                .doesNotContain("grid-template-columns:1fr 1fr 1.2fr")
                //  旧「Rerun rounds 横向条形图」样式及其 :has() 分支已彻底移除，
                //  防止死样式回流（模板已不再产出 .rerun-block）。
                .doesNotContain(".rerun-block")
                .doesNotContain(":has(.rerun-block)")
                .doesNotContain(".attempt-track")
                .doesNotContain(".attempt-axis-row");
        //  新 Rerun 组件样式（2026-11-29 五次重设计）：横向柱 + 条下率文案 + 轮次 tab；
        //  KPI 卡与 feature 表复用 Overview 的 .kpis/.tbl.fo-tbl，本节不再有自己的指标带/网格/表格样式。
        assertThat(css)
                .contains(".page-tabs > .tab-bar > .tab-btn.is-active {")
                .contains(".page-tabs > .tab-pane.is-active { display:block; }")
                .contains(".rr-bar {")
                //  列宽只写在 --rr-cols：条行与横轴共用，避免条与刻度错位
                .contains(".rr-page { --rr-cols:")
                .contains("grid-template-columns:var(--rr-cols)")
                .contains(".rr-bar-track { display:flex; height:20px;")
                .contains(".rr-bar-seg.is-pass { background:#22c55e; }")
                .contains(".rr-bar-seg.is-fail { background:#ef4444; }")
                //  通过率/失败率写在条下方（与邮件报告同口径），条内不再压百分比标签（2026-11-29 用户要求）
                .contains(".rr-bar-sub { display:flex; flex-wrap:wrap; align-items:baseline;")
                .contains(".rr-rate.is-pass b { color:var(--success); }")
                .contains(".rr-rate.is-fail b { color:var(--failure); }")
                .contains(".rr-axis-scale { grid-column:2; position:relative;")
                .contains(".rr-axis-scale i:first-child { transform:none; }")
                .contains(".rr-axis-scale i:last-child { transform:translateX(-100%); }")
                .contains(".rr-page > .tab-pane.is-active { display:block; }")
                //  窄屏逐级收起起止时刻 / 耗时 / 首跑标记，条本身始终保留
                .contains("@media (max-width:1280px)")
                .contains(".rr-bar-window { display:none; }")
                .contains("@media (max-width:860px)")
                //  上一版（竖柱 / 汇总表 / 折叠轮次区块 / 8 格指标带 / 自定义 feature 网格）的样式必须清干净
                .doesNotContain(".rr-col-plot")
                .doesNotContain(".rr-sum")
                .doesNotContain(".rr-round-sum")
                //  条内百分比标签与 case 折叠表随"只显示 feature"下线（2026-11-29 用户要求）
                .doesNotContain(".rr-bar-pct")
                .doesNotContain(".rr-bar-nums")
                .doesNotContain(".rr-expand")
                .doesNotContain(".rr-caret")
                .doesNotContain(".rr-feat-row")
                .doesNotContain(".rr-cases")
                .doesNotContain(".rr-chip")
                .doesNotContain(".rr-state")
                .doesNotContain(".rr-feat-tbl")
                //  单独的通过率 mini 条与"耗时字号补丁"随 Duration 卡一起下线
                .doesNotContain(".rr-bar-rate")
                .doesNotContain(".rr-rate-bar")
                .doesNotContain("rr-num-sm")
                .doesNotContain(".rr-kpi ")
                .doesNotContain(".rr-feats-head")
                .doesNotContain(".rr-round-tabs")
                .doesNotContain(".rr-rail")
                .doesNotContain(".rr-pill")
                .doesNotContain(".rerun-tabs")
                .doesNotContain(".report-tabs")
                .doesNotContain(".rerun-dashboard");
        //  渲染出的页面确实引用该样式表
        assertThat(index).contains("assets/report-v2.css");
    }

    @Test
    @DisplayName("报告名过长时换行+缩小字体，build 信息可收缩，不互相重叠")
    void topbarTitleWrapsAndShrinksWhenLong() throws Exception {
        String css;
        try (var in = ReportLayoutTest.class.getClassLoader()
                .getResourceAsStream("assets/report-v2.css")) {
            assertThat(in).isNotNull();
            css = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        //  标题：不能 nowrap；min-width:0 + 断行 + clamp 字体（窄屏/长名缩小）。
        assertThat(css)
                .contains(".topbar-title")
                .doesNotContain("letter-spacing:.3px; white-space:nowrap")
                .contains("font-size:clamp(13px,1.5vw,18px)")
                .contains("white-space:normal")
                .contains("overflow-wrap:anywhere");
        //  build 区可收缩：stack 有 min-width:0，时间行去掉 nowrap，build pill 可 wrap。
        assertThat(css)
                .contains(".topbar-stack { line-height:1.6; min-width:0; }")
                .doesNotContain(".topbar-ver { font-size:12px; opacity:.85; white-space:nowrap; }")
                .contains("max-width:100%; flex-wrap:wrap");
    }

    @Test
    @DisplayName("步骤内联截图路径必须 HTML 转义，否则文件名含 & 时画廊正常但内联裂图")
    void inlineScreenshotPathIsHtmlEscaped() throws Exception {
        TestOutcome o = OutcomeFixtures.full();
        o.getTestSteps().get(0).setScreenshot("step-002-a&b.png");

        String html = HtmlRenderer.renderToString(o);

        assertThat(html).contains("src=\"screenshots/step-002-a&amp;b.png\"");
    }

    @Test
    @DisplayName("CI 托管（base href 指向报告根）时截图必须补 <outcomeId>/ 前缀，否则 404")
    void hostedScreenshotsResolveUnderOutcomeDirectory() throws Exception {
        TestOutcome o = OutcomeFixtures.full();
        String base = "https://ci.example/job/run/42/Test_20Report/";
        String prefix = base + o.getOutcomeId() + "/screenshots/";

        String html = HtmlRenderer.renderToString(o, base);

        assertThat(html)
                .contains("<base href=\"" + base + "\">")
                .contains("src=\"" + prefix + "step-001.png\"")
                .contains("src=\"" + prefix + "step-002.png\"")
                .contains("var SHOT_BASE = \"" + prefix + "\";")
                .contains("href=\"" + base + "feature-authentication.html\"")
                .contains("href=\"" + base + "index.html\"")
                .doesNotContain("src=\"screenshots/step-")
                .doesNotContain("href=\"../feature-authentication.html\"");
    }

    @Test
    @DisplayName("截图改为点击放大：shot-zoom + 全屏预览层 + 再点/Esc 恢复")
    void screenshotsZoomOnClickAndRestoreOnSecondClick() throws Exception {
        String html = HtmlRenderer.renderToString(OutcomeFixtures.full());

        assertThat(html)
                .contains("class=\"shot-zoom\"")
                .contains("cursor:zoom-in")
                .contains("#shot-hover { position:fixed; inset:0; z-index:999; display:none; overflow:auto;")
                .contains("#shot-hover img { display:block; width:auto; height:auto; max-width:min(1600px,100%); max-height:none;")
                .contains("cursor:zoom-out")
                .contains("openZoom(img.getAttribute('src'))")
                .contains("shotHover.addEventListener('click', closeZoom)")
                .contains("e.key === 'Escape'")
                .contains("Click anywhere or press Esc to restore")
                .contains("img.addEventListener('error'")
                .contains("Screenshot could not be loaded")
                .contains("open in new tab");
        //  旧的 hover 即弹全屏（pointer-events:none，无法主动关闭）与 shot-link 跳转已移除
        assertThat(html).doesNotContain("pointer-events:none; }\n        #shot-hover.on");
        assertThat(html).doesNotContain("shot-link");
        assertThat(html).doesNotContain("shotStepIndex");
    }

    @Test
    @DisplayName("失败消息按 ' | ' 拆段渲染，cause 段单独成徽标")
    void failureMessageIsSplitIntoSegments() throws Exception {
        //  渲染层：模板用 failureLines(...) 逐段输出（ fixture 消息无 " | "，退化为单段）
        String html = HtmlRenderer.renderToString(OutcomeFixtures.full());
        assertThat(html).contains("class=\"failure-seg");
    }

    @Test
    @DisplayName("failureLines 把三段式诊断消息拆成可读的三行，并保留顺序")
    void failureLinesSplitsThreeSegmentDiagnosticMessage() {
        //  与 ElementOperationSupport#buildDiagnosticMessage 的输出逐字同构
        String message = "[NOT_FOUND_IN_DOM] type failed after 1 attempts on '#newPassword'"
                + " | page=https://host/logon title=Log on obstruction=Element not found"
                + " | cause=TimeoutError";

        assertThat(HtmlRenderer.failureLines(message))
                .containsExactly(
                        "[NOT_FOUND_IN_DOM] type failed after 1 attempts on '#newPassword'",
                        "page=https://host/logon title=Log on obstruction=Element not found",
                        "cause=TimeoutError");
    }

    @Test
    @DisplayName("failureLines 对无分段/空白/null 输入安全退化")
    void failureLinesDegradesSafely() {
        assertThat(HtmlRenderer.failureLines(null)).isEmpty();
        assertThat(HtmlRenderer.failureLines("   ")).isEmpty();
        assertThat(HtmlRenderer.failureLines("plain message"))
                .containsExactly("plain message");
        //  分段符两侧的额外空白会被规范化掉（strip 后仍是两段，不产出空行）
        assertThat(HtmlRenderer.failureLines("a  |  b")).containsExactly("a", "b");
        //  单个竖线（两侧无空格）不是分段符：HTML 片段里常见，不能误切
        assertThat(HtmlRenderer.failureLines("a|b")).containsExactly("a|b");
    }

    @Test
    @DisplayName("Trace：播放按钮只开 Viewer 首页，Tips 在路径上方")
    void tracePlayButtonOpensViewerHomeAndTipIsAbovePath() throws Exception {
        TestOutcome o = OutcomeFixtures.full();
        o.setTracePath("login-12-x/trace.zip");
        String html = HtmlRenderer.renderToString(o);

        assertThat(html)
                .contains("href=\"https://trace.playwright.dev\"")
                .doesNotContain("trace.playwright.dev/?trace=")
                .doesNotContain("btn-open-trace");
        assertThat(html.indexOf("class=\"trace-hint\""))
                .isLessThan(html.indexOf("class=\"trace-path-row\""));
    }

    @Test
    @DisplayName("per-scenario 页提供回到所属 Feature 的链接与面包屑")
    void scenarioLinksBackToFeature() throws Exception {
        String html = HtmlRenderer.renderToString(OutcomeFixtures.full());

        // 2026-10-22：顶部返回链接固定文案 "← back to feature"（feature 名过长会挤压标题），
        // 指向仍必须是当前 scenario 所属 feature 页。
        assertThat(html).contains("← back to feature");
        assertThat(html).contains("../feature-authentication.html");
        assertThat(html).contains("<a href=\"../feature-authentication.html\">Authentication.feature</a>");
        // 仍保留回 Overview 的路径
        assertThat(html).contains("<a href=\"../index.html\">Overview</a>");
    }

    @Test
    @DisplayName("无 userStory 时不渲染 feature 链接，回退到 Overview")
    void scenarioWithoutFeatureFallsBackToOverview() throws Exception {
        TestOutcome o = OutcomeFixtures.full();
        o.setUserStory(null);

        String html = HtmlRenderer.renderToString(o);

        assertThat(html).contains("← back to overview");
        assertThat(html).doesNotContain("feature-");
    }

    /** ISO 时刻 → 报告时区的人读串（带 {@code (UTC±hh:mm)} 后缀），与生产同源。 */
    private static String ts(String iso) {
        return SummaryHtmlRenderer.humanTs(OffsetDateTime.parse(iso), PwReportsConfig.reportZone());
    }
}
