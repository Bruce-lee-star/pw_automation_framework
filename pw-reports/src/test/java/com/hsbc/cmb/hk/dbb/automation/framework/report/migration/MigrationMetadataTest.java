package com.hsbc.cmb.hk.dbb.automation.framework.report.migration;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 迁移报告溯源元数据契约（评审 #91）：配置键优先、CI 变量兜底、全缺失留空不造假。
 */
class MigrationMetadataTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static MigrationMetadata collect(Map<String, String> config, Map<String, String> env) {
        return MigrationMetadata.collect(config::get, env::get);
    }

    @Test
    @DisplayName("CI 变量读取：BUILD_NUMBER / API_VERSION / ENVIRONMENT / SUITE")
    void ciEnvValues() {
        MigrationMetadata meta = collect(Map.of(),
                Map.of("BUILD_NUMBER", "1024", "API_VERSION", "v2.3",
                        "ENVIRONMENT", "UAT", "SUITE", "regression"));

        assertThat(meta.buildNumber()).isEqualTo("1024");
        assertThat(meta.apiVersion()).isEqualTo("v2.3");
        assertThat(meta.environment()).isEqualTo("UAT");
        assertThat(meta.suite()).isEqualTo("regression");
    }

    @Test
    @DisplayName("空白环境变量视为未命中，不输出一串空格")
    void blankEnvFallsBackToEmpty() {
        MigrationMetadata meta = collect(Map.of(), Map.of("SUITE", "   "));

        assertThat(meta.suite()).isEmpty();
    }

    @Test
    @DisplayName("环境变量缺失时四项为空串，报告不编造占位值")
    void allMissingStaysEmpty() {
        MigrationMetadata meta = collect(Map.of(), Map.of());

        assertThat(meta.buildNumber()).isEmpty();
        assertThat(meta.apiVersion()).isEmpty();
        assertThat(meta.environment()).isEmpty();
        assertThat(meta.suite()).isEmpty();
    }

    @Test
    @DisplayName("写入报告 metadata 节点：四键齐全，缺失为空串，供模板与自动化读取")
    void writesMetadataNode() {
        ObjectNode report = MAPPER.createObjectNode();
        collect(Map.of(), Map.of("BUILD_NUMBER", "512")).writeTo(report);

        ObjectNode metadata = (ObjectNode) report.path("metadata");
        assertThat(metadata.path("buildNumber").asText()).isEqualTo("512");
        assertThat(metadata.has("apiVersion")).isTrue();
        assertThat(metadata.path("apiVersion").asText()).isEmpty();
        assertThat(metadata.has("environment")).isTrue();
        assertThat(metadata.has("suite")).isTrue();
    }
}
