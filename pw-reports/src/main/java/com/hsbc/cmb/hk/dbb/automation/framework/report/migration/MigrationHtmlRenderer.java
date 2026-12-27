package com.hsbc.cmb.hk.dbb.automation.framework.report.migration;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hsbc.cmb.hk.dbb.automation.framework.report.render.ReportView;
import com.hsbc.cmb.hk.dbb.automation.framework.report.render.StaticAssets;
import com.hsbc.cmb.hk.dbb.automation.framework.report.render.SummaryHtmlRenderer;
import freemarker.template.Configuration;
import freemarker.template.Template;
import freemarker.template.TemplateException;
import freemarker.template.TemplateExceptionHandler;

import java.io.IOException;
import java.io.Writer;
import java.time.Instant;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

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
    public static final String CLASS_TEMPLATE = "migration-class.ftl";
    public static final String CASE_TEMPLATE = "migration-case.ftl";
    public static final String CLASS_INDEX_FILE = "class-index.json";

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
        return render(report, outDir, "index.html");
    }

    /** 渲染到指定目录，并允许调用方指定返回主报告页的相对链接。 */
    public Path render(JsonNode report, Path outDir, String indexHref) throws IOException {
        Path html = outDir.resolve(FILE_NAME);
        Map<String, Object> model = model(report);
        model.put("indexHref", indexHref == null || indexHref.isBlank() ? "index.html" : indexHref);
        try (Writer writer = Files.newBufferedWriter(html, StandardCharsets.UTF_8)) {
            Template template = FREEMARKER.getTemplate(TEMPLATE_NAME);
            template.process(model, writer);
        } catch (TemplateException e) {
            throw new IOException("failed to render migration report", e);
        }
        StaticAssets.copyAssets(outDir);
        return html;
    }

    /**
     * 生成与 Cucumber 报告对齐的三级页面：
     * {@code index.html} → {@code class-<name>.html}（测试类下用例清单） →
     * {@code case-<name>.html}（该用例每个 endpoint 的 API 信息；比对模式额外展示 BASELINE/CANDIDATE 与对比结果）。
     * 单轮执行（compare=false）同样生成三级页，只展示单边 API 请求/响应与用例状态，不出现对比分类。
     * 同时写 {@code class-index.json} 供 index/email 接线，不改已有的 migration-report.html 契约。
     */
    public void renderPages(JsonNode report, Path outDir, String indexHref) throws IOException {
        Map<String, Object> model = model(report);
        render(report, outDir, indexHref);
        boolean compare = Boolean.TRUE.equals(model.get("compare"));
        String backToIndex = indexHref == null || indexHref.isBlank() ? "index.html" : indexHref;
        Map<String, String> runnerStatuses = ReportView.caseStatusesByKey(report);
        Map<String, String> singleStatuses = compare ? Map.of() : caseStatuses(model);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> classGroups = (List<Map<String, Object>>) model.get("classGroups");
        ObjectNode manifest = MAPPER.createObjectNode();
        manifest.put("generatedAt", text(report, "generatedAt"));
        manifest.put("reportHtml", FILE_NAME);
        manifest.put("compare", compare);
        manifest.put("singleRound", !compare);
        ArrayNode classEntries = manifest.putArray("classes");
        Set<String> usedFiles = new LinkedHashSet<>();
        for (Map<String, Object> group : classGroups) {
            String className = text(group.get("className"));
            String displayClass = className.isEmpty() ? "Uncategorized" : className;
            String classPage = uniqueFile("class-" + slug(className) + ".html", usedFiles);
            Map<String, Object> classModel = new LinkedHashMap<>();
            classModel.put("title", displayClass + " · API Test Class");
            classModel.put("generatedAtShort", model.get("generatedAtShort"));
            classModel.put("className", displayClass);
            classModel.put("indexHref", backToIndex);
            classModel.put("compare", compare);
            classModel.put("onlySideLabel", model.get("onlySideLabel"));
            List<Map<String, Object>> caseRows = new ArrayList<>();
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> cases = (List<Map<String, Object>>) group.get("cases");
            for (Map<String, Object> cp : cases) {
                String status = runnerStatuses.getOrDefault(text(cp.get("logicalCaseKey")), "");
                if (status.isEmpty()) {
                    status = runnerStatuses.getOrDefault(text(cp.get("key")), "");
                }
                if (status.isEmpty()) {
                    status = runnerStatuses.getOrDefault(text(cp.get("caseName")), "");
                }
                if (status.isEmpty()) {
                    status = singleStatuses.getOrDefault(text(cp.get("caseName")), "");
                }
                if (status.isEmpty()) {
                    status = singleStatuses.getOrDefault(text(cp.get("key")), "");
                }
                status = normalizeCaseStatus(status);
                cp.put("caseStatus", status);
                String casePage = uniqueFile("case-" + slug(text(cp.get("caseName"))) + ".html", usedFiles);
                Map<String, Object> caseModel = new LinkedHashMap<>();
                caseModel.putAll(cp);
                caseModel.put("title", displayClass + "#" + text(cp.get("caseTitle")) + " · API Test Case");
                caseModel.put("generatedAtShort", model.get("generatedAtShort"));
                caseModel.put("className", displayClass);
                caseModel.put("caseTitle", cp.get("caseTitle"));
                caseModel.put("classHref", classPage);
                caseModel.put("indexHref", backToIndex);
                caseModel.put("compare", compare);
                caseModel.put("onlySideLabel", model.get("onlySideLabel"));
                int caseBlockingApis = cp.get("calls") instanceof List<?> cpCalls
                        ? countBlockingApis(cpCalls) : 0;
                caseModel.put("blockingApis", caseBlockingApis);
                caseModel.put("blockedApis", cp.get("calls") instanceof List<?> cpCalls
                        ? countBlockedApis(cpCalls) : 0);
                processTemplate(CASE_TEMPLATE, outDir.resolve(casePage), caseModel);

                Map<String, Object> row = new LinkedHashMap<>();
                row.put("method", cp.get("caseTitle"));
                row.put("caseHref", casePage);
                row.put("verdict", cp.get("worstVerdict"));
                row.put("verdictLabel", cp.get("worstVerdictLabel"));
                row.put("caseStatus", status);
                row.put("occurrences", cp.get("occurrences"));
                row.put("blockingApis", caseBlockingApis);
                row.put("blocking", cp.get("blocking"));
                row.put("mismatch", cp.get("mismatch"));
                row.put("missing", cp.get("missing"));
                row.put("extra", cp.get("extra"));
                row.put("ignored", cp.get("ignored"));
                caseRows.add(row);
            }
            int passedCases = 0;
            int failedCases = 0;
            int errorCases = 0;
            int skippedCases = 0;
            int blockingApis = 0;
            int blockedApis = 0;
            for (Map<String, Object> cp : cases) {
                switch (text(cp.get("caseStatus"))) {
                    case "PASSED" -> passedCases++;
                    case "FAILED" -> failedCases++;
                    case "ERROR", "BROKEN" -> errorCases++;
                    case "SKIPPED" -> skippedCases++;
                    default -> { }
                }
                if (cp.get("calls") instanceof List<?> cpCalls) {
                    blockingApis += countBlockingApis(cpCalls);
                    blockedApis += countBlockedApis(cpCalls);
                }
            }
            boolean outcomeAvailable = passedCases + failedCases + errorCases + skippedCases > 0;
            classModel.putAll(group);
            classModel.put("className", displayClass);
            classModel.put("cases", caseRows);
            classModel.put("passedCases", passedCases);
            classModel.put("failedCases", failedCases);
            classModel.put("outcomeAvailable", outcomeAvailable);
            classModel.put("blockingApis", blockingApis);
            classModel.put("blockedApis", blockedApis);
            classModel.putAll(classStats(report, group, compare));
            processTemplate(CLASS_TEMPLATE, outDir.resolve(classPage), classModel);

            ObjectNode entry = classEntries.addObject();
            entry.put("className", displayClass).put("pageHref", classPage)
                    .put("cases", cases.size())
                    .put("passedCases", passedCases)
                    .put("failedCases", failedCases)
                    .put("errorCases", errorCases)
                    .put("skippedCases", skippedCases)
                    .put("outcomeAvailable", outcomeAvailable)
                    .put("passPct", outcomeAvailable
                            ? (int) Math.round(passedCases * 100.0 / cases.size()) : 0)
                    .put("occurrences", (Integer) group.get("occurrences"))
                    .put("blockingApis", blockingApis)
                    .put("blockedApis", blockedApis)
                    .put("blocking", compare ? (Integer) group.get("blocking") : 0)
                    .put("blocked", compare ? (Integer) group.get("blocked") : 0)
                    .put("mismatch", compare ? (Integer) group.get("mismatch") : 0)
                    .put("missing", compare ? (Integer) group.get("missing") : 0)
                    .put("extra", compare ? (Integer) group.get("extra") : 0)
                    .put("ignored", compare ? (Integer) group.get("ignored") : 0)
                    .put("equal", compare ? (Integer) group.get("equal") : 0)
                    .put("worstVerdict", text(group.get("worstVerdict")))
                    .put("worstVerdictLabel", text(group.get("worstVerdictLabel")));
        }
        Files.writeString(outDir.resolve(CLASS_INDEX_FILE),
                MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(manifest), StandardCharsets.UTF_8);
    }

    /** 统计调用级 FAIL 数（verdict=FAIL 的 API 调用），与字段级 blocking 严格区分。 */
    private static int countBlockingApis(List<?> calls) {
        int count = 0;
        for (Object c : calls) {
            if (c instanceof Map<?, ?> call && "FAIL".equals(text(call.get("verdict")))) {
                count++;
            }
        }
        return count;
    }

    private static int countBlockedApis(List<?> calls) {
        int count = 0;
        for (Object c : calls) {
            if (c instanceof Map<?, ?> call && ("BLOCKED".equals(text(call.get("verdict")))
                    || Boolean.TRUE.equals(call.get("blocked")))) {
                count++;
            }
        }
        return count;
    }

    /** per-class 统计模型：与 index 同一套 Result / API comparison / Duration / Execution timing 口径。 */
    private static Map<String, Object> classStats(JsonNode report, Map<String, Object> group, boolean compare) {
        Map<String, Object> model = new LinkedHashMap<>();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> cases = (List<Map<String, Object>>) group.get("cases");
        int total = cases.size();
        int passCount = 0;
        int failCount = 0;
        int errorCount = 0;
        int pendingCount = 0;
        int skippedCount = 0;
        List<Long> durations = new ArrayList<>();
        Map<String, Long> caseDurations = ReportView.caseDurationsByKey(report);
        for (Map<String, Object> cp : cases) {
            Long duration = caseDurations.get(text(cp.get("logicalCaseKey")));
            if (duration == null) {
                duration = caseDurations.get(text(cp.get("key")));
            }
            if (duration == null) {
                duration = caseDurations.get(text(cp.get("caseName")));
            }
            if (duration == null) {
                Object fallback = cp.get("apiElapsedMs");
                duration = fallback instanceof Number n ? n.longValue() : 0L;
            }
            durations.add(duration);
            switch (text(cp.get("caseStatus"))) {
                case "PASSED" -> passCount++;
                case "FAILED" -> failCount++;
                case "ERROR", "BROKEN" -> errorCount++;
                case "SKIPPED" -> skippedCount++;
                default -> pendingCount++;
            }
        }
        boolean outcomeAvailable = passCount + failCount + errorCount + skippedCount > 0;
        model.put("apiSummary", Map.of("available", true,
                "singleRound", !compare, "outcomeAvailable", outcomeAvailable));
        model.put("outcomeAvailable", outcomeAvailable);
        model.put("count", outcomeAvailable ? total : 0);
        model.put("passCount", passCount);
        model.put("failCount", failCount);
        model.put("errorCount", errorCount);
        model.put("pendingCount", pendingCount);
        model.put("skippedCount", skippedCount);
        model.put("passPct", pctOf(passCount, total));
        model.put("failPct", pctOf(failCount, total));
        model.put("errorPct", pctOf(errorCount, total));
        model.put("pendingPct", pctOf(pendingCount, total));
        model.put("skippedPct", pctOf(skippedCount, total));
        model.put("resultSegments", ReportView.segments(
                "PASS", "#16a34a", passCount,
                "FAILURE", "#dc2626", failCount,
                "ERROR", "#ea580c", errorCount,
                "PENDING", "#d97706", pendingCount,
                "SKIPPED", "#94a3b8", skippedCount));
        if (compare) {
            Map<String, Integer> counts = new LinkedHashMap<>();
            counts.put(MigrationDiffTaxonomy.MISMATCH, intOf(group.get("mismatch")));
            counts.put(MigrationDiffTaxonomy.MISSING, intOf(group.get("missing")));
            counts.put(MigrationDiffTaxonomy.EXTRA, intOf(group.get("extra")));
            counts.put(MigrationDiffTaxonomy.IGNORED, intOf(group.get("ignored")));
            Map<String, Object> breakdown = MigrationDiffTaxonomy.breakdown(counts);
            model.put("apiDiffBreakdown", breakdown);
            model.put("apiCompare", diffPie(breakdown));
        }
        model.put("durationBuckets", ReportView.caseDurationBuckets(durations));
        model.put("durationTotal", durations.size());
        model.put("durationUnit", "test case(s)" + (compare ? " · baseline + candidate" : ""));
        model.put("timings", timingSummary(durations,
                classWallMs(report, cases, compare),
                compare ? "Baseline + target" : "Single round", "case"));
        return model;
    }

    private static Map<String, Object> diffPie(Map<String, Object> breakdown) {
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rows = (List<Map<String, Object>>) breakdown.get("rows");
        Object[] args = new Object[rows.size() * 3];
        for (int i = 0; i < rows.size(); i++) {
            Map<String, Object> row = rows.get(i);
            args[i * 3] = row.get("code");
            args[i * 3 + 1] = row.get("color");
            args[i * 3 + 2] = row.get("count");
        }
        int differences = intOf(breakdown.get("differences"));
        Map<String, Object> pie = new LinkedHashMap<>();
        pie.put("total", differences);
        pie.put("differences", differences);
        pie.put("segments", ReportView.segments(args));
        return pie;
    }

    private static Map<String, Object> timingSummary(List<Long> durations, long wall,
                                                     String clockLabel, String unitLabel) {
        long sum = 0;
        long max = 0;
        long min = Long.MAX_VALUE;
        for (Long d : durations) {
            sum += d;
            max = Math.max(max, d);
            min = Math.min(min, d);
        }
        if (min == Long.MAX_VALUE) {
            min = 0;
        }
        Map<String, Object> timings = new LinkedHashMap<>();
        timings.put("unitLabel", unitLabel);
        timings.put("total", SummaryHtmlRenderer.formatDuration(sum));
        timings.put("clockLabel", clockLabel);
        timings.put("clock", SummaryHtmlRenderer.formatDuration(wall > 0 ? wall : sum));
        timings.put("avg", SummaryHtmlRenderer.formatDuration(
                durations.isEmpty() ? 0 : Math.round(sum / (double) durations.size())));
        timings.put("max", SummaryHtmlRenderer.formatDuration(max));
        timings.put("min", SummaryHtmlRenderer.formatDuration(min));
        return timings;
    }

    /** 类窗口 = 本类用例在每轮内 earliest startedAt → latest finishedAt 之和，缺失时间戳时退回耗时合计。 */
    private static long classWallMs(JsonNode report, List<Map<String, Object>> cases, boolean compare) {
        Set<String> keys = new LinkedHashSet<>();
        for (Map<String, Object> cp : cases) {
            keys.add(text(cp.get("key")));
            keys.add(text(cp.get("caseName")));
        }
        JsonNode runs = report == null ? null : report.path("runs");
        if (runs == null) {
            return 0;
        }
        List<String> sides = compare
                ? List.of("baseline", "candidate")
                : (runs.path("candidate").path("cases").isArray() ? List.of("candidate") : List.of("baseline"));
        long wall = 0;
        for (String side : sides) {
            long minStart = Long.MAX_VALUE;
            long maxEnd = 0;
            for (JsonNode c : runs.path(side).path("cases")) {
                String key = c.path("logicalCaseKey").asText("");
                if (key.isBlank()) {
                    key = c.path("caseId").asText("");
                }
                if (!keys.contains(key)) {
                    continue;
                }
                long start = parseEpochMillis(c.path("startedAt").asText(""));
                long end = parseEpochMillis(c.path("finishedAt").asText(""));
                if (start > 0) {
                    minStart = Math.min(minStart, start);
                }
                if (end > 0) {
                    maxEnd = Math.max(maxEnd, end);
                }
            }
            if (minStart != Long.MAX_VALUE && maxEnd >= minStart) {
                wall += maxEnd - minStart;
            }
        }
        return wall;
    }

    private static long parseEpochMillis(String value) {
        if (value == null || value.isBlank()) {
            return 0;
        }
        try {
            return Instant.parse(value).toEpochMilli();
        } catch (RuntimeException e) {
            return 0;
        }
    }

    private static int pctOf(int part, int total) {
        return total == 0 ? 0 : (int) Math.round(part * 100.0 / total);
    }

    private static int intOf(Object value) {
        return value instanceof Number n ? n.intValue() : 0;
    }

    /** 单轮报告按用例名/用例 id 索引真实 runner 状态，供三级页展示 Pass / Fail。 */
    @SuppressWarnings("unchecked")
    private static Map<String, String> caseStatuses(Map<String, Object> model) {
        Map<String, String> out = new LinkedHashMap<>();
        if (!(model.get("detail") instanceof Map<?, ?> detail)) {
            return out;
        }
        String onlySide = text(model.get("onlySide"));
        if (!(detail.get(onlySide) instanceof Map<?, ?> side)
                || !(side.get("cases") instanceof List<?> cases)) {
            return out;
        }
        for (Object item : cases) {
            if (!(item instanceof Map<?, ?> c)) {
                continue;
            }
            if (Boolean.TRUE.equals(c.get("statusInferred"))) {
                continue;
            }
            String status = text(c.get("status"));
            if (status.isEmpty()) {
                continue;
            }
            for (String key : List.of("caseId", "scenario", "caseName")) {
                String value = text(c.get(key));
                if (!value.isEmpty()) {
                    out.putIfAbsent(value, status);
                }
            }
        }
        return out;
    }

    private static void processTemplate(String templateName, Path target, Map<String, Object> model)
            throws IOException {
        try (Writer writer = Files.newBufferedWriter(target, StandardCharsets.UTF_8)) {
            FREEMARKER.getTemplate(templateName).process(model, writer);
        } catch (TemplateException e) {
            throw new IOException("failed to render " + templateName, e);
        }
    }

    private static String slug(String value) {
        String safe = value == null ? "" : value.replaceAll("[^A-Za-z0-9._-]", "-");
        if (safe.length() > 80) {
            safe = safe.substring(0, 80);
        }
        return safe.isEmpty() ? "uncategorized" : safe;
    }

    private static String uniqueFile(String candidate, Set<String> used) {
        String name = candidate;
        int dot = name.lastIndexOf('.');
        String stem = dot > 0 ? name.substring(0, dot) : name;
        String ext = dot > 0 ? name.substring(dot) : "";
        int seq = 2;
        while (!used.add(name)) {
            name = stem + "-" + (seq++) + ext;
        }
        return name;
    }

    private Map<String, Object> model(JsonNode report) throws IOException {
        JsonNode evidence = report.path("evidence");
        Map<String, Object> model = new LinkedHashMap<>();
        model.put("title", "API Migration Report");
        model.put("schemaVersion", text(report, "schemaVersion"));
        model.put("generatedAt", text(report, "generatedAt"));
        model.put("generatedAtShort", shortTimestamp(text(report, "generatedAt")));
        model.put("mode", text(report, "mode"));
        model.put("keyMode", text(report.path("effective"), "keyMode"));
        model.put("configFingerprint", shortFingerprint(text(report, "configFingerprint")));
        // 溯源元数据（评审 #91）：schema 3.2 才有；旧报告缺节点时四项为空，模板据此隐藏整段。
        model.put("metadata", metadataView(report.path("metadata")));
        model.put("baselineRun", runView(evidence.path("runs").path("baseline")));
        model.put("candidateRun", runView(evidence.path("runs").path("candidate")));
        model.put("hosts", hostsView(evidence.path("hosts")));
        model.put("captureError", evidence.path("captureError").asLong(0));
        model.put("snapshotComplete", evidence.path("snapshotComplete").asBoolean(false));
        JsonNode reasonsNode = evidence.path("failureReasons");
        if (reasonsNode.isMissingNode()) {
            reasonsNode = evidence.path("inconclusiveReasons");
        }
        model.put("reasons", stringList(reasonsNode));
        model.put("ignoredPaths", stringList(report.path("effective").path("ignoredPaths")));
        model.put("summary", summaryView(report.path("summary")));
        // 3.0 报告带 runs（run + cases）；2.x 报告只有 evidence.runs（扁平元信息），
        // 这里降级渲染跑批事实、case 段留空，保证旧报告也能打开而不是报错。
        JsonNode runs = report.path("runs");
        if (runs.isMissingNode() || runs.isEmpty()) {
            runs = evidence.path("runs");
        }
        List<Map<String, Object>> apis = apiViews(report.path("apis"), caseNames(runs));
        Map<String, Object> detail = detailView(runs);
        // "有没有可比"看的是**整轮**：只有一轮采到记录时不存在比对，
        // 报告退化成单轮执行报告（不出现 verdict / diff 数 / 左右对照）。
        // 单条接口在某一轮缺席不算单轮——那是比对本身就发现的差异，仍按"未采集"标注。
        boolean compare = recordsOf(detail.get("baseline")) > 0 && recordsOf(detail.get("candidate")) > 0;
        boolean hasBase = false;
        boolean hasCand = false;
        for (Map<String, Object> api : apis) {
            hasBase |= Boolean.TRUE.equals(api.get("hasBaseline"));
            hasCand |= Boolean.TRUE.equals(api.get("hasCandidate"));
        }
        String onlySide = compare ? "" : (recordsOf(detail.get("baseline")) > 0 ? "baseline"
                : (recordsOf(detail.get("candidate")) > 0 ? "candidate" : ""));
        if (!compare && onlySide.isEmpty()) {
            // 无 API 记录但 run.json 有真实 case 时，单轮明细仍需选一侧展示，
            // 否则模板的 detail[onlySide] 会取到空 side。
            long baseCases = caseCountOf(detail.get("baseline"));
            long candCases = caseCountOf(detail.get("candidate"));
            if (baseCases > 0 || candCases > 0) {
                onlySide = baseCases >= candCases ? "baseline" : "candidate";
            }
        }
        if (!compare) {
            singleSideMarks(apis);
        }
        List<Map<String, Object>> groups = apiGroups(apis, runs);
        CaseFailureCount caseFailures = countFailedCases(detail);
        model.put("compare", compare);
        model.put("onlySide", onlySide);
        model.put("onlySideLabel", onlySide.isEmpty() ? "" : onlySide.toUpperCase(Locale.ROOT));
        model.put("failedCases", caseFailures.count());
        model.put("failedCasesInferred", caseFailures.inferredOnly());
        model.put("apis", apis);
        model.put("apiGroups", groups);
        model.put("diffLists", diffLists(apis));
        List<Map<String, Object>> caseComparisons = caseComparisons(apis, compare);
        model.put("caseComparisons", caseComparisons);
        model.put("classGroups", classGroups(caseComparisons));
        // Case-result layer (schema 3.1): four-state counts and result diff,
        // independent from API diffs. Single-round reports omit the cross-round
        // diff so "no comparison" is not misread as "agree".
        model.put("caseResults",
                caseResultsView(report.path("caseResults"), compare));
        model.put("caseResultDiffs", compare
                ? caseResultDiffViews(report.path("caseResultDiffs"))
                : List.of());
        model.put("detail", detail);
        return model;
    }

    @SuppressWarnings("unchecked")
    private static long recordsOf(Object round) {
        if (!(round instanceof Map)) {
            return 0;
        }
        Object records = ((Map<String, Object>) round).get("records");
        return records instanceof Number ? ((Number) records).longValue() : 0;
    }

    @SuppressWarnings("unchecked")
    private static long caseCountOf(Object round) {
        if (!(round instanceof Map)) {
            return 0;
        }
        Object count = ((Map<String, Object>) round).get("caseCount");
        return count instanceof Number ? ((Number) count).longValue() : 0;
    }

    /** 失败用例计数及其来源：全部来自证据推断时需在界面显式标注，不冒充 runner 结果。 */
    private record CaseFailureCount(int count, boolean inferredOnly) {
    }

    /**
     * 失败用例数：有真实用例状态时只信真实状态；没有 case meta 时才按证据推断。
     *
     * <p>HTTP 业务状态码（含 4xx/5xx）不是用例失败——负向用例期望的正是它们。
     * 证据兜底只认传输层事实：采集错误、调用状态 FAILED、没有响应码。</p>
     *
     * <p>口径边界：这里的 {@code captureError} 是调用方写进单条证据的标记（例如
     * {@code ApiEvidenceEmitter} 把调用失败写成 {@code status=FAILED}）。sink 自身落盘失败时
     * 没有可归属的 case，只累加运行级 {@code evidence.captureError} 并把整体 verdict 降为
     * FAIL，不在这里伪造一个 failed case。</p>
     */
    @SuppressWarnings("unchecked")
    private static CaseFailureCount countFailedCases(Map<String, Object> detail) {
        Set<String> failed = new LinkedHashSet<>();
        Set<String> inferredFailed = new LinkedHashSet<>();
        for (String side : new String[] {"baseline", "candidate"}) {
            Object roundObj = detail.get(side);
            if (!(roundObj instanceof Map<?, ?> round) || !(round.get("cases") instanceof List<?> cases)) {
                continue;
            }
            boolean evidenceOnly = "EVIDENCE".equalsIgnoreCase(text(round.get("caseSource")));
            for (Object caseObj : cases) {
                if (!(caseObj instanceof Map<?, ?> caseMap)) {
                    continue;
                }
                boolean inferred = evidenceOnly || Boolean.TRUE.equals(caseMap.get("statusInferred"));
                boolean bad = inferred
                        ? inferredFailure(caseMap)
                        : failingResult(CaseResult.from(text(caseMap.get("status"))));
                if (bad) {
                    String id = String.valueOf(caseMap.get("caseId"));
                    failed.add(id);
                    if (inferred) {
                        inferredFailed.add(id);
                    }
                }
            }
        }
        return new CaseFailureCount(failed.size(),
                !failed.isEmpty() && inferredFailed.size() == failed.size());
    }

    private static boolean failingResult(CaseResult result) {
        return result == CaseResult.FAIL || result == CaseResult.ERROR;
    }

    /** 纯证据兜底：只看传输层失败，不把 HTTP 业务状态码映射成用例失败。 */
    private static boolean inferredFailure(Map<?, ?> caseMap) {
        if (!(caseMap.get("apis") instanceof List<?> apis)) {
            return false;
        }
        for (Object apiObj : apis) {
            if (apiObj instanceof Map<?, ?> api) {
                int code = api.get("responseCode") instanceof Number n ? n.intValue() : 0;
                if (!text(api.get("captureError")).isBlank()
                        || "FAILED".equalsIgnoreCase(text(api.get("status")))
                        || code <= 0) {
                    return true;
                }
            }
        }
        return false;
    }

    /** 按字段级分类聚合四清单：Mismatch / Missing field / Extra field / Ignored fields（不展示 Match）。 */
    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> diffLists(List<Map<String, Object>> apis) {
        Map<String, Map<String, Object>> byClass = new LinkedHashMap<>();
        String[][] definitions = {
                {MigrationDiffTaxonomy.MISMATCH, "Mismatch"},
                {MigrationDiffTaxonomy.MISSING, "Missing field"},
                {MigrationDiffTaxonomy.EXTRA, "Extra field"},
                {MigrationDiffTaxonomy.IGNORED, "Ignored fields"}
        };
        for (String[] definition : definitions) {
            Map<String, Object> list = new LinkedHashMap<>();
            list.put("diffClass", definition[0]);
            list.put("title", definition[1]);
            list.put("items", new ArrayList<Map<String, Object>>());
            byClass.put(definition[0], list);
        }
        for (Map<String, Object> api : apis) {
            if (!(api.get("diffs") instanceof List<?> diffs)) {
                continue;
            }
            for (Object diffObj : diffs) {
                if (!(diffObj instanceof Map<?, ?> diff)) {
                    continue;
                }
                String listKey = MigrationDiffTaxonomy.ofDiff(
                        text(diff.get("level")), text(diff.get("type")),
                        text(diff.get("diffClass")), Boolean.TRUE.equals(diff.get("hardFail")),
                        text(api.get("verdict")));
                Map<String, Object> list = byClass.get(listKey);
                if (list == null) {
                    continue;
                }
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("caseName", api.get("caseName"));
                item.put("entityName", api.get("entityName"));
                item.put("method", api.get("method"));
                item.put("endpoint", api.get("endpoint"));
                for (Map.Entry<?, ?> entry : diff.entrySet()) {
                    item.put(String.valueOf(entry.getKey()), entry.getValue());
                }
                // 精确值口径：历史 JSON 里的 VOLATILE / WARN 归一到 MISMATCH，不复活 Dynamic 分类。
                item.put("diffClass", listKey);
                ((List<Map<String, Object>>) list.get("items")).add(item);
            }
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> list : byClass.values()) {
            list.put("count", ((List<?>) list.get("items")).size());
            out.add(list);
        }
        return out;
    }

    /**
     * 单轮模式：抹掉所有差异标记。
     *
     * <p>没有候选轮时，比对引擎会把这批调用全判成 {@code API_MISSING}——那是对"缺失一轮"的判断，
     * 不是字段差异。单轮报告只呈现测试事实，所以分区不标 changed、字段行一律按同值渲染、
     * JSON 行清空差异底色（{@code c/d/i} 三种 class 全部清掉）。</p>
     */
    private static void singleSideMarks(List<Map<String, Object>> apis) {
        for (Map<String, Object> api : apis) {
            for (String key : new String[] {"requestSections", "responseSections"}) {
                for (Map<String, Object> section : castSections(api.get(key))) {
                    section.put("changed", false);
                    section.put("changedRows", 0);
                    section.put("ignoredRows", 0);
                    for (Map<String, Object> row : rowsOf(section.get("rows"))) {
                        row.put("state", "SAME");
                    }
                    for (String linesKey : new String[] {"baseLines", "candLines"}) {
                        for (Map<String, Object> line : rowsOf(section.get(linesKey))) {
                            line.put("cls", "");
                        }
                    }
                }
            }
            api.put("verdict", "");
            api.put("diffCount", 0);
            api.put("ignoredCount", 0);
            api.put("diffs", new ArrayList<Map<String, Object>>());
        }
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> rowsOf(Object value) {
        return value instanceof List ? (List<Map<String, Object>>) value : List.of();
    }

    /**
     * case 显示名索引：{@code caseId → 场景名}。
     *
     * <p>为什么要有它：证据里的 {@code caseId} 在 Cucumber 下是 {@code Scenario.getId()}
     * （形如 {@code file:line}），在 JUnit/TestNG 下是调用方绑定的用例名——都不是给人看的名字。
     * 真正的场景名只存在于运行明细的 {@code cases[].scenario}（由报告总线的 case 元信息带下来），
     * 所以这里先把两侧 run 的 case 名收集起来，比对区按 case 分组时直接用名字，不暴露 id。</p>
     */
    private static Map<String, String> caseNames(JsonNode runs) {
        Map<String, String> names = new LinkedHashMap<>();
        for (String side : new String[] {"baseline", "candidate"}) {
            for (JsonNode c : runs.path(side).path("cases")) {
                String id = c.path("caseId").asText("");
                if (id.isEmpty() || names.containsKey(id)) {
                    continue;
                }
                String scenario = c.path("scenario").asText("");
                names.put(id, scenario.isBlank() ? id : scenario);
            }
        }
        return names;
    }

    /**
     * 两级展示结构：一级按类名分组，二级按用例（方法名）分组，三级是该用例使用的每个
     * endpoint。每个 endpoint 下是 BASELINE/CANDIDATE 全量请求响应表与紧随其后的逐字段对比结果。
     *
     * <p>复用同一批 {@code caseComparisons} 视图，只做归属分组与汇总，不复制明细数据。</p>
     */
    private static List<Map<String, Object>> classGroups(List<Map<String, Object>> caseComparisons) {
        Map<String, Map<String, Object>> groups = new LinkedHashMap<>();
        for (Map<String, Object> cp : caseComparisons) {
            String className = text(cp.get("className"));
            Map<String, Object> group = groups.computeIfAbsent(className, k -> {
                Map<String, Object> g = new LinkedHashMap<>();
                g.put("className", k);
                g.put("cases", new ArrayList<Map<String, Object>>());
                g.put("worstVerdict", "EQUAL");
                g.put("blocking", 0);
                g.put("blocked", 0);
                g.put("mismatch", 0);
                g.put("missing", 0);
                g.put("extra", 0);
                g.put("ignored", 0);
                g.put("equal", 0);
                g.put("occurrences", 0);
                return g;
            });
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> cases = (List<Map<String, Object>>) group.get("cases");
            cases.add(cp);
            group.put("occurrences", (Integer) group.get("occurrences") + (Integer) cp.get("occurrences"));
            for (String key : List.of("blocking", "blocked", "mismatch", "missing", "extra", "ignored", "equal")) {
                group.put(key, (Integer) group.get(key) + (Integer) cp.get(key));
            }
            String verdict = text(cp.get("worstVerdict"));
            if (verdictRank(verdict) > verdictRank(text(group.get("worstVerdict")))) {
                group.put("worstVerdict", verdict);
            }
        }
        List<Map<String, Object>> out = new ArrayList<>(groups.values());
        for (Map<String, Object> group : out) {
            group.put("worstVerdictLabel", verdictLabel(text(group.get("worstVerdict"))));
        }
        return out;
    }

    /**
     * Case-first comparison inventory: group all API observations by case.
     *
     * <p>Each case carries {@code calls}: one per API invocation, each with its baseline vs
     * candidate request/response table and its own {@code items} (comparison results: status,
     * endpoint, path, field, type, baseline → candidate) rendered directly beneath that endpoint.
     * Case-level {@code items} is the same set of results, kept for status counts.</p>
     */
    private static List<Map<String, Object>> caseComparisons(
            List<Map<String, Object>> apis, boolean compare) {
        Map<String, Map<String, Object>> groups = new LinkedHashMap<>();
        for (Map<String, Object> api : apis) {
            String caseId = text(api.get("caseId"));
            String caseName = text(api.get("caseName"));
            String logicalKey = text(api.get("logicalCaseKey"));
            String key = caseId.isEmpty() ? (caseName.isEmpty() ? "uncased" : caseName) : caseId;
            String endpoint = text(api.get("method")) + " "
                    + text(api.get("basePath")) + text(api.get("endpoint"));
            Map<String, Object> group = groups.computeIfAbsent(key, k -> {
                Map<String, Object> g = new LinkedHashMap<>();
                g.put("key", k);
                g.put("logicalCaseKey", logicalKey);
                String display = caseName.isEmpty() ? k : caseName;
                String[] parts = splitCaseName(display);
                String className = parts[0];
                String caseTitle = parts[1];
                if (className.isEmpty()) {
                    String[] tdd = tddParts(logicalKey);
                    if (tdd != null) {
                        className = tdd[0];
                        if (caseTitle.equals(caseId) || caseTitle.equals(k)) {
                            caseTitle = tdd[1];
                        }
                    }
                }
                g.put("className", className);
                g.put("caseTitle", caseTitle);
                g.put("caseName", display);
                g.put("worstVerdict", "EQUAL");
                g.put("blocking", 0);
                g.put("blocked", 0);
                g.put("mismatch", 0);
                g.put("missing", 0);
                g.put("extra", 0);
                g.put("ignored", 0);
                g.put("equal", 0);
                g.put("occurrences", 0);
                g.put("apiElapsedMs", 0L);
                g.put("endpoints", new LinkedHashSet<String>());
                g.put("items", new ArrayList<Map<String, Object>>());
                g.put("calls", new ArrayList<Map<String, Object>>());
                return g;
            });
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> items = (List<Map<String, Object>>) group.get("items");
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> calls = (List<Map<String, Object>>) group.get("calls");
            @SuppressWarnings("unchecked")
            Set<String> endpoints = (Set<String>) group.get("endpoints");
            endpoints.add(endpoint);
            group.put("occurrences", (Integer) group.get("occurrences") + 1);
            Object elapsed = api.get("elapsedMs");
            if (elapsed instanceof Number n) {
                group.put("apiElapsedMs", ((Long) group.get("apiElapsedMs")) + n.longValue());
            }
            List<Map<String, Object>> callItems = itemsOf(api, endpoint, caseName, compare);
            Map<String, Object> call = callView(api, endpoint);
            call.put("items", callItems);
            // 用户策略排除的字段（忽略/易变）不参与对比结果表，只以字段名清单展示
            List<Map<String, Object>> comparedItems = new ArrayList<>();
            Map<String, Map<String, Object>> ignoredFields = new LinkedHashMap<>();
            for (Map<String, Object> item : callItems) {
                String status = text(item.get("status"));
                if (MigrationDiffTaxonomy.IGNORED.equals(status)) {
                    String path = text(item.get("path"));
                    if (!path.isEmpty()) {
                        ignoredFields.computeIfAbsent(path, p -> {
                            Map<String, Object> field = new LinkedHashMap<>();
                            field.put("path", p);
                            field.put("source", text(item.get("policySource")));
                            return field;
                        });
                    }
                } else if (!MigrationDiffTaxonomy.EQUAL.equals(status)) {
                    comparedItems.add(item);
                }
            }
            call.put("comparedItems", comparedItems);
            call.put("ignoredFields", new ArrayList<>(ignoredFields.values()));
            calls.add(call);
            items.addAll(callItems);
            String verdict = text(api.get("verdict"));
            if (verdictRank(verdict) > verdictRank(text(group.get("worstVerdict")))) {
                group.put("worstVerdict", verdict);
            }
        }
        List<Map<String, Object>> out = new ArrayList<>(groups.values());
        for (Map<String, Object> group : out) {
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> items = (List<Map<String, Object>>) group.get("items");
            for (Map<String, Object> item : items) {
                String status = text(item.get("status"));
                if ("BLOCKING".equals(status) || "MISSING".equals(status) || "EXTRA".equals(status)) {
                    group.put("blocking", (Integer) group.get("blocking") + 1);
                }
                String key = switch (status) {
                    case "BLOCKING" -> "mismatch";
                    case "MISSING" -> "missing";
                    case "EXTRA" -> "extra";
                    case "IGNORED" -> "ignored";
                    default -> "equal";
                };
                group.put(key, (Integer) group.get(key) + 1);
            }
            @SuppressWarnings("unchecked")
            Set<String> endpoints = (Set<String>) group.get("endpoints");
            group.put("endpointNames", String.join(", ", endpoints));
            group.put("worstVerdictLabel", verdictLabel(text(group.get("worstVerdict"))));
            group.remove("endpoints");
        }
        return out;
    }

    /** 单个 API 调用的逐字段对比结果：挂在该 endpoint 调用下方展示，同时汇总进 case 计数。 */
    private static List<Map<String, Object>> itemsOf(Map<String, Object> api, String endpoint,
                                                     String caseName, boolean compare) {
        List<Map<String, Object>> out = new ArrayList<>();
        String verdict = text(api.get("verdict"));
        // BLOCKED 是门禁资格态，空 diffs 不生成 Match 合成条目，也不进入差异表。
        if (MigrationDiffTaxonomy.BLOCKED.equals(verdict)) {
            return List.of();
        }
        List<Map<String, Object>> diffs = api.get("diffs") instanceof List
                ? (List<Map<String, Object>>) api.get("diffs") : List.of();
        if (diffs.isEmpty() || !compare) {
            out.add(item(statusOfNoDiff(api, compare), endpoint, "", "", "", "", "", "", "",
                    caseName, api.get("occurrenceIndex")));
            return out;
        }
        for (Map<String, Object> diff : diffs) {
            String status = statusOfDiff(diff, verdict);
            String path = text(diff.get("path"));
            out.add(item(status, endpoint, path, fieldOf(path), text(diff.get("type")),
                    text(diff.get("diffClass")), text(diff.get("policySource")),
                    text(diff.get("baseline")), text(diff.get("candidate")),
                    caseName, api.get("occurrenceIndex")));
        }
        return out;
    }

    /** 把 {@code ClassName#methodName} 拆成类名与用例名；无分隔符时整串作为用例名。 */
    /** runner 原始状态（SUCCESS/FAILURE/...）归一为三级页展示与统计口径。 */
    private static String normalizeCaseStatus(String raw) {
        return switch (CaseResult.from(raw)) {
            case PASS -> "PASSED";
            case FAIL -> "FAILED";
            case ERROR -> "ERROR";
            case SKIP -> "SKIPPED";
            case UNKNOWN -> "";
        };
    }

    /** L2 稳定逻辑键 {@code TDD|全限定类名|方法名|} 解析出 {@code {简单类名, 方法名}}。 */
    private static String[] tddParts(String logicalKey) {
        if (!logicalKey.startsWith("TDD|")) {
            return null;
        }
        String[] parts = logicalKey.split("\\|", -1);
        if (parts.length < 3 || parts[1].isBlank() || parts[2].isBlank()) {
            return null;
        }
        String className = parts[1];
        int dot = className.lastIndexOf('.');
        String simple = dot >= 0 && dot < className.length() - 1
                ? className.substring(dot + 1) : className;
        return new String[] {simple, parts[2]};
    }

    private static String[] splitCaseName(String name) {
        int hash = name.indexOf('#');
        if (hash > 0 && hash < name.length() - 1) {
            return new String[] {name.substring(0, hash), name.substring(hash + 1)};
        }
        return new String[] {"", name};
    }

    private static Map<String, Object> callView(Map<String, Object> api, String endpoint) {
        Map<String, Object> call = new LinkedHashMap<>();
        call.put("endpoint", endpoint);
        call.put("occurrenceIndex", api.get("occurrenceIndex"));
        call.put("elapsedMs", api.get("elapsedMs"));
        call.put("verdict", text(api.get("verdict")));
        call.put("verdictLabel", text(api.get("verdictLabel")));
        call.put("blocked", Boolean.TRUE.equals(api.get("blocked")));
        call.put("blockedReason", text(api.get("blockedReason")));
        call.put("failureStack", text(api.get("failureStack")));
        call.put("diffCount", api.get("diffCount"));
        call.put("ignoredCount", api.get("ignoredCount"));
        call.put("delta", text(api.get("delta")));
        call.put("hasBaseline", Boolean.TRUE.equals(api.get("hasBaseline")));
        call.put("hasCandidate", Boolean.TRUE.equals(api.get("hasCandidate")));
        call.put("baseCode", api.get("baseCode"));
        call.put("candCode", api.get("candCode"));
        call.put("baseStatusClass", text(api.get("baseStatusClass")));
        call.put("candStatusClass", text(api.get("candStatusClass")));
        call.put("expectedStatus", api.get("expectedStatus"));
        call.put("statusExpectationMismatch", api.get("statusExpectationMismatch"));
        call.put("baseElapsed", text(api.get("baseElapsed")));
        call.put("candElapsed", text(api.get("candElapsed")));
        call.put("baseBytes", api.get("baseBytes"));
        call.put("candBytes", api.get("candBytes"));
        call.put("baseUrl", text(api.get("baseUrl")));
        call.put("candUrl", text(api.get("candUrl")));
        boolean singleBaseline = Boolean.TRUE.equals(api.get("hasBaseline"))
                && !Boolean.TRUE.equals(api.get("hasCandidate"));
        call.put("singleCode", singleBaseline ? api.get("baseCode") : api.get("candCode"));
        call.put("singleElapsed", text(singleBaseline ? api.get("baseElapsed") : api.get("candElapsed")));
        call.put("singleBytes", singleBaseline ? api.get("baseBytes") : api.get("candBytes"));
        call.put("singleUrl", text(singleBaseline ? api.get("baseUrl") : api.get("candUrl")));
        call.put("requestSections", api.get("requestSections"));
        call.put("responseSections", api.get("responseSections"));
        return call;
    }

    private static Map<String, Object> item(String status, String endpoint, String path, String field, String type,
                                            String diffClass, String policySource,
                                            String baseline, String candidate,
                                            String caseName, Object occurrenceIndex) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("status", status);
        item.put("endpoint", endpoint);
        item.put("statusLabel", MigrationDiffTaxonomy.label(status));
        item.put("path", path);
        item.put("field", field);
        item.put("type", type);
        item.put("diffClass", diffClass);
        item.put("policySource", policySource);
        item.put("baseline", baseline);
        item.put("candidate", candidate);
        item.put("caseName", caseName);
        item.put("occurrenceIndex", occurrenceIndex instanceof Number n ? n.intValue() : 0);
        return item;
    }

    private static String statusOfDiff(Map<String, Object> diff, String verdict) {
        return MigrationDiffTaxonomy.ofDiff(text(diff.get("level")), text(diff.get("type")),
                text(diff.get("diffClass")), Boolean.TRUE.equals(diff.get("hardFail")), verdict);
    }

    private static String statusOfNoDiff(Map<String, Object> api, boolean compare) {
        return MigrationDiffTaxonomy.ofNoDiff(text(api.get("verdict")),
                !Boolean.FALSE.equals(api.get("hasBaseline")),
                !Boolean.FALSE.equals(api.get("hasCandidate")), compare);
    }

    private static String fieldOf(String path) {
        if (path == null || path.isBlank()) {
            return "";
        }
        String[] parts = path.split("\\.");
        for (int i = parts.length - 1; i >= 0; i--) {
            String part = parts[i].replaceAll("\\[\\d+\\]", "").trim();
            if (!part.isEmpty()) {
                return part;
            }
        }
        return "";
    }

    private static List<Map<String, Object>> apiGroups(List<Map<String, Object>> apis, JsonNode runs) {
        Map<String, Map<String, Object>> groups = new LinkedHashMap<>();
        for (Map<String, Object> api : apis) {
            String caseId = String.valueOf(api.get("caseId"));
            String name = String.valueOf(api.get("caseName"));
            String baseId = sideCaseId(api, "baselineCaseId", caseId);
            String candId = sideCaseId(api, "candidateCaseId", caseId);
            String logicalKey = text(api.get("logicalCaseKey"));
            // 跨轮 caseId 各带时间戳；同一逻辑用例应按 logicalCaseKey 聚成一组，
            // 没有逻辑键时才退回样本 caseId，避免 baseline-only / candidate-only 被拆卡。
            String groupKey = logicalKey.isEmpty() ? caseId : logicalKey;
            Map<String, Object> group = groups.computeIfAbsent(groupKey, k -> {
                Map<String, Object> g = new LinkedHashMap<>();
                g.put("caseId", caseId);
                g.put("caseName", name);
                g.put("baselineCaseId", baseId);
                g.put("candidateCaseId", candId);
                g.put("logicalCaseKey", logicalKey);
                g.put("apis", new ArrayList<Map<String, Object>>());
                return g;
            });
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> bucket = (List<Map<String, Object>>) group.get("apis");
            bucket.add(api);
        }
        // 无 API 证据的 case 没有 apiViews 可依附，但从 run.json 已能拿到身份与真实状态：
        // 补成空 API 分组，避免 HTML 只显示 API 用例而漏掉前置失败 / 纯断言 / 跳过。
        Map<String, Map<String, Object>> caseOnly = new LinkedHashMap<>();
        for (String side : new String[] {"baseline", "candidate"}) {
            for (JsonNode c : runs.path(side).path("cases")) {
                String caseId = c.path("caseId").asText("");
                String logicalKey = c.path("logicalCaseKey").asText("");
                String groupKey = logicalKey.isEmpty() ? caseId : logicalKey;
                if (groupKey.isEmpty()) {
                    continue;
                }
                Map<String, Object> group = caseOnly.computeIfAbsent(groupKey, k -> {
                    Map<String, Object> g = new LinkedHashMap<>();
                    g.put("caseId", caseId);
                    g.put("caseName", caseId);
                    g.put("baselineCaseId", "");
                    g.put("candidateCaseId", "");
                    g.put("logicalCaseKey", logicalKey);
                    g.put("apis", new ArrayList<Map<String, Object>>());
                    return g;
                });
                group.put("baselineCaseId", "baseline".equals(side) ? caseId : group.get("baselineCaseId"));
                group.put("candidateCaseId", "candidate".equals(side) ? caseId : group.get("candidateCaseId"));
                String scenario = c.path("scenario").asText("");
                if (!scenario.isBlank() && caseId.equals(group.get("caseId"))) {
                    group.put("caseName", scenario);
                }
            }
        }
        for (Map.Entry<String, Map<String, Object>> entry : caseOnly.entrySet()) {
            groups.putIfAbsent(entry.getKey(), entry.getValue());
        }

        List<Map<String, Object>> out = new ArrayList<>(groups.values());
        for (Map<String, Object> group : out) {
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> bucket = (List<Map<String, Object>>) group.get("apis");
            group.put("count", bucket.size());
            // 组头要能一句话交代"这条用例在两轮里各自跑成什么样"：状态、时长、起跑时刻。
            // 这些事实原本在两张 run detail 表里，与比对表重复三遍；现在并到 case 头，只出现一次。
            // 两轮 caseId 含各自时间戳，不能互查；各轮用各轮的 id，
            // 缺失时退回跨轮稳定的 logicalCaseKey。
            String logicalKey = text(group.get("logicalCaseKey"));
            group.putAll(caseFacts(runs.path("baseline"),
                    text(group.get("baselineCaseId")), logicalKey, "base"));
            group.putAll(caseFacts(runs.path("candidate"),
                    text(group.get("candidateCaseId")), logicalKey, "cand"));
            int blocking = 0;
            int blocked = 0;
            int mismatch = 0;
            int missing = 0;
            int extra = 0;
            int ignored = 0;
            String caseVerdict = "EQUAL";
            for (Map<String, Object> api : bucket) {
                String verdict = String.valueOf(api.get("verdict"));
                int rank = MigrationComparator.Verdict.rank(verdict);
                if (rank == MigrationComparator.Verdict.FAIL.ordinal()) {
                    blocking++;
                }
                if (rank == MigrationComparator.Verdict.BLOCKED.ordinal()) {
                    blocked++;
                }
                if (api.get("diffs") instanceof List<?> diffs) {
                    for (Object d : diffs) {
                        if (d instanceof Map<?, ?> diff) {
                            String status = MigrationDiffTaxonomy.ofDiff(
                                    text(diff.get("level")), text(diff.get("type")),
                                    text(diff.get("diffClass")), Boolean.TRUE.equals(diff.get("hardFail")),
                                    verdict);
                            switch (status) {
                                case MigrationDiffTaxonomy.MISMATCH -> mismatch++;
                                case MigrationDiffTaxonomy.MISSING -> missing++;
                                case MigrationDiffTaxonomy.EXTRA -> extra++;
                                case MigrationDiffTaxonomy.IGNORED -> ignored++;
                                default -> { }
                            }
                        }
                    }
                }
                if (verdictRank(verdict) > verdictRank(caseVerdict)) {
                    caseVerdict = verdict;
                }
            }
            if (bucket.isEmpty()) {
                // 没有 API 证据可比对时不能显示 MATCH 假绿；真实用例状态由 caseResults 单独呈现。
                caseVerdict = "FAIL";
            }
            group.put("blocking", blocking);
            group.put("blocked", blocked);
            group.put("mismatch", mismatch);
            group.put("missing", missing);
            group.put("extra", extra);
            group.put("ignored", ignored);
            group.put("caseVerdict", caseVerdict);
            group.put("caseVerdictLabel", verdictLabel(caseVerdict));
        }
        return out;
    }

    private static String sideCaseId(Map<String, Object> api, String sideKey, String fallback) {
        String value = text(api.get(sideKey));
        return value.isEmpty() ? fallback : value;
    }

    private static String text(Object value) {
        return value == null || "null".equals(String.valueOf(value)) ? "" : String.valueOf(value);
    }

    /**
     * 某条用例在某一轮里的执行事实；该轮没有这条用例时给出空串，模板按"未采集"渲染。
     *
     * <p>匹配顺序：本轮 caseId → 本轮 outcomeId → 跨轮稳定的 logicalCaseKey。
     * 只靠 caseId 会把 baseline 的时间戳 id 错套到 candidate 上，候选事实永远找不到。</p>
     */
    private static Map<String, Object> caseFacts(JsonNode side, String caseId, String logicalKey,
                                                 String prefix) {
        Map<String, Object> facts = new LinkedHashMap<>();
        facts.put(prefix + "Found", false);
        facts.put(prefix + "Status", "");
        facts.put(prefix + "StatusInferred", false);
        facts.put(prefix + "Duration", "");
        facts.put(prefix + "StartedAt", "");
        facts.put(prefix + "Host", side.path("run").path("host").asText(""));
        facts.put(prefix + "RunId", side.path("run").path("runId").asText(""));
        boolean evidenceOnly = "EVIDENCE".equalsIgnoreCase(
                side.path("run").path("caseSource").asText("EVIDENCE"));
        for (JsonNode c : side.path("cases")) {
            String candidateCaseId = c.path("caseId").asText("");
            String outcomeId = c.path("outcomeId").asText("");
            boolean matched = (!caseId.isEmpty() && caseId.equals(candidateCaseId))
                    || (!caseId.isEmpty() && caseId.equals(outcomeId))
                    || (!logicalKey.isEmpty() && logicalKey.equals(c.path("logicalCaseKey").asText("")));
            if (!matched) {
                continue;
            }
            facts.put(prefix + "Found", true);
            facts.put(prefix + "Status", statusOf(c.path("status").asText("")));
            facts.put(prefix + "StatusInferred", evidenceOnly || c.path("statusInferred").asBoolean(false));
            facts.put(prefix + "Duration", humanDuration(c.path("durationMs").asLong(0)));
            facts.put(prefix + "StartedAt", c.path("startedAt").asText(""));
            break;
        }
        return facts;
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
        boolean evidenceOnly = "EVIDENCE".equalsIgnoreCase(view.get("caseSource").toString());
        List<Map<String, Object>> cases = new ArrayList<>();
        int apiTotal = 0;
        int slowest = 0;
        long wallTotal = 0;
        for (JsonNode c : side.path("cases")) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("caseId", c.path("caseId").asText("-"));
            item.put("feature", c.path("feature").asText(""));
            item.put("scenario", c.path("scenario").asText(""));
            // case 名：有场景名写场景名，否则写绑定的用例名（caseId）；两者相同就不再重复显示 id。
            String caseId = item.get("caseId").toString();
            String scenario = item.get("scenario").toString();
            item.put("caseName", scenario.isBlank() ? caseId : scenario);
            item.put("showCaseId", !scenario.isBlank() && !scenario.equals(caseId));
            item.put("status", statusOf(c.path("status").asText("")));
            item.put("statusInferred", evidenceOnly || c.path("statusInferred").asBoolean(false));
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

    /** 状态码 → 徽标配色类：2xx/3xx 绿（ok）、4xx/5xx 与缺失一律中性灰（na）。
     *  迁移场景里 401 / 500 往往正是用例的期望结果，不应按"失败"染红；
     *  真正的回归由 code 字段的 CHANGED 行与 API verdict 表达。 */
    private static String statusClass(Object code) {
        int value = code instanceof Integer ? (Integer) code : 0;
        if (value <= 0 || value >= 400) {
            return "na";
        }
        return "ok";
    }

    private static String statusOf(String raw) {
        String value = raw == null ? "" : raw.trim();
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
        view.put("verdict", text(summary, "verdict"));
        view.put("verdictLabel", verdictLabel(text(summary, "verdict")));
        view.put("mismatch", summary.path("mismatch").asInt(0));
        view.put("missing", summary.path("missing").asInt(0));
        view.put("extra", summary.path("extra").asInt(0));
        view.put("ignoredFields", summary.path("ignoredFields").asInt(0));
        view.put("blockedApis", summary.path("blockedApis").asInt(0));
        return view;
    }

    /**
     * Build the four-state case-result summary view.
     *
     * @param node    the caseResults JSON node
     * @param compare whether this is a two-round comparison
     * @return the renderer model map
     */
    private static Map<String, Object> caseResultsView(final JsonNode node,
                                                       final boolean compare) {
        Map<String, Object> view = new LinkedHashMap<>();
        Map<String, Object> baseline = new LinkedHashMap<>();
        Map<String, Object> candidate = new LinkedHashMap<>();
        for (CaseResult result : CaseResult.values()) {
            String key = result.name().toLowerCase(Locale.ROOT);
            baseline.put(key, node.path("baseline").path(key).asInt(0));
            candidate.put(key, node.path("candidate").path(key).asInt(0));
        }
        baseline.put("total", node.path("baseline").path("total").asInt(0));
        candidate.put("total", node.path("candidate").path("total").asInt(0));
        view.put("baseline", baseline);
        view.put("candidate", candidate);
        Map<String, Object> diffs = new LinkedHashMap<>();
        for (ResultCategory category : ResultCategory.values()) {
            String key;
            if (category == ResultCategory.INCOMPLETE_EVIDENCE) {
                key = "incompleteEvidence";
            } else {
                key = category.name().toLowerCase(Locale.ROOT);
            }
            diffs.put(key, node.path("diffs").path(key).asInt(0));
        }
        view.put("diffs", diffs);
        view.put("compare", compare);
        view.put("outcomeAvailable", node.path("outcomeAvailable").asBoolean(true));
        view.put("inferredCases", node.path("inferredCases").asInt(0));
        return view;
    }

    private static List<Map<String, Object>> caseResultDiffViews(
            final JsonNode array) {
        List<Map<String, Object>> views = new ArrayList<>();
        for (JsonNode d : array) {
            if (MigrationDiffTaxonomy.EQUAL.equals(d.path("category").asText(""))) {
                continue;
            }
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("caseKey", d.path("caseKey").asText(""));
            view.put("baseline", d.path("baseline").asText(""));
            view.put("candidate", d.path("candidate").asText(""));
            view.put("category", d.path("category").asText(""));
            String label = resultCategoryLabel(d.path("category").asText(""));
            view.put("categoryLabel", label);
            view.put("baselineOccurrences",
                    d.path("baselineOccurrences").asInt(0));
            view.put("candidateOccurrences",
                    d.path("candidateOccurrences").asInt(0));
            views.add(view);
        }
        return views;
    }

    private static String resultCategoryLabel(final String category) {
        return switch (category) {
            case "ADDED" -> "Added";
            case "MISSING" -> "Missing";
            case "DUPLICATE" -> "Duplicate";
            case "INCOMPLETE_EVIDENCE" -> "Evidence gap";
            default -> "Changed";
        };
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

    private List<Map<String, Object>> apiViews(JsonNode apis, Map<String, String> caseNames) throws IOException {
        List<Map<String, Object>> views = new ArrayList<>();
        for (JsonNode api : apis) {
            JsonNode baseline = api.path("baseline");
            JsonNode candidate = api.path("candidate");
            String caseId = api.path("caseId").asText("");
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("stableKey", api.path("stableKey").asText(""));
            view.put("caseId", caseId);
            view.put("logicalCaseKey", api.path("logicalCaseKey").asText(""));
            // 比对区以 case 为第一维度：组头写场景名（无名字时退回 id），不写 "case <id>"。
            view.put("caseName", caseId.isEmpty() || "-".equals(caseId)
                    ? "uncased" : caseNames.getOrDefault(caseId, caseId));
            view.put("headMethod", api.path("method").asText(""));
            view.put("headPath", api.path("basePath").asText("") + api.path("endpoint").asText(""));
            view.put("entityName", api.path("entityName").asText(""));
            view.put("method", api.path("method").asText(""));
            view.put("basePath", api.path("basePath").asText(""));
            view.put("endpoint", api.path("endpoint").asText(""));
            view.put("occurrenceIndex", api.path("occurrenceIndex").asInt(0));
            view.put("elapsedMs", Math.max(0L, baseline.path("elapsedMs").asLong(0L))
                    + Math.max(0L, candidate.path("elapsedMs").asLong(0L)));
            view.put("verdict", api.path("verdict").asText(""));
            view.put("verdictLabel", verdictLabel(view.get("verdict").toString()));
            view.put("blocked", api.path("blocked").asBoolean(false));
            view.put("blockedReason", api.path("blockedReason").asText(""));
            view.put("failureStack", api.path("failureStack").asText(""));
            view.put("diffs", diffViews(api.path("diffs")));
            // diffCount 只数参与裁决的差异：命中 ignore.paths 的记 IGNORE，单列 ignoredCount。
            int counted = 0;
            int ignored = 0;
            for (JsonNode diff : api.path("diffs")) {
                if ("IGNORE".equals(diff.path("level").asText(""))) {
                    ignored++;
                } else {
                    counted++;
                }
            }
            view.put("diffCount", counted);
            view.put("ignoredCount", ignored);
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
            view.put("baseStatusClass", statusClass(view.get("baseCode")));
            view.put("candStatusClass", statusClass(view.get("candCode")));
            // 用例期望状态码属于测试结果轴：不参与 baseline/candidate 比对裁决，
            // 单独在 API 明细上标出 Expected / Actual，避免与比对 Mismatch 混淆。
            JsonNode expectedStatusNode = baseline.path("response").path("expectedStatus");
            if (expectedStatusNode.isMissingNode() || expectedStatusNode.isNull()) {
                expectedStatusNode = candidate.path("response").path("expectedStatus");
            }
            int expectedStatus = expectedStatusNode.isNumber() ? expectedStatusNode.asInt() : 0;
            int baseCode = ((Number) view.get("baseCode")).intValue();
            int candCode = ((Number) view.get("candCode")).intValue();
            view.put("expectedStatus", expectedStatus);
            view.put("statusExpectationMismatch", expectedStatus > 0
                    && ((hasBaseline && baseCode != expectedStatus)
                        || (hasCandidate && candCode != expectedStatus)));
            // 明细展开时才需要的执行事实：完整 URL 与起跑时刻。折叠在行里会撑长度量，收进明细最合适。
            view.put("baseUrl", hasBaseline ? baseline.path("url").asText("") : "");
            view.put("candUrl", hasCandidate ? candidate.path("url").asText("") : "");
            view.put("baseStartedAt", hasBaseline ? baseline.path("startedAt").asText("") : "");
            view.put("candStartedAt", hasCandidate ? candidate.path("startedAt").asText("") : "");
            view.put("delta", delta(hasBaseline ? baseline.path("elapsedMs").asLong(0) : 0,
                    hasCandidate ? candidate.path("elapsedMs").asLong(0) : 0, hasBaseline && hasCandidate));
            // 单轮模式用：只取"存在的那一侧"，模板据此渲染单列执行事实（不摆第二列空壳）。
            view.put("singleCode", hasBaseline ? view.get("baseCode") : view.get("candCode"));
            view.put("singleElapsed", hasBaseline ? view.get("baseElapsed") : view.get("candElapsed"));
            view.put("singleBytes", hasBaseline ? view.get("baseBytes") : view.get("candBytes"));
            view.put("singleUrl", hasBaseline ? view.get("baseUrl") : view.get("candUrl"));
            view.put("singleStartedAt", hasBaseline ? view.get("baseStartedAt") : view.get("candStartedAt"));
            view.put("singleFound", hasBaseline || hasCandidate);
            view.put("baselineJson", hasBaseline ? pretty(baseline) : "");
            view.put("candidateJson", hasCandidate ? pretty(candidate) : "");
            // API 语义分块：请求行 / query / path / form / cookie / 请求头 / 请求正文 +
            // 响应状态 / 响应头 / 响应正文。报告只按这些块展示与标记差异，不再整坨 JSON 对贴。
            view.put("sections", sections(api, baseline, candidate, hasBaseline, hasCandidate));
            List<Map<String, Object>> allSections = castSections(view.get("sections"));
            view.put("requestSections", pickGroup(allSections, "request"));
            view.put("responseSections", pickGroup(allSections, "response"));
            views.add(view);
        }
        return views;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> castSections(Object sections) {
        return sections instanceof List ? (List<Map<String, Object>>) sections : List.of();
    }

    /** 明细分两栏：请求侧与响应侧，模板一次渲染一栏。
     *  两侧都没采到的分区直接不渲染——"这条调用本来就没有 query / form / 请求头 / payload"不是差异，
     *  写一行 `not captured` 只是把没采到的分区名列一遍，读者还得自己去猜哪些字段真没比。 */
    private static List<Map<String, Object>> pickGroup(List<Map<String, Object>> sections, String group) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> section : sections) {
            if (!group.equals(section.get("group"))) {
                continue;
            }
            if (isPlainEmpty(section)) {
                continue;
            }
            out.add(section);
        }
        return out;
    }

    /** 空分区：没有任何字段可展示（head 一定非空，正文两侧都没采到也算空）。 */
    private static boolean isPlainEmpty(Map<String, Object> section) {
        if (section.get("rows") instanceof List && !((List<?>) section.get("rows")).isEmpty()) {
            return false;
        }
        if ("body".equals(section.get("kind")) || "json".equals(section.get("kind"))) {
            return Boolean.TRUE.equals(section.get("empty"));
        }
        return true;
    }

    /**
     * 一个 API 的语义分块视图。
     *
     * <p>为什么不再整条记录对贴 JSON：迁移要看的是"这条 API 的请求与响应变没变"——请求行、
     * query / path / form 参数、请求头、请求正文、响应状态、响应头、响应正文。记录里的
     * order / sha256 / sidecar / 时间戳 / 字节数属于执行元数据，只在头部小字出现一次，
     * 不参与展示级对贴，也不该占满页面。</p>
     */
    private List<Map<String, Object>> sections(JsonNode api, JsonNode baseline, JsonNode candidate,
                                               boolean hasBaseline, boolean hasCandidate) {
        Map<String, String> levels = diffLevels(api.path("diffs"));
        List<Map<String, Object>> out = new ArrayList<>();
        JsonNode baseReq = baseline.path("request");
        JsonNode candReq = candidate.path("request");
        JsonNode baseResp = baseline.path("response");
        JsonNode candResp = candidate.path("response");

        // 请求行不再单独成段：method / path 就是上面接口行的主键（stableKey 里带着，变了就配不上对），
        // url 只差 host，属于两轮环境差异，已在总览的 Host 提示里说清。
        out.add(mapSection("request.queryParams", "query parameters",
                baseReq.path("queryParams"), candReq.path("queryParams"), levels,
                hasBaseline, hasCandidate, false));
        out.add(mapSection("request.pathParams", "path parameters",
                baseReq.path("pathParams"), candReq.path("pathParams"), levels,
                hasBaseline, hasCandidate, false));
        out.add(mapSection("request.formParams", "form parameters",
                baseReq.path("formParams"), candReq.path("formParams"), levels,
                hasBaseline, hasCandidate, false));
        // 请求头一定展示：两侧都没采到时要写明"没有"，否则读者无法区分"没变"与"没采"。
        out.add(mapSection("request.headers", "request headers",
                baseReq.path("headers"), candReq.path("headers"), levels,
                hasBaseline, hasCandidate, true));
        out.add(bodySection("request.body", "request payload",
                bodyText(api, "baselineRequestBody", baseline, "request"),
                bodyText(api, "candidateRequestBody", candidate, "request"), levels,
                hasBaseline, hasCandidate));
        out.add(statusSection(baseResp, candResp, hasBaseline, hasCandidate));
        out.add(mapSection("response.headers", "response headers",
                baseResp.path("headers"), candResp.path("headers"), levels,
                hasBaseline, hasCandidate, true));
        out.add(mapSection("response.cookies", "response cookies",
                baseResp.path("cookies"), candResp.path("cookies"), levels,
                hasBaseline, hasCandidate, false));
        out.add(bodySection("response.body", "response body",
                bodyText(api, "baselineResponseBody", baseline, "response"),
                bodyText(api, "candidateResponseBody", candidate, "response"), levels,
                hasBaseline, hasCandidate));
        return out;
    }

    /**
     * 取一侧的正文原文：优先用 comparator 摘进报告的那份（副作用是完整的），
     * 老报告或手工构造的 JSON 里可能只有记录内的 {@code body.text} 甚至直接是字符串，一并兜住。
     */
    private static String bodyText(JsonNode api, String embeddedField, JsonNode record, String section) {
        String embedded = api.path(embeddedField).asText("");
        if (!embedded.isEmpty()) {
            return embedded;
        }
        JsonNode body = record.path(section).path("body");
        if (body.isTextual()) {
            return body.asText();
        }
        return body.path("text").asText("");
    }

    /** 差异路径 → 级别，供各行标 ERROR / WARN。 */
    private Map<String, String> diffLevels(JsonNode diffs) {
        Map<String, String> levels = new HashMap<>();
        for (JsonNode diff : diffs) {
            levels.put(diff.path("path").asText(""), diff.path("level").asText(""));
        }
        return levels;
    }

    private Map<String, Object> statusSection(JsonNode baseResp, JsonNode candResp,
                                              boolean hasBaseline, boolean hasCandidate) {
        Map<String, Object> section = newSection("response.status", "response status", "status",
                hasBaseline, hasCandidate);
        addRow(section, "code",
                hasBaseline ? String.valueOf(baseResp.path("responseCode").asInt(0)) : "",
                hasCandidate ? String.valueOf(candResp.path("responseCode").asInt(0)) : "", "");
        return section;
    }

    /**
     * 追加一行"字段 · 基线值 · 候选值"。
     *
     * <p>四种状态：{@code SAME} / {@code CHANGED} / {@code MISSING}（只在基线有）/ {@code EXTRA}
     * （只在候选有）；另有 {@code IGNORED}——命中代码内策略 {@code ignorePaths} 的字段，
     * 值照实展示但不计入 changed，也不影响裁决。</p>
     */
    @SuppressWarnings("unchecked")
    private static void addRow(Map<String, Object> section, String name, String base, String cand,
                               String level) {
        addRow(section, name, base, cand, level, false);
    }

    private static void addRow(Map<String, Object> section, String name, String base, String cand,
                               String level, boolean informational) {
        String state;
        if (informational) {
            state = "INFO";
        } else if ("IGNORE".equals(level)) {
            state = "IGNORED";
        } else if (!base.isEmpty() && cand.isEmpty()) {
            state = "MISSING";
        } else if (base.isEmpty() && !cand.isEmpty()) {
            state = "EXTRA";
        } else if (base.equals(cand)) {
            state = "SAME";
        } else {
            state = "CHANGED";
        }
        if (!"SAME".equals(state) && !"IGNORED".equals(state) && !"INFO".equals(state)) {
            section.put("changedRows", (Integer) section.get("changedRows") + 1);
            section.put("changed", true);
        }
        if ("IGNORED".equals(state)) {
            section.put("ignoredRows", (Integer) section.get("ignoredRows") + 1);
        }
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("name", name);
        row.put("base", base);
        row.put("cand", cand);
        row.put("state", state);
        row.put("level", level.isEmpty() ? ("SAME".equals(state) ? "" : "WARN") : level);
        ((List<Map<String, Object>>) section.get("rows")).add(row);
    }

    private Map<String, Object> newSection(String key, String title, String kind,
                                           boolean hasBaseline, boolean hasCandidate) {
        Map<String, Object> section = new LinkedHashMap<>();
        section.put("key", key);
        section.put("title", title);
        section.put("kind", kind);
        section.put("group", key.startsWith("request") ? "request" : "response");
        section.put("hasBaseline", hasBaseline);
        section.put("hasCandidate", hasCandidate);
        section.put("rows", new ArrayList<Map<String, Object>>());
        section.put("changedRows", 0);
        section.put("ignoredRows", 0);
        section.put("changed", false);
        return section;
    }

    /** 键值块（参数 / 头 / cookie）：按名合并两侧，逐行标 SAME / CHANGED / MISSING / EXTRA。
     *
     * <p>请求头 / 响应头例外：整块按 <b>JSON 对象</b>渲染（两侧各一份），不再一个头一行。
     * 头的名字长短不一，拆成逐行后两列根本对不齐，读者还得自己找"基线有没有这个头"；
     * 一整段 JSON 直接左右对看，缺哪个头一眼就能看出来。</p> */
    private Map<String, Object> mapSection(String key, String title, JsonNode baseMap,
                                           JsonNode candMap, Map<String, String> levels,
                                           boolean hasBaseline, boolean hasCandidate,
                                           boolean alwaysShow) {
        Map<String, Object> section = newSection(key, title, "map", hasBaseline, hasCandidate);
        section.put("always", alwaysShow);
        section.put("emptyText", "request.headers".equals(key)
                ? "no request headers recorded for this call"
                : "response.headers".equals(key)
                ? "no response headers recorded"
                : "none captured on either side");
        Map<String, String> base = flatMap(baseMap);
        Map<String, String> cand = flatMap(candMap);
        if (isHeaderKey(key)) {
            section.put("kind", "json");
            Map<String, String> states = statesFor(key, base, cand, levels);
            section.put("baseLines", jsonLines(baseMap, states));
            section.put("candLines", jsonLines(candMap, states));
            section.put("empty", base.isEmpty() && cand.isEmpty());
            section.put("changed", !base.equals(cand));
            int changed = 0;
            for (String state : states.values()) {
                if ("CHANGED".equals(state) || "MISSING".equals(state) || "EXTRA".equals(state)) {
                    changed++;
                }
            }
            section.put("changedRows", changed);
            return section;
        }
        List<String> names = new ArrayList<>();
        for (String name : base.keySet()) {
            if (!names.contains(name)) {
                names.add(name);
            }
        }
        for (String name : cand.keySet()) {
            if (!names.contains(name)) {
                names.add(name);
            }
        }
        for (String name : names) {
            String level = levels.getOrDefault(key + "." + name.toLowerCase(Locale.ROOT), "");
            addRow(section, name, pick(base, name), pick(cand, name), level);
        }
        return section;
    }

    /** 头分区判定：只有这两块按整段 JSON 渲染。 */
    private static boolean isHeaderKey(String key) {
        return "request.headers".equals(key) || "response.headers".equals(key);
    }

    /** 正文块：能解析成 JSON 就两侧按 JSON 对象对看（变更行标色），否则给两侧原文。 */
    private Map<String, Object> bodySection(String key, String title, String baseText, String candText,
                                            Map<String, String> levels, boolean hasBaseline,
                                            boolean hasCandidate) {
        Map<String, Object> section = newSection(key, title, "body", hasBaseline, hasCandidate);
        section.put("baseText", baseText == null ? "" : baseText);
        section.put("candText", candText == null ? "" : candText);
        boolean empty = section.get("baseText").equals("") && section.get("candText").equals("");
        section.put("empty", empty);
        JsonNode baseJson = parseJson(baseText);
        JsonNode candJson = parseJson(candText);
        boolean json = baseJson != null && candJson != null;
        section.put("json", json);
        int changed = 0;
        if (json) {
            Map<String, String> base = flattenJson(baseJson);
            Map<String, String> cand = flattenJson(candJson);
            Map<String, String> states = statesFor(key, base, cand, levels);
            section.put("baseLines", jsonLines(baseJson, states));
            section.put("candLines", jsonLines(candJson, states));
            int ignored = 0;
            for (String state : states.values()) {
                if ("IGNORED".equals(state)) {
                    ignored++;
                } else if ("CHANGED".equals(state) || "MISSING".equals(state) || "EXTRA".equals(state)) {
                    changed++;
                }
            }
            section.put("ignoredRows", ignored);
        } else if (hasBaseline && hasCandidate) {
            changed = section.get("baseText").equals(section.get("candText")) ? 0 : 1;
        }
        section.put("changedRows", changed);
        section.put("changed", changed > 0);
        return section;
    }

    /** 逐路径算状态：两侧都有且相等是 SAME，只在一边是 MISSING / EXTRA，命中忽略配置是 IGNORED。 */
    private static Map<String, String> statesFor(String key, Map<String, String> base,
                                                 Map<String, String> cand, Map<String, String> levels) {
        Map<String, String> states = new LinkedHashMap<>();
        List<String> paths = new ArrayList<>(base.keySet());
        for (String path : cand.keySet()) {
            if (!paths.contains(path)) {
                paths.add(path);
            }
        }
        for (String path : paths) {
            String level = levels.getOrDefault(key + "." + path.toLowerCase(Locale.ROOT), "");
            String b = pick(base, path);
            String c = pick(cand, path);
            String state;
            if ("IGNORE".equals(level)) {
                state = "IGNORED";
            } else if (!b.isEmpty() && c.isEmpty()) {
                state = "MISSING";
            } else if (b.isEmpty() && !c.isEmpty()) {
                state = "EXTRA";
            } else if (b.equals(c)) {
                state = "SAME";
            } else {
                state = "CHANGED";
            }
            states.put(path, state);
        }
        return states;
    }

    /**
     * 按 JSON 原始顺序渲染成带状态的行：一行一处标点，变更行由模板上色。
     *
     * <p>按节点自身顺序走（快照里的顺序即上游下发的顺序），字段路径与 {@code flattenJson}
     * 保持一致（{@code a.b} / {@code a[0].b}），这样才能和差异键对上。</p>
     */
    private static List<Map<String, Object>> jsonLines(JsonNode node, Map<String, String> states) {
        List<Map<String, Object>> lines = new ArrayList<>();
        if (node != null) {
            emitJson(lines, node, "", "", "", true, states);
        }
        return lines;
    }

    private static void emitJson(List<Map<String, Object>> lines, JsonNode node, String path,
                                 String indent, String head, boolean last,
                                 Map<String, String> states) {
        boolean container = (node.isObject() || node.isArray()) && node.size() > 0;
        if (!container) {
            addJsonLine(lines, indent + head + node.toString() + (last ? "" : ","),
                    states.getOrDefault(path, ""));
            return;
        }
        addJsonLine(lines, indent + head + (node.isObject() ? "{" : "["), "");
        String inner = indent + "  ";
        int index = 0;
        int size = node.size();
        if (node.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> it = node.fields();
            while (it.hasNext()) {
                Map.Entry<String, JsonNode> field = it.next();
                index++;
                String childPath = path.isEmpty() ? field.getKey() : path + "." + field.getKey();
                emitJson(lines, field.getValue(), childPath, inner,
                        quote(field.getKey()) + " : ", index == size, states);
            }
        } else {
            for (JsonNode child : node) {
                String childPath = path + "[" + index + "]";
                index++;
                emitJson(lines, child, childPath, inner, "", index == size, states);
            }
        }
        addJsonLine(lines, indent + (node.isObject() ? "}" : "]") + (last ? "" : ","), "");
    }

    private static void addJsonLine(List<Map<String, Object>> lines, String text, String state) {
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("text", text);
        line.put("cls", "CHANGED".equals(state) ? "c"
                : ("MISSING".equals(state) || "EXTRA".equals(state)) ? "d"
                : "IGNORED".equals(state) ? "i" : "");
        lines.add(line);
    }

    private static String quote(String key) {
        try {
            return MAPPER.writeValueAsString(key);
        } catch (JsonProcessingException ex) {
            return "\"" + key + "\"";
        }
    }

    /** 顶栏时间只留到秒：纳秒精度在页面上纯噪音，而且会把右栏挤成三行。 */
    private static String shortTimestamp(String iso) {
        if (iso == null || iso.isEmpty()) {
            return "";
        }
        if (iso.length() < 19) {
            return iso;
        }
        return iso.substring(0, 19).replace('T', ' ') + "Z";
    }

    private static JsonNode parseJson(String text) {
        if (text == null) {
            return null;
        }
        String trimmed = text.strip();
        if (trimmed.isEmpty()) {
            return null;
        }
        char head = trimmed.charAt(0);
        if (head != '{' && head != '[') {
            return null;
        }
        try {
            return MAPPER.readTree(trimmed);
        } catch (IOException ex) {
            return null;
        }
    }

    /** JSON → 扁平的 {@code a.b[0].c → 值}；数组按下标走。 */
    private static Map<String, String> flattenJson(JsonNode node) {
        Map<String, String> out = new LinkedHashMap<>();
        collectFlatten(node, "", out, 0);
        return out;
    }

    private static void collectFlatten(JsonNode node, String prefix, Map<String, String> out, int depth) {
        if (node == null || node.isMissingNode() || depth > 24) {
            return;
        }
        if (node.isObject()) {
            node.fields().forEachRemaining(entry -> collectFlatten(entry.getValue(),
                    prefix.isEmpty() ? entry.getKey() : prefix + "." + entry.getKey(), out, depth + 1));
        } else if (node.isArray()) {
            for (int i = 0; i < node.size(); i++) {
                collectFlatten(node.get(i), prefix + "[" + i + "]", out, depth + 1);
            }
        } else {
            out.put(prefix, node.asText(""));
        }
    }

    private static Map<String, String> flatMap(JsonNode node) {
        Map<String, String> out = new LinkedHashMap<>();
        if (node == null || !node.isObject()) {
            return out;
        }
        node.fields().forEachRemaining(entry -> out.put(entry.getKey(), entry.getValue().asText("")));
        return out;
    }

    private static String pick(Map<String, String> map, String name) {
        String value = map.get(name);
        return value == null ? "" : value;
    }

    private List<Map<String, Object>> diffViews(JsonNode diffs) {
        List<Map<String, Object>> views = new ArrayList<>();
        for (JsonNode diff : diffs) {
            Map<String, Object> view = new LinkedHashMap<>();
            String level = diff.path("level").asText("");
            // 精确值口径：只认 IGNORE 与 MISMATCH，历史 VOLATILE / WARN 差异不再单独成态。
            String diffClass = "IGNORE".equals(level) ? "IGNORED" : "MISMATCH";
            String policySource = diff.path("policySource").asText("GLOBAL");
            if (policySource.isBlank()) {
                policySource = "GLOBAL";
            }
            view.put("path", diff.path("path").asText(""));
            view.put("type", diff.path("type").asText(""));
            view.put("level", level);
            view.put("baseline", diff.path("baseline").asText(""));
            view.put("candidate", diff.path("candidate").asText(""));
            view.put("diffClass", diffClass);
            view.put("policySource", policySource);
            view.put("policyScope", "STATUS".equals(policySource) ? "STATUS"
                    : "CODE".equals(policySource) ? "CODE" : "GLOBAL");
            view.put("hardFail", diff.path("hardFail").asBoolean(false));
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

    /** 溯源元数据视图（评审 #91）：旧报告无 metadata 节点时四项为空，模板据此隐藏整段。 */
    private static Map<String, Object> metadataView(JsonNode node) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("buildNumber", text(node, "buildNumber"));
        view.put("apiVersion", text(node, "apiVersion"));
        view.put("environment", text(node, "environment"));
        view.put("suite", text(node, "suite"));
        view.put("present", view.values().stream().anyMatch(v -> !((String) v).isEmpty()));
        return view;
    }

    /** verdict 严重度与展示标签统一委托比较器枚举，避免报告层另持一套口径。 */
    private static int verdictRank(String verdict) {
        return MigrationComparator.Verdict.rank(verdict);
    }

    /** 界面上不出现 EQUAL / FAIL 这类内部枚举：一律翻成人话。
     *  枚举留在 CSS 类（v-EQUAL）和筛选值里，标签只负责给人看。 */
    private static String verdictLabel(String verdict) {
        return MigrationComparator.Verdict.label(verdict);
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
