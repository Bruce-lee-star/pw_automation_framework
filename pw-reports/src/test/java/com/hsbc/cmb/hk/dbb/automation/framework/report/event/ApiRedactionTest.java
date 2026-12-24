package com.hsbc.cmb.hk.dbb.automation.framework.report.event;

import com.hsbc.cmb.hk.dbb.automation.framework.common.reporting.ApiCallEvidence;
import com.hsbc.cmb.hk.dbb.automation.framework.common.reporting.ApiComparisonPolicy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class ApiRedactionTest {

    @AfterEach
    void clear() {
        System.clearProperty("api.compare.redact");
    }

    private ApiCallEvidence evidence(String requestBody, String responseBody,
                                     ApiComparisonPolicy policy) {
        return ApiCallEvidence.builder()
                .method("POST")
                .endpoint("/api/customers")
                .url("https://host.example/api/customers?accountNo=A123&page=1")
                .requestHeaders(Map.of("X-Trace-Secret", "header-secret-value",
                        "Content-Type", "application/json"))
                .responseHeaders(Map.of("Set-Cookie", "SESSION=abc", "X-Sensitive", "resp-secret"))
                .queryParams(Map.of("accountNo", "A123", "page", "1"))
                .formParams(Map.of("password", "pwd-value", "remark", "keep"))
                .requestBody(requestBody)
                .responseBody(responseBody)
                .comparisonPolicy(policy)
                .build();
    }

    @Test
    @DisplayName("配置 api.compare.redact：裸字段名脱敏 JSON 任意层级、参数与 URL query")
    void configRedactsFieldNamesAndPaths() {
        System.setProperty("api.compare.redact",
                "idCard, customer.name, items[*].cardNo, query.accountNo, request.headers.x-trace-secret");

        ApiCallEvidence scrubbed = ScrubGate.defaults().scrub(evidence(
                "{\"customer\":{\"name\":\"Alice\",\"age\":30},\"idCard\":\"ID-123\"}",
                "{\"items\":[{\"cardNo\":\"6222-1111\",\"ccy\":\"HKD\"}],\"ok\":true}",
                ApiComparisonPolicy.empty()));

        assertThat(scrubbed.getRequestBody()).doesNotContain("Alice", "ID-123")
                .contains("\"name\":\"*****\"", "\"idCard\":\"*****\"", "\"age\":30");
        assertThat(scrubbed.getResponseBody()).doesNotContain("6222-1111")
                .contains("\"cardNo\":\"*****\"", "\"ccy\":\"HKD\"");
        assertThat(scrubbed.getQueryParams()).containsEntry("accountNo", "*****")
                .containsEntry("page", "1");
        assertThat(scrubbed.getUrl()).contains("accountNo=*****", "page=1");
        assertThat(scrubbed.getRequestHeaders()).containsEntry("X-Trace-Secret", "*****");
        assertThat(scrubbed.getResponseHeaders()).containsEntry("X-Sensitive", "resp-secret");
    }

    @Test
    @DisplayName("代码级策略脱敏：redactFields / redactPaths 与配置合并生效")
    void codePolicyRedactWorksWithoutConfig() {
        ApiComparisonPolicy policy = ApiComparisonPolicy.empty()
                .redactFields("accountNo")
                .redactPaths("response.body.customer.name", "request.headers.x-trace-secret");

        ApiCallEvidence scrubbed = ScrubGate.defaults().scrub(evidence(
                "{\"accountNo\":\"A123\",\"keep\":\"x\"}",
                "{\"customer\":{\"name\":\"Alice\",\"age\":30}}",
                policy));

        assertThat(scrubbed.getRequestBody()).contains("\"accountNo\":\"*****\"")
                .doesNotContain("A123").contains("\"keep\":\"x\"");
        assertThat(scrubbed.getResponseBody()).contains("\"name\":\"*****\"", "\"age\":30")
                .doesNotContain("Alice");
        assertThat(scrubbed.getQueryParams()).containsEntry("accountNo", "*****");
        assertThat(scrubbed.getRequestHeaders()).containsEntry("X-Trace-Secret", "*****");
    }

    @Test
    @DisplayName("response.body. 作用域只脱敏响应，不影响同路径请求字段")
    void responseScopeIsolation() {
        System.setProperty("api.compare.redact", "response.body.secret");
        ApiCallEvidence scrubbed = ScrubGate.defaults().scrub(evidence(
                "{\"secret\":\"req-value\"}", "{\"secret\":\"resp-value\"}", ApiComparisonPolicy.empty()));
        assertThat(scrubbed.getRequestBody()).contains("req-value");
        assertThat(scrubbed.getResponseBody()).doesNotContain("resp-value").contains("*****");
    }
}