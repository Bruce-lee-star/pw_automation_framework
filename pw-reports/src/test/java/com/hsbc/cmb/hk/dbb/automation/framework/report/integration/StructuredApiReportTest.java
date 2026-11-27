package com.hsbc.cmb.hk.dbb.automation.framework.report.integration;

import com.hsbc.cmb.hk.dbb.automation.framework.common.reporting.ApiOperationRecord;
import com.hsbc.cmb.hk.dbb.automation.framework.report.config.PwReportsConfig;
import com.hsbc.cmb.hk.dbb.automation.framework.report.event.ReportBus;
import com.hsbc.cmb.hk.dbb.automation.framework.report.event.StepHandle;
import com.hsbc.cmb.hk.dbb.automation.framework.report.model.TestOutcome;
import com.hsbc.cmb.hk.dbb.automation.framework.report.model.TestResult;
import com.hsbc.cmb.hk.dbb.automation.framework.report.model.TestStep;
import com.hsbc.cmb.hk.dbb.automation.framework.report.model.UserStory;
import com.hsbc.cmb.hk.dbb.automation.framework.report.render.HtmlRenderer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static com.hsbc.cmb.hk.dbb.automation.framework.report.event.ScrubGate.MASK;
import static org.assertj.core.api.Assertions.assertThat;

/** ReportingBridgeImpl + ReportBus 的结构化 REST 端到端门禁（DTO 与 String 链路并行）。 */
class StructuredApiReportTest {

    @TempDir
    Path dir;

    private static ApiOperationRecord record(String url, String status) {
        return ApiOperationRecord.builder()
                .kind("REST")
                .entityName("orders")
                .method("POST")
                .url(url)
                .status(status)
                .responseCode(201)
                .elapsedMs(42L)
                .queryParams(Map.of("token", "raw-query-token", "page", "2"))
                .formParams(Map.of("password", "raw-form-secret", "channel", "web"))
                .cookies(Map.of("session", "raw-cookie-secret"))
                .requestHeaders(Map.of("Authorization", "Bearer raw-header-token",
                        "Content-Type", "application/json"))
                .responseCookies(Map.of("JSESSIONID", "raw-response-cookie"))
                .requestBody("{\"auth\":\"Bearer raw-body-token\"}")
                .responseBody("{\"ok\":true}")
                .proxyHost("proxy.internal")
                .proxySchema("http")
                .proxyPort(3128)
                .build();
    }

    @Test
    @DisplayName("端到端：DTO 落到 TestStep/TestOutcome 且已脱敏，String apiOperations 保持独立")
    void dtoLandsInStepAndOutcomeWhileStringChainStaysIntact() {
        ReportBus bus = new ReportBus(PwReportsConfig.builder().enabled(true).outputDir(dir).build());
        ReportBus previous = ReportBus.getDefault();
        ReportBus.installDefault(bus);
        try {
            bus.startCase("dto-case", "feature", "scenario", List.of(), "feature.feature");
            StepHandle step = bus.stepStarted("call orders API");
            ReportingBridgeImpl bridge = new ReportingBridgeImpl();

            bridge.recordApiOperation(record("https://api.example.test/step?token=raw-query-token&page=2", "201"));
            bus.stepFinished(step, TestResult.SUCCESS, null);

            //  显式（不存在）stepId → 回落用例级，覆盖 DTO 的 byStep 重载
            bridge.recordApiOperation("s-missing",
                    record("https://api.example.test/case?token=raw-case-token&page=3", "201"));
            //  字符串链路不受影响：仍走 ScrubGate.scrubLine → apiOperations
            bridge.recordApiOperation("REST|GET|https://api.example.test/legacy?token=raw-legacy-token|200|5 ms");

            TestOutcome outcome = bus.outcomeSnapshots().get(0);
            assertThat(outcome.getTestSteps()).hasSize(1);
            assertThat(outcome.getTestSteps().get(0).getApiRequests()).hasSize(1);
            assertThat(outcome.getApiRequests()).hasSize(1);
            assertThat(outcome.getApiOperations()).hasSize(1);

            ApiOperationRecord stepRecord = outcome.getTestSteps().get(0).getApiRequests().get(0);
            assertThat(stepRecord.getUrl()).contains("token=" + MASK).contains("page=2")
                    .doesNotContain("raw-query-token");
            assertThat(stepRecord.getQueryParams()).containsEntry("token", MASK).containsEntry("page", "2");
            assertThat(stepRecord.getFormParams()).containsEntry("password", MASK).containsEntry("channel", "web");
            assertThat(stepRecord.getCookies()).containsEntry("session", MASK);
            assertThat(stepRecord.getResponseCookies()).containsEntry("JSESSIONID", MASK);
            assertThat(stepRecord.getRequestHeaders())
                    .containsEntry("Authorization", MASK)
                    .containsEntry("Content-Type", "application/json");
            assertThat(stepRecord.getRequestBody()).contains(MASK).doesNotContain("raw-body-token");
            assertThat(stepRecord.getResponseCode()).isEqualTo(201);
            assertThat(stepRecord.getStatus()).isEqualTo("201");
            assertThat(stepRecord.getProxyHost()).isEqualTo("proxy.internal");

            assertThat(outcome.getApiOperations().get(0))
                    .contains("token=" + MASK)
                    .doesNotContain("raw-legacy-token");
        } finally {
            ReportBus.installDefault(previous);
        }
    }

    @Test
    @DisplayName("渲染去重：步骤 DTO 与字符串 REST 同 URL 时只生成一张 API Request 卡片")
    void duplicatedDtoAndStringRenderOneCard() throws Exception {
        TestOutcome outcome = new TestOutcome();
        outcome.setOutcomeId("dto-dedupe");
        outcome.setName("DTO dedupe");
        outcome.setTitle("DTO dedupe");
        outcome.setResult(TestResult.SUCCESS);
        outcome.setStartTime("2026-11-27T10:00:00+08:00");
        outcome.setEndTime("2026-11-27T10:00:01+08:00");
        outcome.setDuration(1000L);
        outcome.setUserStory(new UserStory("feature", "feature", "feature.feature"));

        TestStep step = new TestStep();
        step.setStepId("s1");
        step.setDescription("call orders API");
        step.setResult(TestResult.SUCCESS);
        step.getApiRequests().add(record("https://api.example.test/orders?token=" + MASK, "201"));
        step.getApiOperations().add("REST|POST|https://api.example.test/orders?token=" + MASK + "|201|42 ms");
        outcome.setTestSteps(List.of(step));
        outcome.getApiOperations().add("REST|POST|https://api.example.test/orders?token=" + MASK + "|201|42 ms");

        String html = HtmlRenderer.renderToString(outcome);
        assertThat(countCards(html)).isEqualTo(1);
        assertThat(html).contains("Proxy").contains("Request headers");
    }

    private static int countCards(String html) {
        String marker = "<div class=\"api-card\">";
        int count = 0;
        int from = 0;
        while (true) {
            int hit = html.indexOf(marker, from);
            if (hit < 0) {
                return count;
            }
            count++;
            from = hit + marker.length();
        }
    }
}
