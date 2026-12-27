package com.hsbc.cmb.hk.dbb.automation.framework.report.render;

import com.fasterxml.jackson.databind.JsonNode;
import com.hsbc.cmb.hk.dbb.automation.framework.common.config.ConfigRegistry;
import com.hsbc.cmb.hk.dbb.automation.framework.common.config.ConfigReader;
import com.hsbc.cmb.hk.dbb.automation.framework.report.migration.MigrationDiffTaxonomy;
import com.hsbc.cmb.hk.dbb.automation.framework.report.model.TestOutcome;
import com.hsbc.cmb.hk.dbb.automation.framework.report.model.TestStep;
import freemarker.template.Configuration;
import freemarker.template.Template;
import freemarker.template.TemplateException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * index.html 聚合页（dashboard）——按 result 分组汇总 + 全用例链接。
 */
public final class AggregateBuilder {

    private static final Logger log = LoggerFactory.getLogger(AggregateBuilder.class);

    private static final Configuration FREEMARKER = new Configuration(Configuration.VERSION_2_3_34);

    static {
        FREEMARKER.setClassLoaderForTemplateLoading(AggregateBuilder.class.getClassLoader(), "templates/");
        FREEMARKER.setDefaultEncoding(StandardCharsets.UTF_8.name());
        FREEMARKER.setLogTemplateExceptions(false);
        FREEMARKER.setLocale(Locale.ROOT);
   }

    private AggregateBuilder() {
    }

    /** 渲染并写 {@code <dir>/index.html}；失败降级为纯链接列表。 */
    public static Path writeIndex(Path dir, List<TestOutcome> outcomes) {
        Path target = dir.resolve("index.html");
        // compare-only 输出根由 MigrationArtifactRefresh 补建 index 时没有 RunFinished
        // 的资产拷贝步骤；缺 assets/report-v2.css 会让整页样式丢失。
        StaticAssets.copyAssets(dir);
        try {
            Template template = FREEMARKER.getTemplate("index.ftl");
            String html;
            try (StringWriter sw = new StringWriter()) {
                Map<String, Object> model = indexModel(outcomes);
                model.putAll(MigrationReportLink.from(dir));
                List<Map<String, Object>> classLinks = MigrationReportLink.classLinks(dir);
                model.put("apiClassLinks", classLinks);
                Map<String, Object> apiSummary = apiSummary(dir, classLinks, model);
                model.put("apiSummary", apiSummary);
                if (Boolean.TRUE.equals(apiSummary.get("available"))) {
                    if (!Boolean.TRUE.equals(apiSummary.get("singleRound"))) {
                        model.put("apiCompare", apiComparePie(dir, apiSummary));
                        model.put("apiDiffBreakdown", apiDiffBreakdown(dir, apiSummary));
                    }
                    // compare-only 输出根没有 per-case JSON：用比对证据补齐 UI 统计图模型
                    if (outcomes.isEmpty()) {
                        applyApiStatsOverlay(dir, model);
                    }
                }
                template.process(model, sw);
                html = sw.toString();
            }
            Files.createDirectories(dir);
            Files.writeString(target, html, StandardCharsets.UTF_8);
        } catch (Throwable t) {
            log.warn("index render failed, degrading to plain list", t);
            try {
                Files.createDirectories(dir);
                Files.writeString(target, plainIndex(outcomes), StandardCharsets.UTF_8);
            } catch (IOException io) {
                log.error("even plain index write failed", io);
            }
        }
        return target;
    }

