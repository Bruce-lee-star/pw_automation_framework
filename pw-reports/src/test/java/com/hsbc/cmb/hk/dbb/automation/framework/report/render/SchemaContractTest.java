package com.hsbc.cmb.hk.dbb.automation.framework.report.render;

import com.fasterxml.jackson.databind.JsonNode;
import com.hsbc.cmb.hk.dbb.automation.framework.common.reporting.ApiOperationRecord;
import com.hsbc.cmb.hk.dbb.automation.framework.report.model.TestOutcome;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * JSON 契约门禁（DR-1 additive-only）——序列化产物的每个 JSON 路径都必须声明在
 * {@code pw-reports-schema.json} 里：新增字段忘了更新 schema → 本测试红。
 *
 * <p>方向性说明：JSON ⊆ schema（产物不得包含未声明路径）。反向（schema 声明但产物
 * 没有）是允许的——NON_NULL 序列化下空字段省略，且 additive-only 允许先声明后启用。
 *
 * <p>刻意不引 JSON-schema 校验库：路径覆盖 + 锚点断言（required / reportVersion /
 * result 枚举 / duration 整数）已足够守住「消费方不会读到意外结构」这一核心风险。
 */
class SchemaContractTest {

    private static final String SCHEMA_RESOURCE = "/pw-reports-schema.json";

    @Test
    @DisplayName("序列化 JSON 的每个路径都在 pw-reports-schema.json 中声明")
    void everyJsonPathIsDeclaredInSchema() throws Exception {
        TestOutcome outcome = OutcomeFixtures.full();
        //  不修改 OutcomeFixtures.full()（避免冻结快照漂移）：仅在本次序列化对象上追加 DTO
        outcome.getApiRequests().add(structuredRecord());
        outcome.getTestSteps().get(0).getApiRequests().add(structuredRecord());
        JsonNode root = JsonWriter.mapper().readTree(
                JsonWriter.mapper().writeValueAsString(outcome));
        JsonNode schema = readSchema();

        Set<String> paths = new LinkedHashSet<>();
        collectPaths(root, "$", paths);

        // 防 vacuous：fixture 必须产生足量路径，且关键路径必须出现
        assertThat(paths).hasSizeGreaterThan(20);
        assertThat(paths).contains(
                "$.reportVersion",
                "$.outcomeId",
                "$.userStory.storyName",
                "$.userStory.displayName",
                "$.testSteps[].children[].stepId",
                "$.testSteps[].children[].evidence[]",
                "$.testSteps[].exception.message",
                "$.testSteps[].screenshot",
                "$.testFailureCause.errorType",
                "$.testFailureSummary",
                "$.apiOperations[]",
                "$.apiRequests[]",
                "$.apiRequests[].responseCode",
                "$.apiRequests[].queryParams.token",
                "$.testSteps[].apiRequests[]",
                "$.routeRegistrations[]");

        for (String path : paths) {
            assertThat(isDeclared(schema, path))
                    .as("JSON path %s is not declared in pw-reports-schema.json "
                            + "(additive-only contract: update the schema first)", path)
                    .isTrue();
        }
    }

    @Test
    @DisplayName("契约锚点：required 齐备、reportVersion=1、result 入枚举、duration 为非负整数")
    void contractAnchorsHold() throws Exception {
        TestOutcome outcome = OutcomeFixtures.full();
        JsonNode root = JsonWriter.mapper().readTree(
                JsonWriter.mapper().writeValueAsString(outcome));
        JsonNode schema = readSchema();

        for (JsonNode required : schema.get("required")) {
            assertThat(root.has(required.asText()))
                    .as("required field %s missing from serialized outcome", required.asText())
                    .isTrue();
        }
        assertThat(root.get("reportVersion").intValue()).isEqualTo(1);
        assertThat(root.get("duration").isIntegralNumber()).isTrue();
        assertThat(root.get("duration").longValue()).isGreaterThanOrEqualTo(0);

        JsonNode resultEnum = schema.get("properties").get("result").get("enum");
        assertThat(resultEnum.isArray()).isTrue();
        List<String> allowed = new ArrayList<>();
        resultEnum.forEach(n -> allowed.add(n.asText()));
        assertThat(allowed).contains(root.get("result").asText());
    }

