package com.hsbc.cmb.hk.dbb.automation.framework.report.migration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** 稳定键与路径归一化：路径参数不归一就会把同一 API 拆成两条（设计 §7.1）。 */
class ApiStableKeyTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static ObjectNode record(String caseId, String method, String basePath, String endpoint,
                                     int occurrence) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("caseId", caseId);
        node.put("entityName", "payment");
        node.put("method", method);
        node.put("basePath", basePath);
        node.put("endpoint", endpoint);
        node.put("occurrenceIndex", occurrence);
        return node;
    }

    @Test
    @DisplayName("数字段与 UUID 段归一为 {param}，同 API 不同 id 落同一键")
    void numericAndUuidSegmentsAreNormalized() {
        assertThat(ApiStableKey.normalizePath("/users/123/orders"))
                .isEqualTo("/users/{param}/orders");
        assertThat(ApiStableKey.normalizePath("/orders/0f8fad5b-d9cb-469f-a165-70867728950e"))
                .isEqualTo("/orders/{param}");
        assertThat(ApiStableKey.normalizePath("/users/123")).isEqualTo(ApiStableKey.normalizePath("/users/456"));
    }

    @Test
    @DisplayName("去前后斜杠、压缩重复斜杠；已有占位符不重复替换")
    void slashesAndPlaceholders() {
        assertThat(ApiStableKey.normalizePath("api//orders/")).isEqualTo("/api/orders");
        assertThat(ApiStableKey.normalizePath("/users/{id}")).isEqualTo("/users/{id}");
        assertThat(ApiStableKey.normalizePath("")).isEmpty();
        assertThat(ApiStableKey.normalizePath(null)).isEmpty();
    }

    @Test
    @DisplayName("版本号这类非纯数字段不得被归一")
    void versionSegmentStays() {
        assertThat(ApiStableKey.normalizePath("/v2/orders/42")).isEqualTo("/v2/orders/{param}");
    }

    @Test
    @DisplayName("CASE_STEP 键含 caseId 与序号；API_ONLY 两者都不含")
    void keyModes() {
        ObjectNode a = record("deposit", "post", "/api", "/orders/1", 0);
        ObjectNode b = record("withdraw", "POST", "/api", "/orders/2", 3);

        assertThat(ApiStableKey.of(a, false)).isEqualTo("deposit|payment|POST|/api|/orders/{param}|0");
        assertThat(ApiStableKey.of(b, false)).isEqualTo("withdraw|payment|POST|/api|/orders/{param}|3");
        assertThat(ApiStableKey.of(a, true)).isEqualTo("payment|POST|/api|/orders/{param}|0");
        assertThat(ApiStableKey.of(a, true)).isEqualTo(ApiStableKey.of(b, true));
    }

    @Test
    @DisplayName("CASE_STEP 优先用 logicalCaseKey 跨轮配对，缺字段才回退 caseId")
    void caseStepPrefersLogicalCaseKey() {
        ObjectNode legacy = record("20261218-100000-hash", "post", "/api", "/orders/1", 0);
        assertThat(ApiStableKey.hasLogicalKey(legacy)).isFalse();
        assertThat(ApiStableKey.of(legacy, false))
                .isEqualTo("20261218-100000-hash|payment|POST|/api|/orders/{param}|0");

        ObjectNode baseline = record("20261217-090000-hash-a", "post", "/api", "/orders/1", 0);
        ObjectNode candidate = record("20261218-100000-hash-b", "post", "/api", "/orders/1", 0);
        baseline.put("logicalCaseKey", "TDD|LoginTest|deposit|");
        candidate.put("logicalCaseKey", "TDD|LoginTest|deposit|");

        assertThat(ApiStableKey.hasLogicalKey(baseline)).isTrue();
        assertThat(ApiStableKey.of(baseline, false)).isEqualTo(ApiStableKey.of(candidate, false));
        assertThat(ApiStableKey.of(baseline, false))
                .startsWith("TDD|LoginTest|deposit||payment|POST");
    }
}