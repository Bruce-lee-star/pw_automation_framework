package com.hsbc.cmb.hk.dbb.automation.framework.report.migration;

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
    @DisplayName("HTML 走框架模板栈：链接 report-v2.css 并拷贝 assets，页面只保留 结论带 / 两轮带 / case 卡")
    void rendersThroughFrameworkTemplateStack() throws IOException {
        Path html = new MigrationHtmlRenderer().render(report("{\"amount\":100}"), out);

        assertThat(html).exists();
        String content = Files.readString(html, StandardCharsets.UTF_8);
        assertThat(content)
                .contains("<link rel=\"stylesheet\" href=\"assets/report-v2.css\"/>")
                .contains("<div class=\"topbar\">")
                .contains("class=\"kpis\"")
                .contains("class=\"card\"")
                .contains("class=\"api r-")
                .contains("class=\"case-row")
                .contains("aria-label=\"Filter by verdict\"");
        assertThat(out.resolve("assets/report-v2.css")).exists();
        assertThat(out.resolve("assets/favicon.svg")).exists();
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
                .contains("Blocking drift")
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
                .doesNotContain("Blocking");
    }
}