package com.hsbc.cmb.hk.dbb.automation.framework.report.render;

import com.fasterxml.jackson.databind.JsonNode;
import com.hsbc.cmb.hk.dbb.automation.framework.report.cli.ManualCaseRecorder;
import com.hsbc.cmb.hk.dbb.automation.framework.report.model.FailureCause;
import com.hsbc.cmb.hk.dbb.automation.framework.report.model.TestOutcome;
import com.hsbc.cmb.hk.dbb.automation.framework.report.model.TestResult;
import com.hsbc.cmb.hk.dbb.automation.framework.report.model.UserStory;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * “稳定键 vs 展示名”全出口门禁：feature 展示名必须是 {@code login.feature}，
 * 而分组键、HTML 文件名、迁移门禁的 summary.feature 仍是不带后缀的 {@code login}。
 */
class FeatureFileNameRenderTest {

    @TempDir
    Path dir;

    private static TestOutcome loginOutcome() {
        TestOutcome o = new TestOutcome();
        o.setOutcomeId("login-1");
        o.setName("User logs in");
        o.setUserStory(new UserStory("login", "login.feature", "features/login.feature"));
        o.setResult(TestResult.FAILURE);
        o.setDuration(120L);
        o.setStartTime("2026-11-27T10:00:00+08:00");
        o.setEndTime("2026-11-27T10:00:01+08:00");
        o.setTestFailureCause(new FailureCause("assertion failed", "FAILURE"));
        o.setTestFailureMessage("assertion failed");
        return o;
    }

    @Test
    @DisplayName("per-case HTML：面包屑显示 login.feature，跳转仍指向 feature-login.html")
    void perCaseHtmlShowsFileNameAndSlugLink() throws Exception {
        String html = HtmlRenderer.renderToString(loginOutcome());

        assertThat(html)
                .contains("<a href=\"../feature-login.html\">login.feature</a>")
                .contains("href=\"../feature-login.html\"");
    }

    @Test
    @DisplayName("index 分组与 feature 页展示文件名，物理文件名仍是 feature-login.html")
    void indexAndFeaturePageKeepSlugFileName() throws Exception {
        String index = AggregateBuilder.renderIndexToString(List.of(loginOutcome()));

        assertThat(index)
                .contains(">login.feature</span>")
                .contains("<option value=\"login\">login.feature</option>")
                .contains("data-name=\"login\"")
                .contains("href=\"feature-login.html\"");

        List<Path> pages = FeatureHtmlRenderer.writeFeatures(dir, List.of(loginOutcome()));
        assertThat(pages).containsExactly(dir.resolve("feature-login.html"));
        String feature = Files.readString(pages.get(0));
        assertThat(feature)
                .contains("<title>login.feature · Feature</title>")
                .contains("<h2 class=\"feature-title\">login.feature</h2>")
                .contains("class=\"crumbs\"")
                .contains("<b>login.feature</b>");
    }

    @Test
    @DisplayName("email / CSV / JUnit 展示列都带 .feature 后缀")
    void emailCsvAndJUnitShowFileName() throws Exception {
        String email = EmailReportRenderer.renderToString(List.of(loginOutcome()));
        assertThat(email).contains("login.feature");

        CsvWriter.writeCsv(dir, List.of(loginOutcome()));
        String csv = Files.readString(dir.resolve("pw-summary.csv"));
        assertThat(csv).contains("login-1,login.feature,");

        JunitXmlWriter.writeXml(dir, List.of(loginOutcome()));
        String xml = Files.readString(dir.resolve("pw-junit.xml"));
        assertThat(xml)
                .contains("<testsuite name=\"login.feature\"")
                .contains("classname=\"login.feature\"");
    }

    @Test
    @DisplayName("手工用例录入：--feature 无后缀时自动补齐展示名，但 storyName 不变")
    void manualCaseRecorderAppendsFeatureSuffix() throws Exception {
        ManualCaseRecorder.main(new String[]{"--dir", dir.toString(), "--feature", "Login",
                "--scenario", "Manual check", "--result", "PASS"});

        AtomicBoolean checked = new AtomicBoolean();
        try (var paths = Files.walk(dir)) {
            for (Path json : paths.filter(p -> p.getFileName().toString().endsWith(".json")
                    && !p.getFileName().toString().startsWith("pw-summary")).toList()) {
                TestOutcome manual = JsonWriter.mapper().readValue(json.toFile(), TestOutcome.class);
                if (!"Login - Manual check".equals(manual.getName())) {
                    continue;
                }
                assertThat(manual.getUserStory().getStoryName()).isEqualTo("Login");
                assertThat(manual.getUserStory().getDisplayName()).isEqualTo("Login.feature");
                checked.set(true);
            }
        }
        assertThat(checked).isTrue();
    }

    @Test
    @DisplayName("per-case JSON 与 summary JSON：展示名带后缀，summary.feature 仍是稳定键")
    void jsonOutputsSplitStableKeyAndDisplayName() throws Exception {
        Path caseJson = JsonWriter.writeOutcome(dir, loginOutcome());
        JsonNode perCase = JsonWriter.mapper().readTree(caseJson.toFile());
        assertThat(perCase.path("userStory").path("storyName").asText()).isEqualTo("login");
        assertThat(perCase.path("userStory").path("displayName").asText()).isEqualTo("login.feature");
        assertThat(perCase.path("userStory").path("path").asText()).isEqualTo("features/login.feature");

        Path summaryJson = JsonWriter.writeSummary(dir, List.of(loginOutcome()));
        JsonNode summary = JsonWriter.mapper().readTree(summaryJson.toFile());
        JsonNode row = summary.path("outcomes").get(0);
        assertThat(row.path("feature").asText()).isEqualTo("login");
        assertThat(row.path("featureDisplayName").asText()).isEqualTo("login.feature");
    }
}
