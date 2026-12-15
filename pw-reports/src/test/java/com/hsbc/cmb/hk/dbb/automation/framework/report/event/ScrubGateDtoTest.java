package com.hsbc.cmb.hk.dbb.automation.framework.report.event;

import com.hsbc.cmb.hk.dbb.automation.framework.common.reporting.ApiOperationRecord;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static com.hsbc.cmb.hk.dbb.automation.framework.report.event.ScrubGate.MASK;
import static org.assertj.core.api.Assertions.assertThat;

/** 结构化 REST DTO 的脱敏门禁：字段级规则与幂等性。 */
class ScrubGateDtoTest {

    private final ScrubGate gate = ScrubGate.defaults();

    private ApiOperationRecord rawRecord() {
        return ApiOperationRecord.builder()
                .kind("REST")
                .entityName("/order-service?token=entity-secret")
                .method("POST")
                .baseUri("https://api.example.test")
                .basePath("/gateway")
                .endpoint("/orders")
                .url("https://api.example.test/gateway/orders?accessToken=url-secret&page=2")
                .status("401")
                .error("IllegalStateException: Authorization: Bearer error-secret")
                .proxyHost("proxy.internal")
                .proxySchema("https://proxy.test?sig=proxy-secret")
                .proxyPort(3128)
                .responseCode(401)
                .elapsedMs(86L)
                .requestBody("{\"auth\":\"Bearer body-secret\","
                        + "\"link\":\"https://x.test/api?token=body-url-secret&page=2\"}")
                .responseBody("{\"ok\":false,\"note\":\"sk-abcdefghijklmnopqrst\"}")
                .pathParams(Map.of("orderId", "A-123"))
                .queryParams(Map.of("accessToken", "query-secret", "page", "2"))
                .formParams(Map.of("password", "form-secret", "username", "wp7uat2"))
                .cookies(Map.of("session", "cookie-secret"))
                .requestHeaders(Map.of(
                        "Authorization", "Bearer header-secret",
                        "x-api-key", "header-key-secret",
                        "Content-Type", "application/json",
                        "X-Api-Key-Extra", "keep-me"))
                .responseHeaders(Map.of("Set-Cookie", "sid=response-secret", "Content-Type", "text/plain"))
                .responseCookies(Map.of("JSESSIONID", "response-cookie-secret"))
                .build();
    }

    @Test
    @DisplayName("DTO 脱敏：敏感头/参数/cookie/body/error/URL 全部掩码，非敏感值保留")
    void masksSensitiveFieldsButKeepsHarmlessValues() {
        ApiOperationRecord out = gate.scrub(rawRecord());

        assertThat(out.getUrl()).contains("accessToken=" + MASK).contains("page=2")
                .doesNotContain("url-secret");
        assertThat(out.getEntityName()).contains("token=" + MASK).doesNotContain("entity-secret");
        assertThat(out.getProxySchema()).contains("sig=" + MASK).doesNotContain("proxy-secret");
        assertThat(out.getProxyHost()).isEqualTo("proxy.internal");

        assertThat(out.getQueryParams())
                .containsEntry("accessToken", MASK)
                .containsEntry("page", "2");
        assertThat(out.getFormParams())
                .containsEntry("password", MASK)
                .containsEntry("username", "wp7uat2");
        assertThat(out.getCookies()).containsEntry("session", MASK);
        assertThat(out.getResponseCookies()).containsEntry("JSESSIONID", MASK);

        assertThat(out.getRequestHeaders())
                .containsEntry("Authorization", MASK)
                .containsEntry("x-api-key", MASK)
                .containsEntry("Content-Type", "application/json")
                //  敏感头按名全匹配：前缀相同但名字不同的头不应被误伤
                .containsEntry("X-Api-Key-Extra", "keep-me");
        assertThat(out.getResponseHeaders())
                .containsEntry("Set-Cookie", MASK)
                .containsEntry("Content-Type", "text/plain");

        assertThat(out.getRequestBody())
                .contains("\"auth\":\"" + MASK + "\"")
                .contains("token=" + MASK)
                .contains("page=2")
                .doesNotContain("body-secret", "body-url-secret");
        assertThat(out.getResponseBody()).contains(MASK).doesNotContain("sk-abcdefghijklmnopqrst");
        assertThat(out.getError()).contains(MASK).doesNotContain("error-secret");

        assertThat(out.getPathParams()).containsEntry("orderId", "A-123");
        assertThat(out.getKind()).isEqualTo("REST");
        assertThat(out.getMethod()).isEqualTo("POST");
        assertThat(out.getStatus()).isEqualTo("401");
        assertThat(out.getResponseCode()).isEqualTo(401);
        assertThat(out.getElapsedMs()).isEqualTo(86L);
        assertThat(out.getProxyPort()).isEqualTo(3128);
    }

    @Test
    @DisplayName("幂等：scrub(scrub(record)) 与 scrub(record) 完全一致")
    void scrubbingIsIdempotent() {
        ApiOperationRecord once = gate.scrub(rawRecord());
        ApiOperationRecord twice = gate.scrub(once);

        assertThat(twice).usingRecursiveComparison().isEqualTo(once);
    }

    @Test
    @DisplayName("null 安全：null 记录返回 null，空 map/空字段不抛异常")
    void nullSafe() {
        // 显式转型：scrub 现在有两个重载（ApiOperationRecord / ApiCallEvidence），裸 null 无法定参
        assertThat(gate.scrub((ApiOperationRecord) null)).isNull();

        ApiOperationRecord empty = gate.scrub(ApiOperationRecord.builder().build());
        assertThat(empty.getUrl()).isEmpty();
        assertThat(empty.getRequestHeaders()).isEmpty();
        assertThat(empty.getQueryParams()).isEmpty();
    }
}
