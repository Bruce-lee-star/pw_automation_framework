package com.hsbc.cmb.hk.dbb.automation.framework.report.render;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hsbc.cmb.hk.dbb.automation.framework.report.config.PwReportsConfig;
import com.hsbc.cmb.hk.dbb.automation.framework.report.migration.MigrationComparator;
import com.hsbc.cmb.hk.dbb.automation.framework.report.migration.MigrationDiffTaxonomy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * index / email 对迁移/对比产物的「指针优先 + 同目录兼容探测 + 结论读取」统一入口（设计 §6.5）。
 *
 * <p>新流程由 CompareRunner 在 {@code <reportRoot>/api-compare/latest.json} 写显式指针，
 * 指向版本化目录 {@code api-compare/<comparisonId>/migration-report.html}；旧流程落根目录
 * {@code migration-report.html} 仍兼容探测。无产物时返回空 map，模板条件渲染让页面零变化。</p>
 */
public final class MigrationReportLink {

    public static final String HTML_FILE = "migration-report.html";
    public static final String JSON_FILE = "migration-report.json";
    public static final String POINTER_FILE = "api-compare/latest.json";
    public static final String CLASS_INDEX_FILE = "class-index.json";

    private static final Logger log = LoggerFactory.getLogger(MigrationReportLink.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private MigrationReportLink() {
    }

    /**
     * 探测 {@code dir} 下的对比产物，返回可直接并入 FreeMarker model 的键值。
     * 优先读取 latest.json 指针，旧根目录迁移产物作为兼容 fallback。
     */
    public static Map<String, Object> from(Path dir) {
        Map<String, Object> model = new LinkedHashMap<>();
        if (dir == null) {
            return model;
        }
        Path pointer = dir.resolve(POINTER_FILE);
        if (Files.isRegularFile(pointer)) {
            if (fromPointer(dir, pointer, model)) {
                applyDiffBreakdown(dir, model);
                applyTestOutcome(dir, model);
                return model;
            }
        }
        fromLegacy(dir, model);
        applyDiffBreakdown(dir, model);
        applyTestOutcome(dir, model);
        return model;
    }

    /** 真实 runner 结果的可用性：仅当所有测试类都有结果才算全量，部分可用需显式标注。 */
    public record TestOutcomeSummary(boolean available, boolean partial, int passed, int failed) {
    }

    /** index / email 共用的 runner 结果汇总口径，避免两处各自 OR 造成部分样本假全量。 */
    public static TestOutcomeSummary testOutcomeSummary(List<Map<String, Object>> classLinks) {
        int total = classLinks.size();
        int recorded = 0;
        int passed = 0;
        int failed = 0;
        for (Map<String, Object> link : classLinks) {
            if ("true".equalsIgnoreCase(String.valueOf(link.get("outcomeAvailable")))) {
                recorded++;
                passed += intOf(link.get("passedCases"));
                failed += intOf(link.get("failedCases")) + intOf(link.get("errorCases"));
            }
        }
        return new TestOutcomeSummary(recorded > 0 && recorded == total,
                recorded > 0 && recorded < total, passed, failed);
    }

    /** 从 class-index.json 汇总真实 runner 状态，供 email 与比对结果分离展示。 */
    private static void applyTestOutcome(Path dir, Map<String, Object> model) {
        if (!model.containsKey("migrationVerdict")) {
            return;
        }
        TestOutcomeSummary outcome = testOutcomeSummary(classLinks(dir));
        model.put("migrationOutcomeAvailable", outcome.available());
        model.put("migrationOutcomePartial", outcome.partial());
        model.put("migrationTestOutcome", outcome.available()
                ? "Test result: " + outcome.passed() + " passed · " + outcome.failed()
                        + " failed (from the test runner)"
                : outcome.partial()
                        ? "Test result: partially recorded (" + outcome.passed() + " passed · "
                                + outcome.failed() + " failed in recorded classes)"
                        : "Test result: runner outcome not recorded in this comparison");
    }

    private static int intOf(Object value) {
        if (value instanceof Number n) {
            return n.intValue();
        }
        try {
            return Integer.parseInt(String.valueOf(value).trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** index / email 共用的字段级对比分类（以 migration-report.json 中的 diffs 为准）。 */
    private static void applyDiffBreakdown(Path dir, Map<String, Object> model) {
        List<Map<String, Object>> links = classLinks(dir);
        if (!links.isEmpty() && "true".equalsIgnoreCase(String.valueOf(links.get(0).get("singleRound")))) {
            return;
        }
        JsonNode report = reportJson(dir);
        if (report != null && report.path("apis").isArray() && !report.path("apis").isEmpty()) {
            model.put("migrationDiffBreakdown", MigrationDiffTaxonomy.breakdown(report));
        }
    }

    /**
     * 读取对比产物同目录的 {@code class-index.json}，给 index.html 提供测试类总览链接。
     * 链接均经指针安全解析并改写为相对 {@code dir} 的路径；缺 manifest 时返回空列表，页面零变化。
     */
    public static List<Map<String, Object>> classLinks(Path dir) {
        if (dir == null) {
            return List.of();
        }
        Path html = resolveReportHtml(dir);
        if (html == null) {
            return List.of();
        }
        Path manifest = html.resolveSibling(CLASS_INDEX_FILE);
        if (!Files.isRegularFile(manifest)) {
            return List.of();
        }
        try {
            JsonNode manifestJson = MAPPER.readTree(manifest.toFile());
            JsonNode classes = manifestJson.path("classes");
            if (!classes.isArray()) {
                return List.of();
            }
            boolean singleRound = manifestJson.path("singleRound").asBoolean(false)
                    || !manifestJson.path("compare").asBoolean(true);
            Path base = dir.toAbsolutePath().normalize();
            String prefix = base.relativize(html.getParent().toAbsolutePath().normalize())
                    .toString().replace('\\', '/');
            if (!prefix.isEmpty() && !prefix.endsWith("/")) {
                prefix += "/";
            }
            List<Map<String, Object>> out = new ArrayList<>();
            for (JsonNode entry : classes) {
                String page = entry.path("pageHref").asText("");
                Path resolved = safeResolve(dir, prefix + page);
                if (resolved == null || !Files.isRegularFile(resolved)) {
                    continue;
                }
                Map<String, Object> row = new LinkedHashMap<>();
                entry.fields().forEachRemaining(f -> row.put(f.getKey(), f.getValue().asText()));
                row.put("singleRound", Boolean.toString(singleRound));
                row.put("pageHref", prefix + page);
                out.add(row);
            }
            return out;
        } catch (IOException | RuntimeException e) {
            log.warn("api class index unreadable: {}", manifest, e);
            return List.of();
        }
    }

    /** 安全解析当前指针（或旧根目录产物）指向的 migration-report.json，供 API 统计图读取真实证据。 */
    public static JsonNode reportJson(Path dir) {
        if (dir == null) {
            return null;
        }
        Path pointer = dir.resolve(POINTER_FILE);
        if (Files.isRegularFile(pointer)) {
            try {
                String json = MAPPER.readTree(pointer.toFile()).path("reportJson").asText("")
                        .replace('\\', '/');
                Path resolved = safeResolve(dir, json);
                if (resolved != null && Files.isRegularFile(resolved)) {
                    return MAPPER.readTree(resolved.toFile());
                }
            } catch (IOException | RuntimeException e) {
                log.warn("compare pointer json unreadable: {}", pointer, e);
            }
        }
        Path html = resolveReportHtml(dir);
        if (html != null) {
            Path sibling = html.resolveSibling(JSON_FILE);
            if (Files.isRegularFile(sibling)) {
                try {
                    return MAPPER.readTree(sibling.toFile());
                } catch (IOException | RuntimeException e) {
                    log.warn("migration report json unreadable: {}", sibling, e);
                }
            }
        }
        return null;
    }

    private static Path resolveReportHtml(Path dir) {
        Path pointer = dir.resolve(POINTER_FILE);
        if (Files.isRegularFile(pointer)) {
            try {
                String reportHtml = MAPPER.readTree(pointer.toFile()).path("reportHtml").asText("")
                        .replace('\\', '/');
                Path resolved = safeResolve(dir, reportHtml);
                if (resolved != null && Files.isRegularFile(resolved)) {
                    return resolved;
                }
            } catch (IOException | RuntimeException e) {
                log.warn("compare pointer unreadable: {}", pointer, e);
            }
        }
        Path legacy = dir.resolve(HTML_FILE);
        return Files.isRegularFile(legacy) ? legacy : null;
    }

    /** 指针里的相对路径必须解析在报告根目录内，防止篡改指针指向目录外文件。 */
    private static Path safeResolve(Path dir, String relative) {
        if (relative == null || relative.isBlank()) {
            return null;
        }
        try {
            Path target = Path.of(relative).normalize();
            if (target.isAbsolute() || target.startsWith("..")) {
                return null;
            }
            Path base = dir.toAbsolutePath().normalize();
            Path resolved = base.resolve(target);
            return resolved.startsWith(base) ? resolved : null;
        } catch (java.nio.file.InvalidPathException e) {
            return null;
        }
    }

    private static boolean fromPointer(Path dir, Path pointer, Map<String, Object> model) {
        try {
            JsonNode node = MAPPER.readTree(pointer.toFile());
            String reportHtml = node.path("reportHtml").asText("").replace('\\', '/');
            Path htmlPath = safeResolve(dir, reportHtml);
            if (htmlPath == null || !Files.isRegularFile(htmlPath)) {
                return false;
            }
            JsonNode summary = node.path("summary");
            if (summary.isMissingNode() || !summary.isObject()) {
                String reportJson = node.path("reportJson").asText("");
                Path jsonPath = safeResolve(dir, reportJson);
                if (jsonPath != null && Files.isRegularFile(jsonPath)) {
                    summary = MAPPER.readTree(jsonPath.toFile()).path("summary");
                }
            }
            model.put("migrationLink", reportHtml);
            model.put("migrationReportPath", reportHtml);
            applySummary(dir, model, summary);
            applyPointerDetails(model, node, reportHtml);
            return true;
        } catch (IOException | RuntimeException e) {
            log.warn("compare pointer unreadable: {}", pointer, e);
            return false;
        }
    }

    private static Map<String, Object> fromLegacy(Path dir, Map<String, Object> model) {
        if (!Files.isRegularFile(dir.resolve(HTML_FILE))) {
            return model;
        }
        model.put("migrationLink", HTML_FILE);
        model.put("migrationReportPath", HTML_FILE);
        Path json = dir.resolve(JSON_FILE);
        if (!Files.isRegularFile(json)) {
            return model;
        }
        try {
            JsonNode summary = MAPPER.readTree(json.toFile()).path("summary");
            applySummary(dir, model, summary);
            applyHostDetails(model, summary);
        } catch (IOException | RuntimeException e) {
            log.warn("migration report summary unreadable: {}", json, e);
        }
        return model;
    }

    private static void applySummary(Path dir, Map<String, Object> model, JsonNode summary) {
        // 字段分类表与 index 横幅均以 migration-report.json 为准；指针 summary 仅作无报告 JSON 时的回退，
        // 避免指针缺 blockedApis 时 email 漏报门禁状态。
        JsonNode report = reportJson(dir);
        JsonNode effective = report != null && report.path("summary").isObject()
                ? report.path("summary") : summary;
        if (effective == null || effective.isMissingNode()) {
            return;
        }
        summary = effective;
        String verdict = summary.path("verdict").asText("");
        if (verdict.isEmpty()) {
            return;
        }
        int blocking = summary.path("withError").asInt(0);
        int total = summary.path("totalApis").asInt(0);
        int hardFailures = summary.path("hardFailures").asInt(0);
        int blockedApis = summary.path("blockedApis").asInt(0);
        model.put("migrationVerdict", verdict);
        model.put("migrationVerdictLabel", verdictLabel(verdict));
        model.put("migrationBlocking", blocking);
        model.put("migrationTotal", total);
        model.put("migrationWithError", blocking);
        model.put("migrationHardFailures", hardFailures);
        model.put("migrationSummary", verdictLabel(verdict) + " (" + blocking + " mismatched calls)");
        model.put("migrationBlockedApis", blockedApis);
        model.put("migrationDetailedSummary", verdictLabel(verdict) + " · " + total + " API calls · "
                + blocking + " mismatched calls · " + hardFailures + " hard failures"
                + (blockedApis > 0 ? " · " + blockedApis + " blocked (status expectation check failed)" : ""));
    }

    private static String verdictLabel(String verdict) {
        return MigrationComparator.Verdict.label(verdict);
    }

    private static void applyPointerDetails(Map<String, Object> model, JsonNode pointer, String reportHtml) {
        JsonNode summary = pointer.path("summary");
        applyHostDetails(model, summary);
        model.put("migrationBaselineHost", pointer.path("baseline").path("baseUri").asText(""));
        model.put("migrationTargetHost", pointer.path("target").path("baseUri").asText(""));
        model.put("migrationBaselineRerunCases", pointer.path("baseline").path("rerunCases").asInt(0));
        model.put("migrationTargetRerunCases", pointer.path("target").path("rerunCases").asInt(0));
        // 编排失败时指针没有可比对 API，不能把 "No difference · 0 APIs · 0 mismatched calls" 当正常结论展示。
        if ("ERROR".equalsIgnoreCase(pointer.path("status").asText(""))) {
            String error = pointer.path("error").asText("").trim();
            if (!error.isEmpty()) {
                model.put("migrationSummary", "ERROR: " + error);
                model.put("migrationDetailedSummary", "Comparison failed before reporting APIs: " + error);
            }
        }
        String base = PwReportsConfig.baseUrl();
        if (base != null && !base.isBlank()) {
            model.put("migrationReportUrl", base + reportHtml);
        }
    }

    private static void applyHostDetails(Map<String, Object> model, JsonNode summary) {
        if (summary == null || summary.isMissingNode()) {
            return;
        }
        model.putIfAbsent("migrationWithError", summary.path("withError").asInt(0));
        model.putIfAbsent("migrationHardFailures", summary.path("hardFailures").asInt(0));
    }
}
