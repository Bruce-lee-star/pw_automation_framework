package com.hsbc.cmb.hk.dbb.automation.framework.report.render;

import com.hsbc.cmb.hk.dbb.automation.framework.report.config.PwReportsConfig;
import com.hsbc.cmb.hk.dbb.automation.framework.report.model.FailureCause;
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
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 邮件单页报告门禁——核心契约是<b>自包含</b>：单文件即可渲染，不引用任何外部资源。
 *
 * <p>邮件客户端（Outlook 用 Word 引擎、Gmail 剥离 script/style）决定了这些约束，
 * 一旦有人往 email-report.ftl 里加 {@code <link>} / {@code <script>} / assets 引用，
 * 邮件正文就会出现裸 HTML 或丢样式——故用测试钉死。
 */
class EmailReportRendererTest {

    @Test
    @DisplayName("自包含：无外部 CSS/JS/图片引用")
    void emailReportIsSelfContained() throws Exception {
        String html = EmailReportRenderer.renderToString(List.of(OutcomeFixtures.full()));

        assertThat(html)
                .doesNotContain("<script")
                .doesNotContain("<link")
                .doesNotContain("assets/")
                .doesNotContain("favicon")
                .doesNotContain("src=")
                .doesNotContain("@import")
                .doesNotContain("url(");
        assertThat(html).contains("<style>");
        assertThat(html.trim()).endsWith("</html>");
    }

    @Test
    @DisplayName("自包含：样式内联在本文件内（有 <style> 且具备邮件安全布局）")
    void emailReportUsesInlineStyleAndTableLayout() throws Exception {
        String html = EmailReportRenderer.renderToString(List.of(OutcomeFixtures.full()));

        // 表格布局（Outlook 不支持 flex/grid）+ 关键元素的行内样式（客户端会剥离部分 <style>）
        assertThat(html).contains("<table").contains("bgcolor=");
        assertThat(html).doesNotContain("display:flex").doesNotContain("display: flex");
        assertThat(html).doesNotContain("<svg");
    }

    @Test
    @DisplayName("含汇总、失败明细；Functional Coverage 与环境节已按用户决定删除")
    void emailReportContainsSummaryAndFailures() throws Exception {
        String html = EmailReportRenderer.renderToString(List.of(OutcomeFixtures.full()));

        assertThat(html)
                .contains("Summary")
                .contains("Full Failure List")
                .contains("Full Test Results")
                .contains("Test Failure Overview")
                .contains("User logs in with valid credentials")
                .contains("expected status 200 but was 401")
                .contains("Authentication.feature");
        //  2026-10-22 用户决定：feature 统计并入顶部 KPI 卡后删除 Functional Coverage；
        //  并"email report 去除环境信息这一块"
        assertThat(html)
                .doesNotContain("Functional Coverage")
                .doesNotContain("Environment");
    }

    @Test
    @DisplayName("Test Failure Overview：元素操作失败归 Element not found，不再显示 UNKNOWN")
    void elementFailureIsNotUnknownInOverview() throws Exception {
        TestOutcome o = new TestOutcome();
        o.setOutcomeId("element-not-found-overview");
        o.setName("click login button");
        o.setUserStory(new UserStory("Login", "Login.feature", "features/login.feature"));
        o.setResult(TestResult.FAILURE);
        o.setDuration(120);
        o.setTestFailureCause(new FailureCause(
                "[NOT_FOUND_IN_DOM] click failed after 2 attempts on '#login' | page=unknown title=unknown | cause=TimeoutError",
                "ERROR"));
        o.setTestFailureMessage(o.getTestFailureCause().getMessage());
        o.setTestFailureClassname(
                "com.hsbc.cmb.hk.dbb.automation.framework.web.exceptions.ElementOperationException");

        String html = EmailReportRenderer.renderToString(List.of(o));

        assertThat(html)
                .contains("Test Failure Overview")
                .contains("Element not found")
                .doesNotContain(">UNKNOWN<");
    }

