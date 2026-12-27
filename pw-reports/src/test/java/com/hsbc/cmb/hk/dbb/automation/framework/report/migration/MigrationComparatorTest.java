package com.hsbc.cmb.hk.dbb.automation.framework.report.migration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hsbc.cmb.hk.dbb.automation.framework.common.reporting.ApiComparisonPolicy;
import com.hsbc.cmb.hk.dbb.automation.framework.common.reporting.ValuePattern;
import com.hsbc.cmb.hk.dbb.automation.framework.report.model.TestOutcome;
import com.hsbc.cmb.hk.dbb.automation.framework.report.model.TestResult;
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
 * 否则 {@code SAME_HOST} 会把任何差异都压成 FAIL，用例就测不到差异判定本身。</p>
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
        r.put("logicalCaseKey", "TDD|" + caseId + "|payment|/orders/1001");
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

    private ObjectNode responseHeader(ObjectNode record, String name, String value) {
        ((ObjectNode) record.path("response").path("headers")).put(name, value);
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
    @DisplayName("字段排序且统一小写：Header/JSON 键大小写与书写顺序不同仍判等")
    void fieldCaseAndOrderAreNormalized() throws IOException {
        Path baseDir = roleDir("baseline");
        Path candDir = roleDir("candidate");
        ObjectNode baseRecord = withPolicy(record(baseDir, "deposit", LEGACY, 200,
                "{\"Zeta\":1,\"ALPHA\":{\"UserID\":2,\"Name\":\"Bob\"}}", "Mon"), ApiComparisonPolicy.empty());
        ObjectNode candRecord = withPolicy(record(candDir, "deposit", NEW, 200,
                "{\"alpha\":{\"name\":\"Bob\",\"userid\":2},\"zeta\":1}", "Mon"), ApiComparisonPolicy.empty());
        // 移除默认小写头，改写成不同大小写，验证头名归一
        ((ObjectNode) baseRecord.path("request").path("headers")).remove("content-type");
        ((ObjectNode) baseRecord.path("request").path("headers")).put("Content-Type", "application/json");
        ((ObjectNode) baseRecord.path("response").path("headers")).remove("content-type");
        ((ObjectNode) baseRecord.path("response").path("headers")).put("Content-Type", "application/json");
        ((ObjectNode) candRecord.path("request").path("headers")).put("content-type", "application/json");
        ((ObjectNode) candRecord.path("response").path("headers")).put("content-type", "application/json");

        Path base = snapshot(baseDir, List.of(baseRecord));
        Path cand = snapshot(candDir, List.of(candRecord));

        var result = new MigrationComparator().compare(base, cand, root.resolve("out"));

        assertThat(result.verdict()).isEqualTo(MigrationComparator.Verdict.EQUAL);
        assertThat(result.report().path("summary").path("totalApis").asInt()).isEqualTo(1);
        assertThat(result.report().path("apis").get(0).path("diffs")).isEmpty();
    }

    @Test
    @DisplayName("schema 3.2：报告带溯源 metadata 节点（四键齐全），构建号来自 CI 环境")
    void reportCarriesTraceabilityMetadata() throws IOException {
        Path base = snapshot(roleDir("baseline"), List.of(
                record(roleDir("baseline"), "deposit", LEGACY, 200, "{\"id\":1}", "Mon")));
        Path cand = snapshot(roleDir("candidate"), List.of(
                record(roleDir("candidate"), "deposit", NEW, 200, "{\"id\":1}", "Mon")));

        var result = new MigrationComparator().compare(base, cand, root.resolve("out"));

        assertThat(result.report().path("schemaVersion").asText()).isEqualTo("3.2");
        var metadata = result.report().path("metadata");
        assertThat(metadata.has("buildNumber")).isTrue();
        assertThat(metadata.has("apiVersion")).isTrue();
        assertThat(metadata.has("environment")).isTrue();
        assertThat(metadata.has("suite")).isTrue();
    }

    @Test
    @DisplayName("跨轮 caseId 时间戳不同但逻辑键相同：仍配成同一 API")
    void logicalKeyPairsAcrossRuns() throws IOException {
        Path baseDir = roleDir("baseline", "run-base-111");
        Path candDir = roleDir("candidate", "run-cand-222");
        ObjectNode baseRecord = record(baseDir, "20261217-090000-aaa", LEGACY, 200, "{\"id\":1}", "Mon");
        ObjectNode candRecord = record(candDir, "20261218-100000-bbb", NEW, 200, "{\"id\":1}", "Mon");
        baseRecord.put("logicalCaseKey", "TDD|LoginTest|deposit|");
        candRecord.put("logicalCaseKey", "TDD|LoginTest|deposit|");
        Path base = snapshot(baseDir, List.of(baseRecord));
        Path cand = snapshot(candDir, List.of(candRecord));

        var result = new MigrationComparator().compare(base, cand, root.resolve("out"));

        assertThat(result.verdict()).isEqualTo(MigrationComparator.Verdict.EQUAL);
        assertThat(result.report().path("summary").path("totalApis").asInt()).isEqualTo(1);
        assertThat(diffsOf(result.report(), "API_MISSING")).isEmpty();
        assertThat(diffsOf(result.report(), "API_EXTRA")).isEmpty();
        assertThat(result.report().path("apis").get(0).path("logicalCaseKey").asText())
                .isEqualTo("TDD|LoginTest|deposit|");
        assertThat(result.report().path("evidence").path("failureReasons").toString())
                .doesNotContain("LOGICAL_KEY_FALLBACK");
    }

    @Test
    @DisplayName("逻辑键不同：即使 API 相同也按新增/缺失处理")
    void differentLogicalKeysAreDifferentCases() throws IOException {
        Path baseDir = roleDir("baseline", "run-base-111");
        Path candDir = roleDir("candidate", "run-cand-222");
        ObjectNode baseRecord = record(baseDir, "case-a", LEGACY, 200, "{\"id\":1}", "Mon");
        ObjectNode candRecord = record(candDir, "case-b", NEW, 200, "{\"id\":1}", "Mon");
        baseRecord.put("logicalCaseKey", "TDD|LoginTest|deposit|");
        candRecord.put("logicalCaseKey", "TDD|LoginTest|withdraw|");
        Path base = snapshot(baseDir, List.of(baseRecord));
        Path cand = snapshot(candDir, List.of(candRecord));

        var result = new MigrationComparator().compare(base, cand, root.resolve("out"));

        assertThat(result.verdict()).isEqualTo(MigrationComparator.Verdict.FAIL);
        assertThat(diffsOf(result.report(), "API_MISSING")).isNotEmpty();
        assertThat(diffsOf(result.report(), "API_EXTRA")).isNotEmpty();
    }

    @Test
    @DisplayName("非 JSON 正文第 50 行之后的差异不得被静默忽略")
    void nonJsonBodyDifferenceAfterFiftyLinesIsNotSilentlyIgnored() throws IOException {
        Path base = roleDir("base-text");
        Path cand = roleDir("cand-text");
        String baseBody = textBody(60, -1);
        String candBody = textBody(60, 55);
        snapshot(base, List.of(record(base, "case-1", LEGACY, 200, baseBody, "date-1")));
        snapshot(cand, List.of(record(cand, "case-1", NEW, 200, candBody, "date-1")));

        MigrationComparator.Result result = new MigrationComparator()
                .compare(base, cand, root.resolve("out-text"));

        assertThat(result.verdict()).isEqualTo(MigrationComparator.Verdict.FAIL);
        assertThat(diffsOf(result.report(), "BODY_MISMATCH"))
                .anyMatch(d -> d.path("path").asText().equals("response.body.line[55]"));
    }

    private static String textBody(int lines, int modifiedLine) {
        StringBuilder sb = new StringBuilder();
        for (int i = 1; i <= lines; i++) {
            if (i > 1) {
                sb.append('\n');
            }
            sb.append("line-").append(i).append(i == modifiedLine ? "-changed" : "");
        }
        return sb.toString();
    }

    @DisplayName("meta 缺 captureError 时 run.json 的采集错误不得被漏检")
    @Test
    void captureErrorInRunDocIsNotIgnoredWhenMetaMissing() throws IOException {
        Path base = roleDir("base-runerr");
        Path cand = roleDir("cand-runerr");
        Files.writeString(base.resolve("meta.json"), "{\"schemaVersion\":\"3.0\"}", StandardCharsets.UTF_8);
        Files.writeString(cand.resolve("meta.json"), "{\"schemaVersion\":\"3.0\"}", StandardCharsets.UTF_8);
        snapshot(base, List.of(record(base, "case-1", LEGACY, 200, "{\"a\":1}", "date-1")));
        snapshot(cand, List.of(record(cand, "case-1", NEW, 200, "{\"a\":1}", "date-1")));
        ObjectNode runDoc = MAPPER.createObjectNode();
        ObjectNode run = runDoc.putObject("run");
        run.put("runId", "run-cand");
        run.put("captureError", 1);
        runDoc.putArray("cases");
        Files.writeString(cand.resolve("run.json"), MAPPER.writeValueAsString(runDoc), StandardCharsets.UTF_8);

        MigrationComparator.Result result = new MigrationComparator()
                .compare(base, cand, root.resolve("out-runerr"));

        assertThat(result.verdict()).isEqualTo(MigrationComparator.Verdict.FAIL);
        assertThat(result.report().path("evidence").path("captureError").asLong()).isEqualTo(1);
        assertThat(result.report().path("runs").path("candidate").path("run").path("captureError").asLong())
                .isEqualTo(1);
    }

    @Test
    @DisplayName("同一稳定键两侧调用次数不同：OCCURRENCE_MISMATCH 必须影响 verdict")
    void occurrenceMismatchIsNotSilentlyEqual() throws IOException {
        Path base = roleDir("base-occ");
        Path cand = roleDir("cand-occ");
        ObjectNode b1 = record(base, "case-1", LEGACY, 200, "{\"a\":1}", "date-1");
        ObjectNode b2 = b1.deepCopy();
        b2.put("endpoint", "/orders/1002");
        b2.put("url", LEGACY + "/api/orders/1002");
        snapshot(base, List.of(b1, b2));
        snapshot(cand, List.of(record(cand, "case-1", NEW, 200, "{\"a\":1}", "date-1")));

        MigrationComparator.Result result = new MigrationComparator()
                .compare(base, cand, root.resolve("out-occ"));

        assertThat(result.verdict()).isEqualTo(MigrationComparator.Verdict.FAIL);
        assertThat(diffsOf(result.report(), "OCCURRENCE_MISMATCH")).isNotEmpty();
    }

    @Test
    @DisplayName("旧快照缺 logicalCaseKey：回退 caseId 并显式降 FAIL")
    void legacySnapshotsWithoutLogicalKeyAreInconclusive() throws IOException {
        Path baseDir = roleDir("baseline", "run-base-111");
        Path candDir = roleDir("candidate", "run-cand-222");
        ObjectNode baseRecord = record(baseDir, "case-a", LEGACY, 200, "{\"id\":1}", "Mon");
        ObjectNode candRecord = record(candDir, "case-b", NEW, 200, "{\"id\":1}", "Mon");
        baseRecord.remove("logicalCaseKey");
        candRecord.remove("logicalCaseKey");
        Path base = snapshot(baseDir, List.of(baseRecord));
        Path cand = snapshot(candDir, List.of(candRecord));

        var result = new MigrationComparator().compare(base, cand, root.resolve("out"));

        assertThat(result.verdict()).isEqualTo(MigrationComparator.Verdict.FAIL);
        assertThat(result.report().path("evidence").path("failureReasons").toString())
                .contains("LOGICAL_KEY_FALLBACK");
    }

    @Test
    @DisplayName("比对产物落盘后增量刷新 index/email：入口与结论摘要出现在标准报告里")
    void compareRefreshesIndexAndEmailAfterArtifactsLand() throws IOException {
        Path baseDir = roleDir("baseline");
        Path candDir = roleDir("candidate");
        Path base = snapshot(baseDir, List.of(
                record(baseDir, "deposit", LEGACY, 200, "{\"id\":1}", "Mon")));
        Path cand = snapshot(candDir, List.of(
                record(candDir, "deposit", NEW, 200, "{\"id\":1}", "Mon")));
        Path out = root.resolve("out");
        Files.createDirectories(out);
        TestOutcome outcome = new TestOutcome();
        outcome.setOutcomeId("refresh-case");
        outcome.setName("Refresh case");
        outcome.setResult(TestResult.SUCCESS);
        Files.writeString(out.resolve("refresh-case.json"), MAPPER.writeValueAsString(outcome),
                StandardCharsets.UTF_8);
        TestOutcome decoy = new TestOutcome();
        decoy.setOutcomeId("migration-report-extra");
        decoy.setName("Should not be refreshed");
        Files.writeString(out.resolve("migration-report-extra.json"), MAPPER.writeValueAsString(decoy),
                StandardCharsets.UTF_8);

        new MigrationComparator().compare(base, cand, out);

        assertThat(Files.readString(out.resolve("index.html"), StandardCharsets.UTF_8))
                .contains("class=\"stats-grid no-composition with-api-compare\"")
                .contains("data-section=\"api-compare-card\"")
                .doesNotContain("api-compare-strip")
                .doesNotContain("data-migration-link")
                .doesNotContain("View full migration comparison report")
                .doesNotContain("data-section=\"migration-entry\"")
                .doesNotContain("Should not be refreshed");
        assertThat(Files.readString(out.resolve("email-report.html"), StandardCharsets.UTF_8))
                .contains("data-section=\"migration-summary\"")
                .contains("API comparison result:");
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
    @DisplayName("脱敏/非数字状态码不再是相等：STATUS_INVALID + FAIL")
    void maskedStatusIsIncompleteNotEqual() throws IOException {
        Path baseDir = roleDir("baseline");
        Path candDir = roleDir("candidate");
        ObjectNode baseRecord = record(baseDir, "deposit", LEGACY, 200, "{\"id\":1}", "Mon");
        ObjectNode candRecord = record(candDir, "deposit", NEW, 200, "{\"id\":1}", "Mon");
        ((ObjectNode) baseRecord.path("response")).put("responseCode", "*****");
        ((ObjectNode) candRecord.path("response")).put("responseCode", "*****");
        Path base = snapshot(baseDir, List.of(baseRecord));
        Path cand = snapshot(candDir, List.of(candRecord));

        var result = new MigrationComparator().compare(base, cand, root.resolve("out"));

        assertThat(result.verdict()).isEqualTo(MigrationComparator.Verdict.FAIL);
        assertThat(diffsOf(result.report(), "STATUS_INVALID")).isNotEmpty();
        assertThat(diffsOf(result.report(), "STATUS_MISMATCH")).isEmpty();
    }

    @Test
    @DisplayName("正文超预算且缺 bytes 字段：不 NPE，记 BODY_COMPARE_BUDGET_EXCEEDED")
    void bodyBudgetExceededWithoutBytesField() throws IOException {
        Path baseDir = roleDir("baseline");
        Path candDir = roleDir("candidate");
        ObjectNode baseRecord = record(baseDir, "deposit", LEGACY, 200, "{\"a\":1,\"b\":2}", "Mon");
        ObjectNode candRecord = record(candDir, "deposit", NEW, 200, "{\"a\":1,\"b\":3}", "Mon");
        ((ObjectNode) baseRecord.path("response").path("body")).remove("bytes");
        ((ObjectNode) candRecord.path("response").path("body")).remove("bytes");
        Path base = snapshot(baseDir, List.of(baseRecord));
        Path cand = snapshot(candDir, List.of(candRecord));

        var result = new MigrationComparator(List.of(), 1, true).compare(base, cand, root.resolve("out"));

        assertThat(result.verdict()).isEqualTo(MigrationComparator.Verdict.FAIL);
        assertThat(diffsOf(result.report(), "BODY_COMPARE_BUDGET_EXCEEDED")).isNotEmpty();
    }

    @Test
    @DisplayName("回显类正文里的 Host：精确值对比，值不同即 Mismatch（只有用户策略可忽略）")
    void volatileHeaderNameInsideBodyIsExactMismatch() throws IOException {
        Path baseDir = roleDir("baseline");
        Path candDir = roleDir("candidate");
        Path base = snapshot(baseDir, List.of(
                record(baseDir, "echo", LEGACY, 200, "{\"Host\":\"127.0.0.1:8899\"}", null)));
        Path cand = snapshot(candDir, List.of(
                record(candDir, "echo", NEW, 200, "{\"Host\":\"localhost:8899\"}", null)));

        var result = new MigrationComparator().compare(base, cand, root.resolve("out"));

        assertThat(result.verdict()).isEqualTo(MigrationComparator.Verdict.FAIL);
        JsonNode diff = diffOf(result.report(), "BODY_MISMATCH");
        assertThat(diff).isNotNull();
        assertThat(diff.path("path").asText()).isEqualTo("response.body.host");
        assertThat(diff.path("level").asText()).isEqualTo("ERROR");
    }

    @Test
    @DisplayName("易变头（date）变化：无内置 Dynamic 降级，精确值对比判 FAIL")
    void volatileHeaderIsExactMismatch() throws IOException {
        Path base = snapshot(roleDir("baseline"), List.of(
                record(roleDir("baseline"), "deposit", LEGACY, 200, "{\"id\":1}", "Mon, 01 Jan 2026")));
        Path cand = snapshot(roleDir("candidate"), List.of(
                record(roleDir("candidate"), "deposit", NEW, 200, "{\"id\":1}", "Tue, 02 Jan 2026")));

        var result = new MigrationComparator().compare(base, cand, root.resolve("out"));

        assertThat(result.verdict()).isEqualTo(MigrationComparator.Verdict.FAIL);
        JsonNode diff = diffOf(result.report(), "FIELD_MISMATCH");
        assertThat(diff).isNotNull();
        assertThat(diff.path("level").asText()).isEqualTo("ERROR");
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

        var result = new MigrationComparator(List.of("response.headers.date"),
                MigrationSettings.DEFAULT_NODE_BUDGET, true).compare(base, cand, root.resolve("out"));

        assertThat(result.verdict()).isEqualTo(MigrationComparator.Verdict.EQUAL);
        JsonNode diff = diffOf(result.report(), "IGNORED");
        assertThat(diff).isNotNull();
        assertThat(diff.path("path").asText()).isEqualTo("response.headers.date");
        assertThat(diff.path("level").asText()).isEqualTo("IGNORE");
        assertThat(result.report().path("summary").path("ignoredFields").asInt()).isEqualTo(1);
        // 生效的忽略路径要写进报告，否则"为什么这里没比"无从解释
        assertThat(result.report().path("effective").path("ignoredPaths").get(0).asText())
                .isEqualTo("response.headers.date");
    }

    @Test
    @DisplayName("响应头原始大写 Date 与裸字段名 date 忽略规则大小写不敏感匹配")
    void bareDateIgnoreMatchesUppercaseHttpDateHeader() throws IOException {
        Path baseDir = roleDir("baseline");
        Path candDir = roleDir("candidate");
        ObjectNode baseRecord = record(baseDir, "deposit", LEGACY, 200, "{\"id\":1}", "Mon, 01 Jan 2026");
        ObjectNode candRecord = record(candDir, "deposit", NEW, 200, "{\"id\":1}", "Tue, 02 Jan 2026");
        ((ObjectNode) baseRecord.path("response").path("headers")).remove("date");
        ((ObjectNode) baseRecord.path("response").path("headers")).put("Date", "Mon, 01 Jan 2026");
        ((ObjectNode) candRecord.path("response").path("headers")).remove("date");
        ((ObjectNode) candRecord.path("response").path("headers")).put("Date", "Tue, 02 Jan 2026");
        Path base = snapshot(baseDir, List.of(baseRecord));
        Path cand = snapshot(candDir, List.of(candRecord));

        var result = new MigrationComparator(List.of("date"))
                .compare(base, cand, root.resolve("out-uppercase-date"));

        assertThat(result.verdict()).isEqualTo(MigrationComparator.Verdict.EQUAL);
        JsonNode diff = diffOf(result.report(), "IGNORED");
        assertThat(diff).isNotNull();
        assertThat(diff.path("path").asText()).isEqualTo("response.headers.date");
    }

    @Test
    @DisplayName("Verdict.rank/label 对空与未知 verdict 一致 fail-closed")
    void verdictRankAndLabelFailClosedForEmptyAndUnknown() {
        assertThat(MigrationComparator.Verdict.rank(null))
                .isEqualTo(MigrationComparator.Verdict.FAIL.ordinal());
        assertThat(MigrationComparator.Verdict.rank(""))
                .isEqualTo(MigrationComparator.Verdict.FAIL.ordinal());
        assertThat(MigrationComparator.Verdict.rank("UNRECOGNIZED"))
                .isEqualTo(MigrationComparator.Verdict.FAIL.ordinal());
        assertThat(MigrationComparator.Verdict.rank("EQUAL"))
                .isEqualTo(MigrationComparator.Verdict.EQUAL.ordinal());
        assertThat(MigrationComparator.Verdict.rank("BLOCKED"))
                .isEqualTo(MigrationComparator.Verdict.BLOCKED.ordinal());
        assertThat(MigrationComparator.Verdict.label("")).isEqualTo("Mismatch");
        assertThat(MigrationComparator.Verdict.label("UNRECOGNIZED")).isEqualTo("Mismatch");
        assertThat(MigrationComparator.Verdict.label("BLOCKED")).isEqualTo("Blocked");
    }

    @Test
    @DisplayName("两轮均违反期望状态码：不参与比对，判 BLOCKED 并附明确错误与失败栈")
    void blockedWhenBothRoundsViolateStatusExpectation() throws IOException {
        Path baseDir = roleDir("baseline");
        Path candDir = roleDir("candidate");
        ObjectNode baseRec = record(baseDir, "deposit", LEGACY, 500, "{\"amount\":100}", "Mon");
        ObjectNode candRec = record(candDir, "deposit", NEW, 500, "{\"amount\":100}", "Tue");
        ((ObjectNode) baseRec.path("response")).put("expectedStatus", 200);
        ((ObjectNode) candRec.path("response")).put("expectedStatus", 200);
        writeRunWithFailureStack(baseDir, "java.lang.AssertionError: Response status code mismatch\n\tat BaseStep.verifyResponseStatusCode(BaseStep.java:95)");
        writeRunWithFailureStack(candDir, "java.lang.AssertionError: Response status code mismatch\n\tat BaseStep.verifyResponseStatusCode(BaseStep.java:95)");

        var result = new MigrationComparator(List.of("date")).compare(
                snapshot(baseDir, List.of(baseRec)), snapshot(candDir, List.of(candRec)), root.resolve("out"));

        JsonNode api = result.report().path("apis").get(0);
        assertThat(api.path("verdict").asText()).isEqualTo("BLOCKED");
        assertThat(api.path("blocked").asBoolean()).isTrue();
        assertThat(api.path("blockedReason").asText())
                .contains("expected 200, baseline 500, candidate 500")
                .contains("API comparison skipped");
        assertThat(api.path("diffs")).isEmpty();
        assertThat(api.path("failureStack").asText()).contains("BaseStep.verifyResponseStatusCode");
        assertThat(result.report().path("summary").path("verdict").asText()).isEqualTo("BLOCKED");
        assertThat(result.report().path("summary").path("blockedApis").asInt()).isEqualTo(1);
        // Blocked 不参与比对：不计入 mismatched calls，也不计入字段级差异
        assertThat(result.report().path("summary").path("withError").asInt()).isZero();
        assertThat(result.report().path("summary").path("equal").asInt()).isZero();
        assertThat(result.report().path("summary").path("mismatch").asInt()).isZero();
    }

    @Test
    @DisplayName("仅 candidate 违反期望状态码：判 BLOCKED，阻塞侧为 candidate")
    void blockedWhenOnlyCandidateViolatesStatusExpectation() throws IOException {
        Path baseDir = roleDir("baseline");
        Path candDir = roleDir("candidate");
        ObjectNode baseRec = record(baseDir, "deposit", LEGACY, 200, "{\"amount\":100}", "Mon");
        ObjectNode candRec = record(candDir, "deposit", NEW, 500, "{\"amount\":100}", "Tue");
        ((ObjectNode) baseRec.path("response")).put("expectedStatus", 200);
        ((ObjectNode) candRec.path("response")).put("expectedStatus", 200);

        var result = new MigrationComparator(List.of("date")).compare(
                snapshot(baseDir, List.of(baseRec)), snapshot(candDir, List.of(candRec)), root.resolve("out"));

        JsonNode api = result.report().path("apis").get(0);
        assertThat(api.path("verdict").asText()).isEqualTo("BLOCKED");
        assertThat(api.path("blockedRounds").toString()).contains("candidate").doesNotContain("baseline");
        assertThat(api.path("blockedReason").asText()).contains("expected 200, baseline 200, candidate 500");
        assertThat(api.path("diffs")).isEmpty();
    }

    @Test
    @DisplayName("仅 baseline 违反期望状态码：判 BLOCKED，不能把候选修复直接算通过")
    void blockedWhenOnlyBaselineViolatesStatusExpectation() throws IOException {
        Path baseDir = roleDir("baseline");
        Path candDir = roleDir("candidate");
        ObjectNode baseRec = record(baseDir, "deposit", LEGACY, 500, "{\"amount\":100}", "Mon");
        ObjectNode candRec = record(candDir, "deposit", NEW, 200, "{\"amount\":100}", "Tue");
        ((ObjectNode) baseRec.path("response")).put("expectedStatus", 200);
        ((ObjectNode) candRec.path("response")).put("expectedStatus", 200);

        var result = new MigrationComparator(List.of("date")).compare(
                snapshot(baseDir, List.of(baseRec)), snapshot(candDir, List.of(candRec)), root.resolve("out"));

        JsonNode api = result.report().path("apis").get(0);
        assertThat(api.path("verdict").asText()).isEqualTo("BLOCKED");
        assertThat(api.path("blockedRounds").toString()).contains("baseline").doesNotContain("candidate");
        assertThat(api.path("blockedReason").asText()).contains("expected 200, baseline 500, candidate 200");
        assertThat(api.path("diffs")).isEmpty();
    }

    @Test
    @DisplayName("两轮期望状态码不一致：策略漂移判 BLOCKED 并给出明确原因")
    void blockedWhenBaselineAndCandidateExpectDifferentStatus() throws IOException {
        Path baseDir = roleDir("baseline");
        Path candDir = roleDir("candidate");
        ObjectNode baseRec = record(baseDir, "deposit", LEGACY, 200, "{\"amount\":100}", "Mon");
        ObjectNode candRec = record(candDir, "deposit", NEW, 200, "{\"amount\":100}", "Tue");
        ((ObjectNode) baseRec.path("response")).put("expectedStatus", 200);
        ((ObjectNode) candRec.path("response")).put("expectedStatus", 201);

        var result = new MigrationComparator(List.of("date")).compare(
                snapshot(baseDir, List.of(baseRec)), snapshot(candDir, List.of(candRec)), root.resolve("out"));

        JsonNode api = result.report().path("apis").get(0);
        assertThat(api.path("verdict").asText()).isEqualTo("BLOCKED");
        assertThat(api.path("blockedReason").asText())
                .contains("conflicting expected status")
                .contains("baseline 200")
                .contains("candidate 201");
        assertThat(api.path("diffs")).isEmpty();
        assertThat(result.report().path("summary").path("withError").asInt()).isZero();
        assertThat(result.report().path("summary").path("blockedApis").asInt()).isEqualTo(1);
    }

    @Test
    @DisplayName("两轮均满足期望状态码：正常参与比对并保留字段差异")
    void comparesNormallyWhenBothRoundsMeetStatusExpectation() throws IOException {
        Path baseDir = roleDir("baseline");
        Path candDir = roleDir("candidate");
        ObjectNode baseRec = record(baseDir, "deposit", LEGACY, 200, "{\"amount\":100}", "Mon");
        ObjectNode candRec = record(candDir, "deposit", NEW, 200, "{\"amount\":120}", "Tue");
        ((ObjectNode) baseRec.path("response")).put("expectedStatus", 200);
        ((ObjectNode) candRec.path("response")).put("expectedStatus", 200);

        var result = new MigrationComparator(List.of("date")).compare(
                snapshot(baseDir, List.of(baseRec)), snapshot(candDir, List.of(candRec)), root.resolve("out"));

        JsonNode api = result.report().path("apis").get(0);
        assertThat(api.path("verdict").asText()).isEqualTo("FAIL");
        assertThat(api.path("blocked").asBoolean()).isFalse();
        assertThat(diffsOf(result.report(), "BODY_MISMATCH")).isNotEmpty();
        assertThat(result.report().path("runs").path("baseline")
                .path("cases").get(0).path("apis").get(0).path("expectedStatus").asInt()).isEqualTo(200);
        assertThat(result.report().path("runs").path("candidate")
                .path("cases").get(0).path("apis").get(0).path("expectedStatus").asInt()).isEqualTo(200);
    }

    private void writeRunWithFailureStack(Path dir, String stack) throws IOException {
        ObjectNode run = MAPPER.createObjectNode();
        run.put("runId", "run-1");
        ArrayNode cases = run.putArray("cases");
        ObjectNode c = cases.addObject();
        c.put("caseId", "deposit");
        c.put("logicalCaseKey", "TDD|deposit|payment|/orders/1001");
        c.put("status", "FAILED");
        c.put("failureStack", stack);
        Files.writeString(dir.resolve("run.json"), MAPPER.writeValueAsString(run), StandardCharsets.UTF_8);
    }

    @Test
    @DisplayName("summary 透出字段级 mismatch/missing/extra/ignoredFields 四类计数")
    void summaryExposesFieldLevelCategoryCounts() throws IOException {
        Path baseDir = roleDir("baseline");
        Path candDir = roleDir("candidate");
        Path base = snapshot(baseDir, List.of(record(baseDir, "deposit", LEGACY, 200,
                "{\"amount\":100,\"legacy\":1}", "Mon")));
        Path cand = snapshot(candDir, List.of(record(candDir, "deposit", NEW, 200,
                "{\"amount\":120,\"fresh\":2}", "Tue")));

        var result = new MigrationComparator(List.of("response.headers.date"),
                MigrationSettings.DEFAULT_NODE_BUDGET, true).compare(base, cand, root.resolve("out"));
        JsonNode summary = result.report().path("summary");
        int mismatch = 0;
        int missing = 0;
        int extra = 0;
        int ignored = 0;
        for (JsonNode diff : result.report().path("apis").get(0).path("diffs")) {
            String status = MigrationDiffTaxonomy.ofDiff(diff.path("level").asText(""),
                    diff.path("type").asText(""), diff.path("diffClass").asText(""),
                    diff.path("hardFail").asBoolean(false), "FAIL");
            switch (status) {
                case MigrationDiffTaxonomy.MISMATCH -> mismatch++;
                case MigrationDiffTaxonomy.MISSING -> missing++;
                case MigrationDiffTaxonomy.EXTRA -> extra++;
                case MigrationDiffTaxonomy.IGNORED -> ignored++;
                default -> { }
            }
        }
        assertThat(summary.path("mismatch").asInt()).isEqualTo(mismatch).isPositive();
        assertThat(summary.path("missing").asInt()).isEqualTo(missing).isPositive();
        assertThat(summary.path("extra").asInt()).isEqualTo(extra).isPositive();
        assertThat(summary.path("ignoredFields").asInt()).isEqualTo(ignored).isEqualTo(1);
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

        var result = new MigrationComparator(List.of("response.body.items[*].amount"),
                MigrationSettings.DEFAULT_NODE_BUDGET, true).compare(base, cand, root.resolve("out"));

        assertThat(result.verdict()).isEqualTo(MigrationComparator.Verdict.EQUAL);
        assertThat(result.report().path("summary").path("withError").asInt()).isZero();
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
    @DisplayName("基线缺失该 API：API_MISSING 判 FAIL；failure.on.missing=false 时记 IGNORE")
    void missingApiRespectsPolicy() throws IOException {
        Path base = snapshot(roleDir("baseline"), List.of(
                record(roleDir("baseline"), "deposit", LEGACY, 200, "{\"id\":1}", "Mon")));
        Path cand = snapshot(roleDir("candidate"), List.of(
                record(roleDir("candidate"), "deposit", NEW, 200, "{\"id\":1}", "Mon"),
                record(roleDir("candidate"), "withdraw", NEW, 200, "{\"id\":2}", "Mon")));

        var strict = new MigrationComparator().compare(base, cand, root.resolve("out-strict"));
        assertThat(strict.verdict()).isEqualTo(MigrationComparator.Verdict.FAIL);
        assertThat(diffOf(strict.report(), "API_EXTRA")).isNotNull();

        var lenient = new MigrationComparator(List.of(), MigrationSettings.DEFAULT_NODE_BUDGET, false)
                .compare(base, cand, root.resolve("out-lenient"));
        assertThat(lenient.verdict()).isEqualTo(MigrationComparator.Verdict.EQUAL);
    }

    @Test
    @DisplayName("两轮 Host 相同：FAIL + SAME_HOST（防同环境自比假绿）")
    void sameHostIsInconclusive() throws IOException {
        Path base = snapshot(roleDir("baseline"), List.of(
                record(roleDir("baseline"), "deposit", LEGACY, 200, "{\"id\":1}", "Mon")));
        Path cand = snapshot(roleDir("candidate"), List.of(
                record(roleDir("candidate"), "deposit", LEGACY, 200, "{\"id\":1}", "Mon")));

        var result = new MigrationComparator().compare(base, cand, root.resolve("out"));

        assertThat(result.verdict()).isEqualTo(MigrationComparator.Verdict.FAIL);
        assertThat(result.report().path("evidence").path("failureReasons").toString())
                .contains("SAME_HOST");
        assertThat(result.report().path("evidence").path("snapshotComplete").asBoolean()).isFalse();
    }

    @Test
    @DisplayName("两轮 Host 仅默认端口/末尾斜杠/大小写不同：按规范化同 Host 判 SAME_HOST")
    void sameHostComparisonNormalizesUriForms() throws IOException {
        Path baseDir = roleDir("baseline");
        Path candDir = roleDir("candidate");
        Path base = snapshot(baseDir, List.of(
                record(baseDir, "deposit", "http://API.example.test:80/", 200, "{\"id\":1}", "Mon")));
        Path cand = snapshot(candDir, List.of(
                record(candDir, "deposit", "http://api.example.test", 200, "{\"id\":1}", "Mon")));

        var result = new MigrationComparator().compare(base, cand, root.resolve("out-uri"));

        assertThat(result.verdict()).isEqualTo(MigrationComparator.Verdict.FAIL);
        assertThat(result.report().path("evidence").path("failureReasons").toString())
                .contains("SAME_HOST");
        assertThat(result.report().path("evidence").path("hosts").path("changed").asBoolean()).isFalse();
    }

    @Test
    @DisplayName("快照缺失：FAIL + SNAPSHOT_UNAVAILABLE，不得当成 PASS")
    void missingSnapshotIsInconclusive() throws IOException {
        Path base = snapshot(roleDir("baseline"), List.of(
                record(roleDir("baseline"), "deposit", LEGACY, 200, "{\"id\":1}", "Mon")));
        Path cand = roleDir("candidate-empty");

        var result = new MigrationComparator().compare(base, cand, root.resolve("out"));

        assertThat(result.verdict()).isEqualTo(MigrationComparator.Verdict.FAIL);
        assertThat(result.report().path("evidence").path("failureReasons").toString())
                .contains("SNAPSHOT_UNAVAILABLE");
    }

    @Test
    @DisplayName("verdict 优先级：精确值口径只有 FAIL > EQUAL")
    void verdictPrecedence() {
        var fail = MigrationComparator.Verdict.FAIL;
        var equal = MigrationComparator.Verdict.EQUAL;

        assertThat(equal.worse(equal)).isEqualTo(equal);
        assertThat(equal.worse(fail)).isEqualTo(fail);
        assertThat(fail.worse(equal)).isEqualTo(fail);
    }

    @Test
    @DisplayName("只有分片、没有 snapshot.json：记录仍合并出来，但判 FAIL + SNAPSHOT_INCOMPLETE")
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
        assertThat(result.verdict()).isEqualTo(MigrationComparator.Verdict.FAIL);
        assertThat(result.report().path("evidence").path("failureReasons").toString())
                .contains("SNAPSHOT_INCOMPLETE");
        assertThat(result.report().path("evidence").path("captureError").asLong()).isZero();
    }

    @Test
    @DisplayName("status mismatch 只记 hardFailures：同 Host 不可比时 FAIL 仍优先")
    void statusMismatchDoesNotOverrideInconclusive() throws IOException {
        ApiComparisonPolicy policy = ApiComparisonPolicy.empty().ignoreFields("responseCode");
        Path baseDir = roleDir("baseline");
        Path candDir = roleDir("candidate");
        Path base = snapshot(baseDir, List.of(withPolicy(
                record(baseDir, "deposit", LEGACY, 200, "{\"id\":1}", "Mon"), policy)));
        Path cand = snapshot(candDir, List.of(withPolicy(
                record(candDir, "deposit", LEGACY, 500, "{\"id\":1}", "Mon"), policy)));

        var result = new MigrationComparator().compare(base, cand, root.resolve("out-hard-fail"));

        assertThat(result.verdict()).isEqualTo(MigrationComparator.Verdict.FAIL);
        assertThat(result.report().path("summary").path("hardFailures").asInt()).isEqualTo(1);
        assertThat(result.report().path("evidence").path("failureReasons").toString())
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
    @DisplayName("一侧无响应码（0 vs 200）：证据不全，FAIL 而非硬失败")
    void missingStatusCodeIsInconclusive() throws IOException {
        Path baseDir = roleDir("baseline");
        Path candDir = roleDir("candidate");
        Path base = snapshot(baseDir, List.of(
                record(baseDir, "deposit", LEGACY, 0, "{\"id\":1}", "Mon")));
        Path cand = snapshot(candDir, List.of(
                record(candDir, "deposit", NEW, 200, "{\"id\":1}", "Mon")));

        var result = new MigrationComparator().compare(base, cand, root.resolve("out-zero-status"));

        assertThat(result.verdict()).isEqualTo(MigrationComparator.Verdict.FAIL);
        JsonNode diff = diffOf(result.report(), "STATUS_INVALID");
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
                .containsExactlyInAnyOrder("response.body.ordernumber", "request.headers.x-internal");
        assertThat(ignored).allSatisfy(d -> {
            assertThat(d.path("level").asText()).isEqualTo("IGNORE");
            assertThat(d.path("diffClass").asText()).isEqualTo("IGNORED");
            assertThat(d.path("policySource").asText()).isEqualTo("CODE");
        });
    }

    @Test
    @DisplayName("代码请求头策略不泄漏到响应头：ignoreRequestHeaders 只忽略请求侧，响应头差异仍 FAIL")
    void requestHeaderPolicyDoesNotLeakToResponse() throws IOException {
        ApiComparisonPolicy policy = ApiComparisonPolicy.empty().ignoreRequestHeaders("Content-Type");
        Path baseDir = roleDir("baseline");
        Path candDir = roleDir("candidate");
        ObjectNode baseRecord = withPolicy(record(baseDir, "deposit", LEGACY, 200,
                "{\"id\":1}", "Mon"), policy);
        ObjectNode candRecord = withPolicy(record(candDir, "deposit", NEW, 200,
                "{\"id\":1}", "Mon"), policy);
        // 请求侧 Content-Type 不同（应被策略忽略），响应侧 Content-Type 不同（真实回归，必须 FAIL）。
        // 用小写覆盖 record() 里已有的同名 key，避免大小写双 key 干扰判定。
        requestHeader(baseRecord, "content-type", "application/json");
        requestHeader(candRecord, "content-type", "application/xml");
        responseHeader(baseRecord, "content-type", "application/json");
        responseHeader(candRecord, "content-type", "text/plain");
        Path base = snapshot(baseDir, List.of(baseRecord));
        Path cand = snapshot(candDir, List.of(candRecord));

        var result = new MigrationComparator().compare(base, cand, root.resolve("out-header-scope"));

        assertThat(result.verdict()).isEqualTo(MigrationComparator.Verdict.FAIL);
        assertThat(diffsOf(result.report(), "IGNORED"))
                .extracting((JsonNode d) -> d.path("path").asText())
                .contains("request.headers.content-type")
                .doesNotContain("response.headers.content-type");
        assertThat(diffsOf(result.report(), "FIELD_MISMATCH"))
                .extracting((JsonNode d) -> d.path("path").asText())
                .contains("response.headers.content-type")
                .doesNotContain("request.headers.content-type");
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
    @DisplayName("bodyOverLimit + STATUS_MISMATCH：单 API verdict 仍是 FAIL")
    void bodyOverLimitKeepsApiInconclusiveDespiteStatusMismatch() throws IOException {
        Path baseDir = roleDir("baseline");
        Path candDir = roleDir("candidate");
        ObjectNode baseRecord = record(baseDir, "deposit", LEGACY, 200, "{\"id\":1}", "Mon");
        ObjectNode candRecord = record(candDir, "deposit", NEW, 500, "{\"id\":1}", "Mon");
        candRecord.put("bodyOverLimit", true);
        Path base = snapshot(baseDir, List.of(baseRecord));
        Path cand = snapshot(candDir, List.of(candRecord));

        var result = new MigrationComparator().compare(base, cand, root.resolve("out-overlimit-hardfail"));

        assertThat(result.report().path("apis").get(0).path("verdict").asText())
                .isEqualTo("FAIL");
        assertThat(result.verdict()).isEqualTo(MigrationComparator.Verdict.FAIL);
        assertThat(result.report().path("summary").path("hardFailures").asInt()).isEqualTo(1);
        assertThat(diffOf(result.report(), "BODY_OVER_LIMIT")).isNotNull();
        assertThat(diffOf(result.report(), "STATUS_MISMATCH")).isNotNull();
    }

    @Test
    @DisplayName("单侧缺策略 + STATUS_MISMATCH：单 API verdict 仍是 FAIL")
    void missingPolicyKeepsApiInconclusiveDespiteStatusMismatch() throws IOException {
        ApiComparisonPolicy policy = ApiComparisonPolicy.empty().ignoreFields("amount");
        Path baseDir = roleDir("baseline");
        Path candDir = roleDir("candidate");
        Path base = snapshot(baseDir, List.of(withPolicy(
                record(baseDir, "deposit", LEGACY, 200, "{\"id\":1}", "Mon"), policy)));
        Path cand = snapshot(candDir, List.of(
                record(candDir, "deposit", NEW, 500, "{\"id\":1}", "Mon")));

        var result = new MigrationComparator().compare(base, cand, root.resolve("out-policy-hardfail"));

        assertThat(result.report().path("apis").get(0).path("verdict").asText())
                .isEqualTo("FAIL");
        assertThat(result.verdict()).isEqualTo(MigrationComparator.Verdict.FAIL);
        assertThat(result.report().path("summary").path("hardFailures").asInt()).isEqualTo(1);
        assertThat(diffOf(result.report(), "POLICY_SNAPSHOT_MISSING")).isNotNull();
        assertThat(diffOf(result.report(), "STATUS_MISMATCH")).isNotNull();
    }

    @Test
    @DisplayName("旧快照两侧都缺策略节点：不产生噪音差异，保持 EQUAL")
    void oldSnapshotsWithoutPolicyRemainEqual() throws IOException {
        Path baseDir = roleDir("baseline");
        Path candDir = roleDir("candidate");
        Path base = snapshot(baseDir, List.of(
                record(baseDir, "deposit", LEGACY, 200, "{\"id\":1}", "Mon")));
        Path cand = snapshot(candDir, List.of(
                record(candDir, "deposit", NEW, 200, "{\"id\":1}", "Mon")));

        var result = new MigrationComparator().compare(base, cand, root.resolve("out-old-policy"));

        assertThat(result.verdict()).isEqualTo(MigrationComparator.Verdict.EQUAL);
        assertThat(diffOf(result.report(), "POLICY_SNAPSHOT_MISSING")).isNull();
    }

    @Test
    @DisplayName("单侧缺策略快照：FAIL，不凭空假定两侧策略一致")
    void singleSideMissingPolicyIsInconclusive() throws IOException {
        ApiComparisonPolicy policy = ApiComparisonPolicy.empty().ignoreFields("amount");
        Path baseDir = roleDir("baseline");
        Path candDir = roleDir("candidate");
        Path base = snapshot(baseDir, List.of(withPolicy(
                record(baseDir, "deposit", LEGACY, 200, "{\"id\":1}", "Mon"), policy)));
        Path cand = snapshot(candDir, List.of(
                record(candDir, "deposit", NEW, 200, "{\"id\":1}", "Mon")));

        var result = new MigrationComparator().compare(base, cand, root.resolve("out-one-sided-policy"));

        assertThat(result.verdict()).isEqualTo(MigrationComparator.Verdict.FAIL);
        JsonNode diff = diffOf(result.report(), "POLICY_SNAPSHOT_MISSING");
        assertThat(diff).isNotNull();
        assertThat(diff.path("baseline").asText()).isEqualTo("present");
        assertThat(diff.path("candidate").asText()).isEqualTo("absent");
        assertThat(result.report().path("summary").path("withError").asInt()).isEqualTo(1);
    }

    @Test
    @DisplayName("两轮代码策略不一致：COMPARISON_POLICY_MISMATCH + FAIL")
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

        assertThat(result.verdict()).isEqualTo(MigrationComparator.Verdict.FAIL);
        JsonNode diff = diffOf(result.report(), "COMPARISON_POLICY_MISMATCH");
        assertThat(diff).isNotNull();
        assertThat(diff.path("path").asText()).isEqualTo("comparisonPolicy");
        assertThat(diff.path("level").asText()).isEqualTo("ERROR");
        assertThat(diff.path("baseline").asText()).doesNotContain("amount");
        assertThat(diff.path("candidate").asText()).contains("amount");
    }

    @Test
    @DisplayName("两轮空快照：判 FAIL + NO_EVIDENCE，绝不输出 EQUAL 假绿")
    void emptySnapshotsAreInconclusiveNotEqual() throws IOException {
        Path base = snapshot(roleDir("baseline"), List.of());
        Path cand = snapshot(roleDir("candidate"), List.of());

        var result = new MigrationComparator().compare(base, cand, root.resolve("out-empty"));

        assertThat(result.verdict()).isEqualTo(MigrationComparator.Verdict.FAIL);
        assertThat(result.report().path("apis").size()).isZero();
        assertThat(result.report().path("evidence").path("failureReasons").toString())
                .contains("NO_EVIDENCE");
    }

    @Test
    @DisplayName("attempts 取 run.json 真实值；空白 caseId 不作为代表 id 也不参与推断")
    void attemptsUseRunJsonAndBlankCaseIdIsNotRepresentative() throws IOException {
        Path baseDir = roleDir("baseline", "run-base-attempts");
        Path candDir = roleDir("candidate", "run-cand-attempts");
        snapshot(baseDir, List.of(record(baseDir, "c1", LEGACY, 200, "{\"id\":1}", "Mon")));
        snapshot(candDir, List.of(record(candDir, "", NEW, 200, "{\"id\":1}", "Mon")));
        writeRunJsonWithLogicalKeys(baseDir, "run-base-attempts", "c1", "FAILURE", "TDD|case|");
        writeRunJsonWithLogicalKeys(candDir, "run-cand-attempts", "", "SUCCESS", "TDD|case|");

        ObjectNode baseDoc = (ObjectNode) MAPPER.readTree(
                Files.readString(baseDir.resolve("run.json"), StandardCharsets.UTF_8));
        ((ObjectNode) baseDoc.path("cases").get(0)).put("attempts", 3);
        Files.writeString(baseDir.resolve("run.json"), MAPPER.writeValueAsString(baseDoc),
                StandardCharsets.UTF_8);

        JsonNode report = new MigrationComparator().compare(baseDir, candDir,
                root.resolve("out-attempts")).report();

        JsonNode baseCase = report.path("runs").path("baseline").path("cases").get(0);
        JsonNode candCase = report.path("runs").path("candidate").path("cases").get(0);
        assertThat(baseCase.path("attempts").asInt()).isEqualTo(3);
        assertThat(candCase.path("caseId").asText()).isNotBlank();
        assertThat(candCase.path("caseIds").size()).isZero();
        assertThat(candCase.path("attempts").asInt()).isEqualTo(1);
    }

    // ---------- 用例结果分层（评审 #89） ----------

    /** 写 run.json 的 cases[].status，供用例结果分类读取。参数成对传 caseId,status。 */
    private void writeRunJson(Path dir, String runId, String... caseIdAndStatus) throws IOException {
        writeRunJson(dir, runId, false, caseIdAndStatus);
    }

    private void writeRunJson(Path dir, String runId, boolean inferred,
                              String... caseIdAndStatus) throws IOException {
        ObjectNode doc = MAPPER.createObjectNode();
        doc.put("schemaVersion", "3.0");
        doc.putObject("run").put("runId", runId);
        ArrayNode cases = doc.putArray("cases");
        for (int i = 0; i < caseIdAndStatus.length; i += 2) {
            ObjectNode c = cases.addObject();
            c.put("caseId", caseIdAndStatus[i]);
            c.put("status", caseIdAndStatus[i + 1]);
            c.put("statusSource", inferred ? "EVIDENCE" : "REPORT_BUS");
            c.put("statusInferred", inferred);
        }
        Files.writeString(dir.resolve("run.json"), MAPPER.writeValueAsString(doc), StandardCharsets.UTF_8);
    }

    /** 写 run.json 的 cases[]：三元组依次为 caseId、status、logicalCaseKey。 */
    private void writeRunJsonWithLogicalKeys(Path dir, String runId,
                                             String... caseIdStatusKey) throws IOException {
        ObjectNode doc = MAPPER.createObjectNode();
        doc.put("schemaVersion", "3.0");
        doc.putObject("run").put("runId", runId);
        ArrayNode cases = doc.putArray("cases");
        for (int i = 0; i < caseIdStatusKey.length; i += 3) {
            ObjectNode c = cases.addObject();
            c.put("caseId", caseIdStatusKey[i]);
            c.put("status", caseIdStatusKey[i + 1]);
            c.put("logicalCaseKey", caseIdStatusKey[i + 2]);
            c.put("statusSource", "REPORT_BUS");
            c.put("statusInferred", false);
        }
        Files.writeString(dir.resolve("run.json"), MAPPER.writeValueAsString(doc), StandardCharsets.UTF_8);
    }

    @Test
    @DisplayName("用例结果与 API 差异分层：两轮四态汇总 + 结果 diff 分类")
    void caseResultsAreIndependentFromApiDiffs() throws IOException {
        Path baseDir = roleDir("baseline", "run-base-1");
        Path candDir = roleDir("candidate", "run-cand-2");
        snapshot(baseDir, List.of(record(baseDir, "c1", LEGACY, 200, "{\"id\":1}", "Mon")));
        snapshot(candDir, List.of(record(candDir, "c1", NEW, 200, "{\"id\":1}", "Mon")));
        writeRunJson(baseDir, "run-base-1", "c1", "SUCCESS");
        writeRunJson(candDir, "run-cand-2", "c1", "FAILURE");

        JsonNode report = new MigrationComparator().compare(baseDir, candDir,
                root.resolve("out-case-results")).report();

        JsonNode counts = report.path("caseResults");
        assertThat(counts.path("baseline").path("pass").asInt()).isEqualTo(1);
        assertThat(counts.path("candidate").path("fail").asInt()).isEqualTo(1);
        assertThat(counts.path("diffs").path("mismatch").asInt()).isEqualTo(1);
        JsonNode diff = report.path("caseResultDiffs").get(0);
        assertThat(diff.path("baseline").asText()).isEqualTo("PASS");
        assertThat(diff.path("candidate").asText()).isEqualTo("FAIL");
        assertThat(diff.path("category").asText()).isEqualTo("MISMATCH");
        // 用例结果变化不改变 API verdict：两轮 API 完全一致仍为 EQUAL
        assertThat(report.path("summary").path("verdict").asText()).isEqualTo("EQUAL");
    }

    @Test
    @DisplayName("证据推断状态只保留在 case 明细，不进入真实用例结果统计")
    void inferredCaseStatusNeverBecomesRealCaseResult() throws IOException {
        Path baseDir = roleDir("baseline", "run-base-1");
        Path candDir = roleDir("candidate", "run-cand-2");
        snapshot(baseDir, List.of(record(baseDir, "c1", LEGACY, 200, "{\"id\":1}", "Mon")));
        snapshot(candDir, List.of(record(candDir, "c1", NEW, 200, "{\"id\":1}", "Mon")));
        writeRunJson(baseDir, "run-base-1", true, "c1", "FAILED");
        writeRunJson(candDir, "run-cand-2", true, "c1", "SUCCESS");

        JsonNode report = new MigrationComparator().compare(baseDir, candDir,
                root.resolve("out-inferred-case-status")).report();

        assertThat(report.path("runs").path("baseline").path("cases").get(0)
                .path("statusInferred").asBoolean()).isTrue();
        assertThat(report.path("runs").path("baseline").path("cases").get(0)
                .path("statusSource").asText()).isEqualTo("EVIDENCE");
        // 证据推断状态不是 runner 结果：不得计入 caseResults / caseResultDiffs，
        // 否则 UNKNOWN/INCOMPLETE_EVIDENCE 会被误读成“用例结果发生变化”。
        assertThat(report.path("caseResults").path("baseline").path("unknown").asInt()).isZero();
        assertThat(report.path("caseResults").path("candidate").path("unknown").asInt()).isZero();
        assertThat(report.path("caseResults").path("baseline").path("total").asInt()).isZero();
        assertThat(report.path("caseResults").path("candidate").path("total").asInt()).isZero();
        assertThat(report.path("caseResults").path("diffs").path("incompleteEvidence").asInt())
                .isZero();
        assertThat(report.path("caseResults").path("outcomeAvailable").asBoolean()).isFalse();
        assertThat(report.path("caseResultDiffs")).isEmpty();
    }

    @Test
    @DisplayName("真实 runner 结果缺失/无法识别时仍标 UNKNOWN，绝不静默算作 PASS")
    void realRunnerOutcomeWithUnknownStatusRemainsFailClosed() throws IOException {
        Path baseDir = roleDir("baseline", "run-base-1");
        Path candDir = roleDir("candidate", "run-cand-2");
        snapshot(baseDir, List.of(record(baseDir, "c1", LEGACY, 200, "{\"id\":1}", "Mon")));
        snapshot(candDir, List.of(record(candDir, "c1", NEW, 200, "{\"id\":1}", "Mon")));
        writeRunJson(baseDir, "run-base-1", "c1", "");
        writeRunJson(candDir, "run-cand-2", "c1", "SUCCESS");

        JsonNode report = new MigrationComparator().compare(baseDir, candDir,
                root.resolve("out-real-unknown")).report();

        assertThat(report.path("caseResults").path("baseline").path("unknown").asInt()).isEqualTo(1);
        assertThat(report.path("caseResults").path("outcomeAvailable").asBoolean()).isTrue();
        assertThat(report.path("caseResultDiffs").get(0).path("baseline").asText())
                .isEqualTo("UNKNOWN");
        assertThat(report.path("caseResultDiffs").get(0).path("category").asText())
                .isEqualTo("INCOMPLETE_EVIDENCE");
    }

    @Test
    @DisplayName("ABORTED 按企业级口径归为 SKIP，不计为执行错误")
    void abortedCaseStatusCountsAsSkip() throws IOException {
        Path baseDir = roleDir("baseline", "run-base-1");
        Path candDir = roleDir("candidate", "run-cand-2");
        snapshot(baseDir, List.of(record(baseDir, "c1", LEGACY, 200, "{\"id\":1}", "Mon")));
        snapshot(candDir, List.of(record(candDir, "c1", NEW, 200, "{\"id\":1}", "Mon")));
        writeRunJson(baseDir, "run-base-1", "c1", "ABORTED");
        writeRunJson(candDir, "run-cand-2", "c1", "SUCCESS");

        JsonNode report = new MigrationComparator().compare(baseDir, candDir,
                root.resolve("out-aborted-case-status")).report();

        assertThat(report.path("caseResults").path("baseline").path("skip").asInt()).isEqualTo(1);
        assertThat(report.path("caseResults").path("baseline").path("error").asInt()).isZero();
        assertThat(report.path("caseResultDiffs").get(0).path("category").asText())
                .isEqualTo("MISMATCH");
    }

    @Test
    @DisplayName("结果 diff：新增 / 缺失 / 状态未知(证据不完整) 分类互斥")
    void caseResultDiffClassifiesAddedMissingAndIncomplete() throws IOException {
        Path baseDir = roleDir("baseline", "run-base-1");
        Path candDir = roleDir("candidate", "run-cand-2");
        snapshot(baseDir, List.of(
                record(baseDir, "c1", LEGACY, 200, "{\"id\":1}", "Mon"),
                record(baseDir, "c2", LEGACY, 200, "{\"id\":2}", "Mon")));
        snapshot(candDir, List.of(
                record(candDir, "c1", NEW, 200, "{\"id\":1}", "Mon"),
                record(candDir, "c3", NEW, 200, "{\"id\":3}", "Mon")));
        writeRunJson(baseDir, "run-base-1", "c1", "SUCCESS", "c2", "SKIPPED");
        writeRunJson(candDir, "run-cand-2", "c1", "", "c3", "SUCCESS");

        JsonNode report = new MigrationComparator().compare(baseDir, candDir,
                root.resolve("out-case-diff-classes")).report();

        assertThat(report.path("caseResults").path("diffs").path("added").asInt()).isEqualTo(1);
        assertThat(report.path("caseResults").path("diffs").path("missing").asInt()).isEqualTo(1);
        assertThat(report.path("caseResults").path("diffs").path("incompleteEvidence").asInt()).isEqualTo(1);
        assertThat(report.path("caseResults").path("baseline").path("skip").asInt()).isEqualTo(1);
        for (JsonNode d : report.path("caseResultDiffs")) {
            String key = d.path("caseKey").asText();
            String expected = switch (key) {
                case "TDD|c3|payment|/orders/1001" -> "ADDED";
                case "TDD|c2|payment|/orders/1001" -> "MISSING";
                default -> "INCOMPLETE_EVIDENCE";
            };
            assertThat(d.path("category").asText()).as(key).isEqualTo(expected);
        }
    }

    @Test
    @DisplayName("无 API 证据的真实 case：NO_EVIDENCE 下仍进 runs.cases / caseResults / caseResultDiffs")
    void noEvidenceCasesStillAppearInCaseResultLayer() throws IOException {
        Path baseDir = roleDir("baseline", "run-base-1");
        Path candDir = roleDir("candidate", "run-cand-2");
        snapshot(baseDir, List.of());
        snapshot(candDir, List.of());
        writeRunJsonWithLogicalKeys(baseDir, "run-base-1",
                "shared", "SUCCESS", "TDD|F|shared|",
                "only-base", "SKIPPED", "TDD|F|onlyBase|");
        writeRunJsonWithLogicalKeys(candDir, "run-cand-2",
                "shared", "FAILURE", "TDD|F|shared|",
                "only-cand", "SUCCESS", "TDD|F|onlyCand|");

        var result = new MigrationComparator().compare(baseDir, candDir,
                root.resolve("out-no-evidence-cases"));
        JsonNode report = result.report();

        assertThat(result.verdict()).isEqualTo(MigrationComparator.Verdict.FAIL);
        assertThat(report.path("evidence").path("failureReasons").toString())
                .contains("NO_EVIDENCE");
        JsonNode baseCases = report.path("runs").path("baseline").path("cases");
        JsonNode candCases = report.path("runs").path("candidate").path("cases");
        assertThat(baseCases).hasSize(2);
        assertThat(candCases).hasSize(2);
        assertThat(baseCases.get(0).path("logicalCaseKey").asText()).isEqualTo("TDD|F|shared|");
        assertThat(baseCases.get(0).path("records").asInt()).isZero();
        assertThat(baseCases.get(0).path("statusInferred").asBoolean()).isFalse();

        assertThat(report.path("caseResults").path("baseline").path("pass").asInt()).isEqualTo(1);
        assertThat(report.path("caseResults").path("baseline").path("skip").asInt()).isEqualTo(1);
        assertThat(report.path("caseResults").path("candidate").path("fail").asInt()).isEqualTo(1);
        assertThat(report.path("caseResults").path("candidate").path("pass").asInt()).isEqualTo(1);
        assertThat(report.path("caseResults").path("diffs").path("added").asInt()).isEqualTo(1);
        assertThat(report.path("caseResults").path("diffs").path("missing").asInt()).isEqualTo(1);
        assertThat(report.path("caseResults").path("diffs").path("mismatch").asInt()).isEqualTo(1);
        assertThat(report.path("caseResultDiffs")).hasSize(3);

        Path htmlOut = root.resolve("html-no-evidence");
        Files.createDirectories(htmlOut);
        Path html = new MigrationHtmlRenderer().render(report, htmlOut);
        String content = Files.readString(html, StandardCharsets.UTF_8);
        assertThat(content).contains("only-base", "only-cand", "Skip");
    }

    @Test
    @DisplayName("跨秒重试：按真实 attempts 归并，不按 caseId 数量推断")
    void crossSecondRetryDoesNotBecomeDuplicate() throws IOException {
        String logical = "TDD|RetryTest|flaky|";
        Path baseDir = roleDir("baseline", "run-base-1");
        Path candDir = roleDir("candidate", "run-cand-2");
        ObjectNode b1 = record(baseDir, "retry-base-1", LEGACY, 200, "{\"id\":1}", "Mon");
        ObjectNode b2 = record(baseDir, "retry-base-2", LEGACY, 200, "{\"id\":1}", "Mon");
        ObjectNode c1 = record(candDir, "retry-cand-1", NEW, 200, "{\"id\":1}", "Mon");
        ObjectNode c2 = record(candDir, "retry-cand-2", NEW, 200, "{\"id\":1}", "Mon");
        b1.put("logicalCaseKey", logical);
        b2.put("logicalCaseKey", logical);
        c1.put("logicalCaseKey", logical);
        c2.put("logicalCaseKey", logical);
        Path base = snapshot(baseDir, List.of(b1, b2));
        Path cand = snapshot(candDir, List.of(c1, c2));
        writeRunJsonWithLogicalKeys(baseDir, "run-base-1",
                "retry-base-1", "FAILURE", logical,
                "retry-base-2", "SUCCESS", logical);
        writeRunJsonWithLogicalKeys(candDir, "run-cand-2",
                "retry-cand-1", "FAILURE", logical,
                "retry-cand-2", "SUCCESS", logical);
        // 真实 attempt 挂在同组的第一条 case 上，代表 case 仍是最后一条 SUCCESS。
        ObjectNode baseRun = (ObjectNode) MAPPER.readTree(
                Files.readString(baseDir.resolve("run.json"), StandardCharsets.UTF_8));
        ((ObjectNode) baseRun.path("cases").get(0)).put("attempts", 2);
        Files.writeString(baseDir.resolve("run.json"), MAPPER.writeValueAsString(baseRun),
                StandardCharsets.UTF_8);

        var result = new MigrationComparator().compare(base, cand, root.resolve("out-retry-attempts"));
        JsonNode report = result.report();

        JsonNode cases = report.path("runs").path("baseline").path("cases");
        assertThat(cases).hasSize(1);
        JsonNode merged = cases.get(0);
        assertThat(merged.path("logicalCaseKey").asText()).isEqualTo(logical);
        assertThat(merged.path("attempts").asInt()).isEqualTo(2);
        assertThat(merged.path("caseIds")).hasSize(2);
        assertThat(merged.path("status").asText()).isEqualTo("SUCCESS");
        assertThat(report.path("runs").path("candidate").path("cases")).hasSize(1);
        assertThat(report.path("caseResults").path("baseline").path("total").asInt()).isEqualTo(1);
        assertThat(report.path("caseResults").path("baseline").path("pass").asInt()).isEqualTo(1);
        assertThat(report.path("caseResults").path("diffs").path("duplicate").asInt()).isZero();
        assertThat(report.path("caseResultDiffs")).hasSize(1);
        assertThat(report.path("caseResultDiffs").get(0).path("category").asText())
                .isEqualTo("MATCH");
    }

    @Test
    @DisplayName("API 差异新增 category：新增 / 缺失 / 重复配对 / 证据不完整各有明确口径")
    void apiDiffCategoryIsExplicit() throws IOException {
        Path baseDir = roleDir("baseline");
        Path candDir = roleDir("candidate");
        snapshot(baseDir, List.of(record(baseDir, "c1", LEGACY, 200, "{\"id\":1}", "Mon")));
        snapshot(candDir, List.of(record(candDir, "c2", NEW, 200, "{\"id\":1}", "Mon")));

        JsonNode report = new MigrationComparator().compare(baseDir, candDir,
                root.resolve("out-diff-category")).report();

        assertThat(diffOf(report, "API_MISSING").path("category").asText()).isEqualTo("MISSING");
        assertThat(diffOf(report, "API_EXTRA").path("category").asText()).isEqualTo("ADDED");
        // 常规字段差异仍是 MISMATCH，不被新分类吞掉
        JsonNode report2 = new MigrationComparator().compare(
                snapshot(roleDir("baseline2"), List.of(record(roleDir("baseline2"), "c1", LEGACY, 200,
                        "{\"amount\":1}", "Mon"))),
                snapshot(roleDir("candidate2"), List.of(record(roleDir("candidate2"), "c1", NEW, 200,
                        "{\"amount\":2}", "Mon"))),
                root.resolve("out-diff-category-2")).report();
        assertThat(diffOf(report2, "BODY_MISMATCH").path("category").asText()).isEqualTo("MISMATCH");
    }

    @Test
    @DisplayName("rerun 归一化：只取每个用例最终 attempt，旧 attempt 不参与比对且统计 rerunCases")
    void rerunUsesOnlyFinalAttemptEvidence() throws IOException {
        String logical = "TDD|RetryTest|flaky|/orders/1001";
        Path baseDir = roleDir("baseline", "run-base-1");
        Path candDir = roleDir("candidate", "run-cand-2");
        ObjectNode attempt1 = record(baseDir, "flaky", LEGACY, 500,
                "{\"error\":\"first attempt\"}", "Mon");
        attempt1.put("logicalCaseKey", logical);
        attempt1.put("caseAttempt", 1);
        ObjectNode attempt2 = record(baseDir, "flaky", LEGACY, 200,
                "{\"id\":1}", "Mon");
        attempt2.put("logicalCaseKey", logical);
        attempt2.put("caseAttempt", 2);
        ObjectNode candidate = record(candDir, "flaky", NEW, 200, "{\"id\":1}", "Mon");
        candidate.put("logicalCaseKey", logical);
        candidate.put("caseAttempt", 1);
        Path base = snapshot(baseDir, List.of(attempt1, attempt2));
        Path cand = snapshot(candDir, List.of(candidate));
        writeRunJsonWithLogicalKeys(baseDir, "run-base-1",
                "flaky", "SUCCESS", logical);
        ObjectNode baseRun = (ObjectNode) MAPPER.readTree(
                Files.readString(baseDir.resolve("run.json"), StandardCharsets.UTF_8));
        ((ObjectNode) baseRun.path("cases").get(0)).put("attempts", 2);
        Files.writeString(baseDir.resolve("run.json"), MAPPER.writeValueAsString(baseRun),
                StandardCharsets.UTF_8);
        writeRunJsonWithLogicalKeys(candDir, "run-cand-2",
                "flaky", "SUCCESS", logical);
        ObjectNode candRun = (ObjectNode) MAPPER.readTree(
                Files.readString(candDir.resolve("run.json"), StandardCharsets.UTF_8));
        ((ObjectNode) candRun.path("cases").get(0)).put("attempts", 1);
        Files.writeString(candDir.resolve("run.json"), MAPPER.writeValueAsString(candRun),
                StandardCharsets.UTF_8);

        var result = new MigrationComparator().compare(base, cand, root.resolve("out-rerun-final"));
        JsonNode report = result.report();

        assertThat(result.verdict()).isEqualTo(MigrationComparator.Verdict.EQUAL);
        assertThat(report.path("summary").path("baselineRerunCases").asInt()).isEqualTo(1);
        assertThat(report.path("summary").path("targetRerunCases").asInt()).isZero();
        assertThat(report.path("evidence").path("runs").path("baseline").path("rerunCases").asInt())
                .isEqualTo(1);
        assertThat(report.path("runs").path("baseline").path("cases").get(0)
                .path("records").asInt()).isEqualTo(1);
        assertThat(report.path("evidence").path("failureReasons").toString())
                .doesNotContain("RERUN_FINAL_ATTEMPT_EVIDENCE_GAP");
    }

    @Test
    @DisplayName("rerun 最终 attempt 无接口证据：不回退旧 attempt，整轮降 FAIL")
    void rerunFinalAttemptWithoutEvidenceIsInconclusive() throws IOException {
        String logical = "TDD|RetryTest|flaky|/orders/1001";
        Path baseDir = roleDir("baseline", "run-base-1");
        Path candDir = roleDir("candidate", "run-cand-2");
        ObjectNode attempt1 = record(baseDir, "flaky", LEGACY, 200, "{\"id\":1}", "Mon");
        attempt1.put("logicalCaseKey", logical);
        attempt1.put("caseAttempt", 1);
        ObjectNode candidate = record(candDir, "flaky", NEW, 200, "{\"id\":1}", "Mon");
        candidate.put("logicalCaseKey", logical);
        candidate.put("caseAttempt", 1);
        Path base = snapshot(baseDir, List.of(attempt1));
        Path cand = snapshot(candDir, List.of(candidate));
        writeRunJsonWithLogicalKeys(baseDir, "run-base-1",
                "flaky", "SUCCESS", logical);
        ObjectNode baseRun = (ObjectNode) MAPPER.readTree(
                Files.readString(baseDir.resolve("run.json"), StandardCharsets.UTF_8));
        ((ObjectNode) baseRun.path("cases").get(0)).put("attempts", 2);
        Files.writeString(baseDir.resolve("run.json"), MAPPER.writeValueAsString(baseRun),
                StandardCharsets.UTF_8);
        writeRunJsonWithLogicalKeys(candDir, "run-cand-2",
                "flaky", "SUCCESS", logical);

        var result = new MigrationComparator().compare(base, cand,
                root.resolve("out-rerun-final-gap"));
        JsonNode report = result.report();

        assertThat(result.verdict()).isEqualTo(MigrationComparator.Verdict.FAIL);
        assertThat(report.path("evidence").path("failureReasons").toString())
                .contains("RERUN_FINAL_ATTEMPT_EVIDENCE_GAP");
        assertThat(report.path("summary").path("baselineRerunCases").asInt()).isEqualTo(1);
        assertThat(report.path("runs").path("baseline").path("cases").get(0)
                .path("records").asInt()).isZero();
    }

    @Test
    @DisplayName("rerun 每次 attempt 的 caseId 都带时间戳不同：最终 attempt 有证据时不得误报 EVIDENCE_GAP")
    void rerunWithDistinctAttemptCaseIdsIsNotFlaggedAsGap() throws IOException {
        String logical = "TDD|RetryTest|flaky|/orders/1001";
        Path baseDir = roleDir("baseline", "run-base-1");
        Path candDir = roleDir("candidate", "run-cand-2");
        ObjectNode attempt1 = record(baseDir, "flaky-20261224-1001", LEGACY, 200, "{\"id\":1}", "Mon");
        attempt1.put("logicalCaseKey", logical);
        attempt1.put("caseAttempt", 1);
        ObjectNode attempt2 = record(baseDir, "flaky-20261224-2001", LEGACY, 200, "{\"id\":1}", "Mon");
        attempt2.put("logicalCaseKey", logical);
        attempt2.put("caseAttempt", 2);
        ObjectNode candidate = record(candDir, "flaky-20261224-3001", NEW, 200, "{\"id\":1}", "Mon");
        candidate.put("logicalCaseKey", logical);
        candidate.put("caseAttempt", 1);
        Path base = snapshot(baseDir, List.of(attempt1, attempt2));
        Path cand = snapshot(candDir, List.of(candidate));
        writeRunJsonWithLogicalKeys(baseDir, "run-base-1",
                "flaky-20261224-2001", "SUCCESS", logical);
        ObjectNode baseRun = (ObjectNode) MAPPER.readTree(
                Files.readString(baseDir.resolve("run.json"), StandardCharsets.UTF_8));
        ((ObjectNode) baseRun.path("cases").get(0)).put("attempts", 2);
        Files.writeString(baseDir.resolve("run.json"), MAPPER.writeValueAsString(baseRun),
                StandardCharsets.UTF_8);
        writeRunJsonWithLogicalKeys(candDir, "run-cand-2",
                "flaky-20261224-3001", "SUCCESS", logical);

        var result = new MigrationComparator().compare(base, cand, root.resolve("out-rerun-distinct-ids"));

        assertThat(result.verdict()).isEqualTo(MigrationComparator.Verdict.EQUAL);
        assertThat(result.report().path("evidence").path("failureReasons").toString())
                .doesNotContain("RERUN_FINAL_ATTEMPT_EVIDENCE_GAP");
    }

    @Test
    @DisplayName("同一 body 两侧 sha256 缺失但 sidecar 内容不同：不得直接判 EQUAL")
    void blankBodyShaDoesNotHideDifferentSidecarContent() throws IOException {
        Path baseDir = roleDir("baseline", "run-base-1");
        Path candDir = roleDir("candidate", "run-cand-2");
        ObjectNode baseRecord = record(baseDir, "c1", LEGACY, 200, "{\"id\":1}", "Mon");
        ObjectNode candRecord = record(candDir, "c1", NEW, 200, "{\"id\":2}", "Mon");
        ((ObjectNode) baseRecord.path("response").path("body")).remove("sha256");
        ((ObjectNode) candRecord.path("response").path("body")).remove("sha256");
        Path base = snapshot(baseDir, List.of(baseRecord));
        Path cand = snapshot(candDir, List.of(candRecord));

        var result = new MigrationComparator().compare(base, cand, root.resolve("out-blank-sha"));

        assertThat(result.verdict()).isEqualTo(MigrationComparator.Verdict.FAIL);
        assertThat(diffsOf(result.report(), "BODY_MISMATCH")).isNotEmpty();
    }

    @Test
    @DisplayName("正文 sidecar 缺失属于证据不完整：必须降 FAIL，不能伪造 BODY_MISMATCH 契约失败")
    void missingBodySidecarIsInconclusiveNotContractFailure() throws IOException {
        Path baseDir = roleDir("baseline", "run-base-1");
        Path candDir = roleDir("candidate", "run-cand-2");
        ObjectNode baseRecord = record(baseDir, "c1", LEGACY, 200, "{\"id\":1}", "Mon");
        ObjectNode candRecord = record(candDir, "c1", NEW, 200, "{\"id\":2}", "Mon");
        Files.delete(baseDir.resolve(baseRecord.path("response").path("body").path("sidecar").asText()));
        Path base = snapshot(baseDir, List.of(baseRecord));
        Path cand = snapshot(candDir, List.of(candRecord));

        var result = new MigrationComparator().compare(base, cand, root.resolve("out-missing-sidecar"));

        assertThat(result.verdict()).isEqualTo(MigrationComparator.Verdict.FAIL);
        assertThat(diffsOf(result.report(), "BODY_MISMATCH")).isEmpty();
        assertThat(diffsOf(result.report(), "BODY_EVIDENCE_MISSING")).isNotEmpty();
        assertThat(result.report().path("summary").path("hardFailures").asInt()).isZero();
    }
}
