package com.hsbc.cmb.hk.dbb.automation.framework.report.render;

import com.hsbc.cmb.hk.dbb.automation.framework.report.config.PwReportsConfig;
import com.hsbc.cmb.hk.dbb.automation.framework.report.event.ScrubGate;
import com.hsbc.cmb.hk.dbb.automation.framework.report.model.AttemptRecord;
import com.hsbc.cmb.hk.dbb.automation.framework.report.model.TestOutcome;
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
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 聚合 HTML 出口——{@code monitor-failures.html} + 邮件报告共用的汇总模型
 * {@link #summaryModel(List)}。
 *
 * <p><b>{@code serenity-summary.html} 已于 2026-10-22 整页删除</b>（用户决定）：它与
 * {@code index.html} + {@code feature-*.html} 信息完全重复，且是三页里唯一没对齐顶栏的遗留页。
 * 删除范围：模板 {@code serenity-summary.ftl}、{@code writeSummary}、{@code SUMMARY_FILE}
 * 常量、{@code minimalSummary} 兜底页，以及 {@code LocalReportSink} 里的写盘调用。
 * {@code pw-summary.json} / {@code pw-summary.csv} 是<b>数据出口</b>（供 CI 与
 * 邮件插件消费），与 HTML 页无关，<b>保留不动</b>。
 *
 * <p>与旧实现的差异（有意）：
 * <ul>
 *   <li>数据源不同：旧版读 Serenity HTML/JSON + 跨进程 monitor-failures-by-owner.json；
 *       本类直接读 per-case TestOutcome（同进程内存对象，无第二解析层）；</li>
 *   <li><b>无 owner 维度</b>（用户决策 2026-10-16）：monitor 报告按 feature 分组，
 *       owner 通道待框架侧定义后再加；</li>
 *   <li>monitor 报告<b>无数据不落文件</b>（对齐旧行为，CI 侧「文件存在即有失败」语义不变）。</li>
 * </ul>
 *
 * <p>降级链与 {@link HtmlRenderer} 一致：模板异常 → 纯 Java 兜底页；单报告失败不拖累其余产物。
 */
public final class SummaryHtmlRenderer {

    private static final Logger log = LoggerFactory.getLogger(SummaryHtmlRenderer.class);

    /** 旧模块同名文件（MONITOR_FAILURE_FILE 常量）。 */
    public static final String MONITOR_FAILURE_FILE = "monitor-failures.html";

    private static final Configuration FREEMARKER = new Configuration(Configuration.VERSION_2_3_34);

    static {
        FREEMARKER.setClassLoaderForTemplateLoading(SummaryHtmlRenderer.class.getClassLoader(), "templates/");
        FREEMARKER.setDefaultEncoding(StandardCharsets.UTF_8.name());
        FREEMARKER.setLogTemplateExceptions(false);
        FREEMARKER.setLocale(Locale.ROOT);
   }

    private SummaryHtmlRenderer() {
    }

    // ---------------------------------------------------------------- monitor

    /**
     * 写 {@code monitor-failures.html}：监控失败独立报告（旧版 2026-10-11 拆出语义）。
     *
     * @return 文件路径；<b>无任何监控失败时返回 {@code null} 且不落文件</b>
     *        （对齐旧版：文件存在即有失败）
     */
    public static Path writeMonitorFailures(Path dir, List<TestOutcome> outcomes) {
        List<MonitorEntry> entries = monitorEntries(outcomes);
        if (entries.isEmpty()) {
            return null;
        }
        Path target = dir.resolve(MONITOR_FAILURE_FILE);
        try {
            Map<String, Object> model = new LinkedHashMap<>();
            model.put("baseHref", PwReportsConfig.baseUrl());
            model.put("totalFailures", entries.size());
            model.put("affectedScenarios", entries.stream().map(e -> e.scenario()).distinct().count());
            model.put("groups", monitorGroups(entries));
            model.put("failures", entriesAsMaps(entries));
            String html = process("monitor-failures.ftl", model);
            Files.createDirectories(dir);
            Files.writeString(target, html, StandardCharsets.UTF_8);
        } catch (Throwable t) {
            log.warn("monitor-failures HTML render failed (summary report unaffected)", t);
            return null;
        }
        return target;
    }

    // ---------------------------------------------------------------- model

    /**
     * 汇总模型：totals + feature 分组 + 失败概览 + 占比/环形图分段。
     *
     * <p>{@code serenity-summary.html} 删除后，唯一消费方是
     * {@link EmailReportRenderer}（邮件报告），故模型口径仍保留原样，邮件页不受影响。
     */
    static Map<String, Object> summaryModel(List<TestOutcome> outcomes) {
        Map<String, Object> model = new LinkedHashMap<>();
        Map<String, Object> totals = JsonWriter.totals(outcomes);
        List<Map<String, Object>> groups = featureGroups(outcomes);
        int count = outcomes.size();
        int failures = (int) outcomes.stream()
                .filter(o -> o.getResult() != null && o.getResult().isFailure()).count();
        model.put("totals", totals);
        model.put("count", count);
        model.put("failedCount", failures);
        model.put("allPassed", count > 0 && failures == 0);
        model.put("hasFailures", failures > 0);
        model.put("totalDuration", totals.get("duration"));
        model.put("totalDurationText", formatDuration(((Number) totals.get("duration")).longValue()));
        model.put("successRate", successRate(count, failures));
        model.put("featureCount", groups.size());
        model.put("tags", tagCounts(outcomes));
        model.put("groups", groups);
        model.put("failureList", failureRows(outcomes));
        // 新设计（docs/template-design）所需：分结果计数 / 占比 / 环形图分段 / 自动与手工
        int errorCount = ReportView.count(outcomes, "ERROR");
        int passCount = ReportView.count(outcomes, "PASS");
        int pendingCount = ReportView.count(outcomes, "PENDING");
        int skippedCount = ReportView.count(outcomes, "SKIPPED")
                + ReportView.count(outcomes, "IGNORED")
                + ReportView.count(outcomes, "UNDEFINED");
        int autoCount = (int) outcomes.stream().filter(o -> !o.isManual()).count();
        model.put("passCount", passCount);
        model.put("failCount", failures - errorCount);
        model.put("errorCount", errorCount);
        model.put("pendingCount", pendingCount);
        model.put("skippedCount", skippedCount);
        model.put("autoCount", autoCount);
        model.put("manualCount", count - autoCount);
        model.put("passPct", ReportView.pct(passCount, count));
        model.put("failPct", ReportView.pct(failures - errorCount, count));
        model.put("errorPct", ReportView.pct(errorCount, count));
        model.put("pendingPct", ReportView.pct(pendingCount, count));
        model.put("skippedPct", ReportView.pct(skippedCount, count));
        model.put("autoPct", ReportView.pct(autoCount, count));
        model.put("manualPct", ReportView.pct(count - autoCount, count));
        model.put("baseHref", PwReportsConfig.baseUrl());
        model.put("traceViewerBaseUrl", PwReportsConfig.traceViewerBaseUrl());
        model.put("mixSegments", ReportView.segments(
                "auto", "#3b82f6", autoCount,
                "manual", "#0d9488", count - autoCount));
        model.put("resultSegments", ReportView.segments(
                "PASS", "#16a34a", passCount,
                "FAILURE", "#dc2626", failures - errorCount,
                "ERROR", "#ea580c", errorCount,
                "PENDING", "#d97706", pendingCount,
                "SKIPPED", "#94a3b8", skippedCount));
        return model;
    }

    /** feature 稳定分组键（= storyName）；展示名变化不得影响分组与文件名。 */
    static String featureKey(TestOutcome o) {
        String key = o.getUserStory() == null ? null : o.getUserStory().getStoryName();
        return key == null ? "(unknown feature)" : key;
    }

    /** feature 展示名（= displayName，含 .feature）；缺字段时回退稳定键，兼容旧 JSON。 */
    static String featureDisplayName(TestOutcome o) {
        String display = ReportView.featureDisplayName(o.getUserStory());
        return display == null || display.isBlank() ? featureKey(o) : display;
    }

    /** feature 分组（按 storyName 保持首现顺序）；组内是场景行。 */
    static List<Map<String, Object>> featureGroups(List<TestOutcome> outcomes) {
        Map<String, List<Map<String, Object>>> byFeature = new LinkedHashMap<>();
        Map<String, String> displayByFeature = new LinkedHashMap<>();
        for (TestOutcome o : outcomes) {
            String key = featureKey(o);
            displayByFeature.putIfAbsent(key, featureDisplayName(o));
            byFeature.computeIfAbsent(key, f -> new ArrayList<>()).add(scenarioRow(o));
        }
        List<Map<String, Object>> groups = new ArrayList<>();
        for (Map.Entry<String, List<Map<String, Object>>> e : byFeature.entrySet()) {
            Map<String, Object> g = new LinkedHashMap<>();
            g.put("featureKey", e.getKey());
            g.put("feature", displayByFeature.get(e.getKey()));
            g.put("scenarios", e.getValue());
            g.put("failed", e.getValue().stream()
                    .anyMatch(r -> Boolean.TRUE.equals(r.get("isFailure"))));
            groups.add(g);
        }
        return groups;
    }

    private static Map<String, Object> scenarioRow(TestOutcome o) {
        Map<String, Object> row = new LinkedHashMap<>();
        String result = o.getResult() == null ? "UNKNOWN" : o.getResult().name();
        String resultKey = ReportView.key(o.getResult());
        row.put("name", o.getName());
        row.put("result", result);
        // 新设计（docs/template-design）以 PASS 为准、按 key 出徽章与筛选，故一并给出
        row.put("resultKey", resultKey);
        row.put("resultLabel", ReportView.label(resultKey));
        row.put("auto", !o.isManual());
        row.put("durationSec", ReportView.durationSec(o.getDuration()));
        row.put("isFailure", o.getResult() != null && o.getResult().isFailure());
        row.put("isSuccess", o.getResult() == com.hsbc.cmb.hk.dbb.automation.framework.report.model.TestResult.SUCCESS);
        row.put("durationMs", o.getDuration());
        row.put("durationText", formatDuration(o.getDuration()));
        row.put("link", o.getOutcomeId() + "/" + o.getOutcomeId() + ".html");
        row.put("tags", o.getTags() == null ? List.of() : o.getTags());
        row.put("isOutline", Boolean.TRUE.equals(o.getScenarioOutline()));
        row.put("exampleCount", o.getExamples() == null ? 0 : o.getExamples().size());
        // P1：rerun 场景在 feature/index 表格里保留一个轻量角标，精确轮次仍看 Statistics 的 Rerun rounds。
        int attempts = o.getAttempt();
        List<AttemptRecord> history = o.getAttemptHistory();
        if (history != null) {
            for (AttemptRecord r : history) attempts = Math.max(attempts, r.getAttempt());
        }
        row.put("attempt", attempts);
        row.put("rerun", attempts > 1);
        //  Attempts / Outcome 两列共用一份全轮次时间线（最后一轮即当前结果）。
        //  rerun 独立页会再用原始用例覆盖成「查看的那一轮」，见 ReportView.applyRoundScenarioStates。
        row.putAll(ReportView.scenarioAttemptState(o, attempts));
        return row;
    }

    /** 失败概览行（FAILURE/ERROR 用例）。 */
    static List<Map<String, Object>> failureRows(List<TestOutcome> outcomes) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (TestOutcome o : outcomes) {
            if (o.getResult() == null || !o.getResult().isFailure()) {
                continue;
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("name", o.getName());
            row.put("featureKey", featureKey(o));
            row.put("feature", featureDisplayName(o));
            row.put("result", o.getResult().name());
            row.put("link", o.getOutcomeId() + "/" + o.getOutcomeId() + ".html");
            String message = o.getTestFailureCause() == null || o.getTestFailureCause().getMessage() == null
                    ? (o.getTestFailureMessage() == null ? "(no message)" : o.getTestFailureMessage())
                    : o.getTestFailureCause().getMessage();
            row.put("message", firstLine(message));
            rows.add(row);
        }
        return rows;
    }

    /**
     * 失败概览行只取首行并限长 300 字符。
     *
     * <p>省略位置刻意复用 {@link ScrubGate#TRUNCATION_MARKER}（即报告掩码 {@code *****}）
     * 而不是裸的 {@code …}：裸省略号看不出是内容被省略，统一掩码则读者一眼可辨。
     */
    private static String firstLine(String s) {
        if (s == null) {
            return "";
        }
        int nl = s.indexOf('\n');
        String line = nl >= 0 ? s.substring(0, nl) : s;
        return line.length() > 300 ? line.substring(0, 300) + ScrubGate.TRUNCATION_MARKER : line;
    }

    /** 成功占比（0–100，保留 1 位小数）；空跑记 0。 */
    static double successRate(int count, int failures) {
        if (count <= 0) {
            return 0.0;
        }
        return Math.round((count - failures) * 1000.0 / count) / 10.0;
    }

    /** 人读时长：&lt;1s 用 ms，&lt;1min 用 s，否则 m s（对齐 Serenity 的可读口径）。 */
    public static String formatDuration(long ms) {
        if (ms < 1000) {
            return ms + " ms";
        }
        long totalSec = Math.round(ms / 1000.0);
        long min = totalSec / 60;
        long sec = totalSec % 60;
        if (min > 0) {
            return min + "m " + sec + "s";
        }
        return (ms % 1000 == 0 ? totalSec + "s" : String.format(Locale.ROOT, "%.1fs", ms / 1000.0));
    }

    /**
     * 执行耗时汇总：Total / Clock / Average / Max / Min（已格式化文本）。index / feature / 邮件三处共用。
     *
     * <p>口径（2026-11-21 按用户反馈修正 rerun 语义）：
     * <ul>
     *   <li>{@code Total} = <b>所有轮次</b>耗时之和（{@code attemptHistory} 每轮 duration 累加；
     *       旧 JSON 无历史时回退为该用例当前 duration）——重跑轮的耗时不再被漏掉；</li>
     *   <li>{@code Clock}：index/邮件 = 真实墙钟跨度（最早开始 → 最晚结束，含重跑之间的间隔）；
     *       feature = <b>本 feature 实际执行跨度之和</b>（每轮 end-start 累加），
     *       因为重跑只跑失败 case 且跨 feature 交错，墙钟会把其它 feature 的时间算进来；</li>
     *   <li>{@code Average} = Total / 总执行次数（含重跑），{@code Max/Min} 跨所有轮次取极值。</li>
     * </ul>
     */
    static Map<String, Object> timings(List<TestOutcome> outcomes) {
        return timings(outcomes, false);
    }

    /** @param activeClock true = Clock 只累计本清单各轮真实执行跨度（feature 页用），false = 墙钟跨度。 */
    static Map<String, Object> timings(List<TestOutcome> outcomes, boolean activeClock) {
        List<TestOutcome> list = outcomes == null ? List.of() : outcomes;
        long total = 0;
        long max = 0;
        long min = Long.MAX_VALUE;
        int executions = 0;
        long activeMs = 0;
        OffsetDateTime minStart = null;
        OffsetDateTime maxEnd = null;
        for (TestOutcome o : list) {
            List<AttemptRecord> history = o.getAttemptHistory();
            if (history != null && !history.isEmpty()) {
                for (AttemptRecord r : history) {
                    long d = Math.max(0L, r.getDuration());
                    total += d;
                    max = Math.max(max, d);
                    min = Math.min(min, d);
                    executions++;
                    activeMs += attemptWallSpan(r, d);
                }
            } else {
                long d = Math.max(0L, o.getDuration());
                total += d;
                max = Math.max(max, d);
                min = Math.min(min, d);
                executions++;
                OffsetDateTime s = parseQuietly(firstStartOf(o));
                OffsetDateTime e = parseQuietly(o.getEndTime());
                activeMs += (s != null && e != null && !e.isBefore(s))
                        ? Duration.between(s, e).toMillis() : d;
            }
            OffsetDateTime s = earliestAttemptStart(o);
            OffsetDateTime e = latestAttemptEnd(o);
            if (s != null && (minStart == null || s.isBefore(minStart))) {
                minStart = s;
            }
            if (e != null && (maxEnd == null || e.isAfter(maxEnd))) {
                maxEnd = e;
            }
        }
        if (min == Long.MAX_VALUE) {
            min = 0;
        }
        long avg = executions == 0 ? 0 : Math.round(total / (double) executions);
        long wallClock = (minStart != null && maxEnd != null && !maxEnd.isBefore(minStart))
                ? Duration.between(minStart, maxEnd).toMillis() : total;
        long clock = activeClock ? (activeMs > 0 ? activeMs : total) : wallClock;
        Map<String, Object> t = new LinkedHashMap<>();
        t.put("total", formatDuration(total));
        t.put("clock", formatDuration(clock));
        t.put("avg", formatDuration(avg));
        t.put("max", formatDuration(max));
        t.put("min", formatDuration(min));
        return t;
    }

    /** 单轮真实执行跨度：优先 end-start，缺时间戳时回退 duration。 */
    private static long attemptWallSpan(AttemptRecord r, long fallbackDuration) {
        OffsetDateTime s = parseQuietly(r.getStartTime());
        OffsetDateTime e = parseQuietly(r.getEndTime());
        if (s == null || e == null || e.isBefore(s)) return Math.max(0L, fallbackDuration);
        return Duration.between(s, e).toMillis();
    }

    /**
     * 人读时间戳格式（{@code yyyy-MM-dd HH:mm:ss}）。渲染前统一换算到
     * {@link PwReportsConfig#reportZone()}，并由 {@link #humanTs} 追加 {@code (UTC+08:00)} 后缀——
     * 报告里所有时间同区、且读者一眼看出是哪个时区（2026-11-11 用户要求）。
     */
    private static final DateTimeFormatter HUMAN_TS =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.ROOT);

    /** 只到时分秒：窗口串里同一天的第二段用它，日期与时区各写一次就够。 */
    private static final DateTimeFormatter CLOCK_TS =
            DateTimeFormatter.ofPattern("HH:mm:ss", Locale.ROOT);

    /**
     * 运行窗口（index / feature / per-case / 邮件四份报告顶栏共用，2026-10-22 用户要求：
     * 「顶部除报告名外，显示生成时间、从什么时间开始测试、什么时间结束」）。
     *
     * <p>口径（2026-11-11 按用户反馈修正 rerun 语义）：
     * <ul>
     *   <li>{@code startedAt} = 最早用例的<b>首次</b>开始时间；</li>
     *   <li>{@code endedAt}：index/per-case = 最晚一轮结束；feature = <b>首轮</b>最晚结束，
     *       因为重跑只跑失败 case 且跨 feature 交错，末轮结束会把其它 feature 的时间算进来；</li>
     *   <li>{@code lastStartedAt} = 最后一次执行的开始时刻（per-case 用）；</li>
     *   <li>{@code rerunNote} 仅在发生过重跑时出现，供 index 汇总；feature 顶栏不用。</li>
     * </ul>
     * 空跑或无时间戳时 started/ended 为 {@code "—"}，{@code generatedAt} 恒有值。</p>
     */
    static Map<String, Object> runWindow(List<TestOutcome> outcomes) {
        return runWindow(outcomes, false);
    }

    /** @param firstRoundOnly true = 只用 attempt=1 的时间（feature 页），false = 含全部轮次（index/per-case）。 */
    static Map<String, Object> runWindow(List<TestOutcome> outcomes, boolean firstRoundOnly) {
        List<TestOutcome> list = outcomes == null ? List.of() : outcomes;
        OffsetDateTime min = null;
        OffsetDateTime max = null;
        OffsetDateTime lastStart = null;
        int rerunCases = 0;
        int maxAttempt = 1;
        for (TestOutcome o : list) {
            OffsetDateTime s = firstRoundOnly ? firstAttemptStart(o) : earliestAttemptStart(o);
            OffsetDateTime e = firstRoundOnly ? firstAttemptEnd(o) : latestAttemptEnd(o);
            OffsetDateTime last = firstRoundOnly ? s : latestAttemptStart(o);
            if (s != null && (min == null || s.isBefore(min))) {
                min = s;
            }
            if (e != null && (max == null || e.isAfter(max))) {
                max = e;
            }
            if (last != null && (lastStart == null || last.isAfter(lastStart))) {
                lastStart = last;
            }
            List<AttemptRecord> history = o.getAttemptHistory();
            int caseMaxAttempt = o.getAttempt();
            if (history != null && !history.isEmpty()) {
                for (AttemptRecord r : history) {
                    caseMaxAttempt = Math.max(caseMaxAttempt, r.getAttempt());
                }
            }
            maxAttempt = Math.max(maxAttempt, caseMaxAttempt);
            if (caseMaxAttempt > 1) {
                rerunCases++;
            }
        }
        ZoneId zone = PwReportsConfig.reportZone();
        Map<String, Object> w = new LinkedHashMap<>();
        w.put("startedAt", min == null ? "—" : humanTs(min, zone));
        w.put("endedAt", max == null ? "—" : humanTs(max, zone));
        w.put("lastStartedAt", lastStart == null ? "—" : humanTs(lastStart, zone));
        w.put("generatedAt", humanTs(OffsetDateTime.now(zone), zone));
        if (rerunCases > 0) {
            w.put("rerunNote", "rerun ×" + (maxAttempt - 1)
                    + " · " + rerunCases + (rerunCases == 1 ? " case" : " cases"));
        }
        return w;
    }

    /**
     * 时间戳 → 报告时区的人读串，末尾带时区后缀（{@code 2026-11-11 10:00:00 (UTC+08:00)}）。
     * 包级可见以便单测直接验证换算与后缀。
     */
    static String humanTs(OffsetDateTime ts, ZoneId zone) {
        ZonedDateTime zoned = ts.atZoneSameInstant(zone);
        return HUMAN_TS.format(zoned) + " (" + zoneLabel(zoned.getOffset()) + ")";
    }

    /**
     * 起止时刻串：与页面顶部 Started / Ended 同一格式——起点写全
     * {@code yyyy-MM-dd HH:mm:ss}，终点同一天只写 {@code HH:mm:ss}，末尾统一一个
     * {@code (UTC±hh:mm)} 后缀；跨天则两段都写全，否则看不出跨了哪天。
     *
     * <p>重跑条的每一行、轮内 Feature overview 的副标题都用它：同一份数据在页面上
     * 只允许一种时间写法（2026-11-29 用户反馈"进度条开始时间和结束时间和顶部时间格式没有对齐"）。</p>
     */
    static String windowLabel(OffsetDateTime start, OffsetDateTime end, ZoneId zone) {
        if (start == null || end == null) {
            return "—";
        }
        ZonedDateTime from = start.atZoneSameInstant(zone);
        ZonedDateTime to = end.atZoneSameInstant(zone);
        String endText = from.toLocalDate().equals(to.toLocalDate())
                ? CLOCK_TS.format(to) : HUMAN_TS.format(to);
        return HUMAN_TS.format(from) + " → " + endText
                + " (" + zoneLabel(from.getOffset()) + ")";
    }

    /** 时区标签：{@code UTC} / {@code UTC+08:00} / {@code UTC-05:00}。 */
    private static String zoneLabel(ZoneOffset offset) {
        return offset.getTotalSeconds() == 0 ? "UTC" : "UTC" + offset.getId();
    }

    /** 用例首次开始时间（rerun 后仍指向首轮）；旧 JSON 无该字段时回退 {@code startTime}。 */
    private static String firstStartOf(TestOutcome o) {
        String first = o.getFirstStartTime();
        return first == null || first.isBlank() ? o.getStartTime() : first;
    }

    /** 该用例所有轮次里最早的一次开始（无历史/无时间戳时回退首轮开始）。 */
    private static OffsetDateTime earliestAttemptStart(TestOutcome o) {
        OffsetDateTime earliest = null;
        List<AttemptRecord> history = o.getAttemptHistory();
        if (history != null) {
            for (AttemptRecord r : history) {
                OffsetDateTime s = parseQuietly(r.getStartTime());
                if (s != null && (earliest == null || s.isBefore(earliest))) earliest = s;
            }
        }
        return earliest != null ? earliest : parseQuietly(firstStartOf(o));
    }

    /** 该用例所有轮次里最晚的一次结束（无历史/无时间戳时回退用例 endTime）。 */
    private static OffsetDateTime latestAttemptEnd(TestOutcome o) {
        OffsetDateTime latest = null;
        List<AttemptRecord> history = o.getAttemptHistory();
        if (history != null) {
            for (AttemptRecord r : history) {
                OffsetDateTime e = parseQuietly(r.getEndTime());
                if (e != null && (latest == null || e.isAfter(latest))) latest = e;
            }
        }
        return latest != null ? latest : parseQuietly(o.getEndTime());
    }

    /** 该用例最后一次执行的开始（无历史时回退当前 startTime）。 */
    private static OffsetDateTime latestAttemptStart(TestOutcome o) {
        OffsetDateTime latest = null;
        List<AttemptRecord> history = o.getAttemptHistory();
        if (history != null) {
            for (AttemptRecord r : history) {
                OffsetDateTime s = parseQuietly(r.getStartTime());
                if (s != null && (latest == null || s.isAfter(latest))) latest = s;
            }
        }
        return latest != null ? latest : parseQuietly(o.getStartTime());
    }

    /** 首轮开始（feature 顶栏用；旧数据无历史时回退 firstStartTime/startTime）。 */
    private static OffsetDateTime firstAttemptStart(TestOutcome o) {
        List<AttemptRecord> history = o.getAttemptHistory();
        if (history != null) {
            for (AttemptRecord r : history) {
                if (r.getAttempt() != 1) continue;
                OffsetDateTime s = parseQuietly(r.getStartTime());
                if (s != null) return s;
            }
        }
        return parseQuietly(firstStartOf(o));
    }

    /** 首轮结束（feature 顶栏用；旧数据无历史时回退 endTime）。 */
    private static OffsetDateTime firstAttemptEnd(TestOutcome o) {
        List<AttemptRecord> history = o.getAttemptHistory();
        if (history != null) {
            for (AttemptRecord r : history) {
                if (r.getAttempt() != 1) continue;
                OffsetDateTime e = parseQuietly(r.getEndTime());
                if (e != null) return e;
            }
        }
        return parseQuietly(o.getEndTime());
    }

    /** ISO-8601 → {@link OffsetDateTime}；缺失/不可解析时返回 null（不抛，容忍脏数据）。 */
    private static OffsetDateTime parseQuietly(String iso) {
        if (iso == null || iso.isBlank()) {
            return null;
        }
        try {
            return OffsetDateTime.parse(iso);
        } catch (DateTimeParseException e) {
            log.debug("timestamp without offset, trying local date-time: {}", iso);
        }
        try {
            return LocalDateTime.parse(iso).atZone(ZoneId.systemDefault()).toOffsetDateTime();
        } catch (DateTimeParseException e) {
            log.debug("unparsable timestamp ignored: {}", iso);
            return null;
        }
    }

    /** 标签云：按出现次数降序、同量按字典序；供 index / summary 共用。 */
    static List<Map<String, Object>> tagCounts(List<TestOutcome> outcomes) {
        Map<String, Integer> counts = new java.util.TreeMap<>();
        for (TestOutcome o : outcomes) {
            if (o.getTags() == null) {
                continue;
            }
            for (String tag : o.getTags()) {
                if (tag != null && !tag.isEmpty()) {
                    counts.merge(tag, 1, Integer::sum);
                }
            }
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map.Entry<String, Integer> e : counts.entrySet()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("tag", e.getKey());
            row.put("count", e.getValue());
            rows.add(row);
        }
        rows.sort((a, b) -> {
            int c = Integer.compare((Integer) b.get("count"), (Integer) a.get("count"));
            return c != 0 ? c : ((String) a.get("tag")).compareTo((String) b.get("tag"));
        });
        return rows;
    }

    // ---------------------------------------------------------------- monitor model

    /**
     * 监控失败扁平条目：一个 entry = 一条失败记录。
     *
     * <p>{@code featureKey} 是 storyName（分组键），{@code feature} 是含后缀的展示名。
     */
    record MonitorEntry(String scenario, String feature, String featureKey, String line, String link) {
    }

    static List<MonitorEntry> monitorEntries(List<TestOutcome> outcomes) {
        List<MonitorEntry> entries = new ArrayList<>();
        for (TestOutcome o : outcomes) {
            if (o.getApiMonitorFailures() == null) {
                continue;
            }
            String key = featureKey(o);
            String display = featureDisplayName(o);
            for (String line : o.getApiMonitorFailures()) {
                entries.add(new MonitorEntry(o.getName(), display, key, line,
                        o.getOutcomeId() + "/" + o.getOutcomeId() + ".html"));
            }
        }
        return entries;
    }

    /** feature 分组视图（按 storyName 分组；无 owner 维度，2026-10-16 决策）；items 已转 Map。 */
    static List<Map<String, Object>> monitorGroups(List<MonitorEntry> entries) {
        Map<String, List<MonitorEntry>> byFeature = new LinkedHashMap<>();
        Map<String, String> displayByFeature = new LinkedHashMap<>();
        for (MonitorEntry e : entries) {
            displayByFeature.putIfAbsent(e.featureKey(), e.feature());
            byFeature.computeIfAbsent(e.featureKey(), f -> new ArrayList<>()).add(e);
        }
        List<Map<String, Object>> groups = new ArrayList<>();
        for (Map.Entry<String, List<MonitorEntry>> e : byFeature.entrySet()) {
            Map<String, Object> g = new LinkedHashMap<>();
            g.put("featureKey", e.getKey());
            g.put("feature", displayByFeature.get(e.getKey()));
            g.put("items", entriesAsMaps(e.getValue()));
            groups.add(g);
        }
        return groups;
    }

    private static List<Map<String, Object>> entriesAsMaps(List<MonitorEntry> entries) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (MonitorEntry e : entries) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("line", e.line());
            m.put("scenario", e.scenario());
            m.put("feature", e.feature());
            m.put("link", e.link());
            out.add(m);
        }
        return out;
    }

    // ---------------------------------------------------------------- internals

    private static String process(String templateName, Map<String, Object> model)
            throws IOException, TemplateException {
        Template template = FREEMARKER.getTemplate(templateName);
        try (StringWriter sw = new StringWriter()) {
            template.process(model, sw);
            return sw.toString();
        }
    }
}
