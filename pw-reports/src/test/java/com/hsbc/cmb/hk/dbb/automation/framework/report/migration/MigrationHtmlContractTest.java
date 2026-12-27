package com.hsbc.cmb.hk.dbb.automation.framework.report.migration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * HTML 产出契约（设计 §13）：走框架模板栈，样式与 index 同源，动态文本必须转义。
 */
class MigrationHtmlContractTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path out;

    private ObjectNode report(String baselineBody) {
        ObjectNode report = MAPPER.createObjectNode();
        report.put("schemaVersion", "2.0");
        report.put("generatedAt", "2026-12-16T10:00:00Z");
        report.put("mode", "COMPARE");
        report.put("configFingerprint", "0123456789abcdef0123");
        report.putObject("effective").put("keyMode", "CASE_STEP");

        ObjectNode evidence = report.putObject("evidence");
        evidence.put("captureError", 0);
        evidence.put("snapshotComplete", true);
        ObjectNode runs = evidence.putObject("runs");
        runs.putObject("baseline").put("runId", "run-base-111").put("role", "baseline")
                .put("records", 1).put("snapshotComplete", true);
        runs.putObject("candidate").put("runId", "run-cand-222").put("role", "candidate")
                .put("records", 1).put("snapshotComplete", true);
        ObjectNode hosts = evidence.putObject("hosts");
        hosts.put("baseline", "http://legacy.example.com");
        hosts.put("candidate", "http://new.example.com");
        hosts.put("changed", true);
        evidence.putArray("inconclusiveReasons");

        ObjectNode summary = report.putObject("summary");
        summary.put("totalApis", 1);
        summary.put("equal", 0);
        summary.put("withError", 1);
        summary.put("withWarnOnly", 0);
        summary.put("inconclusive", 0);
        summary.put("verdict", "FAIL");

        ArrayNode apis = report.putArray("apis");
        ObjectNode api = apis.addObject();
        api.put("stableKey", "deposit|payment|POST|/api|/orders/1001|0");
        api.put("caseId", "deposit");
        api.put("logicalCaseKey", "TDD|LoginTest|deposit|");
        api.put("entityName", "payment");
        api.put("method", "POST");
        api.put("basePath", "/api");
        api.put("endpoint", "/orders/1001");
        api.put("occurrenceIndex", 0);
        api.put("verdict", "FAIL");
        ObjectNode diff = api.putArray("diffs").addObject();
        diff.put("path", "response.body.amount");
        diff.put("type", "FIELD_MISMATCH");
        diff.put("level", "ERROR");
        diff.put("baseline", "100");
        diff.put("candidate", "120");

        ObjectNode baseline = api.putObject("baseline");
        baseline.put("caseId", "deposit");
        baseline.put("method", "POST");
        ObjectNode baseRequest = baseline.putObject("request");
        baseRequest.putObject("headers").put("Accept", "application/json");
        baseRequest.putObject("queryParams").put("page", "1");
        baseRequest.putObject("body").put("text", "{\"amount\":100}");
        baseline.putObject("response").putObject("headers").put("Content-Type", "application/json");
        baseline.putObject("response").put("body", baselineBody);
        api.putNull("candidate");
        return report;
    }

    @Test
    @DisplayName("Blocked API 报明确错误并附脱敏失败栈，不产出字段差异行")
    void blockedApiRendersReasonAndFailureStack() throws IOException {
        ObjectNode report = report("{\"amount\":100}");
        ObjectNode api = (ObjectNode) report.path("apis").get(0);
        api.put("verdict", "BLOCKED");
        api.put("blocked", true);
        api.put("blockedReason", "Comparison blocked — test status expectation violated: expected 200, baseline 500, candidate 500; API comparison skipped (baseline + candidate)");
        api.put("failureStack", "java.lang.AssertionError: Response status code mismatch\n"
                + "\tat BaseStep.verifyResponseStatusCode(BaseStep.java:95)");
        ((ArrayNode) api.path("diffs")).removeAll();

        Path rendered = new MigrationHtmlRenderer().render(report, out);
        new MigrationHtmlRenderer().renderPages(report, out, "index.html");

        String html = Files.readString(rendered, StandardCharsets.UTF_8);
        assertThat(html)
                .contains("data-section=\"comparison-blocked\"")
                .contains("Comparison blocked — test status expectation violated")
                .contains("data-section=\"failure-stack\"")
                .contains("BaseStep.verifyResponseStatusCode");
        String caseHtml = Files.readString(out.resolve("case-deposit.html"), StandardCharsets.UTF_8);
        assertThat(caseHtml)
                .contains("data-section=\"comparison-blocked\"")
                .contains("data-section=\"failure-stack\"")
                .contains("BaseStep.verifyResponseStatusCode");
        // BLOCKED 传播到 case/class 徽标，不退化成 No difference，也不合成 Match 差异项
        assertThat(html)
                .contains("data-verdict=\"BLOCKED\"")
                .contains(">Blocked</span>")
                .doesNotContain(">No difference</span>")
                .doesNotContain("match</span>");
        JsonNode manifest = MAPPER.readTree(out.resolve("class-index.json").toFile());
        JsonNode entry = manifest.path("classes").get(0);
        assertThat(entry.path("worstVerdict").asText()).isEqualTo("BLOCKED");
        assertThat(entry.path("blockedApis").asInt()).isEqualTo(1);
    }

    @Test
    @DisplayName("期望状态码与实际不符单独标在测试结果轴，不改写比对 verdict")
    void statusExpectationMismatchIsShownSeparatelyFromComparison() throws IOException {
        ObjectNode report = report("{\"amount\":100}");
        ObjectNode baseResponse = (ObjectNode) report.path("apis").get(0).path("baseline").path("response");
        baseResponse.put("expectedStatus", 200);
        baseResponse.put("responseCode", 500);

        Path rendered = new MigrationHtmlRenderer().render(report, out);

        String html = Files.readString(rendered, StandardCharsets.UTF_8);
        assertThat(html)
                .contains("data-section=\"status-expectation\"")
                .contains("Expected 200 · Actual 500");
    }

    @Test
    @DisplayName("HTML 走框架模板栈：链接 report-v2.css 并拷贝 assets，页面只保留 结论带 / 两轮带 / case 卡")
    void rendersThroughFrameworkTemplateStack() throws IOException {
        Path html = new MigrationHtmlRenderer().render(report("{\"amount\":100}"), out);

        assertThat(html).exists();
        String content = Files.readString(html, StandardCharsets.UTF_8);
        assertThat(content)
                .contains("<link rel=\"stylesheet\" href=\"assets/report-v2.css\"/>")
                .contains("<div class=\"topbar\">")
                .contains("class=\"kpis k6\"")
                .contains("class=\"card\"")
                .contains("class=\"api r-")
                .contains("class=\"case-row")
                .contains("aria-label=\"Filter by result\"");
        assertThat(out.resolve("assets/report-v2.css")).exists();
        assertThat(out.resolve("assets/favicon.svg")).exists();
    }

    @Test
    @DisplayName("两轮 caseId 不同但 logicalKey 相同：case 卡两侧状态与耗时都渲染")
    void caseFactsUseSideSpecificIdsAndLogicalKey() throws IOException {
        String logicalKey = "TDD|LoginTest|deposit|";
        ObjectNode report = report("{\"amount\":100}");
        ObjectNode runs = (ObjectNode) report.path("evidence").path("runs");
        ObjectNode baseRun = (ObjectNode) runs.get("baseline");
        baseRun.put("host", "http://legacy.example.com");
        ObjectNode baseCase = baseRun.putArray("cases").addObject();
        baseCase.put("caseId", "base-case-111").put("outcomeId", "base-case-111")
                .put("logicalCaseKey", logicalKey).put("status", "PASSED")
                .put("durationMs", 1200).put("startedAt", "2026-12-16T10:00:00Z");

        ObjectNode candRun = (ObjectNode) runs.get("candidate");
        candRun.put("host", "http://new.example.com");
        ObjectNode candCase = candRun.putArray("cases").addObject();
        candCase.put("caseId", "cand-case-999").put("outcomeId", "cand-case-999")
                .put("logicalCaseKey", logicalKey).put("status", "FAILED")
                .put("durationMs", 3400).put("startedAt", "2026-12-16T10:01:00Z");

        ObjectNode api = (ObjectNode) report.path("apis").get(0);
        api.put("caseId", "base-case-111")
                .put("baselineCaseId", "base-case-111")
                .put("candidateCaseId", "cand-case-999")
                .put("logicalCaseKey", logicalKey);

        String content = Files.readString(new MigrationHtmlRenderer().render(report, out),
                StandardCharsets.UTF_8);
        assertThat(content)
                .contains("<span class=\"arw\"> → </span>")
                .contains("PASSED")
                .contains("FAILED")
                .contains("1.20 s")
                .contains("3.40 s");
    }

    @Test
    @DisplayName("迁移报告 topbar 回链 index.html（与总览页同目录）")
    void linksBackToIndex() throws IOException {
        String content = Files.readString(
                new MigrationHtmlRenderer().render(report("{\"amount\":100}"), out), StandardCharsets.UTF_8);

        assertThat(content).contains("<a href=\"index.html\" data-back-to-index>");
    }

    @Test
    @DisplayName("两侧 runId 与 verdict 落在页面上，缺失侧标注为未采集")
    void showsBothRunsAndVerdict() throws IOException {
        String content = Files.readString(
                new MigrationHtmlRenderer().render(report("{\"amount\":100}"), out), StandardCharsets.UTF_8);

        assertThat(content)
                .contains("run-base-111")
                .contains("run-cand-222")
                .contains("BASELINE")
                .contains("CANDIDATE")
                .contains("badge v-FAIL")
                .contains("FIELD_MISMATCH")
                .contains("not captured in the candidate round")
                .contains("Host changed between rounds")
                // 页面只出现人话标签，不出现 FAIL / PASS_WITH_WARN 这类内部枚举
                .contains("Mismatch")
                .doesNotContain(">FAIL<");
    }

    @Test
    @DisplayName("同一批接口只画一遍：不再有分隔的 run detail 表，执行事实并进 case 头与明细")
    void rendersEachApiOnce() throws IOException {
        String content = Files.readString(
                new MigrationHtmlRenderer().render(report("{\"amount\":100}"), out), StandardCharsets.UTF_8);

        assertThat(content)
                .doesNotContain("Baseline run detail")
                .doesNotContain("Candidate run detail")
                .doesNotContain("Round overview")
                .doesNotContain("facts-tbl")
                .contains("<div class=\"k\">Facts</div>")
                .contains("started");
    }

    @Test
    @DisplayName("明细按 API 语义分区，且不再重复接口行已有的 method / path / 状态耗时")
    void showsApiSemanticSections() throws IOException {
        String content = Files.readString(
                new MigrationHtmlRenderer().render(report("{\"amount\":100}"), out), StandardCharsets.UTF_8);

        assertThat(content)
                .contains("query parameters")
                .contains("request headers")
                .contains("request payload")
                .contains("response status")
                .contains("response body")
                .contains("Accept")
                .contains("application/json")
                .doesNotContain("request line")
                .doesNotContain("baseline record")
                .doesNotContain("candidate record");
    }

    @Test
    @DisplayName("明细区不再重复接口行的卡头：方法徽标 / 路径 / 状态码只在上方那一行出现一次")
    void omitsDuplicateCardHead() throws IOException {
        String content = Files.readString(
                new MigrationHtmlRenderer().render(report("{\"amount\":100}"), out), StandardCharsets.UTF_8);

        assertThat(content)
                .doesNotContain("class=\"api-card-head\"")
                .doesNotContain("api-method api-m-")
                .contains("baseline · run-base-111")
                .contains("candidate · run-cand-222");
    }

    @Test
    @DisplayName("两侧都有 JSON 正文时按 JSON 对象对看，不同的那一行标色并计入 changed 计数")
    void marksChangedBodyField() throws IOException {
        ObjectNode report = report("{\"amount\":100,\"host\":\"127.0.0.1:8899\"}");
        ObjectNode api = (ObjectNode) report.path("apis").get(0);
        ObjectNode candidate = api.putObject("candidate");
        candidate.put("caseId", "deposit");
        candidate.put("method", "POST");
        ObjectNode candRequest = candidate.putObject("request");
        candRequest.putObject("headers").put("Accept", "application/json");
        candRequest.putObject("queryParams").put("page", "1");
        candRequest.putObject("body").put("text", "{\"amount\":100}");
        candidate.putObject("response").putObject("headers").put("Content-Type", "application/json");
        candidate.putObject("response").put("body", "{\"amount\":100,\"host\":\"localhost:8899\"}");

        String content = Files.readString(
                new MigrationHtmlRenderer().render(report, out), StandardCharsets.UTF_8);

        assertThat(content)
                .contains("class=\"jl c\"")
                .contains("response body")
                .contains("<span class=\"cnt\">1</span>")
                .doesNotContain("1 changed")
                .contains("&quot;host&quot; : &quot;localhost:8899&quot;")
                .doesNotContain("&quot;amount&quot; : &quot;100&quot;,</div>");
    }

    @Test
    @DisplayName("请求头/响应头整块按 JSON 对象左右对看，不再一个头一行；两侧相同也不再打印 identical 字样")
    void rendersHeadersAsJsonBlocks() throws IOException {
        ObjectNode report = report("{\"amount\":100}");
        ObjectNode api = (ObjectNode) report.path("apis").get(0);
        ObjectNode candidate = api.putObject("candidate");
        candidate.put("caseId", "deposit");
        candidate.put("method", "POST");
        ObjectNode candRequest = candidate.putObject("request");
        candRequest.putObject("headers").put("Accept", "application/json");
        candRequest.putObject("queryParams").put("page", "1");
        candRequest.putObject("body").put("text", "{\"amount\":100}");
        candRequest.putObject("pathParams");
        candRequest.putObject("formParams");
        ObjectNode candResponse = candidate.putObject("response");
        candResponse.putObject("headers").put("Content-Type", "application/json");
        candResponse.put("body", "{\"amount\":120}");

        String content = Files.readString(
                new MigrationHtmlRenderer().render(report, out), StandardCharsets.UTF_8);

        assertThat(content)
                .contains("class=\"sec-row\"")
                .contains("&quot;Accept&quot; : &quot;application/json&quot;")
                .contains("&quot;Content-Type&quot; : &quot;application/json&quot;")
                .doesNotContain("identical");
    }

    @Test
    @DisplayName("两侧都没采到的分区整条不渲染：不留 not captured 名目，也不列这些分区名")
    void omitsSectionsWithoutData() throws IOException {
        ObjectNode report = report("{\"amount\":100}");
        ObjectNode api = (ObjectNode) report.path("apis").get(0);
        ((ObjectNode) api.path("baseline").path("request")).remove("headers");
        ((ObjectNode) api.path("baseline").path("response")).remove("headers");

        String content = Files.readString(
                new MigrationHtmlRenderer().render(report, out), StandardCharsets.UTF_8);

        assertThat(content)
                .doesNotContain(">not captured<")
                .doesNotContain("no request headers recorded for this call")
                .doesNotContain("request line")
                .contains("response body");
    }

    @Test
    @DisplayName("比对区按 case 分组：一条用例一张卡，卡头写 case 名 + 该 case 的接口数")
    void groupsComparisonByCaseName() throws IOException {
        ObjectNode report = report("{\"amount\":100}");
        ObjectNode second = report.withArray("apis").addObject();
        second.put("stableKey", "withdrawal|payment|GET|/api|/orders/2002|0");
        second.put("caseId", "withdrawal");
        second.put("method", "GET");
        second.put("basePath", "/api");
        second.put("endpoint", "/orders/2002");
        second.put("occurrenceIndex", 0);
        second.put("verdict", "EQUAL");
        second.putArray("diffs");
        ObjectNode base = second.putObject("baseline");
        base.putObject("request").putObject("headers").put("Accept", "application/json");
        ObjectNode baseResponse = base.putObject("response");
        baseResponse.putObject("headers").put("Content-Type", "application/json");
        baseResponse.put("body", "{\"amount\":100}");
        second.putNull("candidate");

        String content = Files.readString(new MigrationHtmlRenderer()
                .render(report, out), StandardCharsets.UTF_8);

        assertThat(content)
                .contains("data-case=\"deposit\"")
                .contains("data-case=\"withdrawal\"")
                .contains("<span class=\"cname\">deposit</span>")
                .contains("<span class=\"cname\">withdrawal</span>")
                .contains("1 API")
                .doesNotContain("r1case");
    }

    @Test
    @DisplayName("同一逻辑用例的不同轮 caseId 不拆组，按 logicalCaseKey 聚合")
    void groupsByLogicalCaseKeyAcrossRounds() throws IOException {
        ObjectNode report = report("{\"amount\":100}");
        ObjectNode second = report.withArray("apis").addObject();
        second.put("stableKey", "withdrawal|payment|GET|/api|/orders/2002|0");
        second.put("caseId", "deposit-candidate-123");
        second.put("logicalCaseKey", "TDD|LoginTest|deposit|");
        second.put("method", "GET");
        second.put("basePath", "/api");
        second.put("endpoint", "/orders/2002");
        second.put("occurrenceIndex", 0);
        second.put("verdict", "EQUAL");
        second.putArray("diffs");
        second.putNull("baseline");
        second.putNull("candidate");

        String content = Files.readString(new MigrationHtmlRenderer()
                .render(report, out), StandardCharsets.UTF_8);

        assertThat(tagsWithAttr(content, "tr", "data-case", "deposit")).hasSize(1);
        assertThat(tagsWithAttr(content, "section", "data-case", "deposit")).hasSize(1);
        assertThat(content).contains("2 APIs");
    }

    @Test
    @DisplayName("4xx/5xx 只当观测值：状态徽标走中性灰，不按失败染红")
    void treatsErrorStatusAsObservation() throws IOException {
        ObjectNode report = report("{\"amount\":100}");
        ObjectNode api = (ObjectNode) report.path("apis").get(0);
        ((ObjectNode) api.path("baseline").path("response")).put("responseCode", 500);
        ObjectNode candidate = api.putObject("candidate");
        candidate.put("caseId", "deposit");
        candidate.putObject("request").putObject("headers").put("Accept", "application/json");
        ObjectNode candResponse = candidate.putObject("response");
        candResponse.put("responseCode", 401);
        candResponse.putObject("headers").put("Content-Type", "application/json");
        candResponse.put("body", "{\"amount\":100}");

        String content = Files.readString(
                new MigrationHtmlRenderer().render(report, out), StandardCharsets.UTF_8);

        assertThat(content)
                .contains("<span class=\"code\">500</span>")
                .contains("<span class=\"code\">401</span>")
                .doesNotContain("code c-5")
                .doesNotContain("code c-4")
                .doesNotContain("api-s-bad");
    }

    @Test
    @DisplayName("证据正文里的标签被转义，不能把注入文本渲染成脚本")
    void escapesEvidencePayload() throws IOException {
        String content = Files.readString(new MigrationHtmlRenderer()
                .render(report("<script>alert(1)</script>"), out), StandardCharsets.UTF_8);

        assertThat(content).doesNotContain("<script>alert(1)</script>");
        assertThat(content).contains("&lt;script&gt;alert(1)&lt;/script&gt;");
    }

    @Test
    @DisplayName("溯源元数据全缺失时不渲染整段（本地 IDE 报告不出现一排空占位）")
    void hidesMetadataWhenAbsent() throws IOException {
        String content = Files.readString(
                new MigrationHtmlRenderer().render(report("{\"amount\":100}"), out), StandardCharsets.UTF_8);

        assertThat(content).doesNotContain("data-section=\"migration-meta\"");
    }

    @Test
    @DisplayName("溯源元数据逐项渲染并被转义，data-meta 可自动化读取")
    void rendersMetadataAndEscapesIt() throws IOException {
        ObjectNode withMeta = report("{\"amount\":100}");
        ObjectNode metadata = withMeta.putObject("metadata");
        metadata.put("buildNumber", "1024");
        metadata.put("apiVersion", "v2.3");
        metadata.put("environment", "UAT");
        metadata.put("suite", "<img src=x>");

        String content = Files.readString(
                new MigrationHtmlRenderer().render(withMeta, out), StandardCharsets.UTF_8);

        assertThat(content)
                .contains("data-section=\"migration-meta\"")
                .contains("data-meta=\"buildNumber\">build 1024")
                .contains("data-meta=\"apiVersion\">api v2.3")
                .contains("data-meta=\"environment\">env UAT")
                .contains("data-meta=\"suite\">suite &lt;img src=x&gt;")
                .doesNotContain("suite <script>")
                .doesNotContain("suite <img src=x>");
    }

    @Test
    @DisplayName("只有一轮采到时退化成执行清单：不摆比对列、不判 verdict，只给测试跑到的接口")
    void degradesToOneRoundWhenOnlyOneSideCaptured() throws IOException {
        ObjectNode single = report("{\"amount\":100}");
        // 候选轮一条记录都没有 = 这轮根本没跑，谈不上比对
        ((ObjectNode) single.path("evidence").path("runs").path("candidate")).put("records", 0);

        String content = Files.readString(
                new MigrationHtmlRenderer().render(single, out), StandardCharsets.UTF_8);

        assertThat(content)
                .contains("APIs captured")
                .contains("Cases failed")
                .contains("single round · nothing to compare")
                .contains("class=\"api single\"")
                .contains("value · run-base-111")
                .doesNotContain("APIs compared")
                .doesNotContain("badge v-")
                .doesNotContain(">PASS_WITH_WARN<")
                .doesNotContain("Mismatches");
    }

    @Test
    @DisplayName("结构化 DOM：结论横幅 / 两轮结果 / 三清单三个视角同时可见")
    void rendersThreeViewsWithStructuredAnchors() throws IOException {
        ObjectNode report = report("{\"amount\":100}");
        ((ObjectNode) report.path("evidence")).putArray("inconclusiveReasons").add("SAME_HOST");

        String content = Files.readString(
                new MigrationHtmlRenderer().render(report, out), StandardCharsets.UTF_8);

        assertThat(tagsWithAttr(content, "div", "data-section", "conclusion")).hasSize(1);
        assertThat(tagsWithAttr(content, "div", "data-section", "round-results")).hasSize(1);
        assertThat(tagsWithAttr(content, "div", "data-section", "diff-inventory")).hasSize(1);
        assertThat(tagsWithAttr(content, "li", "data-reason", "SAME_HOST")).hasSize(1);
        assertThat(tagsWithAttr(content, "tr", "data-diff-class", "BLOCKING")).hasSize(1);
    }

    @Test
    @DisplayName("两清单按 DiffClass 分组：任何非忽略差异归一为 MISMATCH，仅用户策略忽略入 IGNORED")
    void separatesThreeDiffClassesWithPolicySource() throws IOException {
        ObjectNode report = report("{\"amount\":100}");
        ArrayNode diffs = (ArrayNode) report.path("apis").get(0).path("diffs");
        diffs.addObject()
                .put("path", "response.headers.date")
                .put("type", "VOLATILE_DIFFERENT")
                .put("level", "WARN")
                .put("diffClass", "VOLATILE")
                .put("policySource", "GLOBAL")
                .put("baseline", "Mon")
                .put("candidate", "Tue");
        diffs.addObject()
                .put("path", "response.body.orderNumber")
                .put("type", "IGNORED")
                .put("level", "IGNORE")
                .put("diffClass", "IGNORED")
                .put("policySource", "CODE")
                .put("baseline", "A-1")
                .put("candidate", "B-2");

        String content = Files.readString(
                new MigrationHtmlRenderer().render(report, out), StandardCharsets.UTF_8);

        // 不存在 Dynamic 中间态：WARN 值差异同样是精确 Mismatch；IGNORED 仅列用户策略忽略字段
        assertThat(tagsWithAttr(content, "section", "data-diff-class", "BLOCKING")).hasSize(1);
        assertThat(tagsWithAttr(content, "section", "data-diff-class", "MISSING")).hasSize(1);
        assertThat(tagsWithAttr(content, "section", "data-diff-class", "EXTRA")).hasSize(1);
        assertThat(tagsWithAttr(content, "section", "data-diff-class", "VOLATILE")).isEmpty();
        assertThat(tagsWithAttr(content, "tr", "data-diff-class", "BLOCKING")).hasSize(2);
        assertThat(tagsWithAttr(content, "section", "data-diff-class", "IGNORED")).hasSize(1);
        List<String> ignored = tagsWithAttr(content, "tr", "data-diff-class", "IGNORED");
        assertThat(ignored).hasSize(1);
        assertThat(attribute(ignored.get(0), "data-policy-source")).isEqualTo("CODE");
        String ignoredBody = sectionBody(content, "IGNORED");
        assertThat(ignoredBody).contains("response.body.orderNumber")
                .doesNotContain("response.headers.date")
                .doesNotContain("<th>baseline</th>")
                .doesNotContain("Mon")
                .doesNotContain("Tue");
    }

    @Test
    @DisplayName("case 徽章取组内最严重 verdict，不被组内首个 EQUAL 冲淡")
    void caseBadgeUsesWorstVerdict() throws IOException {
        ObjectNode report = report("{\"amount\":100}");
        ObjectNode second = report.withArray("apis").addObject();
        second.put("stableKey", "deposit|payment|GET|/api|/orders/2002|0");
        second.put("caseId", "deposit");
        second.put("caseName", "deposit");
        second.put("logicalCaseKey", "TDD|LoginTest|deposit|");
        second.put("method", "GET");
        second.put("basePath", "/api");
        second.put("endpoint", "/orders/2002");
        second.put("verdict", "EQUAL");
        second.putArray("diffs");
        ObjectNode base = second.putObject("baseline");
        base.putObject("request").putObject("headers").put("Accept", "application/json");
        ObjectNode baseResponse = base.putObject("response");
        baseResponse.putObject("headers").put("Content-Type", "application/json");
        baseResponse.put("body", "{\"amount\":100}");
        second.putNull("candidate");

        String content = Files.readString(
                new MigrationHtmlRenderer().render(report, out), StandardCharsets.UTF_8);

        List<String> rows = tagsWithAttr(content, "tr", "data-case", "deposit");
        assertThat(rows).hasSize(1);
        assertThat(attribute(rows.get(0), "data-verdict")).isEqualTo("FAIL");
        assertThat(content).contains("badge v-FAIL");
    }

    @Test
    @DisplayName("FAIL 的字段差异默认展开")
    void opensDiffDetailsForBlockingVerdict() throws IOException {
        ObjectNode report = report("{\"amount\":100}");
        String content = Files.readString(
                new MigrationHtmlRenderer().render(report, out), StandardCharsets.UTF_8);

        List<String> details = tagsWithAttr(content, "details", "class", "diffs");
        assertThat(details).hasSize(1);
        assertThat(attribute(details.get(0), "data-diff-open")).isEqualTo("true");
        assertThat(details.get(0)).contains(" open");
        // D5：差异必须真的可见，不能嵌在默认 hidden 的容器里（否则 open 属性形同虚设）。
        Matcher fields = Pattern.compile("<div class=\"api-fields\"[^>]*>").matcher(content);
        assertThat(fields.find()).isTrue();
        assertThat(fields.group()).doesNotContain("hidden");
    }

    @Test
    @DisplayName("API 卡片同时展示稳定逻辑键与执行 ID，便于跨轮配对后追溯")
    void apiCardShowsLogicalCaseKey() throws IOException {
        String content = Files.readString(
                new MigrationHtmlRenderer().render(report("{\"amount\":100}"), out),
                StandardCharsets.UTF_8);

        assertThat(content)
                .contains("class=\"occ logical-key\"")
                .contains("TDD|LoginTest|deposit|");
    }

    @Test
    @DisplayName("负向用例：期望中的 4xx/5xx 不增加 failedCases，HTTP 状态码不是用例失败")
    void failedCasesIgnoresHttpBusinessStatus() throws IOException {
        ObjectNode report = report("{\"amount\":100}");
        ObjectNode runs = report.putObject("runs");
        for (String side : new String[] {"baseline", "candidate"}) {
            ObjectNode run = runs.putObject(side).putObject("run");
            run.put("runId", "run-" + side + "-111").put("caseSource", "REPORT_BUS")
                    .put("records", 1);
            ObjectNode item = ((ObjectNode) runs.path(side)).putArray("cases").addObject();
            item.put("caseId", "deposit").put("status", "PASSED").put("statusInferred", false);
            item.putArray("apis").addObject().put("method", "POST").put("endpoint", "/orders/1001")
                    .put("responseCode", 500).put("status", "Internal Server Error")
                    .put("captureError", "").put("elapsedMs", 12);
        }

        String content = Files.readString(
                new MigrationHtmlRenderer().render(report, out), StandardCharsets.UTF_8);

        List<String> conclusion = tagsWithAttr(content, "div", "data-section", "conclusion");
        assertThat(conclusion).hasSize(1);
        assertThat(attribute(conclusion.get(0), "data-failed-cases")).isEqualTo("0");
    }

    @Test
    @DisplayName("真实用例状态优先：ReportBus 的 FAILED 计入 failedCases，API 码不覆盖")
    void failedCasesTrustsRealCaseStatus() throws IOException {
        ObjectNode report = report("{\"amount\":100}");
        ObjectNode runs = report.putObject("runs");
        ObjectNode baseline = runs.putObject("baseline");
        baseline.putObject("run").put("runId", "run-base-111").put("caseSource", "REPORT_BUS")
                .put("records", 1);
        ObjectNode item = baseline.putArray("cases").addObject();
        item.put("caseId", "deposit").put("status", "FAILED").put("statusInferred", false);
        item.putArray("apis").addObject().put("method", "POST").put("endpoint", "/orders/1001")
                .put("responseCode", 200).put("status", "OK").put("elapsedMs", 12);
        addRunSide(runs.putObject("candidate"), 200, "", "run-cand-222");

        String content = Files.readString(
                new MigrationHtmlRenderer().render(report, out), StandardCharsets.UTF_8);

        List<String> conclusion = tagsWithAttr(content, "div", "data-section", "conclusion");
        assertThat(conclusion).hasSize(1);
        assertThat(attribute(conclusion.get(0), "data-failed-cases")).isEqualTo("1");
    }

    @Test
    @DisplayName("证据推断的 case 状态显式标注 inferred，不与真实用例状态混淆")
    void inferredCaseStatusIsMarkedInHtml() throws IOException {
        ObjectNode report = report("{\"amount\":100}");
        ObjectNode runs = report.putObject("runs");
        ObjectNode baseline = runs.putObject("baseline");
        baseline.putObject("run").put("runId", "run-base-111").put("caseSource", "EVIDENCE")
                .put("records", 1);
        ObjectNode item = baseline.putArray("cases").addObject();
        item.put("caseId", "deposit").put("status", "PASSED").put("statusInferred", true);
        item.putArray("apis").addObject().put("method", "POST").put("endpoint", "/orders/1001")
                .put("responseCode", 503).put("status", "OK").put("elapsedMs", 12);
        addRunSide(runs.putObject("candidate"), 200, "", "run-cand-222");

        String content = Files.readString(
                new MigrationHtmlRenderer().render(report, out), StandardCharsets.UTF_8);

        assertThat(content).contains("data-status-inferred").contains(">inferred<");
        List<String> conclusion = tagsWithAttr(content, "div", "data-section", "conclusion");
        // 503 是业务响应而非传输失败，即使推断状态显示为 FAILED 也不进入 failedCases
        assertThat(attribute(conclusion.get(0), "data-failed-cases")).isEqualTo("0");
    }

    @Test
    @DisplayName("failedCases：per-API captureError 与 FAILED 状态同样计入，不依赖 case test status")
    void failedCasesCountsCaptureErrorAndFailedApiStatus() throws IOException {
        ObjectNode report = report("{\"amount\":100}");
        ObjectNode runs = report.putObject("runs");
        addRunSide(runs.putObject("baseline"), 200, "sidecar write failed", "run-base-111");
        ObjectNode candidate = runs.putObject("candidate");
        addRunSide(candidate, 200, "", "run-cand-222");
        ((ObjectNode) candidate.path("cases").get(0).path("apis").get(0)).put("status", "FAILED");

        String content = Files.readString(
                new MigrationHtmlRenderer().render(report, out), StandardCharsets.UTF_8);

        List<String> conclusion = tagsWithAttr(content, "div", "data-section", "conclusion");
        assertThat(conclusion).hasSize(1);
        assertThat(attribute(conclusion.get(0), "data-failed-cases")).isEqualTo("1");
    }

    @Test
    @DisplayName("用例结果独立区块：四态汇总 + 结果 diff 分类不与 API 差异混在一起")
    void rendersIndependentCaseResultSection() throws IOException {
        ObjectNode report = report("{\"amount\":100}");
        ObjectNode cr = report.putObject("caseResults");
        ObjectNode b = cr.putObject("baseline");
        b.put("pass", 2).put("fail", 1).put("skip", 1).put("error", 0).put("unknown", 0).put("total", 4);
        ObjectNode c = cr.putObject("candidate");
        c.put("pass", 1).put("fail", 2).put("skip", 0).put("error", 1).put("unknown", 0).put("total", 4);
        ObjectNode d = cr.putObject("diffs");
        d.put("match", 1).put("mismatch", 2).put("added", 0).put("missing", 0)
                .put("duplicate", 0).put("incompleteEvidence", 1);
        ObjectNode cd = report.putArray("caseResultDiffs").addObject();
        cd.put("caseKey", "TDD|LoginTest|deposit|").put("baseline", "PASS").put("candidate", "FAIL")
                .put("category", "MISMATCH").put("categoryLabel", "Changed")
                .put("baselineOccurrences", 1).put("candidateOccurrences", 1);

        String content = Files.readString(
                new MigrationHtmlRenderer().render(report, out), StandardCharsets.UTF_8);

        assertThat(tagsWithAttr(content, "div", "data-section", "case-results")).hasSize(1);
        assertThat(content).contains("data-case-result-layer=\"independent\"");
        assertThat(tagsWithAttr(content, "tr", "data-case-result", "pass")).hasSize(1);
        assertThat(content).contains("data-result-class=\"MISMATCH\"");
        assertThat(content).contains("TDD|LoginTest|deposit|");
        assertThat(content).contains("Case results").contains("test outcome layer");
    }

    @Test
    @DisplayName("单轮报告：用例结果汇总仍显示，跨轮结果 diff 不显示")
    void singleRoundHidesCaseResultDiffs() throws IOException {
        ObjectNode report = report("{\"amount\":100}");
        // 单轮：只有基线采到记录（候选侧为空），avoid 双空时模板无 onlySide 可渲染
        ((ObjectNode) report.path("evidence").path("runs").path("candidate")).put("records", 0);
        ObjectNode cr = report.putObject("caseResults");
        cr.putObject("baseline").put("total", 1).put("pass", 1);
        cr.putObject("candidate");
        cr.putObject("diffs");
        report.putArray("caseResultDiffs").addObject().put("caseKey", "should-not-render")
                .put("category", "MISMATCH");

        String content = Files.readString(
                new MigrationHtmlRenderer().render(report, out), StandardCharsets.UTF_8);

        assertThat(tagsWithAttr(content, "div", "data-section", "case-results")).hasSize(1);
        assertThat(content).contains("Single round: no cross-round case result comparison.");
        assertThat(content).doesNotContain("data-result-class=");
        assertThat(content).doesNotContain("should-not-render");
    }

    @Test
    @DisplayName("case 优先、结果挂在对应 endpoint 下：每个 API 调用对照 BASELINE/CANDIDATE 并紧随其逐字段对比结果")
    void rendersCaseFirstComparisonItems() throws IOException {
        ObjectNode report = report("{\"amount\":100}");
        ArrayNode apis = (ArrayNode) report.get("apis");
        apis.removeAll();
        ObjectNode equalApi = apis.addObject();
        equalApi.put("caseId", "C1").put("logicalCaseKey", "C1")
                .put("method", "GET").put("basePath", "").put("endpoint", "/api/compare/equal")
                .put("occurrenceIndex", 0).put("verdict", "EQUAL");
        equalApi.putArray("diffs");
        equalApi.putObject("baseline").putObject("response").put("responseCode", 200);
        equalApi.putObject("candidate").putObject("response").put("responseCode", 200);
        for (String endpoint : new String[] {"/api/compare/equal", "/api/compare/redact"}) {
            ObjectNode api = apis.addObject();
            api.put("caseId", "C1").put("logicalCaseKey", "C1")
                    .put("method", "GET").put("basePath", "").put("endpoint", endpoint)
                    .put("occurrenceIndex", 0).put("verdict", "FAIL");
            ArrayNode diffs = api.putArray("diffs");
            ObjectNode diff = diffs.addObject();
            diff.put("path", "response.headers.date").put("type", "FIELD_MISMATCH")
                    .put("level", "ERROR").put("diffClass", "MISMATCH")
                    .put("policySource", "GLOBAL")
                    .put("baseline", "Fri, 25 Dec 2026 10:28:57 GMT")
                    .put("candidate", "Fri, 25 Dec 2026 10:31:11 GMT");
            if ("/api/compare/equal".equals(endpoint)) {
                diffs.addObject()
                        .put("path", "response.body.orderNumber").put("type", "IGNORED")
                        .put("level", "IGNORE").put("diffClass", "IGNORED")
                        .put("policySource", "CODE")
                        .put("baseline", "A-1").put("candidate", "B-2");
            }
        }

        String content = Files.readString(
                new MigrationHtmlRenderer().render(report, out), StandardCharsets.UTF_8);

        assertThat(tagsWithAttr(content, "div", "data-section", "case-comparisons")).hasSize(1);
        // 3 个 API 同属一个 case：主视图按 case 分组，不按 endpoint 拆分。
        assertThat(tagsWithAttr(content, "section", "data-case", "C1")).hasSize(1);
        assertThat(content).contains("GET /api/compare/equal").contains("GET /api/compare/redact");
        assertThat(content).contains("<details class=\"case-card\" open>");
        assertThat(content).contains("<th>Field</th><th>BASELINE</th><th>CANDIDATE</th>");
        assertThat(content).contains("<th>Status</th><th>Path</th><th>Field</th>"
                + "<th>BASELINE</th><th>CANDIDATE</th>");
        assertThat(content).contains("<table class=\"tbl field-tbl\">");
        assertThat(content).contains("<link rel=\"stylesheet\" href=\"assets/migration-report.css\"/>");
        assertThat(Files.readString(out.resolve("assets/migration-report.css"), StandardCharsets.UTF_8))
                .contains(".case-items { table-layout:fixed; border-collapse:collapse; min-width:680px; }");
        assertThat(content.replaceAll("\\s+", " "))
                .contains("<tr class=\"st-SAME\"> <td class=\"name\">code</td> "
                        + "<td class=\"val\">200</td> <td class=\"val cand\">200</td>");
        assertThat(content).doesNotContain("API results").contains("Comparison results");
        // 3 个 endpoint 各有自己的 BASELINE/CANDIDATE 表与紧随其后的对比结果表，不再是 case 底部一张合并表。
        assertThat(tagsWithAttr(content, "div", "data-call-endpoint", "GET /api/compare/equal")).hasSize(2);
        assertThat(tagsWithAttr(content, "div", "data-call-endpoint", "GET /api/compare/redact")).hasSize(1);
        assertThat(countOf(content, "<table class=\"tbl compact case-items\">")).isEqualTo(3);
        // 精确值口径：无 Dynamic 中间态；非忽略值差异入 MISMATCH，用户忽略字段只以字段名清单展示
        assertThat(tagsWithAttr(content, "tr", "data-diff-status", "VOLATILE")).isEmpty();
        assertThat(tagsWithAttr(content, "tr", "data-diff-status", "IGNORED")).isEmpty();
        assertThat(tagsWithAttr(content, "tr", "data-diff-status", "BLOCKING")).hasSize(2);
        assertThat(tagsWithAttr(content, "tr", "data-diff-status", "EQUAL")).isEmpty();
        assertThat(tagsWithAttr(content, "div", "data-section", "case-ignored-fields")).hasSize(1);
        assertThat(content).contains("response.body.orderNumber · CODE")
                .doesNotContain("Dynamic values")
                .doesNotContain("<span class=\"flag warn\">Ignored</span>");

        // 每条对比结果行归属其所属 endpoint 调用块：位于该调用头之后，且在下一个调用头之前。
        Matcher diffRows = Pattern.compile("<tr\\b[^>]*data-diff-endpoint=\"([^\"]+)\"[^>]*>",
                Pattern.CASE_INSENSITIVE).matcher(content);
        int checked = 0;
        while (diffRows.find()) {
            String endpoint = diffRows.group(1);
            int pos = diffRows.start();
            int call = content.lastIndexOf("data-call-endpoint=\"" + endpoint + "\"", pos);
            assertThat(call).isPositive();
            int blockStart = content.indexOf('>', call) + 1;
            assertThat(content.substring(blockStart, pos)).doesNotContain("data-call-endpoint=");
            checked++;
        }
        // 不展示 Match / Ignored 行，只保留 Mismatch / Missing / Extra 对比结果行
        assertThat(checked).isEqualTo(2);
    }

    @Test
    @DisplayName("主视图一级为类名，二级为方法名，其后才是该用例使用的 endpoint")
    void rendersClassNameBeforeCaseName() throws IOException {
        ObjectNode report = report("{\"amount\":100}");
        ArrayNode apis = (ArrayNode) report.get("apis");
        apis.removeAll();
        ObjectNode api = apis.addObject();
        api.put("caseId", "EqualE2ETest#equalResponses").put("logicalCaseKey", "EqualE2ETest#equalResponses")
                .put("method", "GET").put("basePath", "").put("endpoint", "/api/compare/equal")
                .put("occurrenceIndex", 0).put("verdict", "EQUAL");
        api.putArray("diffs");
        api.putObject("baseline").putObject("response").put("responseCode", 200);
        api.putObject("candidate").putObject("response").put("responseCode", 200);

        String content = Files.readString(
                new MigrationHtmlRenderer().render(report, out), StandardCharsets.UTF_8);
        int classHeader = content.indexOf("<summary class=\"class-hd\">");
        int methodHeader = content.indexOf("<summary class=\"case-hd\">");
        int endpoint = content.indexOf("data-call-endpoint=\"GET /api/compare/equal\"");

        assertThat(classHeader).isPositive();
        assertThat(methodHeader).isGreaterThan(classHeader);
        assertThat(endpoint).isGreaterThan(methodHeader);
        String classSummary = content.substring(classHeader, content.indexOf("</summary>", classHeader));
        String methodSummary = content.substring(methodHeader, content.indexOf("</summary>", methodHeader));
        assertThat(classSummary).contains("<span class=\"cclass\">EqualE2ETest</span>")
                .doesNotContain("equalResponses");
        assertThat(methodSummary).contains("<span class=\"cname\">equalResponses</span>")
                .doesNotContain("EqualE2ETest");
    }

    @Test
    @DisplayName("同类多方法、多类分组：每个方法下逐 endpoint 展示 BASELINE/CANDIDATE 表格与紧随其后的对比结果")
    void rendersClassThenMethodThenEndpointHierarchy() throws IOException {
        ObjectNode report = report("{\"amount\":100}");
        ArrayNode apis = (ArrayNode) report.get("apis");
        apis.removeAll();
        appendApi(apis, "EqualE2ETest#equalResponses", "GET", "/api/first", "EQUAL", "", "", "", "");
        appendApi(apis, "EqualE2ETest#equalResponses", "POST", "/api/second", "FAIL", "response.body.b", "FIELD_MISMATCH", "100", "120");
        appendApi(apis, "EqualE2ETest#anotherMethod", "GET", "/api/third", "EQUAL", "", "", "", "");
        appendApi(apis, "MigrationE2ETest#redactedFields", "GET", "/api/fourth", "EQUAL", "", "", "", "");

        String content = Files.readString(
                new MigrationHtmlRenderer().render(report, out), StandardCharsets.UTF_8);

        assertThat(tagsWithAttr(content, "section", "data-class-name", "EqualE2ETest")).hasSize(1);
        assertThat(tagsWithAttr(content, "section", "data-class-name", "MigrationE2ETest")).hasSize(1);
        assertThat(tagsWithAttr(content, "section", "data-case", "EqualE2ETest#equalResponses")).hasSize(1);
        assertThat(tagsWithAttr(content, "section", "data-case", "EqualE2ETest#anotherMethod")).hasSize(1);
        assertThat(tagsWithAttr(content, "section", "data-case", "MigrationE2ETest#redactedFields")).hasSize(1);
        assertThat(tagsWithAttr(content, "div", "data-call-endpoint", "GET /api/first")).hasSize(1);
        assertThat(tagsWithAttr(content, "div", "data-call-endpoint", "POST /api/second")).hasSize(1);
        assertThat(tagsWithAttr(content, "div", "data-call-endpoint", "GET /api/third")).hasSize(1);
        assertThat(tagsWithAttr(content, "div", "data-call-endpoint", "GET /api/fourth")).hasSize(1);
        assertThat(countOf(content, "<table class=\"tbl compact case-items\">")).isEqualTo(4);
        assertThat(tagsWithAttr(content, "tr", "data-diff-status", "BLOCKING")).hasSize(1);
        assertThat(tagsWithAttr(content, "tr", "data-diff-endpoint", "POST /api/second")).hasSize(1);
    }

    private static void appendApi(ArrayNode apis, String caseId, String method, String endpoint, String verdict,
                                  String path, String diffType, String baseline, String candidate) {
        ObjectNode api = apis.addObject();
        api.put("caseId", caseId).put("logicalCaseKey", caseId)
                .put("method", method).put("basePath", "").put("endpoint", endpoint)
                .put("occurrenceIndex", 0).put("verdict", verdict);
        if (!path.isEmpty()) {
            ObjectNode diff = api.putArray("diffs").addObject();
            diff.put("path", path).put("type", diffType).put("level", "ERROR")
                    .put("baseline", baseline).put("candidate", candidate);
        } else {
            api.putArray("diffs");
        }
        api.putObject("baseline").putObject("response").put("responseCode", 200);
        api.putObject("candidate").putObject("response").put("responseCode", 200);
    }

    @Test
    @DisplayName("缺少字段与多字段分别成态，absent 单元格有视觉区分")
    void rendersMissingAndExtraFieldStatuses() throws IOException {
        ObjectNode report = report("{\"amount\":100}");
        ArrayNode apis = (ArrayNode) report.get("apis");
        apis.removeAll();
        ObjectNode api = apis.addObject();
        api.put("caseId", "C1").put("logicalCaseKey", "C1")
                .put("method", "GET").put("basePath", "").put("endpoint", "/api/compare/fields")
                .put("occurrenceIndex", 0).put("verdict", "FAIL");
        ArrayNode diffs = api.putArray("diffs");
        ObjectNode missing = diffs.addObject();
        missing.put("path", "response.body.legacyId").put("type", "FIELD_MISSING")
                .put("level", "ERROR").put("diffClass", "MISMATCH").put("policySource", "GLOBAL")
                .put("baseline", "1001").put("candidate", "absent");
        ObjectNode extra = diffs.addObject();
        extra.put("path", "response.body.newId").put("type", "FIELD_EXTRA")
                .put("level", "ERROR").put("diffClass", "MISMATCH").put("policySource", "GLOBAL")
                .put("baseline", "absent").put("candidate", "2002");

        String content = Files.readString(
                new MigrationHtmlRenderer().render(report, out), StandardCharsets.UTF_8);

        assertThat(tagsWithAttr(content, "tr", "data-diff-status", "MISSING")).hasSize(1);
        assertThat(tagsWithAttr(content, "tr", "data-diff-status", "EXTRA")).hasSize(1);
        assertThat(content).contains("Missing field").contains("Extra field")
                .contains("data-diff-type=\"FIELD_MISSING\"")
                .contains("data-diff-type=\"FIELD_EXTRA\"")
                .contains("<td class=\"absent\">absent</td>");
        assertThat(tagsWithAttr(content, "section", "data-case", "C1")).hasSize(1);
        assertThat(content).contains("<span class=\"flag bad\">2 mismatches</span>");
    }

    @Test
    @DisplayName("Cucumber 对齐三级页面：class 页列用例、case 页列每个 endpoint 的 BASELINE/CANDIDATE 与对比结果")
    void rendersClassAndCasePagesWithManifest() throws IOException {
        ObjectNode report = report("{\"amount\":100}");
        ArrayNode apis = (ArrayNode) report.get("apis");
        apis.removeAll();
        appendApi(apis, "EqualE2ETest#equalResponses", "GET", "/api/equal", "EQUAL", "", "", "", "");
        appendApi(apis, "EqualE2ETest#equalResponses", "POST", "/api/echo", "FAIL",
                "response.body.amount", "FIELD_MISMATCH", "100", "120");
        appendApi(apis, "DiffE2ETest#detectsDrift", "GET", "/api/body-diff", "EQUAL", "", "", "", "");

        new MigrationHtmlRenderer().renderPages(report, out, "index.html");

        Path classIndex = out.resolve("class-index.json");
        assertThat(classIndex).exists();
        JsonNode manifest = MAPPER.readTree(classIndex.toFile());
        assertThat(manifest.path("classes")).hasSize(2);
        String equalClassPage = manifest.path("classes").get(0).path("pageHref").asText();
        String diffClassPage = manifest.path("classes").get(1).path("pageHref").asText();
        assertThat(equalClassPage).startsWith("class-").endsWith(".html");
        assertThat(diffClassPage).startsWith("class-").endsWith(".html");
        // index 用 blockingApis（失败 API 数）与 blocking（逐字段差异数）分别展示，避免口径冲突
        JsonNode equalEntry = manifest.path("classes").get(0);
        assertThat(equalEntry.path("cases").asInt()).isEqualTo(1);
        assertThat(equalEntry.path("outcomeAvailable").asBoolean()).isFalse();
        assertThat(equalEntry.path("passedCases").asInt()).isZero();
        assertThat(equalEntry.path("failedCases").asInt()).isZero();
        assertThat(equalEntry.path("passPct").asInt()).isZero();
        assertThat(equalEntry.path("blockingApis").asInt()).isEqualTo(1);
        assertThat(equalEntry.path("blocking").asInt()).isEqualTo(1);
        assertThat(equalEntry.path("mismatch").asInt()).isEqualTo(1);
        JsonNode diffEntry = manifest.path("classes").get(1);
        assertThat(diffEntry.path("outcomeAvailable").asBoolean()).isFalse();
        assertThat(diffEntry.path("passedCases").asInt()).isZero();
        assertThat(diffEntry.path("failedCases").asInt()).isZero();
        assertThat(diffEntry.path("passPct").asInt()).isZero();
        assertThat(diffEntry.path("blockingApis").asInt()).isEqualTo(0);
        assertThat(diffEntry.path("equal").asInt()).isEqualTo(1);

        String classHtml = Files.readString(out.resolve(equalClassPage), StandardCharsets.UTF_8);
        assertThat(classHtml)
                .contains("data-section=\"api-class-header\"")
                .contains("data-section=\"api-class-cases\"")
                .contains("EqualE2ETest")
                .contains("equalResponses")
                .contains("<div class=\"label\">Mismatch</div>")
                .contains("<div class=\"label\">Missing field</div>")
                .contains("<div class=\"label\">Extra field</div>")
                .contains("<div class=\"label\">Ignored fields</div>")
                .doesNotContain(">Match<")
                .contains("assets/migration-report.css")
                .doesNotContain("<th>Endpoints</th>")
                .doesNotContain("Full migration comparison report →");
        assertThat(classHtml).contains("case-");
        String diffClassHtml = Files.readString(out.resolve(diffClassPage), StandardCharsets.UTF_8);
        assertThat(diffClassHtml).contains("DiffE2ETest").contains("detectsDrift");

        Matcher caseLink = Pattern.compile("href=\"(case-[^\"]+\\.html)\"").matcher(classHtml);
        assertThat(caseLink.find()).isTrue();
        String caseHtml = Files.readString(out.resolve(caseLink.group(1)), StandardCharsets.UTF_8);
        assertThat(caseHtml)
                .contains("data-section=\"api-case-header\"")
                .contains("data-section=\"api-case-endpoints\"")
                .contains("EqualE2ETest")
                .contains("equalResponses")
                .contains("<th>Field</th><th>BASELINE</th><th>CANDIDATE</th>")
                .contains("<th>Status</th><th>Path</th><th>Field</th><th>BASELINE</th><th>CANDIDATE</th>")
                .contains("data-diff-status=\"BLOCKING\"")
                .doesNotContain("Full migration comparison report →")
                .contains("data-diff-endpoint=\"POST /api/echo\"")
                .contains("assets/migration-report.css");
        // 每个 endpoint 独立成一个语义化 section，内含 endpoint 头、API 信息区与对比结果区
        assertThat(tagsWithAttr(caseHtml, "section", "data-call-endpoint", "GET /api/equal")).hasSize(1);
        assertThat(tagsWithAttr(caseHtml, "section", "data-call-endpoint", "POST /api/echo")).hasSize(1);
        assertThat(caseHtml)
                .contains("<header class=\"endpoint-hd\">")
                .contains("class=\"endpoint-api\"")
                .contains("class=\"endpoint-results\"")
                .contains("API information")
                .contains("Comparison results");
        // case 页 KPI 卡片不展示 endpoint 列表，endpoint 信息只出现在下方各自的 section 内
        int headerStart = caseHtml.indexOf("data-section=\"api-case-header\"");
        int endpointsStart = caseHtml.indexOf("data-section=\"api-case-endpoints\"");
        assertThat(headerStart).isPositive();
        assertThat(endpointsStart).isGreaterThan(headerStart);
        assertThat(caseHtml.substring(headerStart, endpointsStart))
                .doesNotContain("/api/equal")
                .doesNotContain("/api/echo");
    }

    @Test
    @DisplayName("对比失败不代表用例失败：passedCases/failedCases 只取真实 runner 状态，与 API 比对结论正交")
    void comparisonFailureDoesNotFailTestCase() throws IOException {
        ObjectNode report = report("{\"amount\":100}");
        ArrayNode apis = (ArrayNode) report.get("apis");
        apis.removeAll();
        appendApi(apis, "DiffE2ETest#runnerPassesWithDiff", "GET", "/api/diff", "FAIL",
                "response.body.amount", "FIELD_MISMATCH", "100", "120");
        appendApi(apis, "DiffE2ETest#runnerFailsWithoutDiff", "GET", "/api/equal", "EQUAL",
                "", "", "", "");
        ObjectNode runsNode = report.putObject("runs");
        runsNode.putObject("baseline").putObject("run").put("records", 2);
        ObjectNode candRun = runsNode.putObject("candidate");
        candRun.putObject("run").put("records", 2);
        ArrayNode candidateCases = candRun.putArray("cases");
        candidateCases.addObject().put("caseId", "DiffE2ETest#runnerPassesWithDiff")
                .put("logicalCaseKey", "DiffE2ETest#runnerPassesWithDiff")
                .put("status", "PASSED").put("statusInferred", false);
        candidateCases.addObject().put("caseId", "DiffE2ETest#runnerFailsWithoutDiff")
                .put("logicalCaseKey", "DiffE2ETest#runnerFailsWithoutDiff")
                .put("status", "FAILED").put("statusInferred", false);

        new MigrationHtmlRenderer().renderPages(report, out, "index.html");

        JsonNode entry = MAPPER.readTree(out.resolve("class-index.json").toFile())
                .path("classes").get(0);
        assertThat(entry.path("outcomeAvailable").asBoolean()).isTrue();
        assertThat(entry.path("passedCases").asInt()).isEqualTo(1);
        assertThat(entry.path("failedCases").asInt()).isEqualTo(1);
        assertThat(entry.path("passPct").asInt()).isEqualTo(50);
        assertThat(entry.path("blockingApis").asInt()).isEqualTo(1);

        String classHtml = Files.readString(out.resolve(entry.path("pageHref").asText()),
                StandardCharsets.UTF_8);
        assertThat(classHtml)
                .contains(">PASSED<")
                .contains(">FAILED<")
                .doesNotContain("data-section=\"runner-outcome-unavailable\"");
        String passingCase = Files.readString(out.resolve("case-DiffE2ETest-runnerPassesWithDiff.html"),
                StandardCharsets.UTF_8);
        assertThat(passingCase)
                .contains("data-section=\"test-result\"")
                .contains(">PASSED<")
                .contains(">Mismatch<");
    }

    @Test
    @DisplayName("L2 TDD 稳定逻辑键归组类名并接上真实 runner 状态")
    void l2TddLogicalKeyGroupsClassNameAndRunnerOutcome() throws IOException {
        ObjectNode report = report("{\"amount\":100}");
        ArrayNode apis = (ArrayNode) report.get("apis");
        apis.removeAll();
        String logical = "TDD|com.example.ApiE2ETest|statusExpectationViolation|";
        appendApi(apis, "20261227-abcdef", "GET", "/api/compare/status-diff", "BLOCKED", "", "", "", "");
        ((ObjectNode) apis.get(0)).put("logicalCaseKey", logical);
        ObjectNode runsNode = report.putObject("runs");
        ObjectNode baseRun = runsNode.putObject("baseline");
        baseRun.putObject("run").put("records", 1);
        baseRun.putArray("cases").addObject()
                .put("caseId", "20261227-abcdef")
                .put("logicalCaseKey", logical)
                .put("status", "SUCCESS")
                .put("statusInferred", false);
        ObjectNode candRun = runsNode.putObject("candidate");
        candRun.putObject("run").put("records", 1);
        candRun.putArray("cases").addObject()
                .put("caseId", "20261227-abcdef")
                .put("logicalCaseKey", logical)
                .put("status", "FAILURE")
                .put("statusInferred", false);

        new MigrationHtmlRenderer().renderPages(report, out, "index.html");

        JsonNode entry = MAPPER.readTree(out.resolve("class-index.json").toFile())
                .path("classes").get(0);
        assertThat(entry.path("className").asText()).isEqualTo("ApiE2ETest");
        assertThat(entry.path("outcomeAvailable").asBoolean()).isTrue();
        assertThat(entry.path("failedCases").asInt()).isEqualTo(1);
        assertThat(entry.path("passedCases").asInt()).isZero();
        assertThat(entry.path("blockedApis").asInt()).isEqualTo(1);
        String classHtml = Files.readString(out.resolve(entry.path("pageHref").asText()),
                StandardCharsets.UTF_8);
        assertThat(classHtml).contains("ApiE2ETest").contains("statusExpectationViolation");
    }

    @Test
    @DisplayName("单轮报告的 statusInferred 推断态不得进入 Test result KPI")
    void singleRoundInferredStatusDoesNotEnterTestResult() throws IOException {
        ObjectNode report = report("{\"amount\":100}");
        report.withObject("detail").withObject("baseline").withArray("cases")
                .addObject().put("caseId", "deposit").put("caseName", "deposit")
                .put("status", "PASSED").put("statusInferred", true);

        new MigrationHtmlRenderer().renderPages(report, out, "index.html");

        JsonNode entry = MAPPER.readTree(out.resolve("class-index.json").toFile())
                .path("classes").get(0);
        assertThat(entry.path("outcomeAvailable").asBoolean()).isFalse();
        String caseHtml = Files.readString(out.resolve("case-deposit.html"), StandardCharsets.UTF_8);
        assertThat(caseHtml)
                .contains("data-section=\"test-result\"")
                .doesNotContain(">PASSED<");
    }

    @Test
    @DisplayName("无真实 runner 结果时：Test result 显式不可用，不用比对结论伪造通过率或失败用例")
    void comparisonResultDoesNotFabricateRunnerOutcome() throws IOException {
        ObjectNode report = report("{\"amount\":100}");
        ObjectNode runsNode = report.putObject("runs");
        runsNode.putObject("baseline").putObject("run").put("records", 1);
        ObjectNode candRun = runsNode.putObject("candidate");
        candRun.putObject("run").put("records", 1);
        candRun.putArray("cases").addObject().put("caseId", "deposit")
                .put("logicalCaseKey", "deposit").put("status", "PASSED")
                .put("statusInferred", true);

        new MigrationHtmlRenderer().renderPages(report, out, "index.html");
        assertThat(MAPPER.readTree(out.resolve("class-index.json").toFile())
                .path("compare").asBoolean()).isTrue();

        JsonNode entry = MAPPER.readTree(out.resolve("class-index.json").toFile())
                .path("classes").get(0);
        assertThat(entry.path("outcomeAvailable").asBoolean()).isFalse();
        assertThat(entry.path("passedCases").asInt()).isZero();
        assertThat(entry.path("failedCases").asInt()).isZero();
        assertThat(entry.path("passPct").asInt()).isZero();

        String classHtml = Files.readString(out.resolve(entry.path("pageHref").asText()),
                StandardCharsets.UTF_8);
        assertThat(classHtml).contains("data-section=\"runner-outcome-unavailable\"");
        String caseHtml = Files.readString(out.resolve("case-deposit.html"), StandardCharsets.UTF_8);
        assertThat(caseHtml)
                .contains("data-section=\"test-result\"")
                .doesNotContain(">PASSED<");
    }

    @Test
    @DisplayName("per-class 补齐统计卡：用例级 Result / Duration / Execution timing，mismatched calls 用调用数而非字段差异数")
    void rendersClassStatisticsWithCaseLevelTiming() throws IOException {
        ObjectNode report = report("{\"amount\":100}");
        ArrayNode apis = (ArrayNode) report.get("apis");
        apis.removeAll();
        appendApi(apis, "StatsE2ETest#passes", "GET", "/api/equal", "EQUAL", "", "", "", "");
        appendApi(apis, "StatsE2ETest#fails", "GET", "/api/diff", "FAIL",
                "response.body.amount", "FIELD_MISMATCH", "100", "120");
        appendApi(apis, "StatsE2ETest#fails", "GET", "/api/extra", "FAIL",
                "response.body.amount", "FIELD_MISMATCH", "100", "120");
        ObjectNode runs = report.putObject("runs");
        ObjectNode base = runs.putObject("baseline");
        base.putObject("run").put("durationMs", 3105).put("records", 3);
        ArrayNode baseCases = base.putArray("cases");
        baseCases.addObject().put("logicalCaseKey", "StatsE2ETest#passes").put("durationMs", 200)
                .put("startedAt", "2026-12-16T10:00:00Z").put("finishedAt", "2026-12-16T10:00:00.200Z");
        baseCases.addObject().put("logicalCaseKey", "StatsE2ETest#fails").put("durationMs", 1500)
                .put("startedAt", "2026-12-16T10:00:01Z").put("finishedAt", "2026-12-16T10:00:02.500Z");
        ObjectNode cand = runs.putObject("candidate");
        cand.putObject("run").put("durationMs", 4278).put("records", 3);
        ArrayNode candCases = cand.putArray("cases");
        candCases.addObject().put("logicalCaseKey", "StatsE2ETest#passes").put("durationMs", 300)
                .put("startedAt", "2026-12-16T10:00:03Z").put("finishedAt", "2026-12-16T10:00:03.300Z");
        candCases.addObject().put("logicalCaseKey", "StatsE2ETest#fails").put("durationMs", 1800)
                .put("startedAt", "2026-12-16T10:00:04Z").put("finishedAt", "2026-12-16T10:00:05.800Z");

        new MigrationHtmlRenderer().renderPages(report, out, "index.html");

        String classHtml = Files.readString(out.resolve("class-StatsE2ETest.html"), StandardCharsets.UTF_8);
        assertThat(classHtml)
                .contains("data-section=\"api-class-stats\"")
                .contains("Result distribution")
                .contains("API comparison")
                .contains("Duration distribution")
                .contains("Execution timing")
                .contains("<span>2 test case(s) · baseline + candidate</span>")
                .contains(">Average / case<")
                .contains(">3.8s</span>")
                .contains(">5.3s</span>")
                .contains("<div class=\"pct\">2 mismatched calls</div>")
                .doesNotContain(">Match<");
        String caseHtml = Files.readString(out.resolve("case-StatsE2ETest-fails.html"), StandardCharsets.UTF_8);
        assertThat(caseHtml)
                .doesNotContain("data-section=\"api-case-stats\"")
                .contains("in this test case · 2 mismatched calls")
                .doesNotContain("in this test case · 3 mismatched calls");
    }

    @Test
    @DisplayName("单轮 API 测试（compare=false）同样生成 class/case 三级页，只展示单边请求/响应与用例状态")
    void rendersSingleRoundPagesWithoutComparisonCategories() throws IOException {
        ObjectNode report = report("{\"amount\":100}");
        report.put("mode", "SINGLE");
        ((ObjectNode) report.path("evidence").path("runs")).remove("candidate");
        ObjectNode baselineSide = report.putObject("runs").putObject("baseline");
        addRunSide(baselineSide, 200, "0", "run-single-111");
        ObjectNode caseNode = (ObjectNode) baselineSide.withArray("cases").get(0);
        caseNode.put("scenario", "LoginTest#deposit");
        // 单轮不存在 diff：基线侧请求/响应仍完整保留在 apis[0].baseline
        ((ArrayNode) report.path("apis").get(0).path("diffs")).removeAll();

        new MigrationHtmlRenderer().renderPages(report, out, "index.html");

        JsonNode manifest = MAPPER.readTree(out.resolve("class-index.json").toFile());
        assertThat(manifest.path("compare").asBoolean(true)).isFalse();
        assertThat(manifest.path("singleRound").asBoolean(false)).isTrue();
        assertThat(manifest.path("classes")).hasSize(1);
        JsonNode entry = manifest.path("classes").get(0);
        assertThat(entry.path("className").asText()).isEqualTo("LoginTest");
        assertThat(entry.path("cases").asInt()).isEqualTo(1);
        assertThat(entry.path("passedCases").asInt()).isEqualTo(1);
        assertThat(entry.path("blocking").asInt()).isZero();
        assertThat(entry.path("ignored").asInt()).isZero();

        String classHtml = Files.readString(out.resolve(entry.path("pageHref").asText()),
                StandardCharsets.UTF_8);
        assertThat(classHtml)
                .contains("API Test Report")
                .contains("data-section=\"single-round-kpis\"")
                .contains("data-section=\"single-round-cases\"")
                .contains("LoginTest")
                .contains("deposit")
                .contains("Passed")
                .doesNotContain("BASELINE")
                .doesNotContain("CANDIDATE")
                .doesNotContain("Mismatch")
                .doesNotContain("Ignored")
                .doesNotContain("Incomplete");
        Matcher caseLink = Pattern.compile("href=\"(case-[^\"]+\\.html)\"").matcher(classHtml);
        assertThat(caseLink.find()).isTrue();
        String caseHtml = Files.readString(out.resolve(caseLink.group(1)), StandardCharsets.UTF_8);
        assertThat(caseHtml)
                .contains("API Test Report")
                .contains("data-section=\"single-round-kpis\"")
                .contains("data-section=\"single-round-call\"")
                .contains("POST /api/orders/1001")
                .contains("single-field-tbl")
                .contains("Accept")
                .contains("application/json")
                .doesNotContain("BASELINE")
                .doesNotContain("CANDIDATE")
                .doesNotContain("Mismatch")
                .doesNotContain("Ignored")
                .doesNotContain("Incomplete");
    }

    @Test
    @DisplayName("主报告/class/case 统一四类字段分类且不展示 Match 与 Incomplete evidence")
    void fourCategoriesAreUnifiedAcrossComparePagesWithoutMatch() throws IOException {
        ObjectNode report = report("{\"amount\":100}");
        ArrayNode apis = (ArrayNode) report.get("apis");
        apis.removeAll();
        ObjectNode api = apis.addObject();
        api.put("caseId", "UnifiedTest#allCategories").put("logicalCaseKey", "UnifiedTest#allCategories")
                .put("method", "GET").put("basePath", "").put("endpoint", "/api/compare/all")
                .put("occurrenceIndex", 0).put("verdict", "FAIL");
        ArrayNode diffs = api.putArray("diffs");
        diffs.addObject().put("path", "response.body.amount").put("type", "FIELD_MISMATCH")
                .put("level", "ERROR").put("diffClass", "MISMATCH").put("baseline", "100").put("candidate", "120");
        diffs.addObject().put("path", "response.body.legacyId").put("type", "FIELD_MISSING")
                .put("level", "ERROR").put("diffClass", "MISMATCH").put("baseline", "1001").put("candidate", "absent");
        diffs.addObject().put("path", "response.body.newId").put("type", "FIELD_EXTRA")
                .put("level", "ERROR").put("diffClass", "MISMATCH").put("baseline", "absent").put("candidate", "2002");
        diffs.addObject().put("path", "response.headers.date").put("type", "IGNORED")
                .put("level", "IGNORE").put("diffClass", "IGNORED").put("policySource", "GLOBAL");
        api.putObject("baseline").putObject("response").put("responseCode", 200);
        api.putObject("candidate").putObject("response").put("responseCode", 200);

        MigrationHtmlRenderer renderer = new MigrationHtmlRenderer();
        Path mainHtml = renderer.render(report, out);
        renderer.renderPages(report, out, "index.html");
        JsonNode manifest = MAPPER.readTree(out.resolve("class-index.json").toFile());
        String classHtml = Files.readString(
                out.resolve(manifest.path("classes").get(0).path("pageHref").asText()), StandardCharsets.UTF_8);
        Matcher caseLink = Pattern.compile("href=\"(case-[^\"]+\\.html)\"").matcher(classHtml);
        assertThat(caseLink.find()).isTrue();
        String caseHtml = Files.readString(out.resolve(caseLink.group(1)), StandardCharsets.UTF_8);

        for (String page : List.of(
                Files.readString(mainHtml, StandardCharsets.UTF_8), classHtml, caseHtml)) {
            assertThat(page)
                    .contains("<div class=\"label\">Mismatch</div>")
                    .contains("<div class=\"label\">Missing field</div>")
                    .contains("<div class=\"label\">Extra field</div>")
                    .contains("<div class=\"label\">Ignored fields</div>")
                    .doesNotContain(">Match<")
                    .doesNotContain(">Match</")
                    .doesNotContain("Incomplete evidence")
                    .doesNotContain("Dynamic")
                    .doesNotContain("has-warn")
                    .doesNotContain("col-vol");
        }
        assertThat(tagsWithAttr(Files.readString(mainHtml, StandardCharsets.UTF_8),
                "section", "data-diff-class", "MISSING")).hasSize(1);
        assertThat(tagsWithAttr(Files.readString(mainHtml, StandardCharsets.UTF_8),
                "section", "data-diff-class", "EXTRA")).hasSize(1);
    }

    @Test
    @DisplayName("endpoint API 表内 JSON 左右分栏与 Field/BASELINE/CANDIDATE 列分界对齐")
    void jsonPairColumnsAlignWithTableColumns() throws IOException {
        Path mainHtml = new MigrationHtmlRenderer().render(report("{\"amount\":100}"), out);
        String html = Files.readString(mainHtml, StandardCharsets.UTF_8);
        String css = Files.readString(out.resolve("assets/migration-report.css"), StandardCharsets.UTF_8);

        assertThat(html).contains("<colgroup><col class=\"f-name\"/><col/><col/></colgroup>");
        assertThat(css)
                .contains(".field-tbl col.f-name { width:180px; }")
                .contains(".jsonpair { display:grid; grid-template-columns:180px minmax(0,1fr) minmax(0,1fr); }")
                .contains(".jsonpair > .jp { grid-column:2;")
                .contains(".jsonpair > .jp + .jp { grid-column:3;")
                .contains(".jsonpair { grid-template-columns:110px minmax(0,1fr) minmax(0,1fr); }");
    }

    private static void addRunSide(ObjectNode side, int code, String captureError, String runId) {
        ObjectNode run = side.putObject("run");
        run.put("runId", runId).put("role", "baseline").put("records", 1)
                .put("captureError", 0).put("snapshotComplete", true);
        ObjectNode item = side.putArray("cases").addObject();
        item.put("caseId", "deposit").put("scenario", "deposit").put("status", "PASSED");
        ObjectNode api = item.putArray("apis").addObject();
        api.put("method", "POST").put("endpoint", "/orders/1001")
                .put("responseCode", code).put("status", "OK")
                .put("captureError", captureError).put("elapsedMs", 12);
    }

    private static int countOf(String html, String token) {
        int count = 0;
        int pos = 0;
        while ((pos = html.indexOf(token, pos)) >= 0) {
            count++;
            pos += token.length();
        }
        return count;
    }

    /** 轻量结构化 DOM 读取：按标签 + data 属性取开标签，避免新增解析依赖。 */
    private static List<String> tagsWithAttr(String html, String tag, String attr, String value) {
        Pattern pattern = Pattern.compile("<" + Pattern.quote(tag) + "\\b(?=[^>]*"
                + Pattern.quote(attr) + "=\"" + Pattern.quote(value) + "\")[^>]*>",
                Pattern.CASE_INSENSITIVE);
        Matcher matcher = pattern.matcher(html);
        List<String> found = new ArrayList<>();
        while (matcher.find()) {
            found.add(matcher.group());
        }
        return found;
    }

    private static String attribute(String tag, String name) {
        Matcher matcher = Pattern.compile(Pattern.quote(name) + "=\"([^\"]*)\"").matcher(tag);
        return matcher.find() ? matcher.group(1) : null;
    }

    /** 按 data-diff-class 取一个清单 section 的完整内容，用于校验条目归属。 */
    private static String sectionBody(String html, String diffClass) {
        Pattern pattern = Pattern.compile(
                "<section\\b(?=[^>]*data-diff-class=\"" + Pattern.quote(diffClass) + "\")[^>]*>.*?</section>",
                Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
        Matcher matcher = pattern.matcher(html);
        return matcher.find() ? matcher.group() : "";
    }
}