    @Test
    @DisplayName("契约锚点：apiRequests[] 引用完整 DTO 定义，旧 apiOperations 定义保留")
    void apiRequestsContractAnchorsHold() throws Exception {
        JsonNode schema = readSchema();
        JsonNode outcomeApi = schema.get("properties").get("apiRequests");
        JsonNode stepApi = schema.get("definitions").get("testStep").get("properties").get("apiRequests");
        assertThat(outcomeApi.get("type").asText()).isEqualTo("array");
        assertThat(stepApi.get("type").asText()).isEqualTo("array");
        assertThat(outcomeApi.get("items").get("$ref").asText())
                .isEqualTo("#/definitions/apiOperationRecord");
        assertThat(stepApi.get("items").get("$ref").asText())
                .isEqualTo("#/definitions/apiOperationRecord");
        //  旧字符串链路保持原定义，未被新字段替换
        assertThat(schema.get("properties").get("apiOperations").get("items").get("type").asText())
                .isEqualTo("string");
        assertThat(schema.get("definitions").get("testStep").get("properties")
                .get("apiOperations").get("items").get("type").asText()).isEqualTo("string");

        JsonNode props = schema.get("definitions").get("apiOperationRecord").get("properties");
        Set<String> names = new LinkedHashSet<>();
        props.fieldNames().forEachRemaining(names::add);
        assertThat(names).containsExactlyInAnyOrder(
                "kind", "entityName", "method", "baseUri", "basePath", "endpoint", "url", "status", "error",
                "proxyHost", "proxySchema", "proxyPort", "responseCode", "elapsedMs", "requestBody", "responseBody",
                "pathParams", "queryParams", "formParams", "cookies", "requestHeaders", "responseHeaders",
                "responseCookies");
        assertThat(props.get("responseCode").get("type").asText()).isEqualTo("integer");
        assertThat(props.get("elapsedMs").get("type").asText()).isEqualTo("integer");
        assertThat(props.get("proxyPort").get("type").asText()).isEqualTo("integer");
        for (String mapField : List.of("pathParams", "queryParams", "formParams", "cookies",
                "requestHeaders", "responseHeaders", "responseCookies")) {
            assertThat(props.get(mapField).get("type").asText()).isEqualTo("object");
            assertThat(props.get(mapField).get("additionalProperties").get("type").asText())
                    .isEqualTo("string");
        }
    }

    @Test
    @DisplayName("展示名契约：per-case userStory.displayName 与 summary featureDisplayName 都带 .feature")
    void featureDisplayNameContractAnchorsHold() throws Exception {
        JsonNode schema = readSchema();
        JsonNode display = schema.get("properties").get("userStory").get("properties").get("displayName");
        assertThat(display.get("description").asText()).contains("including .feature extension");

        //  per-case JSON 路径由 everyJsonPathIsDeclaredInSchema 覆盖，这里钉 schema 语义与值。
        TestOutcome outcome = OutcomeFixtures.full();
        assertThat(outcome.getUserStory().getDisplayName()).isEqualTo("Authentication.feature");

        //  pw-summary.json 用 feature=storyName 给 Serenity 迁移门禁，展示名走新增字段。
        Map<String, Object> summaryRow = JsonWriter.outcomeSummary(outcome);
        assertThat(summaryRow)
                .containsEntry("feature", "Authentication")
                .containsEntry("featureDisplayName", "Authentication.feature");
    }

    // ---------------------------------------------------------------- path 收集

    /** 递归收集 JSON 路径；数组成员统一记 {@code field[]}（数组项共享同一 schema）。 */
    private static void collectPaths(JsonNode node, String path, Set<String> out) {
        if (node.isObject()) {
            node.fieldNames().forEachRemaining(field -> {
                String child = path + "." + field;
                out.add(child);
                collectPaths(node.get(field), child, out);
            });
        } else if (node.isArray()) {
            String itemPath = path + "[]";
            out.add(itemPath);
            for (JsonNode item : node) {
                collectPaths(item, itemPath, out);
            }
        }
    }

    // ---------------------------------------------------------------- schema 解析

