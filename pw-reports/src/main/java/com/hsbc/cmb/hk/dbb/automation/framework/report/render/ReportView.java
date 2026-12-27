package com.hsbc.cmb.hk.dbb.automation.framework.report.render;

import com.fasterxml.jackson.databind.JsonNode;
import com.hsbc.cmb.hk.dbb.automation.framework.common.config.ConfigReader;
import com.hsbc.cmb.hk.dbb.automation.framework.common.config.ConfigRegistry;
import com.hsbc.cmb.hk.dbb.automation.framework.report.config.PwReportsConfig;
import com.hsbc.cmb.hk.dbb.automation.framework.report.model.AttemptRecord;
import com.hsbc.cmb.hk.dbb.automation.framework.report.model.TestOutcome;
import com.hsbc.cmb.hk.dbb.automation.framework.report.model.UserStory;
import com.hsbc.cmb.hk.dbb.automation.framework.report.model.TestResult;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 新报告设计（对齐 docs/template-design）的视图辅助：结果键/文案、百分比、秒、运行环境等。
 *
 * <p><b>为什么要 key 这一层</b>：模板的徽章类名与文案以 {@code PASS} 为准，而本库枚举是
 * {@link TestResult#SUCCESS}；二者是同一语义的两种命名。所有对外（模板/JSON）统一经
 * {@link #key(TestResult)} 归一为 {@code PASS/FAILURE/ERROR/PENDING/SKIPPED/IGNORED/UNDEFINED}，
 * 避免模板里散落 {@code SUCCESS→PASS} 的特判。</p>
 *
 * <p>格式化一律钉 {@link Locale#ROOT}，避免不同机器 locale 导致报告数字漂移（与 golden 基线同理）。</p>
 */
public final class ReportView {

    /** Maven 发行目录名里的版本号（如 {@code D:\Software\apache-maven-3.9.9}）。 */
    private static final Pattern MAVEN_HOME_VERSION = Pattern.compile("apache-maven-(\\d+(?:\\.\\d+)+)");

    private ReportView() {
    }

    /**
     * per-feature 的 Attempts 列只显示「当前轮前后各 5 轮」。
     *
     * <p>一条用例重跑几十轮时，全量 chip 会把表格行撑爆且看不出当前轮在哪；窗口里当前轮
     * 永远带描边，窗口外被省略的轮次用省略 chip 标出范围（数据不丢，tooltip 仍写总轮次）。
     * 合计最多 {@code 2 * ATTEMPT_WINDOW_RADIUS + 1} 个 chip。</p>
     */
    public static final int ATTEMPT_WINDOW_RADIUS = 5;

    /** 结果键：{@code SUCCESS} 归一为模板约定的 {@code PASS}；null 视为 UNDEFINED。 */
    public static String key(TestResult r) {
        if (r == null) {
            return "UNDEFINED";
        }
        return r == TestResult.SUCCESS ? "PASS" : r.name();
    }

    /** 结果文案（英文，与“输出使用英文”一致）。 */
    public static String label(String key) {
        if (key == null) {
            return "Unknown";
        }
        switch (key) {
            case "PASS":
                return "Passed";
            case "FAILURE":
                return "Failed";
            case "ERROR":
                return "Error";
            case "PENDING":
                return "Pending";
            case "SKIPPED":
                return "Skipped";
            case "IGNORED":
                return "Ignored";
            case "UNDEFINED":
                return "Undefined";
            default:
                return key;
        }
    }

    /** 百分比（0–100，保留 1 位小数）；空跑记 0。 */
    public static double pct(int part, int total) {
        if (total <= 0) {
            return 0.0;
        }
        return Math.round(part * 1000.0 / total) / 10.0;
    }

    /** 毫秒 → 秒字符串（一位小数）；0/负返回空串（模板渲染为 —）。 */
    public static String durationSec(long ms) {
        if (ms <= 0) {
            return "";
        }
        return String.format(Locale.ROOT, "%.1f", ms / 1000.0);
    }

    /** 按结果键计数。 */
    public static int count(List<TestOutcome> outcomes, String key) {
        int n = 0;
        for (TestOutcome o : outcomes) {
            if (key.equals(key(o.getResult()))) {
                n++;
            }
        }
        return n;
    }

    /**
     * 环形图分段（只保留 value&gt;0 的段，与模板 JS 行为一致：空段不画）。
     *
     * @param entries 顺序即绘制顺序（顺时针，12 点起）
     */
    public static List<Map<String, Object>> segments(Object... keyColorValue) {
        List<Map<String, Object>> segs = new ArrayList<>();
        for (int i = 0; i + 2 < keyColorValue.length; i += 3) {
            Map<String, Object> seg = new LinkedHashMap<>();
            seg.put("key", String.valueOf(keyColorValue[i]));
            seg.put("color", String.valueOf(keyColorValue[i + 1]));
            seg.put("value", ((Number) keyColorValue[i + 2]).intValue());
            segs.add(seg);
        }
        return segs;
    }

    /**
     * 耗时分布直方图（横轴=执行时间分桶，纵轴=用例数）。
     *
     * <p>分桶按本批用例的<b>最长耗时</b>自适应选择秒级 / 分钟级刻度：
     * 全在 1 分钟内时用 5s/10s/20s/40s/60s，避免像旧版那样 21 个 case 全挤在 &lt;1m 一根柱子里。
     * 每桶给出 count 与 pct（相对最高桶的百分比，用于 CSS 柱高），避免前端再做换算。</p>
     */
    public static List<Map<String, Object>> durationBuckets(List<TestOutcome> outcomes) {
        List<TestOutcome> list = outcomes == null ? List.of() : outcomes;
        long maxMs = 0;
        for (TestOutcome o : list) {
            if (o != null) maxMs = Math.max(maxMs, o.getDuration());
        }
        String[] labels;
        long[] upperBounds;
        if (maxMs <= 60_000L) {
            labels = new String[]{"<5s", "5-10s", "10-20s", "20-40s", "40-60s", ">60s"};
            upperBounds = new long[]{5_000L, 10_000L, 20_000L, 40_000L, 60_000L, Long.MAX_VALUE};
        } else if (maxMs <= 300_000L) {
            labels = new String[]{"<30s", "30-60s", "1-2m", "2-3m", "3-5m", ">5m"};
            upperBounds = new long[]{30_000L, 60_000L, 120_000L, 180_000L, 300_000L, Long.MAX_VALUE};
        } else {
            labels = new String[]{"<1m", "1-2m", "2-5m", "5-10m", "10-30m", ">30m"};
            upperBounds = new long[]{60_000L, 120_000L, 300_000L, 600_000L, 1_800_000L, Long.MAX_VALUE};
        }
        int[] counts = new int[labels.length];
        for (TestOutcome o : list) {
            if (o == null) continue;
            long ms = o.getDuration();
            for (int i = 0; i < upperBounds.length; i++) {
                if (ms < upperBounds[i]) {
                    counts[i]++;
                    break;
                }
            }
        }
        int max = 0;
        for (int c : counts) {
            max = Math.max(max, c);
        }
        List<Map<String, Object>> buckets = new ArrayList<>();
        for (int i = 0; i < labels.length; i++) {
            Map<String, Object> b = new LinkedHashMap<>();
            b.put("label", labels[i]);
            b.put("count", counts[i]);
            b.put("pct", max == 0 ? 0 : Math.round(counts[i] * 1000.0 / max) / 10.0);
            buckets.add(b);
        }
        return buckets;
    }

    /**
     * 按测试用例聚合两轮耗时：每个 logicalCaseKey 一条样本（baseline + candidate 合计）。
     * 优先取 runs.*.cases[].durationMs（用例真实窗口）；旧产物缺用例级窗口时，
     * 退化为按 logicalCaseKey 汇总 apis[].{baseline,candidate}.elapsedMs，绝不按 API 调用次数计数。
     */
    public static Map<String, Long> caseDurationsByKey(JsonNode report) {
        Map<String, Long> byCase = new LinkedHashMap<>();
        JsonNode runs = report == null ? null : report.path("runs");
        accumulateCaseDurations(byCase, runs == null ? null : runs.path("baseline").path("cases"));
        accumulateCaseDurations(byCase, runs == null ? null : runs.path("candidate").path("cases"));
        if (!byCase.isEmpty()) {
            return byCase;
        }
        Map<String, Long> byApiCase = new LinkedHashMap<>();
        if (report != null) {
            for (JsonNode api : report.path("apis")) {
                String key = caseKey(api);
                if (key.isEmpty()) {
                    continue;
                }
                long ms = Math.max(0L, api.path("baseline").path("elapsedMs").asLong(0L))
                        + Math.max(0L, api.path("candidate").path("elapsedMs").asLong(0L));
                byApiCase.merge(key, ms, Long::sum);
            }
        }
        return byApiCase;
    }

    /** 按用例键取耗时列表，供总览页 Duration distribution 使用。 */
    public static List<Long> caseDurations(JsonNode report) {
        return new ArrayList<>(caseDurationsByKey(report).values());
    }

    private static void accumulateCaseDurations(Map<String, Long> byCase, JsonNode cases) {
        if (cases == null || !cases.isArray()) {
            return;
        }
        for (JsonNode c : cases) {
            String key = caseKey(c);
            if (key.isEmpty()) {
                continue;
            }
            byCase.merge(key, Math.max(0L, c.path("durationMs").asLong(0L)), Long::sum);
        }
    }

    /**
     * 按稳定用例键取真实 runner 状态（优先 candidate 轮，缺则 baseline），
     * 不含证据推断状态；API 比对 verdict 永不进入此映射。
     */
    public static Map<String, String> caseStatusesByKey(JsonNode report) {
        Map<String, String> byKey = new LinkedHashMap<>();
        JsonNode runs = report == null ? null : report.path("runs");
        accumulateCaseStatuses(byKey, runs == null ? null : runs.path("baseline").path("cases"));
        accumulateCaseStatuses(byKey, runs == null ? null : runs.path("candidate").path("cases"));
        return byKey;
    }

    private static void accumulateCaseStatuses(Map<String, String> byKey, JsonNode cases) {
        if (cases == null || !cases.isArray()) {
            return;
        }
        for (JsonNode c : cases) {
            if (c.path("statusInferred").asBoolean(false)) {
                continue;
            }
            String status = c.path("status").asText("").trim();
            String key = caseKey(c);
            if (!status.isEmpty() && !key.isEmpty()) {
                byKey.put(key, status);
            }
        }
    }

    private static String caseKey(JsonNode node) {
        String key = node.path("logicalCaseKey").asText("");
        if (key.isBlank()) {
            key = node.path("caseId").asText("");
        }
        if (key.isBlank()) {
            key = node.path("stableKey").asText("");
        }
        return key.trim();
    }

    /**
     * API 测试用例耗时直方图（毫秒级分桶）：API 用例普遍在几十毫秒到几秒，
     * 复用秒级 case 分桶会让全部用例挤进 <5s 一根柱子，失去分布意义。
     *
     * <p>每个样本代表一个测试用例（compare 模式下为 baseline + candidate 两轮合计），
     * 不按 API 调用次数计数。</p>
     */
    public static List<Map<String, Object>> caseDurationBuckets(List<Long> durationsMs) {
        String[] labels = {"<100ms", "100-300ms", "300ms-1s", "1-3s", "3-10s", ">10s"};
        long[] upperBounds = {100L, 300L, 1_000L, 3_000L, 10_000L, Long.MAX_VALUE};
        int[] counts = new int[labels.length];
        int max = 0;
        for (Long value : durationsMs == null ? List.<Long>of() : durationsMs) {
            if (value == null || value < 0) {
                continue;
            }
            for (int i = 0; i < upperBounds.length; i++) {
                if (value < upperBounds[i]) {
                    counts[i]++;
                    max = Math.max(max, counts[i]);
                    break;
                }
            }
        }
        List<Map<String, Object>> buckets = new ArrayList<>();
        for (int i = 0; i < labels.length; i++) {
            Map<String, Object> b = new LinkedHashMap<>();
            b.put("label", labels[i]);
            b.put("count", counts[i]);
            b.put("pct", max == 0 ? 0 : Math.round(counts[i] * 1000.0 / max) / 10.0);
            buckets.add(b);
        }
        return buckets;
    }

    /**
     * Rerun 横轴上限：至少 10，否则取实际最大 case 数。
     * 不再向上取整到 5 的倍数，否则最高轮条长只到 21/25，视觉上会与 21 cases 的刻度错位。
     */
    public static int attemptAxisMax(int maxCases) {
        return Math.max(10, maxCases);
    }

    /**
     * Rerun 横轴刻度：{@code 0} 起步、按动态步长等距、末端严格落在上限
     * （上限 = {@link #attemptAxisMax(int)}，至少 10，否则取最大轮的 case 数）。
     *
     * <p>刻度密度跟着轴长走：以前固定「0 / 中点 / 上限」三点，21 条 case 会被画成
     * 0 / 10 / 21，一格跨 10 条，读不出 15 条落在哪（2026-11-29 用户反馈"以 10 为单位
     * 跨有点大"）。现在按「约 4~5 格」反推步长，并只取 1/2/2.5/5×10^n 这类好读的整数；
     * 步长下限 5，保证 10 这条最短的轴仍是熟悉的 0/5/10。</p>
     *
     * <p>末端固定写上限本身（而不是最后一个整步长）：最高一轮的条尾就落在最后一个刻度上，
     * 条长与刻度不会各说各话。离上限不足半格的整步长会被丢掉，避免出现 "20 21" 这种
     * 几乎贴在一起的标签。</p>
     */
    public static List<Map<String, Object>> attemptAxisTicks(int maxCases) {
        int axisMax = attemptAxisMax(maxCases);
        int step = attemptAxisStep(axisMax);
        List<Map<String, Object>> ticks = new ArrayList<>();
        ticks.add(axisTick(0, axisMax));
        for (int v = step; v < axisMax - step / 2.0; v += step) {
            ticks.add(axisTick(v, axisMax));
        }
        ticks.add(axisTick(axisMax, axisMax));
        return ticks;
    }

    /**
     * 刻度步长：{@code axisMax / 5} 向上靠到最近的「好读整数」（1/2/2.5/5 × 10^n），
     * 下限 5。21 → 5（0/5/10/15/21），51 → 10，120 → 25，1000 → 200。
     */
    private static int attemptAxisStep(int axisMax) {
        double rough = axisMax / 5.0;
        int magnitude = 1;
        while (magnitude * 10 <= rough) {
            magnitude *= 10;
        }
        int best = 10 * magnitude;
        for (double factor : new double[]{1, 2, 2.5, 5, 10}) {
            double candidate = factor * magnitude;
            if (Math.abs(candidate - rough) < Math.abs(best - rough)) {
                best = (int) candidate;
            }
        }
        return Math.max(5, best);
    }

    private static Map<String, Object> axisTick(int value, int axisMax) {
        Map<String, Object> t = new LinkedHashMap<>();
        t.put("value", value);
        t.put("label", String.valueOf(value));
        t.put("pct", Math.round(value * 1000.0 / axisMax) / 10.0);
        return t;
    }

    /**
     * 横轴刻度（按 overview 桶自身的 {@code axisMax} 生成）。
     *
     * <p>刻度必须跟着条走：上限取自 {@link #attemptBuckets(List)} 写进桶里的 {@code axisMax}，
     * 而条宽也由同一个值算出，两处只认一个数，模板里不再做任何算术。index 与 feature 两个
     * 渲染入口都只调这一个方法，避免某一侧忘了换成本 feature 口径。</p>
     */
    public static List<Map<String, Object>> rerunAxisTicks(List<Map<String, Object>> buckets) {
        if (buckets == null || buckets.isEmpty()) {
            return List.of();
        }
        Object axisMax = buckets.get(0).get("axisMax");
        return attemptAxisTicks(axisMax instanceof Number n ? n.intValue() : 0);
    }

    /**
     * 每轮执行成败分布 —— rerun 轮次汇总数据源（{@link #rerunRounds(List)} 复用其中的
     * 轮次总数、耗时与窗口，不再由模板直接画图）。
     *
     * <p>每个桶 = 一轮：{@code attempt/short/first/label/pass/fail/total/passAxisPct/failAxisPct/
     * axisMax/ratePct/failRatePct}，其中 {@code passAxisPct/failAxisPct} 与
     * {@code axisMax} 共用同一分母（横轴 = max(10, 最长一轮的 case 数)），条宽与刻度因此天然对齐；
     * {@code ratePct/failRatePct} 是本轮真实通过率/失败率，写在条下方（与邮件报告同一口径）。
     * 时间侧只给一个 {@code windowText}（与页面顶部 Started/Ended 同格式的起止串）。
     * 优先用精确的 {@code attemptHistory}；旧 JSON 无历史时按 rerun 语义回退：前 attempt-1 轮
     * 为 FAILURE（Failsafe 只重跑失败用例），最后一轮为当前 result。</p>
     */
    public static List<Map<String, Object>> attemptBuckets(List<TestOutcome> outcomes) {
        List<TestOutcome> list = outcomes == null ? List.of() : outcomes;
        int maxAttempt = 1;
        for (TestOutcome o : list) {
            int a = Math.max(1, o.getAttempt());
            if (o.getAttemptHistory() != null && !o.getAttemptHistory().isEmpty()) {
                for (AttemptRecord r : o.getAttemptHistory()) {
                    a = Math.max(a, r.getAttempt());
                }
            }
            maxAttempt = Math.max(maxAttempt, a);
        }
        int[] pass = new int[maxAttempt + 1];
        int[] fail = new int[maxAttempt + 1];
        long[] roundMs = new long[maxAttempt + 1];
        OffsetDateTime[] roundStart = new OffsetDateTime[maxAttempt + 1];
        OffsetDateTime[] roundEnd = new OffsetDateTime[maxAttempt + 1];
        for (TestOutcome o : list) {
            List<AttemptRecord> history = o.getAttemptHistory();
            if (history != null && !history.isEmpty()) {
                for (AttemptRecord r : history) {
                    if (r.getAttempt() < 1 || r.getAttempt() > maxAttempt) {
                        continue;
                    }
                    String k = normalizeResultKey(r.getResult());
                    if ("PASS".equals(k)) {
                        pass[r.getAttempt()]++;
                    } else {
                        fail[r.getAttempt()]++;
                    }
                    roundMs[r.getAttempt()] += Math.max(0L, r.getDuration());
                    mergeRoundWindow(roundStart, roundEnd, r.getAttempt(),
                            parseTime(r.getStartTime()), parseTime(r.getEndTime()));
                }
            } else {
                // 旧 JSON 回退：前 attempt-1 轮失败，最后一轮为当前结果。
                int a = Math.max(1, o.getAttempt());
                String current = key(o.getResult());
                for (int round = 1; round <= a; round++) {
                    boolean isLast = round == a;
                    String k = isLast ? current : "FAILURE";
                    if ("PASS".equals(k)) {
                        pass[round]++;
                    } else {
                        fail[round]++;
                    }
                    // 旧 JSON 无每轮耗时：仅末轮有当前 duration，前面轮次未知（记 0）。
                    if (isLast) {
                        roundMs[round] += Math.max(0L, o.getDuration());
                    }
                    String first = o.getFirstStartTime();
                    String sRaw = (round == 1 && first != null && !first.isBlank())
                            ? first : (isLast ? o.getStartTime() : null);
                    mergeRoundWindow(roundStart, roundEnd, round,
                            parseTime(sRaw), isLast ? parseTime(o.getEndTime()) : null);
                }
            }
        }
        int maxTotal = 0;
        for (int i = 1; i <= maxAttempt; i++) {
            maxTotal = Math.max(maxTotal, pass[i] + fail[i]);
        }
        // 条长与底部 case 数横轴严格同比例：18 pass + 3 fail 必须结束在刻度 21，而不是铺满到刻度 25。
        // 颜色仍沿用 Result distribution 的实色语义（绿 pass / 红 fail）。
        int axisMax = attemptAxisMax(maxTotal);
        List<Map<String, Object>> buckets = new ArrayList<>();
        for (int i = 1; i <= maxAttempt; i++) {
            Map<String, Object> b = new LinkedHashMap<>();
            int cases = pass[i] + fail[i];
            b.put("attempt", i);
            b.put("label", "Round " + i);
            b.put("pass", pass[i]);
            b.put("fail", fail[i]);
            b.put("total", cases);
            // short = 柱状图/表头用的短标签（R1…Rn）；first 标出首跑轮次（不属于 rerun）。
            b.put("short", "R" + i);
            b.put("first", i == 1);
            // 条宽只有一个分母：底部 case 数横轴（axisMax = max(10, 最长一轮)）。
            // ratePct/failRatePct 相对本轮 total，是该轮真实通过率/失败率，二者不可混用。
            // 曾经另有一对「相对最长一轮」的 passPct/failPct 供条宽，横轴却是 axisMax 口径：
            // 不到 10 个 case 的运行会把条画满而刻度写着 10。现只保留横轴口径。
            b.put("ratePct", pct(pass[i], cases));
            b.put("failRatePct", pct(fail[i], cases));
            b.put("axisMax", axisMax);
            // 条宽按 case 数横轴归一，末尾严格落在 ${axisMax} 刻度以内的实际 case 数上。
            b.put("passAxisPct", Math.round(pass[i] * 1000.0 / axisMax) / 10.0);
            b.put("failAxisPct", Math.round(fail[i] * 1000.0 / axisMax) / 10.0);
            long avgMs = cases == 0 ? 0 : Math.round(roundMs[i] / (double) cases);
            b.put("durationMs", roundMs[i]);
            b.put("durationText", SummaryHtmlRenderer.formatDuration(roundMs[i]));
            // 重跑只覆盖失败 case，durationMs 是该轮所有 case 的执行时长之和（与底部 TOTAL 同口径）。
            // 右列主显该 sum；窗口墙钟与 avg 放 tooltip 供核对，避免与"总时间"混读。
            b.put("avgMs", avgMs);
            b.put("avgText", SummaryHtmlRenderer.formatDuration(avgMs));
            // 每轮可见窗口（该轮所有 case 最早 start → 最晚 end）。只有这一个字段：
            // 行内显示、tooltip、轮内副标题都用它，且格式与页面顶部 Started/Ended 完全一致
            // （日期 + 时区只写一次，跨天两段都写全）。此前"行内只有时分秒、tooltip 才有日期"
            // 造成同一份数据两种写法（2026-11-29 用户反馈"和顶部时间格式没有对齐"）。
            b.put("windowText", SummaryHtmlRenderer.windowLabel(
                    roundStart[i], roundEnd[i], PwReportsConfig.reportZone()));
            // 保留轮次墙钟（end-start）供 tooltip 核对：与右列执行 sum 的口径不同，
            // 前者含轮内空档，后者只累计 case 真实执行时长。
            long wallMs = (roundStart[i] == null || roundEnd[i] == null
                    || roundEnd[i].isBefore(roundStart[i]))
                    ? 0 : Duration.between(roundStart[i], roundEnd[i]).toMillis();
            b.put("wallMs", wallMs);
            b.put("wallText", wallMs == 0 ? "—" : SummaryHtmlRenderer.formatDuration(wallMs));
            buckets.add(b);
        }
        return buckets;
    }

    /**
     * Rerun 轮次明细（index 的 Rerun tab 与 feature 页共用）。
     *
     * <p>只收 {@code attempt >= 2} 的轮次：第 1 轮是首跑，不属于 rerun。每轮输出
     * {@code round/label/featureCount/caseCount/passCount/failCount/passPct/
     * fixedCount/stillFailCount/regressedCount/durationText/windowText} 与 {@code features[]}；
     * feature 内是 {@code cases[]}（{@code name/resultKey/resultLabel/pass/link/durationText/
     * attempts/history[]/stateKey/stateLabel}），feature 自身带 {@code passCount/failCount/
     * caseCount/passPct/failPct}（feature 行直接画通过率条）。feature 顺序 = 该轮首次出现顺序。</p>
     *
     * <p><b>history / state（2026-11-29 重设计）</b>：只看一轮的 pass/fail 说明不了 rerun 的价值，
     * 用户真正要看的是「这条用例 R1 红、R2 红、R3 绿」的过程。故每条 case 额外带一条
     * 全轮次时间线（{@code history: [{round,label,resultKey,pass,current}]}）与本轮相对上一轮的
     * 变化（{@code stateKey}：{@code fixed/passed/still-failing/regressed/failing}），
     * 轮次上再聚合 {@code fixedCount/stillFailCount/regressedCount}。</p>
     *
     * <p>口径与 {@link #attemptBuckets(List)} 严格一致：优先 {@code attemptHistory}；旧 JSON 无历史时
     * 按 rerun 语义回退（前 attempt-1 轮失败、末轮为当前结果）。轮次耗时/窗口直接复用 bucket，
     * 避免两处各算一套。</p>
     */
    public static List<Map<String, Object>> rerunRounds(List<TestOutcome> outcomes) {
        return rerunRounds(outcomes, false);
    }

    /**
     * @param includeBaseline true 时把 R1 首跑也纳入轮次明细，供 Baseline Tab 查看每轮 case 成败；
     *                        为 false 时维持 rerun 口径（只含 R2+）。
     */
    public static List<Map<String, Object>> rerunRounds(List<TestOutcome> outcomes, boolean includeBaseline) {
        List<TestOutcome> list = outcomes == null ? List.of() : outcomes;
        int firstRound = includeBaseline ? 1 : 2;
        Map<Integer, Map<String, Map<String, Object>>> byRound = new TreeMap<>();
        for (TestOutcome o : list) {
            if (o == null) {
                continue;
            }
            List<AttemptRecord> history = o.getAttemptHistory();
            if (history != null && !history.isEmpty()) {
                for (AttemptRecord r : history) {
                    if (r.getAttempt() < firstRound) {
                        continue;
                    }
                    addRerunCase(byRound, r.getAttempt(), o, r.getResult(), r.getDuration());
                }
            } else {
                int attempts = Math.max(1, o.getAttempt());
                for (int round = firstRound; round <= attempts; round++) {
                    boolean last = round == attempts;
                    String result = last && o.getResult() != null ? o.getResult().name() : "FAILURE";
                    addRerunCase(byRound, round, o, result, last ? o.getDuration() : 0L);
                }
            }
        }
        if (byRound.isEmpty()) {
            return List.of();
        }
        Map<Integer, Map<String, Object>> stats = new LinkedHashMap<>();
        for (Map<String, Object> b : attemptBuckets(list)) {
            stats.put(((Number) b.get("attempt")).intValue(), b);
        }
        List<Map<String, Object>> rounds = new ArrayList<>();
        for (Map.Entry<Integer, Map<String, Map<String, Object>>> e : byRound.entrySet()) {
            Map<String, Object> bucket = stats.get(e.getKey());
            List<Map<String, Object>> features = new ArrayList<>(e.getValue().values());
            int pass = 0;
            int fail = 0;
            int fixed = 0;
            int stillFail = 0;
            int regressed = 0;
            for (Map<String, Object> f : features) {
                int fPass = ((Number) f.get("passCount")).intValue();
                int fFail = ((Number) f.get("failCount")).intValue();
                pass += fPass;
                fail += fFail;
                //  feature 行与 index 的 Feature overview 用同一个宏（macros.ftl#featureOverview），
                //  字段名必须对齐：scenarioCount / passCount / issueCount / passRate 一套；
                //  轮次口径里没通过就是 issues（含 error/pending，统一按"这一轮没通过"记）。
                f.put("scenarioCount", f.get("caseCount"));
                f.put("issueCount", fFail);
                f.put("passRate", pct(fPass, fPass + fFail));
                for (Object raw : (List<?>) f.get("cases")) {
                    if (!(raw instanceof Map<?, ?> c)) {
                        continue;
                    }
                    Object state = c.get("stateKey");
                    if ("fixed".equals(state)) {
                        fixed++;
                    } else if ("still-failing".equals(state)) {
                        stillFail++;
                    } else if ("regressed".equals(state)) {
                        regressed++;
                    }
                }
            }
            // 轮次模型只保模板用得上的字段：旧的 mini index（KPI/统计/Feature overview 全套）
            // 已在 2026-11-29 重设计中移除——一轮只有几条 case 时它既臃肿又重复首页信息。
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("round", e.getKey());
            m.put("label", "R" + e.getKey());
            m.put("first", e.getKey() == 1);
            m.put("isRerun", e.getKey() > 1);
            m.put("features", features);
            m.put("featureCount", features.size());
            m.put("caseCount", pass + fail);
            m.put("passCount", pass);
            m.put("failCount", fail);
            m.put("passPct", pct(pass, pass + fail));
            m.put("failPct", pct(fail, pass + fail));
            m.put("fixedCount", fixed);
            m.put("stillFailCount", stillFail);
            m.put("regressedCount", regressed);
            m.put("durationText", bucket == null ? "—" : bucket.get("durationText"));
            // 窗口串与总览条行内、页面顶部同源同格式（日期 + 时区只写一次）。
            m.put("windowText", bucket == null ? "—" : bucket.get("windowText"));
            m.put("avgText", bucket == null ? "—" : bucket.get("avgText"));
            m.put("wallText", bucket == null ? "—" : bucket.get("wallText"));
            rounds.add(m);
        }
        return rounds;
    }

    /** 往「轮次 → feature」聚合里追加一条 case 明细；feature 首次出现时建卡片。 */
    @SuppressWarnings("unchecked")
    private static void addRerunCase(Map<Integer, Map<String, Map<String, Object>>> byRound,
                                     int round, TestOutcome o, String rawResult, long durationMs) {
        String featureKey = SummaryHtmlRenderer.featureKey(o);
        Map<String, Map<String, Object>> features = byRound.computeIfAbsent(round, k -> new LinkedHashMap<>());
        Map<String, Object> f = features.get(featureKey);
        if (f == null) {
            f = new LinkedHashMap<>();
            f.put("featureKey", featureKey);
            f.put("feature", SummaryHtmlRenderer.featureDisplayName(o));
            f.put("link", reportLinkForRound(featureSlug(featureKey) + ".html", round));
            f.put("cases", new ArrayList<Map<String, Object>>());
            f.put("passCount", 0);
            f.put("failCount", 0);
            f.put("errorCount", 0);
            f.put("pendingCount", 0);
            f.put("caseCount", 0);
            // Automated / Manual 与 index 的 Feature overview 同一列，按本轮跑过的 case 现算。
            f.put("autoCount", 0);
            f.put("manualCount", 0);
            features.put(featureKey, f);
        }
        String resultKey = normalizeResultKey(rawResult);
        boolean pass = "PASS".equals(resultKey);
        boolean error = "ERROR".equals(resultKey);
        boolean pending = "PENDING".equals(resultKey) || "SKIPPED".equals(resultKey)
                || "IGNORED".equals(resultKey) || "UNDEFINED".equals(resultKey);
        long ms = Math.max(0L, durationMs);
        List<Map<String, Object>> history = attemptTimeline(o, round);
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("name", o.getName());
        c.put("resultKey", resultKey);
        c.put("resultLabel", label(resultKey));
        c.put("pass", pass);
        c.put("link", reportLinkForRound(
                o.getOutcomeId() + "/" + o.getOutcomeId() + ".html", round));
        c.put("durationMs", ms);
        c.put("durationText", SummaryHtmlRenderer.formatDuration(ms));
        c.put("attempts", history.size());
        c.put("history", history);
        c.put("stateKey", rerunStateKey(history, round));
        c.put("stateLabel", rerunStateLabel(rerunStateKey(history, round)));
        ((List<Map<String, Object>>) f.get("cases")).add(c);
        f.put("passCount", ((Number) f.get("passCount")).intValue() + (pass ? 1 : 0));
        f.put("failCount", ((Number) f.get("failCount")).intValue() + (pass ? 0 : 1));
        f.put("errorCount", ((Number) f.get("errorCount")).intValue() + (error ? 1 : 0));
        f.put("pendingCount", ((Number) f.get("pendingCount")).intValue() + (pending ? 1 : 0));
        f.put("autoCount", ((Number) f.get("autoCount")).intValue() + (o.isManual() ? 0 : 1));
        f.put("manualCount", ((Number) f.get("manualCount")).intValue() + (o.isManual() ? 1 : 0));
        f.put("caseCount", ((Number) f.get("caseCount")).intValue() + 1);
    }

    /**
     * 场景行的全轮次时间：Attempts 列（每位一轮，当前轮 outlined）直接使用这份数据。
     * outcomeKey / outcomeLabel 仅保留给统计与历史数据兼容，UI 不再渲染 Outcome 列。
     *
     * <p>chip 只给「当前轮前后各 {@link #ATTEMPT_WINDOW_RADIUS} 轮」：轮次很多时全量 chip
     * 既撑爆行宽又看不出当前轮在哪。被省略的部分不丢数据，用 {@code attemptsOmittedBefore/After}
     * 与对应的 {@code …Label}（如 {@code R1–R3}）交给模板画一个省略 chip；
     * {@code attemptCount} 始终是真实总轮次，Attempts 筛选用它，不受窗口影响。</p>
     *
     * <p>窗口化时（{@code attemptWindowed}）额外给 {@code attemptsCode}（全量历史的紧凑编码
     * {@code round:P|round:F}）与 {@code attemptAnchor}（窗口中心）：行内两侧箭头据此翻页，
     * 把窗口前后移动而不是重新请求，筛选读的仍是 {@code attemptCount}。</p>
     *
     * @param currentRound 当前查看的轮次；传 0 表示没有当前轮（以末轮为锚点，chip 都不描边）
     */
    public static Map<String, Object> scenarioAttemptState(TestOutcome o, int currentRound) {
        List<Map<String, Object>> history = attemptTimeline(o, currentRound);
        //  用户口径：结果只说本轮成败，不引入 Fixed / Regressed / Failing 这类变化态。
        //  变化的语义仍留在 stateKey（KPI 需要按变化类型计数），但显示一律二分。
        boolean pass = false;
        for (int i = 0; i < history.size(); i++) {
            Map<String, Object> chip = history.get(i);
            if (Boolean.TRUE.equals(chip.get("current")) || i == history.size() - 1) {
                pass = Boolean.TRUE.equals(chip.get("pass"));
                break;
            }
        }
        // 锚点：当前轮；没有当前轮时用末轮，窗口仍然以「最后看到的这一轮」为中心。
        int anchor = 0;
        if (!history.isEmpty()) {
            anchor = roundOf(history.get(history.size() - 1));
            for (Map<String, Object> chip : history) {
                if (Boolean.TRUE.equals(chip.get("current"))) {
                    anchor = roundOf(chip);
                    break;
                }
            }
        }
        int from = anchor - ATTEMPT_WINDOW_RADIUS;
        int to = anchor + ATTEMPT_WINDOW_RADIUS;
        List<Map<String, Object>> visible = new ArrayList<>();
        int omittedBefore = 0;
        int omittedAfter = 0;
        int firstBefore = 0;
        int lastBefore = 0;
        int firstAfter = 0;
        int lastAfter = 0;
        for (Map<String, Object> chip : history) {
            int round = roundOf(chip);
            if (round < from) {
                if (omittedBefore == 0) {
                    firstBefore = round;
                }
                lastBefore = round;
                omittedBefore++;
            } else if (round > to) {
                if (omittedAfter == 0) {
                    firstAfter = round;
                }
                lastAfter = round;
                omittedAfter++;
            } else {
                visible.add(chip);
            }
        }
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("attempts", visible);
        state.put("attemptCount", history.size());
        state.put("attemptsOmittedBefore", omittedBefore);
        state.put("attemptsOmittedAfter", omittedAfter);
        state.put("attemptsOmittedBeforeLabel", roundRangeLabel(firstBefore, lastBefore));
        state.put("attemptsOmittedAfterLabel", roundRangeLabel(firstAfter, lastAfter));
        //  窗口化时给模板一份可翻页的全量历史（"1:F|2:P"）与锚点：
        //  行内箭头据此在 ±5 的窗口上前后移动，不用把全部 chip 都塞进 HTML。
        //  只有长历史才带，常见的一两次重跑仍是零额外负载。
        boolean windowed = omittedBefore > 0 || omittedAfter > 0;
        state.put("attemptWindowed", windowed);
        state.put("attemptWindowRadius", ATTEMPT_WINDOW_RADIUS);
        state.put("attemptAnchor", anchor);
        state.put("attemptsCode", windowed ? attemptHistoryCode(history) : "");
        state.put("outcomeKey", pass ? "passed" : "failed");
        state.put("outcomeLabel", pass ? "Passed" : "Failed");
        return state;
    }

    /** 全量轮次压缩成 {@code round:P|round:F}：行内翻页只需要轮次与成败两件事。 */
    private static String attemptHistoryCode(List<Map<String, Object>> history) {
        StringBuilder code = new StringBuilder();
        for (Map<String, Object> chip : history) {
            if (code.length() > 0) {
                code.append('|');
            }
            code.append(roundOf(chip)).append(':').append(Boolean.TRUE.equals(chip.get("pass")) ? "P" : "F");
        }
        return code.toString();
    }

    private static int roundOf(Map<String, Object> chip) {
        Object raw = chip == null ? null : chip.get("round");
        return raw instanceof Number n ? n.intValue() : 0;
    }

    /** 省略轮次的范围文案：{@code R1–R3}；单轮就是 {@code R1}；没有省略返回空串。 */
    private static String roundRangeLabel(int first, int last) {
        if (first <= 0 || last <= 0) {
            return "";
        }
        return first == last ? "R" + first : "R" + first + "–R" + last;
    }

    /**
     * 把轮次独立页面的场景行换成「原始用例」的全轮次时间（快照自身只有本轮结果）。
     * 与 {@link #applyRoundLinks(Map, int)} 同形：只改模型 Map，不修改 underlying TestOutcome。
     *
     * @param byId 按 outcomeId 索引的原始用例（带 attemptHistory）
     */
    @SuppressWarnings("unchecked")
    public static void applyRoundScenarioStates(Map<String, Object> model,
                                                Map<String, TestOutcome> byId, int round) {
        if (model == null || byId == null || round <= 0
                || !(model.get("groups") instanceof List<?> groups)) {
            return;
        }
        for (Object item : groups) {
            if (!(item instanceof Map<?, ?> g)
                    || !(g.get("scenarios") instanceof List<?> rows)) {
                continue;
            }
            for (Object row : rows) {
                if (!(row instanceof Map<?, ?> s) || !(s.get("link") instanceof String link)) {
                    continue;
                }
                String id = link.substring(link.lastIndexOf('/') + 1)
                        .replace(".html", "").replaceFirst("-r\\d+$", "");
                TestOutcome original = byId.get(id);
                if (original != null) {
                    ((Map<String, Object>) s).putAll(scenarioAttemptState(original, round));
                }
            }
        }
    }

    /**
     * 一条用例的全轮次时间线（R1…Rn）；{@code current=true} 标出当前查看的轮次。
     *
     * <p>优先 {@code attemptHistory}；旧 JSON 无历史时按 rerun 语义回退（前 attempt-1 轮失败、
     * 末轮为当前结果），与 {@link #rerunRounds(List)} 的明细口径一致。缺失的轮次不补空 chip，
     * 因为「这轮没跑」和「这轮失败」是两件事，混在一起会误导。</p>
     */
    private static List<Map<String, Object>> attemptTimeline(TestOutcome o, int currentRound) {
        Map<Integer, String> byRound = new TreeMap<>();
        List<AttemptRecord> history = o.getAttemptHistory();
        if (history != null && !history.isEmpty()) {
            for (AttemptRecord r : history) {
                if (r == null || r.getAttempt() < 1) {
                    continue;
                }
                byRound.put(r.getAttempt(), r.getResult());
            }
        }
        if (byRound.isEmpty()) {
            int attempts = Math.max(1, o.getAttempt());
            for (int i = 1; i <= attempts; i++) {
                boolean last = i == attempts;
                byRound.put(i, last && o.getResult() != null ? o.getResult().name() : "FAILURE");
            }
        }
        List<Map<String, Object>> chips = new ArrayList<>();
        for (Map.Entry<Integer, String> e : byRound.entrySet()) {
            String key = normalizeResultKey(e.getValue());
            Map<String, Object> chip = new LinkedHashMap<>();
            chip.put("round", e.getKey());
            chip.put("label", "R" + e.getKey());
            chip.put("resultKey", key);
            chip.put("pass", "PASS".equals(key));
            chip.put("current", e.getKey() == currentRound);
            chips.add(chip);
        }
        return chips;
    }

    /** 本轮相对上一轮的变化：修好 / 仍失败 / 回归 / 一直通过 / 首次失败。 */
    private static String rerunStateKey(List<Map<String, Object>> history, int round) {
        boolean currentPass = false;
        Boolean prevPass = null;
        for (Map<String, Object> chip : history) {
            int r = ((Number) chip.get("round")).intValue();
            boolean pass = Boolean.TRUE.equals(chip.get("pass"));
            if (r == round) {
                currentPass = pass;
            } else if (r == round - 1) {
                prevPass = pass;
            }
        }
        if (currentPass) {
            return prevPass != null && !prevPass ? "fixed" : "passed";
        }
        if (prevPass == null) {
            return "failing";
        }
        return prevPass ? "regressed" : "still-failing";
    }

    /** 用户可见结果只有 Passed / Failed：stateKey 仅用于内部变化统计，不再外露为第三种文案。 */
    private static String rerunStateLabel(String stateKey) {
        return "fixed".equals(stateKey) || "passed".equals(stateKey) ? "Passed" : "Failed";
    }

    /**
     * 取某次 attempt 的快照用例：优先使用录制期保存的完整证据快照，
     * 旧 JSON（无 snapshot）才用元数据字段构造轻量快照。
     */
    public static TestOutcome attemptOutcome(TestOutcome source, AttemptRecord record) {
        if (source == null || record == null) {
            return source;
        }
        if (record.getOutcome() != null) {
            return record.getOutcome();
        }
        TestOutcome snapshot = rerunSnapshotBase(source);
        snapshot.setResult(parseResult(record.getResult(), source.getResult()));
        snapshot.setDuration(Math.max(0L, record.getDuration()));
        snapshot.setStartTime(record.getStartTime());
        snapshot.setFirstStartTime(record.getStartTime());
        snapshot.setEndTime(record.getEndTime());
        snapshot.setAttempt(record.getAttempt());
        return snapshot;
    }

    /** 快照只复制汇总所需身份字段，不携带步骤/证据，避免把完整 case 数据复制 N 份。 */
    private static TestOutcome rerunSnapshotBase(TestOutcome source) {
        TestOutcome snapshot = new TestOutcome();
        snapshot.setReportVersion(source.getReportVersion());
        snapshot.setOutcomeId(source.getOutcomeId());
        snapshot.setName(source.getName());
        snapshot.setUserStory(source.getUserStory());
        snapshot.setManual(source.isManual());
        if (source.getTags() != null) {
            snapshot.setTags(new ArrayList<>(source.getTags()));
        }
        return snapshot;
    }

    /** AttemptRecord 存的是枚举名；非法值回退到用例当前结果，绝不因脏数据炸掉渲染。 */
    private static TestResult parseResult(String raw, TestResult fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return TestResult.valueOf(raw);
        } catch (IllegalArgumentException e) {
            return fallback;
        }
    }

    private static void mergeRoundWindow(OffsetDateTime[] starts, OffsetDateTime[] ends,
                                         int attempt, OffsetDateTime start, OffsetDateTime end) {
        if (attempt < 1 || attempt >= starts.length) return;
        if (start != null && (starts[attempt] == null || start.isBefore(starts[attempt]))) {
            starts[attempt] = start;
        }
        if (end != null && (ends[attempt] == null || end.isAfter(ends[attempt]))) {
            ends[attempt] = end;
        }
    }

    private static OffsetDateTime parseTime(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            return OffsetDateTime.parse(raw);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** AttemptRecord 里存的是枚举名（SUCCESS→PASS），归一为模板 key。 */
    private static String normalizeResultKey(String resultName) {
        if (resultName == null) {
            return "UNDEFINED";
        }
        if ("SUCCESS".equals(resultName)) {
            return "PASS";
        }
        return resultName;
    }

    /** 把普通页面链接改写成该轮的独立页面链接（如 feature-x.html → feature-x-r2.html）。 */
    public static String reportLinkForRound(String link, int round) {
        if (round <= 0 || link == null || link.isBlank()) {
            return link;
        }
        int dot = link.lastIndexOf('.');
        if (dot <= 0) {
            return link;
        }
        return link.substring(0, dot) + "-r" + round + link.substring(dot);
    }

    /**
     * 把汇总模型里的 feature / scenario 链接改写到该轮独立页面。
     *
     * <p>由 rerun mini-index 与每轮 feature 页共用，避免两处各自拼文件名。
     * 只改模型 Map，不修改 underlying TestOutcome。</p>
     */
    @SuppressWarnings("unchecked")
    public static void applyRoundLinks(Map<String, Object> model, int round) {
        if (model == null || round <= 0) {
            return;
        }
        Object raw = model.get("groups");
        if (!(raw instanceof List<?> groups)) {
            return;
        }
        for (Object item : groups) {
            if (!(item instanceof Map<?, ?> g)) {
                continue;
            }
            Object link = g.get("link");
            if (link instanceof String s) {
                ((Map<String, Object>) g).put("link", reportLinkForRound(s, round));
            }
            Object scenarios = g.get("scenarios");
            if (scenarios instanceof List<?> rows) {
                for (Object row : rows) {
                    if (row instanceof Map<?, ?> r && r.get("link") instanceof String s) {
                        ((Map<String, Object>) r).put("link", reportLinkForRound(s, round));
                    }
                }
            }
        }
    }

    /** Feature 页文件名（与用例页 <outcomeId>.html 同目录）。 */
    public static String featureSlug(String feature) {
        String base = feature == null ? "unknown" : feature;
        String slug = base.trim().toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9]+", "-")
                .replaceAll("^-+|-+$", "");
        return "feature-" + (slug.isEmpty() ? "unknown" : slug);
    }

    /**
     * feature 展示名：优先 {@code displayName}（含 {@code .feature}），缺失时回退稳定键
     * {@code storyName}。所有渲染出口共用这一处回退口径，避免各自拼出不同名字。
     *
     * <p>文件名生成始终用 {@link #featureSlug(String)} 传 {@code storyName}，绝不传展示名。
     */
    public static String featureDisplayName(UserStory story) {
        if (story == null) {
            return null;
        }
        String display = story.getDisplayName();
        return display == null || display.isBlank() ? story.getStoryName() : display;
    }

    /**
     * 运行环境（取自 JVM 系统属性与框架配置）。
     *
     * <p>空值一律不进入结果集（2026-10-18 用户反馈：Environment 出现一排 “—” 很难看），
     * 模板只渲染有值行，不再需要占位符。浏览器分布需按用例统计，当前模型未记录每用例浏览器，
     * 故仅在显式配置时给出，否则空列表。</p>
     */
    public static List<Map<String, Object>> environment() {
        List<Map<String, Object>> rows = new ArrayList<>();
        add(rows, "JDK", join(System.getProperty("java.version"), System.getProperty("java.vm.name")));
        add(rows, "Build tool", buildTool());
        add(rows, "Test framework", ConfigReader.getProperty(
                ConfigRegistry.REPORT_TEST_FRAMEWORK.key(),
                ConfigRegistry.REPORT_TEST_FRAMEWORK.defaultValue()));
        add(rows, "Browser driver", playwrightDriver());
        add(rows, "OS", join(System.getProperty("os.name"), System.getProperty("os.version")));
        add(rows, "Target", firstNonBlank(ConfigReader.getProperty(ConfigRegistry.REPORT_TARGET.key()),
                ConfigReader.getProperty("base.url")));
        rows.removeIf(row -> row.get("v") == null);
        return rows;
    }

    /** 浏览器分布；无数据时返回空列表（模板据此隐藏分布条）。 */
    public static List<Map<String, Object>> browsers() {
        List<Map<String, Object>> out = new ArrayList<>();
        String configured = ConfigReader.getProperty(ConfigRegistry.REPORT_BROWSERS.key());
        if (configured != null && !configured.isBlank()) {
            for (String part : configured.split(",")) {
                String[] kv = part.split(":", 2);
                if (kv[0].isBlank()) {
                    continue;
                }
                Map<String, Object> b = new LinkedHashMap<>();
                b.put("name", kv[0].trim());
                b.put("version", kv.length > 1 ? kv[1].trim() : "");
                out.add(b);
            }
        }
        return out;
    }

    /**
     * CI / 构建信息（取自流水线环境变量，Jenkins / GitLab CI 通用）。
     *
     * <p>仅当存在 {@code BUILD_URL}（或其等价物 {@code CI_JOB_URL}），或同时具备
     * {@code JOB_NAME}+{@code BUILD_NUMBER} 时才认为“有构建上下文”，模板据此渲染顶栏构建链接；
     * 本地 IDE 运行无这些变量，{@code present=false}，报告不显示任何 CI 痕迹。</p>
     *
     * <p>链接由模板以 {@code target="_blank" rel="noopener noreferrer"} 打开，避免反向标签页劫持。
     * 字段：ciName(Jenkins/CI) / url / job / number / commit(全) / commitShort(前 7) / node / branch。</p>
     *
     * <p>构建链接直接取自流水线环境变量 {@code BUILD_URL} / {@code CI_JOB_URL}（Built-in 自动注入），
     * 无需任何覆盖配置：CI 环境自动获取，本地 IDE 无这些变量则不显示。</p>
     */
    public static Map<String, Object> ciBuild() {
        return ciBuild(System.getenv());
    }

    /** 测试用重载：注入环境变量映射（真实运行传 {@link System#getenv()}）。 */
    static Map<String, Object> ciBuild(Map<String, String> env) {
        String jenkinsUrl = env.get("JENKINS_URL");
        String job = env.get("JOB_NAME");
        String number = env.get("BUILD_NUMBER");
        String node = env.get("NODE_NAME");
        String commit = firstNonBlank(env.get("GIT_COMMIT"), env.get("CI_COMMIT_SHA"));
        String branch = firstNonBlank(env.get("BRANCH_NAME"), env.get("GIT_BRANCH"),
                env.get("CI_COMMIT_REF_NAME"));

        //  构建链接直接取流水线自动注入的 BUILD_URL / CI_JOB_URL，无需覆盖配置。
        String buildUrl = firstNonBlank(env.get("BUILD_URL"), env.get("CI_JOB_URL"));

        //  Jenkins 提供 JENKINS_URL 但未给 BUILD_URL 时，按约定拼出构建页链接
        if (buildUrl == null && jenkinsUrl != null && job != null && number != null) {
            String base = jenkinsUrl.endsWith("/") ? jenkinsUrl : jenkinsUrl + "/";
            buildUrl = base + "job/" + job.replace("/", "/job/") + "/" + number + "/";
        }

        boolean isJenkins = jenkinsUrl != null
                || (buildUrl != null && buildUrl.toLowerCase(Locale.ROOT).contains("jenkins"));
        boolean isCi = isJenkins || env.get("CI") != null
                || env.get("CI_JOB_URL") != null || env.get("GITLAB_CI") != null;
        String ciName = isJenkins ? "Jenkins" : (isCi ? "CI" : "CI");

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("present", buildUrl != null || (job != null && number != null));
        m.put("ciName", ciName);
        m.put("url", buildUrl);
        m.put("job", job);
        m.put("number", number);
        m.put("node", node);
        m.put("branch", branch);
        if (commit != null && commit.length() >= 7) {
            m.put("commit", commit);
            m.put("commitShort", commit.substring(0, 7));
        } else {
            m.put("commit", commit);
            m.put("commitShort", commit);
        }
        return m;
    }

    /**
     * 构建工具：优先 {@code maven.version} / {@code maven.build.version} 系统属性；
     * Surefire fork 通常不传，退而解析 {@code maven.home} 目录名（如 {@code apache-maven-3.9.9}）。
     * 两者都取不到则返回 {@code null}（环境面板不展示该行）。
     */
    private static String buildTool() {
        String v = firstNonBlank(System.getProperty("maven.version"),
                System.getProperty("maven.build.version"));
        if (v != null) {
            return v.startsWith("Maven") ? v : "Maven " + v;
        }
        String home = firstNonBlank(System.getProperty("maven.home"),
                System.getenv("MAVEN_HOME"), System.getenv("M2_HOME"));
        if (home == null) {
            return null;
        }
        Matcher m = MAVEN_HOME_VERSION.matcher(home);
        return m.find() ? "Maven " + m.group(1) : "Maven";
    }

    /**
     * 浏览器驱动：{@code pw.report.browser.driver} / {@code playwright.version} 系统属性优先；
     * 否则反射探测 Playwright JAR 的 {@code Implementation-Version}（本模块不依赖 Playwright，
     * 探测失败视为未知——只是不展示该行，绝不影响报告生成）。
     */
    private static String playwrightDriver() {
        String v = firstNonBlank(ConfigReader.getProperty(ConfigRegistry.REPORT_BROWSER_DRIVER.key()),
                System.getProperty("playwright.version"));
        if (v == null) {
            v = probePlaywrightVersion();
        }
        if (v == null) {
            return null;
        }
        return v.startsWith("Playwright") ? v : "Playwright " + v;
    }

    private static String probePlaywrightVersion() {
        try {
            Class<?> type = Class.forName("com.microsoft.playwright.Playwright");
            Package pkg = type.getPackage();
            String v = pkg == null ? null : pkg.getImplementationVersion();
            return v == null || v.isBlank() ? null : v;
        } catch (Throwable ignored) {
            return null; // 可选集成探测：缺类/链接错误一律视为未知
        }
    }

    private static void add(List<Map<String, Object>> rows, String k, String v) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("k", k);
        row.put("v", v == null || v.isBlank() ? null : v);
        rows.add(row);
    }

    private static String join(String a, String b) {
        if (a == null || a.isBlank()) {
            return b;
        }
        return b == null || b.isBlank() ? a : a + " (" + b + ")";
    }

    private static String firstNonBlank(String... values) {
        if (values == null) {
            return null;
        }
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v;
            }
        }
        return null;
    }
}