    @Test
    @DisplayName("Test Failure Overview：click 元素操作无结构 token 也归 Element not found")
    void clickElementFailureIsNotUnknownInOverview() throws Exception {
        TestOutcome o = new TestOutcome();
        o.setOutcomeId("click-element-not-found-overview");
        o.setName("click login button");
        o.setUserStory(new UserStory("Login", "Login.feature", "features/login.feature"));
        o.setResult(TestResult.FAILURE);
        o.setTestFailureCause(new FailureCause(
                "Operation [click] failed on element [#login]", "ERROR"));
        o.setTestFailureClassname(
                "com.hsbc.cmb.hk.dbb.automation.framework.web.exceptions.ElementOperationException");

        String html = EmailReportRenderer.renderToString(List.of(o));

        assertThat(html)
                .contains("Test Failure Overview")
                .contains("Element not found")
                .doesNotContain(">UNKNOWN<");
    }

    @Test
    @DisplayName("无失败时展示全绿横幅，而非空的失败表")
    void showsAllPassedBannerWhenNoFailures() throws Exception {
        TestOutcome ok = new TestOutcome();
        ok.setOutcomeId("demo-1-passes-cleanly");
        ok.setName("Passes cleanly");
        ok.setUserStory(new UserStory("Demo", "Demo.feature", "features/demo.feature"));
        ok.setResult(TestResult.SUCCESS);
        ok.setDuration(500);

        String html = EmailReportRenderer.renderToString(List.of(ok));

        assertThat(html).contains("All scenarios passed");
        assertThat(html).doesNotContain("Full Failure List");
    }

    @Test
    @DisplayName("落盘名为 email-report.html 且内容自包含")
    void writesEmailReportFile(@TempDir Path dir) throws Exception {
        Path out = EmailReportRenderer.writeEmailReport(dir, List.of(OutcomeFixtures.full()));

        assertThat(out).exists();
        assertThat(out.getFileName().toString()).isEqualTo("email-report.html");

        String onDisk = Files.readString(out, StandardCharsets.UTF_8);
        assertThat(onDisk).doesNotContain("<script").doesNotContain("<link");
        assertThat(onDisk).contains("<style>");
    }

    @Test
    @DisplayName("兜底页同样自包含（模板异常时降级）")
    void minimalPageIsSelfContained() {
        String html = EmailReportRenderer.minimalEmail(List.of(OutcomeFixtures.full()));

        assertThat(html)
                .doesNotContain("<script")
                .doesNotContain("<link")
                .contains("Test Report")
                .contains("Failed: 1");
    }

    @Test
    @DisplayName("空用例集也能渲染（不除零、不报错）")
    void rendersWithEmptyOutcomeList() throws Exception {
        String html = EmailReportRenderer.renderToString(List.of());

        assertThat(html).contains("<style>").contains("Summary");
        assertThat(html).contains("All scenarios passed");
    }

    @Test
    @DisplayName("报告名居中放大：配置了 project.report.name 就显示它，不再显示 Test Report")
    void bannerUsesConfiguredReportName() throws Exception {
        String saved = System.getProperty("project.report.name");
        System.setProperty("project.report.name", "DBB Regression Suite");
        try {
            String html = EmailReportRenderer.renderToString(List.of(OutcomeFixtures.full()));

            assertThat(html)
                    .contains("DBB Regression Suite")
                    .contains("align=\"center\"")
                    .contains("font-size:28px");
            // 配置了名字，标题就不该再回落成 "Test Report"
            assertThat(html).doesNotContain(">Test Report</div>");
        } finally {
            if (saved == null) {
                System.clearProperty("project.report.name");
            } else {
                System.setProperty("project.report.name", saved);
            }
        }
    }

    @Test
    @DisplayName("KPI：通过率/失败率是主数字大字（对齐 index.ftl），不再是小字百分比")
    void kpiPassFailRateUseLargeFont() throws Exception {
        String html = EmailReportRenderer.renderToString(List.of(OutcomeFixtures.full()));
        assertThat(html)
                .contains(">Pass rate</div>")
                .contains(">Fail rate</div>")
                // KPI 数字 30px（index.ftl 的 .num 同款），百分比作为主数字呈现
                .contains("font-size:30px;font-weight:700")
                // pct 小字由 11px 提到 13px，避免通过率/失败率辅助信息过小
                .contains("font-size:13px;color:#6b7a90");
    }

