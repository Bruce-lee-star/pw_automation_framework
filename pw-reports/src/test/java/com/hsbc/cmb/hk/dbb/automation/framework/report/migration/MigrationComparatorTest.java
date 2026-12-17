package com.hsbc.cmb.hk.dbb.automation.framework.report.migration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hsbc.cmb.hk.dbb.automation.framework.common.reporting.ApiComparisonPolicy;
import com.hsbc.cmb.hk.dbb.automation.framework.common.reporting.ValuePattern;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 比对引擎契约（设计 §8 / §9）：verdict 优先级、逐字段命中、正文不截断、主机同源降级。
 *
 * <p>夹具纪律：两侧 {@code baseUri} 默认为<b>不同</b>主机（legacy vs new），
 * 否则 {@code SAME_HOST} 会把任何差异都压成 INCONCLUSIVE，用例就测不到差异判定本身。</p>
 */
class MigrationComparatorTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String LEGACY = "http://legacy.example.com";
    private static final String NEW = "http://new.example.com";

    @TempDir
    Path root;

    // ---------- 夹具 ----------

    private Path roleDir(String name) throws IOException {
        return roleDir(name, "run-1");
    }

    private Path roleDir(String name, String runId) throws IOException {
        Path dir = root.resolve(name);
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("meta.json"),
                "{\"schemaVersion\":\"2.0\",\"runId\":\"" + runId + "\",\"captureError\":0}",
                StandardCharsets.UTF_8);
        return dir;
    }

    private ObjectNode body(Path dir, String content) {
        BodySidecarStore store = new BodySidecarStore(dir, 64);
        BodySidecarStore.BodyRef ref = store.write("resp", content);
        ObjectNode node = MAPPER.createObjectNode();
        node.put("sha256", ref.getSha256());
        node.put("bytes", ref.getBytes());
        node.put("preview", ref.getPreview());
        node.put("sidecar", ref.getSidecar());
        return node;
    }

    private ObjectNode record(Path dir, String caseId, String host, int code,
                              String respBody, String dateHeader) {
        ObjectNode r = MAPPER.createObjectNode();
        r.put("caseId", caseId);
        r.put("entityName", "payment");
        r.put("method", "POST");
        r.put("basePath", "/api");
        r.put("endpoint", "/orders/1001");
        r.put("occurrenceIndex", 0);
        r.put("url", host + "/api/orders/1001");
        r.put("kind", "REST");
        r.put("baseUri", host);

        ObjectNode request = r.putObject("request");
        request.putObject("headers").put("content-type", "application/json");
        request.putObject("pathParams").put("id", "1001");
        request.putObject("queryParams");
        request.putObject("formParams");
        request.putObject("cookies");
        request.putObject("body").put("sha256", "");

        ObjectNode response = r.putObject("response");
        response.put("responseCode", code);
        response.put("status", "OK");
        response.putNull("error");
        ObjectNode headers = response.putObject("headers");
        headers.put("content-type", "application/json");
        headers.put("date", dateHeader);
        response.putObject("cookies");
        response.set("body", body(dir, respBody));

        r.putObject("cookieAttributes");
        r.put("elapsedMs", 12);
        r.put("bodyOverLimit", false);
        r.putNull("captureError");
        return r;
    }

    private Path snapshot(Path dir, List<ObjectNode> records) throws IOException {
        ArrayNode array = MAPPER.createArrayNode();
        records.forEach(array::add);
        Files.writeString(dir.resolve("snapshot.json"),
                MAPPER.writeValueAsString(array), StandardCharsets.UTF_8);
        return dir;
    }

    private JsonNode diffOf(JsonNode report, String type) {
        List<JsonNode> found = diffsOf(report, type);
        return found.isEmpty() ? null : found.get(0);
    }

    private List<JsonNode> diffsOf(JsonNode report, String type) {
        List<JsonNode> found = new ArrayList<>();
        for (JsonNode api : report.path("apis")) {
            for (JsonNode diff : api.path("diffs")) {
                if (type.equals(diff.path("type").asText())) {
                    found.add(diff);
                }
            }
        }
        return found;
    }

    private ObjectNode requestHeader(ObjectNode record, String name, String value) {
        ((ObjectNode) record.path("request").path("headers")).put(name, value);
        return record;
    }

    /** 与 sink 的快照节点同形：comparator 只认这份落盘契约，不依赖 pw-api-core。 */
    private ObjectNode withPolicy(ObjectNode record, ApiComparisonPolicy policy) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("source", "CODE");
        node.set("ignoreFields", MAPPER.valueToTree(ApiComparisonPolicy.sorted(policy.ignoreFields())));
        node.set("ignorePaths", MAPPER.valueToTree(ApiComparisonPolicy.sorted(policy.ignorePaths())));
        node.set("volatileFields", MAPPER.valueToTree(ApiComparisonPolicy.sorted(policy.volatileFields())));
        node.set("ignoredHeaders", MAPPER.valueToTree(ApiComparisonPolicy.sorted(policy.ignoredHeaders())));
        ObjectNode patterns = node.putObject("headerValuePatterns");
        policy.headerValuePatterns().forEach((pattern, headers) ->
                patterns.set(pattern.token(), MAPPER.valueToTree(ApiComparisonPolicy.sorted(headers))));
        record.set("comparisonPolicy", node);
        return record;
    }

    // ---------- 用例 ----------

    @Test
    @DisplayName("两轮完全一致：EQUAL，报告 JSON 与 HTML 都落盘")
    void equalSnapshots() throws IOException {
        Path base = snapshot(roleDir("baseline"), List.of(
                record(roleDir("baseline"), "deposit", LEGACY, 200, "{\"id\":1,\"amount\":100}", "Mon")));
        Path cand = snapshot(roleDir("candidate"), List.of(
                record(roleDir("candidate"), "deposit", NEW, 200, "{\"id\":1,\"amount\":100}", "Mon")));

        var result = new MigrationComparator().compare(base, cand, root.resolve("out"));

        assertThat(result.verdict()).isEqualTo(MigrationComparator.Verdict.EQUAL);
        assertThat(result.report().path("summary").path("equal").asInt()).isEqualTo(1);
        assertThat(result.jsonPath()).exists();
        assertThat(result.htmlPath()).exists();
        assertThat(Files.readString(result.htmlPath(), StandardCharsets.UTF_8)).contains("deposit");
        // 报告不得出现 Host 值（§9.2 禁止来源字段）
        assertThat(Files.readString(result.jsonPath(), StandardCharsets.UTF_8))
                .doesNotContain("fingerprint\":\"http");
    }

    @Test
    @DisplayName("两轮各带自己的 runId：报告分别记账，不复用同一个")
    void bothRunIdsAreKeptApart() throws IOException {
        Path baseDir = roleDir("baseline", "run-base-111");
        Path candDir = roleDir("candidate", "run-cand-222");
        Path base = snapshot(baseDir,
                List.of(record(baseDir, "deposit", LEGACY, 200, "{\"id\":1}", "Mon")));
        Path cand = snapshot(candDir,
                List.of(record(candDir, "deposit", NEW, 200, "{\"id\":1}", "Mon")));

        var result = new MigrationComparator().compare(base, cand, root.resolve("out"));
        JsonNode runs = result.report().path("evidence").path("runs");

        assertThat(runs.path("baseline").path("runId").asText()).isEqualTo("run-base-111");
        assertThat(runs.path("candidate").path("runId").asText()).isEqualTo("run-cand-222");
        assertThat(result.report().has("runId")).isFalse();
        assertThat(Files.readString(result.htmlPath(), StandardCharsets.UTF_8))
                .contains("run-base-111").contains("run-cand-222");
    }

    @Test
    @DisplayName("响应码变化：FAIL + STATUS_MISMATCH")
    void statusMismatch() throws IOException {
        Path base = snapshot(roleDir("baseline"), List.of(
                record(roleDir("baseline"), "deposit", LEGACY, 200, "{\"id\":1}", "Mon")));
        Path cand = snapshot(roleDir("candidate"), List.of(
                record(roleDir("candidate"), "deposit", NEW, 500, "{\"id\":1}", "Mon")));

        var result = new MigrationComparator().compare(base, cand, root.resolve("out"));

        assertThat(result.verdict()).isEqualTo(MigrationComparator.Verdict.FAIL);
        JsonNode diff = diffOf(result.report(), "STATUS_MISMATCH");
        assertThat(diff).isNotNull();
        assertThat(diff.path("path").asText()).isEqualTo("response.responseCode");
        assertThat(diff.path("baseline").asText()).isEqualTo("200");
        assertThat(diff.path("candidate").asText()).isEqualTo("500");
    }

    @Test
    @DisplayName("回显类正文里的 Host：与易变头共用名单，只 WARN，不判 FAIL")
    void volatileHeaderNameInsideBodyIsWarningOnly() throws IOException {
        Path baseDir = roleDir("baseline");
        Path candDir = roleDir("candidate");
        Path base = snapshot(baseDir, List.of(
                record(baseDir, "echo", LEGACY, 200, "{\"Host\":\"127.0.0.1:8899\"}", null)));
        Path cand = snapshot(candDir, List.of(
                record(candDir, "echo", NEW, 200, "{\"Host\":\"localhost:8899\"}", null)));

        var result = new MigrationComparator().compare(base, cand, root.resolve("out"));

        assertThat(result.verdict()).isEqualTo(MigrationComparator.Verdict.PASS_WITH_WARN);
        JsonNode diff = diffOf(result.report(), "VOLATILE_DIFFERENT");
        assertThat(diff).isNotNull();
        assertThat(diff.path("path").asText()).isEqualTo("response.body.Host");
        assertThat(diff.path("level").asText()).isEqualTo("WARN");
    }

    @Test
    @DisplayName("易变头（date）变化只 WARN：PASS_WITH_WARN，不阻断流水线")
    void volatileHeaderIsWarningOnly() throws IOException {
        Path base = snapshot(roleDir("baseline"), List.of(
                record(roleDir("baseline"), "deposit", LEGACY, 200, "{\"id\":1}", "Mon, 01 Jan 2026")));
        Path cand = snapshot(roleDir("candidate"), List.of(
                record(roleDir("candidate"), "deposit", NEW, 200, "{\"id\":1}", "Tue, 02 Jan 2026")));

        var result = new MigrationComparator().compare(base, cand, root.resolve("out"));

        assertThat(result.verdict()).isEqualTo(MigrationComparator.Verdict.PASS_WITH_WARN);
        JsonNode diff = diffOf(result.report(), "VOLATILE_DIFFERENT");
        assertThat(diff).isNotNull();
        assertThat(diff.path("level").asText()).isEqualTo("WARN");
    }

    @Test
    @DisplayName("配了 ignore.paths 的字段：记 IGNORED，不进裁决也不进 diff 计数")
    void ignoredPathDoesNotAffectVerdict() throws IOException {
        Path baseDir = roleDir("baseline");
        Path candDir = roleDir("candidate");
        Path base = snapshot(baseDir, List.of(
                record(baseDir, "deposit", LEGACY, 200, "{\"id\":1}", "Mon, 01 Jan 2026")));
        Path cand = snapshot(candDir, List.of(
                record(candDir, "deposit", NEW, 200, "{\"id\":1}", "Tue, 02 Jan 2026")));

        String previous = System.getProperty("api.migration.ignore.paths");
        System.setProperty("api.migration.ignore.paths", "response.headers.date");
        try {
            var result = new MigrationComparator().compare(base, cand, root.resolve("out"));

            assertThat(result.verdict()).isEqualTo(MigrationComparator.Verdict.EQUAL);
            JsonNode diff = diffOf(result.report(), "IGNORED");
            assertThat(diff).isNotNull();
            assertThat(diff.path("path").asText()).isEqualTo("response.headers.date");
            assertThat(diff.path("level").asText()).isEqualTo("IGNORE");
            assertThat(result.report().path("summary").path("ignoredFields").asInt()).isEqualTo(1);
            // 生效的忽略路径要写进报告，否则"为什么这里没比"无从解释
            assertThat(result.report().path("effective").path("ignoredPaths").get(0).asText())
                    .isEqualTo("response.headers.date");
        } finally {
            if (previous == null) {
                System.clearProperty("api.migration.ignore.paths");
            } else {
                System.setProperty("api.migration.ignore.paths", previous);
            }
        }
    }

    @Test
    @DisplayName("ignore.paths 用通配匹配正文深层字段：整条差异被丢弃，verdict 回到 EQUAL")
    void ignoredBodyPathWithGlob() throws IOException {
        Path baseDir = roleDir("baseline");
        Path candDir = roleDir("candidate");
        Path base = snapshot(baseDir, List.of(record(baseDir, "deposit", LEGACY, 200,
                "{\"items\":[{\"amount\":100}]}", "Mon")));
        Path cand = snapshot(candDir, List.of(record(candDir, "deposit", NEW, 200,
                "{\"items\":[{\"amount\":999}]}", "Mon")));

        String previous = System.getProperty("api.migration.ignore.paths");
        System.setProperty("api.migration.ignore.paths", "response.body.items[*].amount");
        try {
            var result = new MigrationComparator().compare(base, cand, root.resolve("out"));

            assertThat(result.verdict()).isEqualTo(MigrationComparator.Verdict.EQUAL);
            assertThat(result.report().path("summary").path("withError").asInt()).isZero();
        } finally {
            if (previous == null) {
                System.clearProperty("api.migration.ignore.paths");
            } else {
                System.setProperty("api.migration.ignore.paths", previous);
            }
        }
    }

    @Test
    @DisplayName("正文 JSON 差异定位到字段路径：FAIL + BODY_MISMATCH @ response.body.items[0].amount")
    void bodyJsonDiffIsLocated() throws IOException {
        Path base = snapshot(roleDir("baseline"), List.of(record(roleDir("baseline"), "deposit", LEGACY, 200,
                "{\"items\":[{\"amount\":100,\"ccy\":\"HKD\"}]}", "Mon")));
        Path cand = snapshot(roleDir("candidate"), List.of(record(roleDir("candidate"), "deposit", NEW, 200,
                "{\"items\":[{\"amount\":120,\"ccy\":\"HKD\"}]}", "Mon")));

        var result = new MigrationComparator().compare(base, cand, root.resolve("out"));

        assertThat(result.verdict()).isEqualTo(MigrationComparator.Verdict.FAIL);
        JsonNode diff = diffOf(result.report(), "BODY_MISMATCH");
        assertThat(diff).isNotNull();
        assertThat(diff.path("path").asText()).isEqualTo("response.body.items[0].amount");
        assertThat(diff.path("baseline").asText()).isEqualTo("100");
    }

    @Test
    @DisplayName("超长正文（>512 字符）尾部差异必须被发现：证明走 sidecar 而非 512 字符截断")
    void longBodyTailDiffIsDetected() throws IOException {
        String prefix = "{\"pad\":\"" + "a".repeat(2000);
        String baseBody = prefix + "\",\"total\":100}";
        String candBody = prefix + "\",\"total\":999}";
        Path base = snapshot(roleDir("baseline"), List.of(
                record(roleDir("baseline"), "deposit", LEGACY, 200, baseBody, "Mon")));
        Path cand = snapshot(roleDir("candidate"), List.of(
                record(roleDir("candidate"), "deposit", NEW, 200, candBody, "Mon")));

        var result = new MigrationComparator().compare(base, cand, root.resolve("out"));

        assertThat(result.verdict()).isEqualTo(MigrationComparator.Verdict.FAIL);
        JsonNode diff = diffOf(result.report(), "BODY_MISMATCH");
        assertThat(diff).isNotNull();
        assertThat(diff.path("path").asText()).isEqualTo("response.body.total");
        assertThat(diff.path("baseline").asText()).isEqualTo("100");
    }

    @Test
    @DisplayName("基线缺失该 API：API_MISSING；failure.on.missing=false 时降为 WARN")
    void missingApiRespectsPolicy() throws IOException {
        Path base = snapshot(roleDir("baseline"), List.of(
                record(roleDir("baseline"), "deposit", LEGACY, 200, "{\"id\":1}", "Mon")));
        Path cand = snapshot(roleDir("candidate"), List.of(
                record(roleDir("candidate"), "deposit", NEW, 200, "{\"id\":1}", "Mon"),
                record(roleDir("candidate"), "withdraw", NEW, 200, "{\"id\":2}", "Mon")));

        var strict = new MigrationComparator().compare(base, cand, root.resolve("out-strict"));
        assertThat(strict.verdict()).isEqualTo(MigrationComparator.Verdict.FAIL);
        assertThat(diffOf(strict.report(), "API_EXTRA")).isNotNull();

        System.setProperty("api.migration.failure.on.missing", "false");
        try {
            var lenient = new MigrationComparator().compare(base, cand, root.resolve("out-lenient"));
            assertThat(lenient.verdict()).isEqualTo(MigrationComparator.Verdict.PASS_WITH_WARN);
        } finally {
            System.clearProperty("api.migration.failure.on.missing");
        }
    }

    @Test
    @DisplayName("两轮 Host 相同：INCONCLUSIVE + SAME_HOST（防同环境自比假绿）")
    void sameHostIsInconclusive() throws IOException {
        Path base = snapshot(roleDir("baseline"), List.of(
                record(roleDir("baseline"), "deposit", LEGACY, 200, "{\"id\":1}", "Mon")));
        Path cand = snapshot(roleDir("candidate"), List.of(
                record(roleDir("candidate"), "deposit", LEGACY, 200, "{\"id\":1}", "Mon")));

        var result = new MigrationComparator().compare(base, cand, root.resolve("out"));

        assertThat(result.verdict()).isEqualTo(MigrationComparator.Verdict.INCONCLUSIVE);
        assertThat(result.report().path("evidence").path("inconclusiveReasons").toString())
                .contains("SAME_HOST");
        assertThat(result.report().path("evidence").path("snapshotComplete").asBoolean()).isFalse();
    }

    @Test
    @DisplayName("快照缺失：INCONCLUSIVE + SNAPSHOT_UNAVAILABLE，不得当成 PASS")
    void missingSnapshotIsInconclusive() throws IOException {
        Path base = snapshot(roleDir("baseline"), List.of(
                record(roleDir("baseline"), "deposit", LEGACY, 200, "{\"id\":1}", "Mon")));
        Path cand = roleDir("candidate-empty");

        var result = new MigrationComparator().compare(base, cand, root.resolve("out"));

        assertThat(result.verdict()).isEqualTo(MigrationComparator.Verdict.INCONCLUSIVE);
        assertThat(result.report().path("evidence").path("inconclusiveReasons").toString())
                .contains("SNAPSHOT_UNAVAILABLE");
    }

    @Test
    @DisplayName("verdict 优先级：INCONCLUSIVE > FAIL > PASS_WITH_WARN")
    void verdictPrecedence() {
        var inconclusive = MigrationComparator.Verdict.INCONCLUSIVE;
        var fail = MigrationComparator.Verdict.FAIL;
        var warn = MigrationComparator.Verdict.PASS_WITH_WARN;
        var equal = MigrationComparator.Verdict.EQUAL;

        assertThat(equal.worse(warn)).isEqualTo(warn);
        assertThat(warn.worse(fail)).isEqualTo(fail);
        assertThat(fail.worse(inconclusive)).isEqualTo(inconclusive);
        assertThat(inconclusive.worse(equal)).isEqualTo(inconclusive);
    }

    @Test
    @DisplayName("只有分片、没有 snapshot.json：记录仍合并出来，但判 INCONCLUSIVE + SNAPSHOT_INCOMPLETE")
    void partsOnlyIsInconclusive() throws IOException {
        Path baseDir = roleDir("baseline");
        ObjectNode baseRecord = record(baseDir, "deposit", LEGACY, 200, "{\"id\":1}", "Mon");
        Files.writeString(baseDir.resolve("snapshot.part-1-1-1.json"),
                MAPPER.writeValueAsString(baseRecord) + "\n", StandardCharsets.UTF_8);
        Path candDir = roleDir("candidate");
        ObjectNode candRecord = record(candDir, "deposit", NEW, 200, "{\"id\":1}", "Mon");
        Files.writeString(candDir.resolve("snapshot.part-2-1-1.json"),
                MAPPER.writeValueAsString(candRecord) + "\n", StandardCharsets.UTF_8);

        var result = new MigrationComparator().compare(baseDir, candDir, root.resolve("out"));

        // 这一轮没跑完（没合并出 snapshot.json）：合并出的记录仍要能看见，但绝不判绿
        assertThat(result.report().path("summary").path("totalApis").asInt()).isEqualTo(1);
        assertThat(result.verdict()).isEqualTo(MigrationComparator.Verdict.INCONCLUSIVE);
        assertThat(result.report().path("evidence").path("inconclusiveReasons").toString())
                .contains("SNAPSHOT_INCOMPLETE");
        assertThat(result.report().path("evidence").path("captureError").asLong()).isZero();
    }

    @Test
    @DisplayName("status mismatch 是硬失败：策略忽略与同 Host 的 INCONCLUSIVE 都不能压过它")
    void statusMismatchHardFailsOverIgnoreAndInconclusive() throws IOException {
        ApiComparisonPolicy policy = ApiComparisonPolicy.empty().ignoreFields("responseCode");
        Path baseDir = roleDir("baseline");
        Path candDir = roleDir("candidate");
        Path base = snapshot(baseDir, List.of(withPolicy(
                record(baseDir, "deposit", LEGACY, 200, "{\"id\":1}", "Mon"), policy)));
        Path cand = snapshot(candDir, List.of(withPolicy(
                record(candDir, "deposit", LEGACY, 500, "{\"id\":1}", "Mon"), policy)));

        var result = new MigrationComparator().compare(base, cand, root.resolve("out-hard-fail"));

        assertThat(result.verdict()).isEqualTo(MigrationComparator.Verdict.FAIL);
        assertThat(result.report().path("evidence").path("inconclusiveReasons").toString())
                .contains("SAME_HOST");
        JsonNode diff = diffOf(result.report(), "STATUS_MISMATCH");
        assertThat(diff).isNotNull();
        assertThat(diff.path("path").asText()).isEqualTo("response.responseCode");
        assertThat(diff.path("hardFail").asBoolean()).isTrue();
        assertThat(diff.path("policySource").asText()).isEqualTo("STATUS");
        assertThat(diff.path("diffClass").asText()).isEqualTo("MISMATCH");
        assertThat(diffOf(result.report(), "IGNORED")).isNull();
    }

    @Test
    @DisplayName("一侧无响应码（0 vs 200）：证据不全，INCONCLUSIVE 而非硬失败")
    void missingStatusCodeIsInconclusive() throws IOException {
        Path baseDir = roleDir("baseline");
        Path candDir = roleDir("candidate");
        Path base = snapshot(baseDir, List.of(
                record(baseDir, "deposit", LEGACY, 0, "{\"id\":1}", "Mon")));
        Path cand = snapshot(candDir, List.of(
                record(candDir, "deposit", NEW, 200, "{\"id\":1}", "Mon")));

        var result = new MigrationComparator().compare(base, cand, root.resolve("out-zero-status"));

        assertThat(result.verdict()).isEqualTo(MigrationComparator.Verdict.INCONCLUSIVE);
        JsonNode diff = diffOf(result.report(), "STATUS_INCOMPLETE");
        assertThat(diff).isNotNull();
        assertThat(diff.path("path").asText()).isEqualTo("response.responseCode");
        assertThat(diff.path("hardFail").asBoolean()).isFalse();
        assertThat(diff.path("baseline").asText()).isEqualTo("0");
        assertThat(diff.path("candidate").asText()).isEqualTo("200");
    }

    @Test
    @DisplayName("代码策略 ignoreFields / ignorePaths：记为 CODE 来源的 IGNORED，不影响 verdict")
    void codeIgnorePolicySuppressesFieldDiffs() throws IOException {
        ApiComparisonPolicy policy = ApiComparisonPolicy.empty()
                .ignoreFields("orderNumber")
                .ignorePaths("request.headers.x-internal");
        Path baseDir = roleDir("baseline");
        Path candDir = roleDir("candidate");
        ObjectNode baseRecord = withPolicy(record(baseDir, "deposit", LEGACY, 200,
                "{\"id\":1,\"orderNumber\":\"A-1\"}", "Mon"), policy);
        ObjectNode candRecord = withPolicy(record(candDir, "deposit", NEW, 200,
                "{\"id\":1,\"orderNumber\":\"B-2\"}", "Mon"), policy);
        requestHeader(baseRecord, "X-Internal", "old");
        requestHeader(candRecord, "X-Internal", "new");
        Path base = snapshot(baseDir, List.of(baseRecord));
        Path cand = snapshot(candDir, List.of(candRecord));

        var result = new MigrationComparator().compare(base, cand, root.resolve("out-code-ignore"));

        assertThat(result.verdict()).isEqualTo(MigrationComparator.Verdict.EQUAL);
        assertThat(result.report().path("summary").path("ignoredFields").asInt()).isEqualTo(2);
        List<JsonNode> ignored = diffsOf(result.report(), "IGNORED");
        assertThat(ignored).hasSize(2);
        assertThat(ignored).extracting((JsonNode d) -> d.path("path").asText())
                .containsExactlyInAnyOrder("response.body.orderNumber", "request.headers.x-internal");
        assertThat(ignored).allSatisfy(d -> {
            assertThat(d.path("level").asText()).isEqualTo("IGNORE");
            assertThat(d.path("diffClass").asText()).isEqualTo("IGNORED");
            assertThat(d.path("policySource").asText()).isEqualTo("CODE");
        });
    }

    @Test
    @DisplayName("随机请求头按 UUID 值形态归一：标准 UUID 与 32 位无连字符视为相等")
    void uuidHeaderValuesAreNormalized() throws IOException {
        ApiComparisonPolicy policy = ApiComparisonPolicy.empty()
                .normalizeRequestHeaderValues(ValuePattern.UUID, "X-Correlation-Uuid");
        Path baseDir = roleDir("baseline");
        Path candDir = roleDir("candidate");
        ObjectNode baseRecord = withPolicy(
                record(baseDir, "deposit", LEGACY, 200, "{\"id\":1}", "Mon"), policy);
        ObjectNode candRecord = withPolicy(
                record(candDir, "deposit", NEW, 200, "{\"id\":1}", "Mon"), policy);
        requestHeader(baseRecord, "X-Correlation-Uuid", "123e4567-e89b-12d3-a456-426614174000");
        requestHeader(candRecord, "X-Correlation-Uuid", "123e4567e89b12d3a456426614174000");
        Path base = snapshot(baseDir, List.of(baseRecord));
        Path cand = snapshot(candDir, List.of(candRecord));

        var result = new MigrationComparator().compare(base, cand, root.resolve("out-uuid-normalized"));

        assertThat(result.verdict()).isEqualTo(MigrationComparator.Verdict.EQUAL);
        assertThat(diffOf(result.report(), "FIELD_MISMATCH")).isNull();
        assertThat(diffOf(result.report(), "IGNORED")).isNull();
    }

    @Test
    @DisplayName("UUID 归一不掩盖普通值差异：非 UUID 请求头仍按原值比对")
    void nonUuidHeaderValueStillFails() throws IOException {
        ApiComparisonPolicy policy = ApiComparisonPolicy.empty()
                .normalizeRequestHeaderValues(ValuePattern.UUID, "X-Correlation-Uuid");
        Path baseDir = roleDir("baseline");
        Path candDir = roleDir("candidate");
        ObjectNode baseRecord = withPolicy(
                record(baseDir, "deposit", LEGACY, 200, "{\"id\":1}", "Mon"), policy);
        ObjectNode candRecord = withPolicy(
                record(candDir, "deposit", NEW, 200, "{\"id\":1}", "Mon"), policy);
        requestHeader(baseRecord, "X-Correlation-Uuid", "not-a-uuid");
        requestHeader(candRecord, "X-Correlation-Uuid", "still-not-a-uuid");
        Path base = snapshot(baseDir, List.of(baseRecord));
        Path cand = snapshot(candDir, List.of(candRecord));

        var result = new MigrationComparator().compare(base, cand, root.resolve("out-non-uuid"));

        assertThat(result.verdict()).isEqualTo(MigrationComparator.Verdict.FAIL);
        JsonNode diff = diffOf(result.report(), "FIELD_MISMATCH");
        assertThat(diff).isNotNull();
        assertThat(diff.path("path").asText()).isEqualTo("request.headers.x-correlation-uuid");
        assertThat(diff.path("baseline").asText()).isEqualTo("not-a-uuid");
    }

    @Test
    @DisplayName("UUID 归一不忽略 header 结构：一侧缺失仍 FAIL")
    void uuidPolicyDoesNotHideMissingHeader() throws IOException {
        ApiComparisonPolicy policy = ApiComparisonPolicy.empty()
                .normalizeRequestHeaderValues(ValuePattern.UUID, "X-Correlation-Uuid");
        Path baseDir = roleDir("baseline");
        Path candDir = roleDir("candidate");
        ObjectNode baseRecord = withPolicy(
                record(baseDir, "deposit", LEGACY, 200, "{\"id\":1}", "Mon"), policy);
        ObjectNode candRecord = withPolicy(
                record(candDir, "deposit", NEW, 200, "{\"id\":1}", "Mon"), policy);
        requestHeader(baseRecord, "X-Correlation-Uuid", "123e4567-e89b-12d3-a456-426614174000");
        Path base = snapshot(baseDir, List.of(baseRecord));
        Path cand = snapshot(candDir, List.of(candRecord));

        var result = new MigrationComparator().compare(base, cand, root.resolve("out-missing-uuid-header"));

        assertThat(result.verdict()).isEqualTo(MigrationComparator.Verdict.FAIL);
        JsonNode diff = diffOf(result.report(), "FIELD_MISSING");
        assertThat(diff).isNotNull();
        assertThat(diff.path("path").asText()).isEqualTo("request.headers.x-correlation-uuid");
    }

    @Test
    @DisplayName("旧快照两侧都缺策略节点：记 POLICY_SNAPSHOT_MISSING WARN，但仍保持 EQUAL")
    void oldSnapshotsWithoutPolicyRemainEqual() throws IOException {
        Path baseDir = roleDir("baseline");
        Path candDir = roleDir("candidate");
        Path base = snapshot(baseDir, List.of(
                record(baseDir, "deposit", LEGACY, 200, "{\"id\":1}", "Mon")));
        Path cand = snapshot(candDir, List.of(
                record(candDir, "deposit", NEW, 200, "{\"id\":1}", "Mon")));

        var result = new MigrationComparator().compare(base, cand, root.resolve("out-old-policy"));

        assertThat(result.verdict()).isEqualTo(MigrationComparator.Verdict.EQUAL);
        JsonNode diff = diffOf(result.report(), "POLICY_SNAPSHOT_MISSING");
        assertThat(diff).isNotNull();
        assertThat(diff.path("level").asText()).isEqualTo("WARN");
        assertThat(diff.path("diffClass").asText()).isEqualTo("VOLATILE");
    }

    @Test
    @DisplayName("单侧缺策略快照：INCONCLUSIVE，不凭空假定两侧策略一致")
    void singleSideMissingPolicyIsInconclusive() throws IOException {
        ApiComparisonPolicy policy = ApiComparisonPolicy.empty().ignoreFields("amount");
        Path baseDir = roleDir("baseline");
        Path candDir = roleDir("candidate");
        Path base = snapshot(baseDir, List.of(withPolicy(
                record(baseDir, "deposit", LEGACY, 200, "{\"id\":1}", "Mon"), policy)));
        Path cand = snapshot(candDir, List.of(
                record(candDir, "deposit", NEW, 200, "{\"id\":1}", "Mon")));

        var result = new MigrationComparator().compare(base, cand, root.resolve("out-one-sided-policy"));

        assertThat(result.verdict()).isEqualTo(MigrationComparator.Verdict.INCONCLUSIVE);
        JsonNode diff = diffOf(result.report(), "POLICY_SNAPSHOT_MISSING");
        assertThat(diff).isNotNull();
        assertThat(diff.path("baseline").asText()).isEqualTo("present");
        assertThat(diff.path("candidate").asText()).isEqualTo("absent");
        assertThat(result.report().path("summary").path("inconclusive").asInt()).isEqualTo(1);
    }

    @Test
    @DisplayName("两轮代码策略不一致：COMPARISON_POLICY_MISMATCH + INCONCLUSIVE")
    void policyDriftIsInconclusive() throws IOException {
        Path baseDir = roleDir("baseline");
        Path candDir = roleDir("candidate");
        Path base = snapshot(baseDir, List.of(withPolicy(
                record(baseDir, "deposit", LEGACY, 200, "{\"id\":1}", "Mon"),
                ApiComparisonPolicy.empty())));
        Path cand = snapshot(candDir, List.of(withPolicy(
                record(candDir, "deposit", NEW, 200, "{\"id\":1}", "Mon"),
                ApiComparisonPolicy.empty().ignoreFields("amount"))));

        var result = new MigrationComparator().compare(base, cand, root.resolve("out-policy-drift"));

        assertThat(result.verdict()).isEqualTo(MigrationComparator.Verdict.INCONCLUSIVE);
        JsonNode diff = diffOf(result.report(), "COMPARISON_POLICY_MISMATCH");
        assertThat(diff).isNotNull();
        assertThat(diff.path("path").asText()).isEqualTo("comparisonPolicy");
        assertThat(diff.path("level").asText()).isEqualTo("WARN");
        assertThat(diff.path("baseline").asText()).doesNotContain("amount");
        assertThat(diff.path("candidate").asText()).contains("amount");
    }
}