    /**
     * compare-only 输出根没有 per-case JSON：用 class-index.json 汇总出 KPI 与总览表所需的真实数据。
     * 老产物缺 class-index.json 时，仍从 latest.json / migration-report.json 的结论补齐 Statistics。
     */
    private static Map<String, Object> apiSummary(Path dir, List<Map<String, Object>> classLinks,
                                                  Map<String, Object> model) {
        Map<String, Object> out = new LinkedHashMap<>();
        boolean singleRound = !classLinks.isEmpty()
                && "true".equalsIgnoreCase(String.valueOf(classLinks.get(0).get("singleRound")));
        out.put("present", !classLinks.isEmpty());
        out.put("singleRound", singleRound);
        out.put("available", !classLinks.isEmpty() || model.containsKey("migrationLink"));
        int cases = 0;
        int passed = 0;
        int failed = 0;
        int errors = 0;
        int skipped = 0;
        int calls = 0;
        int blockingApis = 0;
        int blockingDiffs = 0;
        int mismatch = 0;
        int missing = 0;
        int extra = 0;
        int ignored = 0;
        int equal = 0;
        if (classLinks.isEmpty()) {
            out.put("classes", 0);
            out.put("cases", 0);
            out.put("passedCases", 0);
            out.put("failedCases", 0);
            out.put("errorCases", 0);
            out.put("skippedCases", 0);
            out.put("outcomeAvailable", false);
            out.put("outcomePartial", false);
            out.put("passPct", 0);
            out.put("apiCalls", intOf(model.get("migrationTotal")));
            out.put("blockingApis", intOf(model.get("migrationBlocking")));
            out.put("blockingDiffs", 0);
            out.put("blocking", intOf(model.get("migrationBlocking")));
            out.put("mismatch", intOf(model.get("migrationBlocking")));
            out.put("missing", 0);
            out.put("extra", 0);
            out.put("ignored", 0);
            out.put("equal", 0);
            out.put("blockedApis", intOf(model.get("migrationBlockedApis")));
            return out;
        }
        for (Map<String, Object> link : classLinks) {
            int c = intOf(link.get("cases"));
            cases += c;
            passed += Math.min(c, intOf(link.get("passedCases")));
            failed += Math.min(c, intOf(link.get("failedCases")));
            errors += Math.min(c, intOf(link.get("errorCases")));
            skipped += Math.min(c, intOf(link.get("skippedCases")));
            calls += intOf(link.get("occurrences"));
            blockingApis += intOf(link.get("blockingApis"));
            blockingDiffs += intOf(link.get("blocking"));
            mismatch += intOf(link.get("mismatch"));
            missing += intOf(link.get("missing"));
            extra += intOf(link.get("extra"));
            ignored += intOf(link.get("ignored"));
            equal += intOf(link.get("equal"));
        }
        out.put("classes", classLinks.size());
        // API calls 以 migration-report.json 的 apis[] 为权威（每对 baseline/candidate 记 1 次），
        // class-index.json 的 occurrences 之和应与之一致；缺报告 JSON 时回退 manifest 汇总，避免旧产物显示 0。
        JsonNode report = MigrationReportLink.reportJson(dir);
        if (report != null && report.path("apis").isArray() && !report.path("apis").isEmpty()) {
            calls = report.path("apis").size();
        }
        out.put("cases", cases);
        out.put("passedCases", passed);
        out.put("failedCases", failed);
        out.put("errorCases", errors);
        out.put("skippedCases", skipped);
        MigrationReportLink.TestOutcomeSummary outcome =
                MigrationReportLink.testOutcomeSummary(classLinks);
        out.put("outcomeAvailable", outcome.available());
        out.put("outcomePartial", outcome.partial());
        out.put("passPct", outcome.available() && cases > 0
                ? (int) Math.round(outcome.passed() * 100.0 / cases) : 0);
        out.put("apiCalls", calls);
        out.put("blockingApis", blockingApis);
        out.put("blockingDiffs", blockingDiffs);
        out.put("blocking", blockingApis);
        out.put("mismatch", mismatch);
        out.put("missing", missing);
        out.put("extra", extra);
        out.put("ignored", ignored);
        out.put("equal", equal);
        int blockedApis = 0;
        if (report != null) {
            blockedApis = report.path("summary").path("blockedApis").asInt(0);
            if (blockedApis == 0 && report.path("apis").isArray()) {
                for (JsonNode api : report.path("apis")) {
                    if (api.path("blocked").asBoolean(false)) {
                        blockedApis++;
                    }
                }
            }
        }
        // 缺报告 JSON 时回退 class-index.json 的调用级门禁计数
        if (report == null) {
            for (Map<String, Object> link : classLinks) {
                blockedApis += Math.min(intOf(link.get("occurrences")), intOf(link.get("blockedApis")));
            }
        }
        out.put("blockedApis", blockedApis);
        return out;
    }

    private static int intOf(Object value) {
        if (value instanceof Number n) {
            return n.intValue();
        }
        if (value instanceof String s) {
            try {
                return Integer.parseInt(s.trim());
            } catch (NumberFormatException ignored) {
                return 0;
            }
        }
        return 0;
    }