    /**
     * 路径是否在 schema 中声明。支持 {@code $ref}（{@code #/definitions/...}）与
     * array items 解引用。
     */
    private static boolean isDeclared(JsonNode schemaDoc, String path) {
        String[] tokens = path.substring(2).split("\\.");
        JsonNode current = schemaDoc;
        for (String token : tokens) {
            boolean arrayElement = token.endsWith("[]");
            String name = arrayElement ? token.substring(0, token.length() - 2) : token;
            JsonNode resolved = deref(schemaDoc, current);
            JsonNode properties = resolved.has("properties") ? resolved.get("properties") : null;
            JsonNode next = properties != null && properties.has(name) ? properties.get(name) : null;
            if (next == null) {
                //  map 字段（如 queryParams）的键是运行时数据，由 additionalProperties 统一声明
                JsonNode additional = resolved.get("additionalProperties");
                if (additional == null || !additional.isObject()) {
                    return false;
                }
                next = additional;
            }
            if (arrayElement) {
                JsonNode items = deref(schemaDoc, next).get("items");
                if (items == null) {
                    return false;
                }
                next = deref(schemaDoc, items);
            }
            current = next;
        }
        return true;
    }

    /** 沿 $ref 链解引用（同文档内指针，如 #/definitions/testStep；外部引用不在门禁范围）。 */
    private static JsonNode deref(JsonNode schemaDoc, JsonNode node) {
        JsonNode current = node;
        int guard = 0;
        while (current != null && current.has("$ref") && guard++ < 16) {
            String pointer = current.get("$ref").asText();
            if (pointer.equals("#")) {
                current = schemaDoc;
                continue;
            }
            if (!pointer.startsWith("#/")) {
                return current;
            }
            JsonNode target = schemaDoc;
            for (String segment : pointer.substring(2).split("/")) {
                target = target == null ? null : target.get(segment);
            }
            if (target == null) {
                return current;
            }
            current = target;
        }
        return current;
    }

    @Test
    @DisplayName("reader 容错：JSON 含未知字段时反序列化不抛异常（additive-only 前向兼容）")
    void readerToleratesUnknownFields() throws Exception {
        // 模拟未来版本新增字段（additive-only）后，旧消费方仍能读旧 POJO
        TestOutcome source = OutcomeFixtures.full();
        source.getApiRequests().add(structuredRecord());
        String jsonWithExtra = JsonWriter.mapper().writeValueAsString(source)
                .replaceFirst("\\{", "{\"futureField\":\"nope\",");
        TestOutcome read = JsonWriter.mapper().readValue(jsonWithExtra, TestOutcome.class);
        assertThat(read).isNotNull();
        assertThat(read.getOutcomeId()).isEqualTo(OutcomeFixtures.full().getOutcomeId());
        assertThat(read.getReportVersion()).isEqualTo(1);
        assertThat(read.getTestSteps()).isNotEmpty();
        assertThat(read.getApiRequests()).hasSize(1);
        assertThat(read.getApiRequests().get(0).getQueryParams()).containsEntry("token", "*****");
        assertThat(read.getApiRequests().get(0).getProxyPort()).isEqualTo(3128);
    }

    /** 只为契约门禁构造：不写入共享 fixture，避免冻结 HTML 快照漂移。 */
    private static ApiOperationRecord structuredRecord() {
        return ApiOperationRecord.builder()
                .kind("REST")
                .entityName("orders")
                .method("POST")
                .baseUri("https://api.example.test")
                .basePath("/gateway")
                .endpoint("/orders")
                .url("https://api.example.test/gateway/orders?token=*****")
                .status("201")
                .error("TimeoutException: remote timeout")
                .proxyHost("proxy.internal")
                .proxySchema("http")
                .proxyPort(3128)
                .responseCode(201)
                .elapsedMs(42L)
                .requestBody("{\"ok\":true}")
                .responseBody("{\"id\":42}")
                .pathParams(Map.of("id", "42"))
                .queryParams(Map.of("token", "*****", "page", "2"))
                .formParams(Map.of("channel", "web"))
                .cookies(Map.of("session", "*****"))
                .requestHeaders(Map.of("Content-Type", "application/json"))
                .responseHeaders(Map.of("Content-Type", "application/json"))
                .responseCookies(Map.of("JSESSIONID", "*****"))
                .build();
    }

    private static JsonNode readSchema() throws Exception {
        try (InputStream in = SchemaContractTest.class.getResourceAsStream(SCHEMA_RESOURCE)) {
            assertThat(in).as("schema resource %s must exist on the test classpath", SCHEMA_RESOURCE)
                    .isNotNull();
            return JsonWriter.mapper().readTree(
                    new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
    }
}
