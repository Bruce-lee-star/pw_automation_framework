package com.hsbc.cmb.hk.dbb.automation.framework.report.render;

import com.hsbc.cmb.hk.dbb.automation.framework.report.config.PwReportsConfig;
import com.hsbc.cmb.hk.dbb.automation.framework.report.model.AttemptRecord;
import com.hsbc.cmb.hk.dbb.automation.framework.report.model.TestOutcome;
import freemarker.template.Configuration;
import freemarker.template.Template;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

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
 * Feature 详情页（新设计：Overview → Feature → Scenario 两级下钻）。
 *
 * <p>每个 feature 输出一个 {@code feature-<slug>.html}，文件名由 {@link ReportView#featureSlug(String)}
 * 生成，并已写入分组的 {@code link} 字段，故总览页链接与此处产出天然一致。</p>
 *
 * <p>统计区与总览页一致（构成 / 结果 / 耗时）：耗时直方图使用<b>本 feature 自己的</b>
 * {@code durationBuckets}（由本次 feature 的用例重新分桶），而非沿用全量桶。</p>
 *
 * <p>fail-open：单页渲染失败只告警，不影响其余页面与汇总产物。</p>
 */
public final class FeatureHtmlRenderer {

    private static final Logger log = LoggerFactory.getLogger(FeatureHtmlRenderer.class);

    private static final Configuration FREEMARKER = new Configuration(Configuration.VERSION_2_3_34);

    static {
        FREEMARKER.setClassLoaderForTemplateLoading(FeatureHtmlRenderer.class.getClassLoader(), "templates/");
        FREEMARKER.setDefaultEncoding(StandardCharsets.UTF_8.name());
        FREEMARKER.setLogTemplateExceptions(false);
        FREEMARKER.setLocale(Locale.ROOT);
   }

    private FeatureHtmlRenderer() {
    }

    /** 渲染全部 feature 页，返回写出的文件路径（失败时返回已成功的部分）。 */
    public static List<Path> writeFeatures(Path dir, List<TestOutcome> outcomes) {
        List<Path> written = new ArrayList<>();
        if (outcomes == null || outcomes.isEmpty()) {
            return written;
        }
        try {
            Map<String, Object> index = AggregateBuilder.indexModel(outcomes);
            List<Map<String, Object>> groups = castGroups(index.get("groups"));
            Template template = FREEMARKER.getTemplate("feature.ftl");
            Files.createDirectories(dir);
            for (Map<String, Object> g : groups) {
                Map<String, Object> model = new LinkedHashMap<>(index);
                model.putAll(featureModel(g));
                // 本 feature 自己的耗时分布与耗时汇总（覆盖继承来的全量口径）。
                List<TestOutcome> featureList = featureOutcomes(outcomes, String.valueOf(g.get("featureKey")));
                model.put("durationBuckets", ReportView.durationBuckets(featureList));
                // P2：feature 的 Clock 只累计本 feature 各轮真实执行跨度。重跑只跑失败 case 且跨 feature
                // 交错，用墙钟会把其它 feature 的执行/等待时间算进来（2026-11-21 用户反馈）。
                Map<String, Object> timings = SummaryHtmlRenderer.timings(featureList, true);
                timings.put("clockLabel", "Active");
                model.put("timings", timings);
                //  Rerun 明细必须按本 feature 重新聚合：indexModel 里继承来的是「整个运行」的轮次，
                //  若不覆盖，任意 feature 页都会列出其它 feature 的重跑 case（2026-11-28 用户要求：
                //  feature 页只看本 feature 在当前轮重跑了哪些 case、成功/失败）。
                List<Map<String, Object>> featureRerunRounds = ReportView.rerunRounds(featureList);
                model.put("rerunRounds", featureRerunRounds);
                model.put("attemptRounds", ReportView.rerunRounds(featureList, true));
                //  与 index 同一口径：计数封顶、明细全保留（rerunCountTotal 供 tooltip 说明真实轮数）。
                model.put("rerunCount", ReportView.rerunCount(featureRerunRounds.size()));
                model.put("rerunCountTotal", featureRerunRounds.size());
                model.put("rerunCountCapped", featureRerunRounds.size() > ReportView.RERUN_COUNT_CAP);
                //  跨轮总览同样换成本 feature 口径，否则柱状图/汇总表会显示整个运行的数字。
                List<Map<String, Object>> overview = ReportView.attemptBuckets(featureList);
                model.put("rerunOverview", overview);
                //  横轴刻度必须跟着这条柱状图的上限走，否则 feature 页会沿用 index 的刻度。
                model.put("rerunAxisTicks", ReportView.rerunAxisTicks(overview));
                //  顶栏时间用【本 feature 首轮】窗口：Started = 首轮最早开始，Ended = 首轮最晚结束。
                //  重跑只跑失败 case 且跨 feature 交错，若把重跑结束算进 Ended，会把其它 feature 的
                //  执行/等待时间混进来（2026-11-21 用户反馈）。重跑明细仍看 Rerun rounds 图。
                //  口径分工：index = 整个运行（含重跑）；feature = 该 feature 首轮；per-case = 该用例。
                model.put("run", SummaryHtmlRenderer.runWindow(featureList, true));
                Files.writeString(dir.resolve(String.valueOf(g.get("link"))),
                        render(template, model), StandardCharsets.UTF_8);
                written.add(dir.resolve(String.valueOf(g.get("link"))));
            }
        } catch (Throwable t) {
            log.warn("feature page render failed (non-fatal)", t);
        }
        return written;
    }

    /**
     * 为每个 attempt 生成独立 feature 页（{@code feature-<slug>-r<n>.html}）。
     *
     * <p>页面数据与 rerun mini-index 同源：attemptHistory[].outcome 快照（旧 JSON 回退元数据
     * 快照）；页内 scenario 链接也由 {@link AggregateBuilder#rerunRoundModel(List, int)} 改写到
     * 该轮 per-case 页。第 1 轮同样产出，便于按轮次直接访问完整历史。</p>
     */
    public static List<Path> writeRerunAttemptFeatures(Path dir, List<TestOutcome> outcomes) {
        List<Path> written = new ArrayList<>();
        if (outcomes == null || outcomes.isEmpty()) {
            return written;
        }
        Map<Integer, Map<String, List<TestOutcome>>> byRound = new LinkedHashMap<>();
        for (TestOutcome o : outcomes) {
            List<AttemptRecord> history = o.getAttemptHistory();
            if (history == null || history.isEmpty()) {
                continue;
            }
            for (AttemptRecord r : history) {
                int attempt = r.getAttempt();
                if (attempt < 1) {
                    continue;
                }
                byRound.computeIfAbsent(attempt, k -> new LinkedHashMap<>())
                        .computeIfAbsent(SummaryHtmlRenderer.featureKey(o), k -> new ArrayList<>())
                        .add(ReportView.attemptOutcome(o, r));
            }
        }
        if (byRound.isEmpty()) {
            return written;
        }
        Map<String, TestOutcome> originals = new LinkedHashMap<>();
        for (TestOutcome o : outcomes) {
            originals.put(o.getOutcomeId(), o);
        }
        try {
            Template template = FREEMARKER.getTemplate("feature.ftl");
            Files.createDirectories(dir);
            for (Map.Entry<Integer, Map<String, List<TestOutcome>>> round : byRound.entrySet()) {
                List<TestOutcome> roundOutcomes = new ArrayList<>();
                round.getValue().values().forEach(roundOutcomes::addAll);
                Map<String, Object> index = AggregateBuilder.rerunRoundModel(roundOutcomes, round.getKey());
                //  Attempts / Outcome 列必须看原始用例的全轮次历史，而不是本轮快照（快照只有本轮结果）。
                ReportView.applyRoundScenarioStates(index, originals, round.getKey());
                for (Map<String, Object> g : castGroups(index.get("groups"))) {
                    Map<String, Object> model = new LinkedHashMap<>(index);
                    model.putAll(featureModel(g));
                    // 轮次页只看本轮：耗时分布与 Clock 都按本轮快照重算。
                    model.put("durationBuckets", ReportView.durationBuckets(roundOutcomes));
                    Map<String, Object> timings = SummaryHtmlRenderer.timings(roundOutcomes, true);
                    timings.put("clockLabel", "Active");
                    model.put("timings", timings);
                    model.put("rerunRounds", List.of());
                    model.put("rerunOverview", List.of());
                    model.put("run", SummaryHtmlRenderer.runWindow(roundOutcomes));
                    model.put("roundLabel", "Round " + round.getKey());
                    model.put("round", round.getKey());
                    String file = String.valueOf(g.get("link"));
                    Files.writeString(dir.resolve(file), render(template, model), StandardCharsets.UTF_8);
                    written.add(dir.resolve(file));
                }
            }
        } catch (Throwable t) {
            log.warn("rerun feature pages render failed (non-fatal)", t);
        }
        return written;
    }

    private static Map<String, Object> featureModel(Map<String, Object> g) {
        int total = num(g.get("scenarioCount"));
        int pass = num(g.get("passCount"));
        int fail = num(g.get("failCount"));
        int err = num(g.get("errorCount"));
        int pend = num(g.get("pendingCount"));
        int auto = num(g.get("autoCount"));
        int manual = num(g.get("manualCount"));

        Map<String, Object> m = new LinkedHashMap<>();
        //  页面 title / h2 / 面包屑显示 feature 文件名；物理文件名仍由 g.link（storyName slug）决定。
        m.put("featureName", g.get("feature"));
        m.put("scenarios", g.get("scenarios"));
        m.put("scenarioCount", total);
        m.put("passCount", pass);
        m.put("failCount", fail);
        m.put("errorCount", err);
        m.put("pendingCount", pend);
        m.put("autoCount", auto);
        m.put("manualCount", manual);
        m.put("issueCount", num(g.get("issueCount")));
        m.put("passRate", g.get("passRate"));
        m.put("passPct", ReportView.pct(pass, total));
        m.put("failPct", ReportView.pct(fail, total));
        m.put("errorPct", ReportView.pct(err, total));
        m.put("pendingPct", ReportView.pct(pend, total));
        m.put("autoPct", ReportView.pct(auto, total));
        m.put("manualPct", ReportView.pct(manual, total));
        m.put("baseHref", PwReportsConfig.baseUrl());
        //  只有真的发生过重跑才占两列 Attempts / Outcome，普通运行保持原来的 4 列。
        //  Attempts 筛选的选项取本 feature 实际出现的轮次数（倒序），不写死档位。
        //  必须用 attemptCount（真实总轮次）：行内 chip 只画当前轮 ±5，按 chip 数取档位会把
        //  60 轮的长历史列成 "6 attempts"，筛选与 data-attempts 对不上（2026-12-01 用户提醒）。
        boolean showAttempts = false;
        java.util.Set<Integer> counts = new java.util.TreeSet<>(java.util.Comparator.reverseOrder());
        if (g.get("scenarios") instanceof List<?> rows) {
            for (Object row : rows) {
                if (row instanceof Map<?, ?> s && s.get("attemptCount") instanceof Number n) {
                    int attempts = n.intValue();
                    counts.add(attempts);
                    if (attempts > 1) {
                        showAttempts = true;
                    }
                }
            }
        }
        m.put("showAttempts", showAttempts);
        m.put("attemptCounts", new ArrayList<>(counts));
        m.put("traceViewerBaseUrl", PwReportsConfig.traceViewerBaseUrl());
        //  CI / 构建信息（顶栏构建链接）；per-case / feature / index / 邮件四处同源
        m.put("ci", ReportView.ciBuild());
        m.put("mixSegments", ReportView.segments(
                "auto", "#3b82f6", auto,
                "manual", "#0d9488", manual));
        m.put("resultSegments", ReportView.segments(
                "PASS", "#16a34a", pass,
                "FAILURE", "#dc2626", fail,
                "ERROR", "#ea580c", err,
                "PENDING", "#d97706", pend));
        return m;
    }

    /** 取属于指定 feature 的用例（与 {@code featureGroups} 的分组口径一致）。 */
    private static List<TestOutcome> featureOutcomes(List<TestOutcome> outcomes, String feature) {
        List<TestOutcome> list = new ArrayList<>();
        for (TestOutcome o : outcomes) {
            if (feature.equals(featureOf(o))) {
                list.add(o);
            }
        }
        return list;
    }

    private static String featureOf(TestOutcome o) {
        var story = o.getUserStory();
        return story == null || story.getStoryName() == null ? "(unknown feature)" : story.getStoryName();
    }

    private static String render(Template template, Map<String, Object> model) throws Exception {
        try (StringWriter sw = new StringWriter()) {
            template.process(model, sw);
            return sw.toString();
        }
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> castGroups(Object raw) {
        return raw instanceof List<?> list ? (List<Map<String, Object>>) list : new ArrayList<>();
    }

    private static int num(Object v) {
        return v instanceof Number n ? n.intValue() : 0;
    }
}