    @Test
    @DisplayName("版式：960 宽正文 + 耗时指标条 + 运行时间行（2026-10-22 用户反馈页面太窄、时间区不好看、缺时间信息）")
    void layoutUsesWideContainerAndTimingStrip() throws Exception {
        String html = EmailReportRenderer.renderToString(List.of(OutcomeFixtures.full()));

        // 正文宽度 720 → 960（仍是邮件客户端安全上限内）
        assertThat(html).contains("width=\"960\"");
        // 耗时由「一行粗体文本」改为 5 格分隔指标条：标签小字加粗 + 数值加大
        assertThat(html)
                .contains("background:#f8fafc;border:1px solid #e8eef6;border-radius:8px")
                .contains(">Total</div>")
                .contains(">Clock</div>")
                .contains(">Average</div>")
                .contains(">Max</div>")
                .contains(">Min</div>");
        //  指标条标签加粗提色（用户反馈"Total/Clock 这些字体不显眼"）
        assertThat(html).contains("font-size:11px;font-weight:700;color:#475569;text-transform:uppercase");
        //  运行时间行：生成 / 开始 / 结束（与三份站点报告同源的 run 窗口，带时区后缀）
        String started = SummaryHtmlRenderer.humanTs(
                OffsetDateTime.parse("2026-10-15T10:15:30.123+08:00"), PwReportsConfig.reportZone());
        assertThat(html)
                .contains("tests executed")
                .contains("Generated at <b>")
                .contains("Started <b>" + started + "</b>");
    }

    @Test
    @DisplayName("feature 统计进顶部 KPI 卡；Functional Coverage 与环境信息已从邮件去除")
    void featureStatsInKpiRowAndCoverageAndEnvRemoved() throws Exception {
        String html = EmailReportRenderer.renderToString(List.of(OutcomeFixtures.full()));

        //  feature 统计：KPI 行新增 Features 卡（6 卡，16.66% 宽）
        assertThat(html)
                .contains("Features")
                .contains("executed in this run")
                .contains("width=\"16.66%\"");
        //  Functional Coverage 整节删除（用户 2026-10-22 决定）
        assertThat(html).doesNotContain("Functional Coverage");
        //  环境信息从邮件去除（用户反馈 Summary 加环境列后不好看）
        assertThat(html).doesNotContain("Environment");
    }

    @Test
    @DisplayName("失败总览按 report.error.types 配置的类型聚合，而非整段消息片段")
    void frequentFailureTypesRespectConfig() throws Exception {
        String saved = System.getProperty("report.error.types");
        System.setProperty("report.error.types", "AuthFailure=401|unauthorized");
        try {
            String html = EmailReportRenderer.renderToString(List.of(OutcomeFixtures.full()));

            assertThat(html)
                    .contains("Most Frequent Failure Types")
                    .contains("AuthFailure");
        } finally {
            if (saved == null) {
                System.clearProperty("report.error.types");
            } else {
                System.setProperty("report.error.types", saved);
            }
        }
    }

    @Test
    @DisplayName("自定义规则按完整 token 匹配：cause=TimeoutError 不抢走元素失败分类")
    void customRuleDoesNotMatchInsideTimeoutErrorToken() throws Exception {
        String saved = System.getProperty("report.error.types");
        System.setProperty("report.error.types", "ConfiguredTimeout=timeout");
        try {
            TestOutcome o = new TestOutcome();
            o.setOutcomeId("element-with-cause-timeout");
            o.setName("click login button");
            o.setUserStory(new UserStory("Login", "Login.feature", "features/login.feature"));
            o.setResult(TestResult.FAILURE);
            o.setTestFailureCause(new FailureCause(
                    "[NOT_FOUND_IN_DOM] click failed on '#login' | cause=TimeoutError", "ERROR"));
            o.setTestFailureClassname(
                    "com.hsbc.cmb.hk.dbb.automation.framework.web.exceptions.ElementOperationException");

            String html = EmailReportRenderer.renderToString(List.of(o));

            assertThat(html)
                    .contains("Element not found")
                    .doesNotContain("ConfiguredTimeout");
        } finally {
            if (saved == null) {
                System.clearProperty("report.error.types");
            } else {
                System.setProperty("report.error.types", saved);
            }
        }
    }

