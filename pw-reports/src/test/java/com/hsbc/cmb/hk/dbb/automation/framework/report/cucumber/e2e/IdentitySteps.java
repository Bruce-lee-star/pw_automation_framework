package com.hsbc.cmb.hk.dbb.automation.framework.report.cucumber.e2e;

import com.hsbc.cmb.hk.dbb.automation.framework.common.reporting.ApiCallEvidence;
import com.hsbc.cmb.hk.dbb.automation.framework.core.context.ScenarioContext;
import com.hsbc.cmb.hk.dbb.automation.framework.report.migration.MigrationEvidenceSink;
import io.cucumber.java.en.When;

import java.util.Map;

/** 真实 Cucumber 步骤：不依赖业务 @Before/@After，直接读插件绑定的 L2 身份。 */
public final class IdentitySteps {

    @When("a stable API call is recorded")
    public void stableApiCall() {
        CucumberCapture.caseId = ScenarioContext.currentScenarioId();
        CucumberCapture.logicalCaseKey = ScenarioContext.currentLogicalCaseKey();

        MigrationEvidenceSink.getDefault().record(ApiCallEvidence.builder()
                .caseId(CucumberCapture.caseId)
                .logicalCaseKey(CucumberCapture.logicalCaseKey)
                .stepId("api-call")
                .entityName("payment")
                .method("GET")
                .basePath("/api")
                .endpoint("/orders/1")
                .url("http://example.test/api/orders/1")
                .kind("HTTP")
                .baseUri("http://example.test")
                .requestHeaders(Map.of("Accept", "application/json"))
                .responseCode(200)
                .status("OK")
                .responseHeaders(Map.of("Content-Type", "application/json"))
                .responseBody("{\"id\":1}")
                .elapsedMs(10L)
                .startedAt("2026-12-20T10:00:00Z")
                .finishedAt("2026-12-20T10:00:01Z")
                .build());
    }

    /** 测试数据捕获点；每轮运行前由测试复位。 */
    public static final class CucumberCapture {
        public static String caseId;
        public static String logicalCaseKey;

        private CucumberCapture() {
        }

        public static void reset() {
            caseId = null;
            logicalCaseKey = null;
        }
    }
}