    /**
     * 从比对证据派生索引页统计图模型：Result distribution 按用例结果，
     * Comparison result 饼图按字段差异分类，Duration / Execution timing 按用例级真实耗时
     * （每个测试用例一条样本，baseline + candidate 两轮合计；不按 API 调用次数计数）。
     * 所有数字来自真实证据，未知 verdict 不计入任何结果段（fail-closed）。
     */
    private static void applyApiStatsOverlay(Path dir, Map<String, Object> model) {
        JsonNode report = MigrationReportLink.reportJson(dir);
        if (report == null) {
            return;
        }
        JsonNode apis = report.path("apis");
        if (!apis.isArray() || apis.isEmpty()) {
            return;
        }
        List<Long> durations = ReportView.caseDurations(report);
        Map<?, ?> summary = (Map<?, ?>) model.get("apiSummary");
        int cases = intOf(summary.get("cases"));
        boolean outcomeAvailable = Boolean.TRUE.equals(summary.get("outcomeAvailable"));
        int passedCases = outcomeAvailable ? intOf(summary.get("passedCases")) : 0;
        int failedCases = outcomeAvailable ? intOf(summary.get("failedCases")) : 0;
        int errorCases = outcomeAvailable ? intOf(summary.get("errorCases")) : 0;
        int skippedCases = outcomeAvailable ? intOf(summary.get("skippedCases")) : 0;
        model.put("outcomeAvailable", outcomeAvailable);
        model.put("outcomePartial", Boolean.TRUE.equals(summary.get("outcomePartial")));
        model.put("count", outcomeAvailable ? cases : 0);
        model.put("passCount", passedCases);
        model.put("failCount", failedCases);
        model.put("errorCount", errorCases);
        model.put("pendingCount", 0);
        model.put("skippedCount", skippedCases);
        model.put("warningCount", 0);
        model.put("passPct", pctOf(passedCases, cases));
        model.put("failPct", pctOf(failedCases, cases));
        model.put("errorPct", pctOf(errorCases, cases));
        model.put("pendingPct", 0);
        model.put("skippedPct", pctOf(skippedCases, cases));
        model.put("resultSegments", ReportView.segments(
                "PASS", "#16a34a", passedCases,
                "FAILURE", "#dc2626", failedCases,
                "ERROR", "#ea580c", errorCases,
                "PENDING", "#d97706", 0,
                "SKIPPED", "#94a3b8", skippedCases));

        model.put("durationBuckets", ReportView.caseDurationBuckets(durations));
        model.put("durationTotal", durations.size());
        model.put("durationUnit", "test case(s) · baseline + candidate");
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
        long wall = Math.max(0L, report.path("runs").path("baseline").path("run").path("durationMs").asLong(0L))
                + Math.max(0L, report.path("runs").path("candidate").path("run").path("durationMs").asLong(0L));
        Map<String, Object> timings = new LinkedHashMap<>();
        timings.put("unitLabel", "case");
        timings.put("total", SummaryHtmlRenderer.formatDuration(sum));
        timings.put("clockLabel", "Baseline + target");
        timings.put("clock", SummaryHtmlRenderer.formatDuration(wall > 0 ? wall : sum));
        timings.put("avg", SummaryHtmlRenderer.formatDuration(durations.isEmpty() ? 0 : Math.round(sum / (double) durations.size())));
        timings.put("max", SummaryHtmlRenderer.formatDuration(max));
        timings.put("min", SummaryHtmlRenderer.formatDuration(min));
        model.put("timings", timings);
    }