    @Test
    @DisplayName("同目录有迁移产物时 email 内联迁移结论摘要，保持自包含无外部资源")
    void includesMigrationSummaryWhenArtifactExists(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve(MigrationReportLink.HTML_FILE), "<html>migration</html>",
                StandardCharsets.UTF_8);
        Files.writeString(dir.resolve(MigrationReportLink.JSON_FILE),
                "{\"summary\":{\"verdict\":\"FAIL\",\"withError\":2,\"totalApis\":5},"
                        + "\"apis\":[{\"verdict\":\"FAIL\",\"diffs\":["
                        + "{\"level\":\"ERROR\",\"type\":\"FIELD_MISMATCH\",\"diffClass\":\"MISMATCH\"},"
                        + "{\"level\":\"ERROR\",\"type\":\"FIELD_MISSING\",\"diffClass\":\"MISMATCH\"},"
                        + "{\"level\":\"ERROR\",\"type\":\"FIELD_EXTRA\",\"diffClass\":\"MISMATCH\"},"
                        + "{\"level\":\"IGNORE\",\"type\":\"IGNORED\",\"diffClass\":\"IGNORED\","
                        + "\"path\":\"response.body.nonce\",\"policySource\":\"CODE\"}]}]}",
                StandardCharsets.UTF_8);

        Path target = EmailReportRenderer.writeEmailReport(dir, List.of(OutcomeFixtures.full()));
        String html = Files.readString(target, StandardCharsets.UTF_8);

