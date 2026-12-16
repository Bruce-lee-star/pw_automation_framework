package com.hsbc.cmb.hk.dbb.automation.framework.report.migration;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hsbc.cmb.hk.dbb.automation.framework.report.render.StaticAssets;
import freemarker.template.Configuration;
import freemarker.template.Template;
import freemarker.template.TemplateException;
import freemarker.template.TemplateExceptionHandler;

import java.io.IOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 报告 JSON → {@code migration-report.html}，走框架既有 FreeMarker 模板栈。
 *
 * <p>与 {@code index} / {@code feature} 报告同源：模板 {@code templates/migration-report.ftl}，
 * 样式 {@code assets/report-v2.css}（由 {@link StaticAssets#copyAssets(Path)} 拷到输出目录），
 * 构件复用 {@code .topbar/.kpis/.kpi/.card/.tbl/.badge}，因此本地打开时与总览页同一观感。
 * 与 {@code email-report} 不同——那份模板刻意内联全部样式（邮件客户端不加载外部 CSS），
 * 迁移报告是本地/CI 产物，不需要这层限制。</p>
 *
 * <p>安全：动态文本由模板内的 {@code ?html} 转义；不输出覆盖来源、不输出未脱敏内容
 * （快照已在 sink 侧过 {@code ScrubGate}）。</p>
 */
public final class MigrationHtmlRenderer {

    public static final String TEMPLATE_NAME = "migration-report.ftl";
    public static final String FILE_NAME = "migration-report.html";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final Configuration FREEMARKER = new Configuration(Configuration.VERSION_2_3_34);

    static {
        FREEMARKER.setClassLoaderForTemplateLoading(
                MigrationHtmlRenderer.class.getClassLoader(), "templates/");
        FREEMARKER.setDefaultEncoding(StandardCharsets.UTF_8.name());
        FREEMARKER.setLogTemplateExceptions(false);
        FREEMARKER.setLocale(Locale.ROOT);
        FREEMARKER.setTemplateExceptionHandler(TemplateExceptionHandler.RETHROW_HANDLER);
    }

    /**
     * 渲染并落盘。
     *
     * @param report 比对报告根节点（见 {@link MigrationComparator}）
     * @param outDir 报告输出目录；同时是 {@code assets/} 的落点
     * @return 生成的 HTML 路径
     */
    public Path render(JsonNode report, Path outDir) throws IOException {
        Path html = outDir.resolve(FILE_NAME);
        Map<String, Object> model = model(report);
        try (Writer writer = Files.newBufferedWriter(html, StandardCharsets.UTF_8)) {
            Template template = FREEMARKER.getTemplate(TEMPLATE_NAME);
            template.process(model, writer);
        } catch (TemplateException e) {
            throw new IOException("failed to render migration report", e);
        }
        StaticAssets.copyAssets(outDir);
        return html;
    }

    private Map<String, Object> model(JsonNode report) throws IOException {
        JsonNode evidence = report.path("evidence");
        Map<String, Object> model = new LinkedHashMap<>();
        model.put("title", "API Migration Report");
        model.put("schemaVersion", text(report, "schemaVersion"));
        model.put("generatedAt", text(report, "generatedAt"));
        model.put("mode", text(report, "mode"));
        model.put("keyMode", text(report.path("effective"), "keyMode"));
        model.put("configFingerprint", shortFingerprint(text(report, "configFingerprint")));
        model.put("baselineRun", runView(evidence.path("runs").path("baseline")));
        model.put("candidateRun", runView(evidence.path("runs").path("candidate")));
        model.put("hosts", hostsView(evidence.path("hosts")));
        model.put("captureError", evidence.path("captureError").asLong(0));
        model.put("snapshotComplete", evidence.path("snapshotComplete").asBoolean(false));
        model.put("reasons", stringList(evidence.path("inconclusiveReasons")));
        model.put("summary", summaryView(report.path("summary")));
        model.put("apis", apiViews(report.path("apis")));
        // 3.0 报告带 runs（run + cases）；2.x 报告只有 evidence.runs（扁平元信息），
        // 这里降级渲染跑批事实、case 段留空，保证旧报告也能打开而不是报错。
        JsonNode runs = report.path("runs");
        if (runs.isMissingNode() || runs.isEmpty()) {
            runs = evidence.path("runs");
        }
        model.put("detail", detailView(runs));
        return model;
    }

    /** 3.0 报告正文的两轮明细：每轮 run 头 + case 列表（每个 case 带自己的 API 执行表）。 */
    private Map<String, Object> detailView(JsonNode runs) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("baseline", roundView(runs.path("baseline")));
        view.put("candidate", roundView(runs.path("candidate")));
        return view;
    }

    private Map<String, Object> roundView(JsonNode side) {
        JsonNode run = side.has("run") ? side.path("run") : side;
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("runId", run.path("runId").asText("unknown"));
        view.put("role", run.path("role").asText(""));
        view.put("host", run.path("host").asText(""));
        view.put("startedAt", run.path("startedAt").asText(""));
        view.put("finishedAt", run.path("finishedAt").asText(""));
        view.put("durationMs", run.path("durationMs").asLong(0));
        view.put("duration", humanDuration(run.path("durationMs").asLong(0)));
        view.put("records", run.path("records").asLong(0));
        view.put("captureError", run.path("captureError").asLong(0));
        view.put("snapshotComplete", run.path("snapshotComplete").asBoolean(true));
        view.put("caseSource", run.path("caseSource").asText("EVIDENCE"));
        List<Map<String, Object>> cases = new ArrayList<>();
        int apiTotal = 0;
        int slowest = 0;
        long wallTotal = 0;
        for (JsonNode c : side.path("cases")) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("caseId", c.path("caseId").asText("-"));
            item.put("feature", c.path("feature").asText(""));
            item.put("scenario", c.path("scenario").asText(""));
            item.put("status", statusOf(c.path("status").asText("")));
            item.put("startedAt", c.path("startedAt").asText(""));
            item.put("finishedAt", c.path("finishedAt").asText(""));
            item.put("durationMs", c.path("durationMs").asLong(0));
            item.put("duration", humanDuration(c.path("durationMs").asLong(0)));
            List<Map<String, Object>> apis = new ArrayList<>();
            for (JsonNode a : c.path("apis")) {
                long elapsed = a.path("elapsedMs").asLong(0);
                slowest = (int) Math.max(slowest, elapsed);
                wallTotal += elapsed;
                Map<String, Object> api = new LinkedHashMap<>();
                api.put("order", a.path("order").asLong(0));
                api.put("method", a.path("method").asText(""));
                api.put("basePath", a.path("basePath").asText(""));
                api.put("endpoint", a.path("endpoint").asText(""));
                api.put("url", a.path("url").asText(""));
                api.put("startedAt", a.path("startedAt").asText(""));
                api.put("finishedAt", a.path("finishedAt").asText(""));
                api.put("elapsedMs", elapsed);
                api.put("responseCode", a.path("responseCode").asInt(0));
                api.put("status", a.path("status").asText(""));
                api.put("responseBytes", a.path("responseBytes").asLong(0));
                api.put("requestBytes", a.path("requestBytes").asLong(0));
                api.put("captureError", a.path("captureError").asText(""));
                apis.add(api);
            }
            apiTotal += apis.size();
            item.put("apis", apis);
            item.put("apiCount", apis.size());
            cases.add(item);
        }
        view.put("cases", cases);
        view.put("caseCount", cases.size());
        view.put("apiCount", apiTotal);
        view.put("apiWallMs", wallTotal);
        view.put("apiWall", humanDuration(wallTotal));
        view.put("slowestMs", slowest);
        return view;
    }

    /** 耗时差：{@code +18 ms} / {@code -4 ms} / {@code =}；两侧缺一侧给 {@code -}。 */
    private static String delta(long baseMs, long candMs, boolean both) {
        if (!both) {
            return "-";
        }
        long diff = candMs - baseMs;
        if (diff == 0) {
            return "=";
        }
        return (diff > 0 ? "+" : "") + diff + " ms";
    }

    private static String statusOf(String raw) {
        String value = raw == null ? "" : raw.trim();
        if (value.isEmpty()) {
            return "UNKNOWN";
        }
        return value.toUpperCase(Locale.ROOT);
    }

    /** 毫秒 → 人读时长：{@code 1.42 s} / {@code 2 m 05 s} / {@code 320 ms}。 */
    private static String humanDuration(long millis) {
        if (millis <= 0) {
            return "-";
        }
        if (millis < 1000) {
            return millis + " ms";
        }
        if (millis < 60_000) {
            return String.format(Locale.ROOT, "%.2f s", millis / 1000.0);
        }
        long minutes = millis / 60_000;
        long seconds = (millis % 60_000) / 1000;
        return String.format(Locale.ROOT, "%d m %02d s", minutes, seconds);
    }

    private Map<String, Object> summaryView(JsonNode summary) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("totalApis", summary.path("totalApis").asInt(0));
        view.put("equal", summary.path("equal").asInt(0));
        view.put("withError", summary.path("withError").asInt(0));
        view.put("withWarnOnly", summary.path("withWarnOnly").asInt(0));
        view.put("inconclusive", summary.path("inconclusive").asInt(0));
        view.put("verdict", text(summary, "verdict"));
        return view;
    }

    private Map<String, Object> runView(JsonNode run) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("runId", run.path("runId").asText("unknown"));
        view.put("role", run.path("role").asText("unknown"));
        view.put("records", run.path("records").asLong(0));
        view.put("snapshotComplete", run.path("snapshotComplete").asBoolean(false));
        return view;
    }

    private Map<String, Object> hostsView(JsonNode hosts) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("baseline", hosts.path("baseline").asText(""));
        view.put("candidate", hosts.path("candidate").asText(""));
        view.put("changed", hosts.path("changed").asBoolean(false));
        return view;
    }

    private List<Map<String, Object>> apiViews(JsonNode apis) throws IOException {
        List<Map<String, Object>> views = new ArrayList<>();
        for (JsonNode api : apis) {
            JsonNode baseline = api.path("baseline");
            JsonNode candidate = api.path("candidate");
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("stableKey", api.path("stableKey").asText(""));
            view.put("caseId", api.path("caseId").asText(""));
            view.put("entityName", api.path("entityName").asText(""));
            view.put("method", api.path("method").asText(""));
            view.put("basePath", api.path("basePath").asText(""));
            view.put("endpoint", api.path("endpoint").asText(""));
            view.put("occurrenceIndex", api.path("occurrenceIndex").asInt(0));
            view.put("verdict", api.path("verdict").asText(""));
            view.put("diffs", diffViews(api.path("diffs")));
            view.put("diffCount", api.path("diffs").size());
            boolean hasBaseline = !baseline.isMissingNode() && !baseline.isNull();
            boolean hasCandidate = !candidate.isMissingNode() && !candidate.isNull();
            view.put("hasBaseline", hasBaseline);
            view.put("hasCandidate", hasCandidate);
            // 并在同一行给出两侧的执行事实：状态码、耗时、返回体积——差异之外，先看"有没有变慢/变坏"
            view.put("baseCode", hasBaseline ? baseline.path("response").path("responseCode").asInt(0) : 0);
            view.put("candCode", hasCandidate ? candidate.path("response").path("responseCode").asInt(0) : 0);
            view.put("baseElapsed", hasBaseline ? humanDuration(baseline.path("elapsedMs").asLong(0)) : "-");
            view.put("candElapsed", hasCandidate ? humanDuration(candidate.path("elapsedMs").asLong(0)) : "-");
            view.put("baseBytes", hasBaseline ? baseline.path("response").path("body").path("bytes").asLong(0) : 0);
            view.put("candBytes", hasCandidate ? candidate.path("response").path("body").path("bytes").asLong(0) : 0);
            view.put("delta", delta(hasBaseline ? baseline.path("elapsedMs").asLong(0) : 0,
                    hasCandidate ? candidate.path("elapsedMs").asLong(0) : 0, hasBaseline && hasCandidate));
            view.put("baselineJson", hasBaseline ? pretty(baseline) : "");
            view.put("candidateJson", hasCandidate ? pretty(candidate) : "");
            views.add(view);
        }
        return views;
    }

    private List<Map<String, Object>> diffViews(JsonNode diffs) {
        List<Map<String, Object>> views = new ArrayList<>();
        for (JsonNode diff : diffs) {
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("path", diff.path("path").asText(""));
            view.put("type", diff.path("type").asText(""));
            view.put("level", diff.path("level").asText(""));
            view.put("baseline", diff.path("baseline").asText(""));
            view.put("candidate", diff.path("candidate").asText(""));
            views.add(view);
        }
        return views;
    }

    private static List<String> stringList(JsonNode array) {
        List<String> values = new ArrayList<>();
        for (JsonNode node : array) {
            values.add(node.asText(""));
        }
        return values;
    }

    private static String text(JsonNode node, String field) {
        return node.path(field).asText("");
    }

    private static String pretty(JsonNode node) throws IOException {
        try {
            return MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(node);
        } catch (JsonProcessingException e) {
            throw new IOException("failed to format evidence record", e);
        }
    }

    /** 摘要只展示前 12 位：完整指纹无阅读价值，文件里也不该出现一长串十六进制。 */
    private static String shortFingerprint(String fingerprint) {
        return fingerprint.length() <= 12 ? fingerprint : fingerprint.substring(0, 12);
    }
}