    /** Comparison result 饼图：只含参与比对的三类差异，Ignored 策略排除不进分母。 */
    private static Map<String, Object> apiComparePie(Path dir, Map<String, Object> apiSummary) {
        Map<String, Object> breakdown = apiDiffBreakdown(dir, apiSummary);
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

    /**
     * 字段级对比分类：以 migration-report.json 的 apis[].diffs 为权威来源，
     * 缺报告 JSON 时回退 class-index.json 计数，保证 index / email / case 同口径。
     */
    private static Map<String, Object> apiDiffBreakdown(Path dir, Map<String, Object> apiSummary) {
        JsonNode report = MigrationReportLink.reportJson(dir);
        if (report != null && report.path("apis").isArray() && !report.path("apis").isEmpty()) {
            return MigrationDiffTaxonomy.breakdown(report);
        }
        JsonNode summary = report == null ? null : report.path("summary");
        if (summary != null && summary.isObject() && summary.hasNonNull("verdict")) {
            Map<String, Integer> counts = new LinkedHashMap<>();
            counts.put(MigrationDiffTaxonomy.MISMATCH,
                    summary.path("mismatch").asInt(summary.path("withError").asInt(0)));
            counts.put(MigrationDiffTaxonomy.MISSING, summary.path("missing").asInt(0));
            counts.put(MigrationDiffTaxonomy.EXTRA, summary.path("extra").asInt(0));
            counts.put(MigrationDiffTaxonomy.IGNORED, summary.path("ignoredFields").asInt(0));
            return MigrationDiffTaxonomy.breakdown(counts);
        }
        Map<String, Integer> counts = new LinkedHashMap<>();
        counts.put(MigrationDiffTaxonomy.MISMATCH, intOf(apiSummary.get("mismatch")));
        counts.put(MigrationDiffTaxonomy.MISSING, intOf(apiSummary.get("missing")));
        counts.put(MigrationDiffTaxonomy.EXTRA, intOf(apiSummary.get("extra")));
        counts.put(MigrationDiffTaxonomy.IGNORED, intOf(apiSummary.get("ignored")));
        return MigrationDiffTaxonomy.breakdown(counts);
    }

    private static int pctOf(int part, int total) {
        return total == 0 ? 0 : (int) Math.round(part * 100.0 / total);
    }

    /** reportVersion：从首个用例取（全用例同值），空列表回退 1。index / 邮件报告共用。 */
    static int reportVersion(List<TestOutcome> outcomes) {
        return outcomes.isEmpty() ? 1 : outcomes.get(0).getReportVersion();
    }

    private static String plainIndex(List<TestOutcome> outcomes) {
        StringBuilder sb = new StringBuilder();
        sb.append("<!DOCTYPE html><html lang=\"en\"><head><meta charset=\"UTF-8\"><title>Test report</title>")
                .append("<link rel=\"stylesheet\" href=\"assets/report.css\"></head><body><h1>Test report</h1><ul>");
        for (TestOutcome o : outcomes) {
            String result = o.getResult() == null ? "UNKNOWN" : o.getResult().name();
            sb.append("<li class=\"result-").append(result.toLowerCase(Locale.ROOT)).append("\">")
                    .append("<a href=\"").append(HtmlRenderer.esc(o.getOutcomeId()))
                    .append("/").append(HtmlRenderer.esc(o.getOutcomeId())).append(".html\">")
                    .append(HtmlRenderer.esc(o.getName())).append("</a> — ").append(result)
                    .append("</li>");
        }
        sb.append("</ul></body></html>");
        return sb.toString();
    }

    /** index 模型：totals + feature 分组（含内联步骤）+ 标签云 + 成功率 + 项目名。 */
    static Map<String, Object> indexModel(List<TestOutcome> outcomes) {
        return summaryModel(outcomes, true);
    }

    /**
     * 单个 rerun 轮次的 mini index 模型。
     *
     * <p>输入是「该轮 attempt 的快照用例」（每条只有本轮 result/duration/window），
     * 因此 KPI、统计与 Feature overview 全部按该轮口径计算；不再嵌 Rerun tab，
     * 避免轮内二次递归。</p>
     */
    static Map<String, Object> rerunRoundModel(List<TestOutcome> outcomes) {
        return rerunRoundModel(outcomes, 0);
    }

    /** @param round 轮次号（&gt;1 时把 feature / scenario 链接改写到该轮独立页面）。 */
    static Map<String, Object> rerunRoundModel(List<TestOutcome> outcomes, int round) {
        Map<String, Object> model = summaryModel(outcomes, false);
        ReportView.applyRoundLinks(model, round);
        return model;
    }

    /** index / rerun 共用汇总模型；includeRerunRounds=false 时不递归构造 rerunRounds。 */
    private static Map<String, Object> summaryModel(List<TestOutcome> outcomes, boolean includeRerunRounds) {
        Map<String, Object> totals = JsonWriter.totals(outcomes);
        List<Map<String, Object>> groups = SummaryHtmlRenderer.featureGroups(outcomes);
        Map<String, TestOutcome> byId = new LinkedHashMap<>();
        for (TestOutcome o : outcomes) {
            byId.put(o.getOutcomeId(), o);
        }
        for (Map<String, Object> g : groups) {
            List<Map<String, Object>> scenarios = (List<Map<String, Object>>) g.get("scenarios");
            for (Map<String, Object> s : scenarios) {
                String link = (String) s.get("link");
                //  link 形如 <outcomeId>/<outcomeId>.html（2026-10-21 迁移），取末段文件名作 id
                String id = link.substring(link.lastIndexOf('/') + 1).replace(".html", "");
                s.put("steps", buildSteps(byId.get(id)));
            }
            featureStats(g, outcomes);
        }
        int count = outcomes.size();
        int failures = (int) outcomes.stream()
                .filter(o -> o.getResult() != null && o.getResult().isFailure()).count();
        int errorCount = ReportView.count(outcomes, "ERROR");
        int passCount = ReportView.count(outcomes, "PASS");
        int pendingCount = ReportView.count(outcomes, "PENDING");
        int skippedCount = ReportView.count(outcomes, "SKIPPED")
                + ReportView.count(outcomes, "IGNORED")
                + ReportView.count(outcomes, "UNDEFINED");
        int autoCount = (int) outcomes.stream().filter(o -> !o.isManual()).count();
        Map<String, Object> model = new LinkedHashMap<>();
        model.put("passCount", passCount);
        model.put("failCount", failures - errorCount);
        model.put("errorCount", errorCount);
        model.put("pendingCount", pendingCount);
        model.put("skippedCount", skippedCount);
        model.put("autoCount", autoCount);
        model.put("manualCount", count - autoCount);
        model.put("autoPct", ReportView.pct(autoCount, count));
        model.put("manualPct", ReportView.pct(count - autoCount, count));
        model.put("passPct", ReportView.pct(passCount, count));
        model.put("failPct", ReportView.pct(failures - errorCount, count));
        model.put("errorPct", ReportView.pct(errorCount, count));
        model.put("pendingPct", ReportView.pct(pendingCount, count));
        model.put("skippedPct", ReportView.pct(skippedCount, count));
        model.put("issuePct", ReportView.pct(failures + pendingCount, count));
        model.put("mixSegments", ReportView.segments(
                "auto", "#3b82f6", autoCount,
                "manual", "#0d9488", count - autoCount));
        model.put("resultSegments", ReportView.segments(
                "PASS", "#16a34a", passCount,
                "FAILURE", "#dc2626", failures - errorCount,
                "ERROR", "#ea580c", errorCount,
                "PENDING", "#d97706", pendingCount,
                "SKIPPED", "#94a3b8", skippedCount));
        model.put("durationBuckets", ReportView.durationBuckets(outcomes));
        //  Rerun 明细（2026-11-28 用户要求）：只含 attempt>=2 的轮次，按「轮次 → feature → case」
        //  聚合，供页面级 Rerun tab（rerun.ftl）逐轮展示；无重跑时为空列表，模板据此不渲染 tab。
        List<Map<String, Object>> rerunRounds =
                includeRerunRounds ? ReportView.rerunRounds(outcomes) : List.of();
        model.put("rerunRounds", rerunRounds);
        //  2026-12-01：R1 首跑只作 baseline，不计入 rerun 数量，但要能看该轮 case 成败。
        //  attemptRounds = R1 + 所有 rerun，专供 Rerun 面板内的「执行轮次」Tab；
        //  rerunCount 始终按 R2+ 算，页面级 Rerun 徽标与卡片副标题都用它。
        model.put("attemptRounds", includeRerunRounds
                ? ReportView.rerunRounds(outcomes, true) : List.of());
        //  rerunCount = 真实 R2+ 轮数，页面徽标与副标题一律按实际显示，不封顶。
        model.put("rerunCount", rerunRounds.size());
        //  跨轮总览（2026-11-29 用户要求"增加总览每轮柱状图"）：含首跑 R1，用于堆叠柱状图与
        //  「每轮开始/结束/通过数/失败数/成功率/失败率」汇总表；与 rerunRounds 同源同口径。
        List<Map<String, Object>> rerunOverview =
                includeRerunRounds ? ReportView.attemptBuckets(outcomes) : List.of();
        model.put("rerunOverview", rerunOverview);
        //  横轴刻度随数据动态变化（用户 2026-11-29 要求）：取自 overview 桶里的 axisMax，
        //  与条宽同一个数，模板只负责摆位置。
        model.put("rerunAxisTicks", ReportView.rerunAxisTicks(rerunOverview));
        model.put("env", ReportView.environment());
        model.put("browsers", ReportView.browsers());
        //  CI / 构建信息（顶栏构建链接）；本地运行无 Jenkins/GitLab 变量时 present=false，不渲染
        model.put("ci", ReportView.ciBuild());
        model.put("outcomes", outcomes);
        model.put("totals", totals);
        model.put("reportVersion", reportVersion(outcomes));
        model.put("count", count);
        model.put("failedCount", failures);
        model.put("allPassed", count > 0 && failures == 0);
        model.put("hasFailures", failures > 0);
        model.put("successRate", SummaryHtmlRenderer.successRate(count, failures));
        model.put("totalDurationText",
                SummaryHtmlRenderer.formatDuration(((Number) totals.get("duration")).longValue()));
        //  执行耗时汇总（Total / Clock / Average / Max / Min）：与邮件报告同口径，
        //  index / feature 都要展示（2026-10-22 用户反馈两块都缺"整个 case 执行总时长"）。
        model.put("timings", SummaryHtmlRenderer.timings(outcomes));
        //  运行窗口（generatedAt / startedAt / endedAt）：顶栏除报告名外的时间信息
        //  （2026-10-22 用户要求，index / feature / per-case / 邮件四处共用）。
        model.put("run", SummaryHtmlRenderer.runWindow(outcomes));
        model.put("groups", groups);
        model.put("tags", SummaryHtmlRenderer.tagCounts(outcomes));
        model.put("projectName", projectName());
        return model;
    }

    /** Feature 行统计（新设计：总览表需自动/手工、通过/失败/出错/待定、通过率与详情页链接）。 */
    private static void featureStats(Map<String, Object> g, List<TestOutcome> outcomes) {
        //  分组/链接只认稳定键 storyName；g.feature 是展示名，参与统计会漂移。
        String featureKey = String.valueOf(g.get("featureKey"));
        int total = ((List<?>) g.get("scenarios")).size();
        int auto = 0;
        int manual = 0;
        int pass = 0;
        int fail = 0;
        int err = 0;
        int pend = 0;
        for (TestOutcome o : outcomes) {
            String f = SummaryHtmlRenderer.featureKey(o);
            if (!featureKey.equals(f)) {
                continue;
            }
            if (o.isManual()) {
                manual++;
            } else {
                auto++;
            }
            switch (ReportView.key(o.getResult())) {
                case "PASS" -> pass++;
                case "FAILURE" -> fail++;
                case "ERROR" -> err++;
                case "PENDING" -> pend++;
                default -> {
                }
            }
        }
        g.put("scenarioCount", total);
        g.put("autoCount", auto);
        g.put("manualCount", manual);
        g.put("passCount", pass);
        g.put("failCount", fail);
        g.put("errorCount", err);
        g.put("pendingCount", pend);
        g.put("issueCount", fail + err + pend);
        g.put("passRate", ReportView.pct(pass, total));
        g.put("link", ReportView.featureSlug(featureKey) + ".html");
    }

    /** 把用例的步骤树拍平为带层级深度的列表（仅取渲染所需字段）。 */
    static List<Map<String, Object>> buildSteps(TestOutcome o) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (o != null) {
            flattenSteps(o.getTestSteps(), out, 0);
        }
        return out;
    }