        assertThat(html)
                .contains("data-section=\"migration-summary\"")
                .contains("API comparison result:")
                .contains("data-section=\"test-result\"")
                .contains("Test result: runner outcome not recorded in this comparison")
                .contains("Mismatch")
                .contains("2 mismatched calls")
                .contains("Field comparison")
                .contains("data-diff-category=\"BLOCKING\"")
                .contains("data-diff-category=\"MISSING\"")
                .contains("data-diff-category=\"EXTRA\"")
                .doesNotContain("ignored field difference(s) excluded from comparison")
                .doesNotContain("data-diff-category=\"IGNORED\"")
                .contains("#dc2626").contains("#ea580c").contains("#7c3aed")
                .doesNotContain("response.body.nonce · CODE")
                .doesNotContain("Ignored fields (excluded from comparison):")
                .doesNotContain("Definition")
                .doesNotContain("Dynamic")
                .doesNotContain("<script")
                .doesNotContain("<link");
    }

    @Test
    @DisplayName("email Test result 轴取真实 runner 状态，不把比对差异当用例失败")
    void emailTestResultAxisUsesRealRunnerOutcome(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve(MigrationReportLink.HTML_FILE), "<html>migration</html>",
                StandardCharsets.UTF_8);
        Files.writeString(dir.resolve(MigrationReportLink.JSON_FILE),
                "{\"summary\":{\"verdict\":\"FAIL\",\"withError\":1,\"totalApis\":2},"
                        + "\"apis\":[{\"verdict\":\"FAIL\",\"diffs\":["
                        + "{\"level\":\"ERROR\",\"type\":\"FIELD_MISMATCH\",\"diffClass\":\"MISMATCH\"}]}]}",
                StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("class-C.html"), "<html>class</html>", StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("class-index.json"),
                "{\"classes\":[{\"className\":\"C\",\"pageHref\":\"class-C.html\","
                        + "\"cases\":2,\"passedCases\":1,\"failedCases\":1,"
                        + "\"outcomeAvailable\":true,\"occurrences\":2}]}",
                StandardCharsets.UTF_8);

        Path target = EmailReportRenderer.writeEmailReport(dir, List.of(OutcomeFixtures.full()));
        String html = Files.readString(target, StandardCharsets.UTF_8);

        assertThat(html)
                .contains("data-section=\"test-result\"")
                .contains("Test result: 1 passed · 1 failed (from the test runner)")
                .doesNotContain("runner outcome not recorded in this comparison");
    }

    @Test
    @DisplayName("email 混合 runner 结果显式标注部分可用，不把部分样本当全量")
    void emailTestResultAxisMarksPartialRunnerOutcome(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve(MigrationReportLink.HTML_FILE), "<html>migration</html>",
                StandardCharsets.UTF_8);
        Files.writeString(dir.resolve(MigrationReportLink.JSON_FILE),
                "{\"summary\":{\"verdict\":\"FAIL\",\"withError\":1,\"totalApis\":2},"
                        + "\"apis\":[{\"verdict\":\"FAIL\",\"diffs\":["
                        + "{\"level\":\"ERROR\",\"type\":\"FIELD_MISMATCH\",\"diffClass\":\"MISMATCH\"}]}]}",
                StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("class-A.html"), "<html>class A</html>", StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("class-B.html"), "<html>class B</html>", StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("class-index.json"),
                "{\"classes\":["
                        + "{\"className\":\"A\",\"pageHref\":\"class-A.html\",\"cases\":1,"
                        + "\"passedCases\":1,\"failedCases\":0,\"outcomeAvailable\":true,\"occurrences\":1},"
                        + "{\"className\":\"B\",\"pageHref\":\"class-B.html\",\"cases\":1,"
                        + "\"passedCases\":0,\"failedCases\":0,\"outcomeAvailable\":false,\"occurrences\":1}]}",
                StandardCharsets.UTF_8);

        Path target = EmailReportRenderer.writeEmailReport(dir, List.of(OutcomeFixtures.full()));
        String html = Files.readString(target, StandardCharsets.UTF_8);

        assertThat(html)
                .contains("data-section=\"test-result\"")
                .contains("Test result: partially recorded (1 passed · 0 failed in recorded classes)")
                .doesNotContain("runner outcome not recorded in this comparison");
    }

    @Test
    @DisplayName("BLOCKED 在 email 摘要与门禁横幅独立展示，指针 summary 缺字段时回退报告 JSON")
    void emailBlockedBannerUsesReportJsonSummary(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve(MigrationReportLink.HTML_FILE), "<html>migration</html>",
                StandardCharsets.UTF_8);
        Files.writeString(dir.resolve(MigrationReportLink.JSON_FILE),
                "{\"summary\":{\"verdict\":\"BLOCKED\",\"withError\":0,\"totalApis\":1,"
                        + "\"hardFailures\":0,\"blockedApis\":1},\"apis\":[]}",
                StandardCharsets.UTF_8);
        Files.createDirectories(dir.resolve("api-compare"));
        Files.writeString(dir.resolve(MigrationReportLink.POINTER_FILE),
                "{\"status\":\"OK\",\"reportHtml\":\"migration-report.html\","
                        + "\"reportJson\":\"migration-report.json\","
                        + "\"summary\":{\"verdict\":\"BLOCKED\",\"withError\":0,"
                        + "\"totalApis\":1,\"hardFailures\":0}}",
                StandardCharsets.UTF_8);

        Path target = EmailReportRenderer.writeEmailReport(dir, List.of(OutcomeFixtures.full()));
        String html = Files.readString(target, StandardCharsets.UTF_8);

        assertThat(html)
                .contains("data-section=\"migration-summary\"")
                .contains("data-section=\"test-result\"")
                .contains("data-section=\"comparison-blocked\"")
                .contains("1 API call(s) blocked — status expectation check failed")
                .contains("0 mismatched calls")
                .contains("1 blocked (status expectation check failed)")
                .doesNotContain("status expectation violated");
    }

    @Test
    @DisplayName("同目录无迁移产物时 email 零渲染迁移摘要")
    void omitsMigrationSummaryWhenArtifactAbsent(@TempDir Path dir) throws Exception {
        Path target = EmailReportRenderer.writeEmailReport(dir, List.of(OutcomeFixtures.full()));
        String html = Files.readString(target, StandardCharsets.UTF_8);

        assertThat(html)
                .doesNotContain("data-section=\"migration-summary\"")
                .doesNotContain("API comparison result:");
    }
}