    private static void flattenSteps(List<TestStep> steps, List<Map<String, Object>> out, int depth) {
        if (steps == null) {
            return;
        }
        for (TestStep st : steps) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("description", st.getDescription());
            m.put("result", st.getResult() == null ? null : st.getResult().name());
            m.put("depth", depth);
            String shot = st.getScreenshot();
            m.put("hasScreenshot", shot != null && !shot.isEmpty());
            out.add(m);
            flattenSteps(st.getChildren(), out, depth + 1);
        }
    }



    /**
     * 报告标题：读框架配置 {@code project.report.name}，缺省回退 {@code Test Report}。index / 邮件报告共用。
     *
     * <p>统一走 {@link ConfigReader#resolve}：系统属性 → 环境变量 → SPI 配置源 → 默认值，
     * 与框架其它配置读取链路一致，保证「所有报告使用同一个 name」。</p>
     */
    static String projectName() {
        String name = ConfigReader.resolve(ConfigRegistry.WEB_FRAMEWORK_PROJECT_NAME.key(),
                ConfigRegistry.WEB_FRAMEWORK_PROJECT_NAME.defaultValue());
        //  <b>未配置 → Test Report</b>：不再拿框架自带的默认值冒充"用户配的名字"
        //  （2026-10-22 用户要求：只显示配置的，没配置就显示 Test Report）。
        return name == null || name.isBlank() ? "Test Report" : name;
    }

    /** 测试用：渲染为字符串。 */
    public static String renderIndexToString(List<TestOutcome> outcomes) throws IOException, TemplateException {
        Template template = FREEMARKER.getTemplate("index.ftl");
        try (StringWriter sw = new StringWriter()) {
            template.process(indexModel(outcomes), sw);
            return sw.toString();
        }
    }
}
