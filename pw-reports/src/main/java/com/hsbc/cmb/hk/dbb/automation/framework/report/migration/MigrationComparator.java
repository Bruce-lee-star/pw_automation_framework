package com.hsbc.cmb.hk.dbb.automation.framework.report.migration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hsbc.cmb.hk.dbb.automation.framework.common.config.ApiCompareConfig;
import com.hsbc.cmb.hk.dbb.automation.framework.common.reporting.ApiComparisonPolicy;
import com.hsbc.cmb.hk.dbb.automation.framework.common.reporting.ValuePattern;
import com.hsbc.cmb.hk.dbb.automation.framework.core.time.FrameworkClock;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * 迁移比对引擎：配对 → 规范化 → 逐字段 diff → verdict → 报告。
 *
 * <p>纯离线：输入两份快照目录（含 part 与 sidecar），<b>不访问任何 Host</b>，也不依赖
 * {@code pw-api-core} 的任何类型（不变量 I7）。</p>
 *
 * <p>精确值口径：结论只有 {@code EQUAL} / {@code FAIL} / {@code BLOCKED}（门禁资格态）。
 * 不存在内置易变值降级或 {@code INCONCLUSIVE} 中间态；只有用户策略显式声明不参与对比的字段才记 {@code IGNORE}，
 * 证据缺失、超预算等异常一律 {@code FAIL}；期望状态码违约或双侧重期望冲突判 {@code BLOCKED} 并给出精确原因，绝不假绿。</p>
 */
public final class MigrationComparator {

    /** 单 API 与整体的结论枚举；声明顺序即严重度升序。 */
    public enum Verdict {
        EQUAL, FAIL, BLOCKED;

        /** 取更严重的一方。 */
        public Verdict worse(Verdict other) {
            return other.ordinal() > this.ordinal() ? other : this;
        }

        /** 统一严重度：EQUAL=0、FAIL=1、BLOCKED=2；空值与未知 verdict 一律按 FAIL 处理（fail-closed）。 */
        public static int rank(String verdict) {
            if (verdict == null || verdict.isEmpty()) {
                return FAIL.ordinal();
            }
            try {
                return valueOf(verdict).ordinal();
            } catch (IllegalArgumentException e) {
                return FAIL.ordinal();
            }
        }

        /** 统一人话标签：界面不出现内部枚举，也不残留历史 PASS_WITH_WARN / INCONCLUSIVE。 */
        public static String label(String verdict) {
            if (verdict == null) {
                return "";
            }
            return switch (verdict) {
                case "EQUAL" -> "No difference";
                case "BLOCKED" -> "Blocked";
                default -> "Mismatch";
            };
        }
    }

    /** 报告主视图只分两类；技术子类型保留在 diff 的 type/detail 里。 */
    public enum DiffClass {
        IGNORED, MISMATCH;

        static DiffClass from(String level) {
            return IGNORE.equals(level) ? IGNORED : MISMATCH;
        }
    }

    /** 差异等级。 */
    private static final String ERROR = "ERROR";
    /** 命中用户策略的 ignorePaths / volatileFields：只登记字段名与来源，不参与裁决。 */
    private static final String IGNORE = "IGNORE";

    /**
     * Report schema minor version.
     *
     * <p>3.1 added caseResults / caseResultDiffs and diff.category on top of 3.0.
     * 3.2 adds the {@code metadata} block (buildNumber / apiVersion / environment / suite,
     * review #91) for artifact traceability, without changing evidence snapshot compatibility.
     */
    private static final String REPORT_SCHEMA_VERSION = "3.2";

    /** 稳定键模式：是否把用例/步骤维度算进键。 */
    public enum KeyMode { CASE_STEP, API_ONLY }

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final KeyMode keyMode;
    private final Canonicalizer canonicalizer;
    private final boolean failureOnMissing;
    private final boolean cookieStructure;
    private final MigrationIgnorePaths ignorePaths;
    private final int nodeBudget;

    public MigrationComparator() {
        this(List.of(), MigrationSettings.DEFAULT_NODE_BUDGET, true);
    }

    /** 生产入口：接受用户显式声明的全局忽略路径；大小写不敏感，裸字段名匹配任意层级。 */
    public MigrationComparator(List<String> ignorePaths) {
        this(ignorePaths, MigrationSettings.DEFAULT_NODE_BUDGET, true);
    }

    /** 包级可见：仅单测可调比对预算 / 缺项策略 / 追加忽略路径；生产不读取任何内部配置键。 */
    MigrationComparator(List<String> extraIgnorePaths, int nodeBudget, boolean failureOnMissing) {
        this.keyMode = KeyMode.CASE_STEP;
        this.canonicalizer = new Canonicalizer(true, List.of());
        this.failureOnMissing = failureOnMissing;
        this.cookieStructure = true;
        this.ignorePaths = MigrationIgnorePaths.fromPatterns(extraIgnorePaths);
        this.nodeBudget = nodeBudget <= 0 ? MigrationSettings.DEFAULT_NODE_BUDGET : nodeBudget;
    }

    private static List<String> splitCsv(String raw) {
        List<String> out = new java.util.ArrayList<>();
        for (String item : raw.split(",")) {
            String value = item.trim();
            if (!value.isEmpty()) {
                out.add(value);
            }
        }
        return out;
    }

    /** 单条调用的有效策略：全局配置 + 该调用携带的代码专项策略。 */
    private final class EffectivePolicy {
        private final ApiComparisonPolicy code;
        private final MigrationIgnorePaths codeIgnorePaths;

        private EffectivePolicy(ApiComparisonPolicy code) {
            this.code = code == null ? ApiComparisonPolicy.empty() : code;
            this.codeIgnorePaths = MigrationIgnorePaths.fromPatterns(this.code.ignorePaths());
        }

        private String ignoreSource(String path) {
            if (code.ignoresField(path) || codeIgnorePaths.matches(path)
                    || code.isVolatileField(path)) {
                return "CODE";
            }
            return ignorePaths.matches(path) ? "GLOBAL" : "";
        }

        private String normalizeHeaderValue(String header, String value) {
            return code.normalizeHeaderValue(header, value);
        }

        private boolean ignoresHeader(String header) {
            return code.ignoresHeader(header);
        }
    }

    /** 正文预览长度（字节）；固定 256。 */
    private static int previewBytes() {
        return MigrationSettings.DEFAULT_PREVIEW_BYTES;
    }

    /** 比对结果：报告 JSON + 结论 + 产物路径。 */
    public static final class Result {
        private final ObjectNode report;
        private final Verdict verdict;
        private final Path jsonPath;
        private final Path htmlPath;

        Result(ObjectNode report, Path jsonPath, Path htmlPath) {
            this.report = report;
            this.verdict = Verdict.valueOf(report.path("summary").path("verdict").asText("FAIL"));
            this.jsonPath = jsonPath;
            this.htmlPath = htmlPath;
        }

        public ObjectNode report() {
            return report;
        }

        public Verdict verdict() {
            return verdict;
        }

        public Path jsonPath() {
            return jsonPath;
        }

        public Path htmlPath() {
            return htmlPath;
        }
    }

    /**
     * 执行比对并落报告。
     *
     * @param baselineDir  基线轮目录（含 {@code snapshot.json} 或 {@code snapshot.part-*.json}）
     * @param candidateDir 候选轮目录
     * @param outDir       报告输出目录
     */
    public Result compare(Path baselineDir, Path candidateDir, Path outDir) throws IOException {
        return compare(baselineDir, candidateDir, outDir, null);
    }

    /**
     * 执行比对并按主报告目录渲染（CompareRunner 使用）。
     *
     * <p>当 {@code reportRoot} 非空时：迁移报告可能位于 {@code reportRoot/api-compare/<cid>/}，
     * 需要按相对深度生成回链 {@code indexHref}；根报告的 index/email 刷新由编排器在写入
     * latest.json 指针后统一执行，避免此处刷新时还读不到指针。</p>
     */
    public Result compare(Path baselineDir, Path candidateDir, Path outDir, Path reportRoot) throws IOException {
        return compare(baselineDir, candidateDir, outDir, reportRoot, false);
    }

    /**
     * @param allowSameHost 同址升级复用历史 Baseline 快照时允许两侧 baseUri 相同；
     *                      普通双轮对比仍将相同 Host 视为不可比（SAME_HOST）
     */
    public Result compare(Path baselineDir, Path candidateDir, Path outDir, Path reportRoot,
                          boolean allowSameHost) throws IOException {
        List<JsonNode> baselineRaw = loadRecords(baselineDir);
        List<JsonNode> candidateRaw = loadRecords(candidateDir);
        ObjectNode baseMeta = loadMeta(baselineDir);
        ObjectNode candMeta = loadMeta(candidateDir);
        ObjectNode baseRunDoc = loadRunDoc(baselineDir);
        ObjectNode candRunDoc = loadRunDoc(candidateDir);

        Set<String> infraReasons = new LinkedHashSet<>();
        if (baselineRaw == null || candidateRaw == null) {
            infraReasons.add("SNAPSHOT_UNAVAILABLE");
        }
        List<JsonNode> baseline = finalAttemptRecords(baselineRaw, baseRunDoc, infraReasons);
        List<JsonNode> candidate = finalAttemptRecords(candidateRaw, candRunDoc, infraReasons);
        // 空快照（全被跳过 / 过滤器筛空 / 采到 0 条）没有任何结论价值：
        // 不得因为"没有差异"就产出干净的 EQUAL 假绿，必须判 FAIL。
        if ((baseline != null && baseline.isEmpty()) || (candidate != null && candidate.isEmpty())) {
            infraReasons.add("NO_EVIDENCE");
        }
        // CASE_STEP 配对依赖 logicalCaseKey；旧快照只能回退带时间戳的 caseId，
        // 无法证明跨轮是同一用例，必须显式降级而不是假装可比。
        if (keyMode == KeyMode.CASE_STEP
                && (anyMissingLogicalKey(baseline) || anyMissingLogicalKey(candidate))) {
            infraReasons.add("LOGICAL_KEY_FALLBACK");
        }
        // 业务只会选择 BDD 或 TDD 一种范式；若意外出现混比，必须显式降级而非伪造可比性。
        boolean crossParadigm = keyMode == KeyMode.CASE_STEP && isCrossParadigm(baseline, candidate);
        if (crossParadigm) {
            infraReasons.add("CROSS_PARADIGM_UNSUPPORTED");
        }
        // 只有 part、没有 snapshot.json = 这一轮没跑完（被强杀或还在写）。记录照样合并出来给人看，
        // 但绝不能因此判 EQUAL：两轮执行纪律是"先基线跑完、再跑候选"，缺一轮终态的比对没有结论价值。
        if (hasRecordsButNoFinalSnapshot(baselineDir, baseline)
                || hasRecordsButNoFinalSnapshot(candidateDir, candidate)) {
            infraReasons.add("SNAPSHOT_INCOMPLETE");
        }
        // meta.json 与 run.json 都可能记录采集错误；取较大值，避免任一侧缺字段时把证据缺口伪装成可比。
        long captureErrors = captureErrorsOf(baseMeta, baseRunDoc)
                + captureErrorsOf(candMeta, candRunDoc);

        Map<String, List<JsonNode>> baseIndex = index(baseline == null ? List.of() : baseline);
        Map<String, List<JsonNode>> candIndex = index(candidate == null ? List.of() : candidate);

        ArrayNode apis = MAPPER.createArrayNode();
        int equal = 0;
        int withError = 0;
        Verdict overall = captureErrors > 0 || baseline == null || candidate == null
                ? Verdict.FAIL : Verdict.EQUAL;

        Set<String> keys = new TreeSet<>(baseIndex.keySet());
        keys.addAll(candIndex.keySet());
        for (String key : keys) {
            ObjectNode api = compareOne(key, baseIndex.get(key), candIndex.get(key), baselineDir, candidateDir,
                    crossParadigm);
            apis.add(api);
            Verdict verdict = Verdict.valueOf(api.path("verdict").asText("FAIL"));
            overall = overall.worse(verdict);
            if (verdict == Verdict.EQUAL) {
                equal++;
            } else if (verdict != Verdict.BLOCKED) {
                // Blocked 是门禁资格态而非比对差异，单独由 summary.blockedApis 计数。
                withError++;
            }
        }

        String baselineHost = firstBaseUri(baseline);
        String candidateHost = firstBaseUri(candidate);
        boolean sameHost = equivalentHost(baselineHost, candidateHost);
        if (!allowSameHost && sameHost) {
            infraReasons.add("SAME_HOST");
        }
        if (captureErrors > 0) {
            infraReasons.add("CAPTURE_ERROR");
        }
        if (!infraReasons.isEmpty()) {
            overall = Verdict.FAIL;
        }
        int hardFailures = countHardFailures(apis);

        ObjectNode report = MAPPER.createObjectNode();
        report.put("schemaVersion", REPORT_SCHEMA_VERSION);
        // 两轮各自一个 runId，报告不假装只有一个：一对快照由两次独立进程跑出来，
        // 把谁配谁写进 evidence.runs，避免"报告 runId"被误读成唯一一次运行。
        report.put("generatedAt", FrameworkClock.instant().toString());
        report.put("mode", "COMPARE");
        report.put("configFingerprint", configFingerprint());
        // 溯源元数据（评审 #91）：与 configFingerprint 并列，回答「哪次构建 / 哪版 API / 哪个环境 / 哪套用例」。
        MigrationMetadata.collect().writeTo(report);

        ObjectNode effective = report.putObject("effective");
        effective.put("enabled", ApiCompareConfig.captureActive());
        effective.put("mode", "COMPARE");
        String phase = MigrationSettings.phase().toUpperCase(java.util.Locale.ROOT);
        effective.put("role", "BASELINE".equals(phase) ? "BASELINE"
                : ("TARGET".equals(phase) || "CANDIDATE".equals(phase)) ? "CANDIDATE" : "AUTO");
        effective.put("keyMode", keyMode.name());
        ArrayNode ignoredPaths = effective.putArray("ignoredPaths");
        ignorePaths.patterns().forEach(ignoredPaths::add);

        ObjectNode evidence = report.putObject("evidence");
        evidence.put("captureError", captureErrors);
        evidence.put("snapshotComplete", baseline != null && candidate != null && infraReasons.isEmpty());
        ObjectNode runs = evidence.putObject("runs");
        ObjectNode baseRunSummary = runs.putObject("baseline");
        fillRun(baseRunSummary, baseMeta, baseRunDoc, baseline);
        baseRunSummary.put("rerunCases", rerunCaseCount(baseRunDoc));
        ObjectNode candRunSummary = runs.putObject("candidate");
        fillRun(candRunSummary, candMeta, candRunDoc, candidate);
        candRunSummary.put("rerunCases", rerunCaseCount(candRunDoc));
        ObjectNode hosts = evidence.putObject("hosts");
        hosts.put("baseline", baselineHost == null ? "" : baselineHost);
        hosts.put("candidate", candidateHost == null ? "" : candidateHost);
        hosts.put("changed", baselineHost != null && candidateHost != null && !sameHost);
        ArrayNode reasons = evidence.putArray("failureReasons");
        infraReasons.forEach(reasons::add);

        // 报告 schema 3.0：两轮各自"运行 → case → API"三层明细，供报告正文逐轮展开；
        // 上面 evidence 保留为比对裁决的口径（谁和谁配、为什么不可比）。
        ObjectNode runDetail = report.putObject("runs");
        runDetail.set("baseline",
                buildRun(baselineDir, baseline == null ? List.of() : baseline));
        runDetail.set("candidate",
                buildRun(candidateDir, candidate == null ? List.of() : candidate));

        // Blocked API 附带已脱敏的失败栈：定位是哪条断言/哪一行抛错，而不是只给一个状态码。
        int blockedApis = 0;
        for (JsonNode api : apis) {
            if (api.path("blocked").asBoolean(false)) {
                blockedApis++;
                ((ObjectNode) api).put("failureStack", blockedFailureStack(runDetail, api));
            }
        }

        // Case-result layer: independent from API contract diffs. Two rounds of
        // four-state counts plus a cross-round result diff. Added / missing /
        // duplicate / incomplete each have an explicit category; never merged
        // into apis[].diffs or summary.verdict.
        ObjectNode caseResults = report.putObject("caseResults");
        int baseInferred = fillCaseResultCounts(caseResults.putObject("baseline"),
                runDetail.path("baseline"));
        int candInferred = fillCaseResultCounts(caseResults.putObject("candidate"),
                runDetail.path("candidate"));
        caseResults.put("inferredCases", baseInferred + candInferred);
        // 两轮都没有真实 runner 结果时，用例结果层不可比对；报告应显式标注不可用，
        // 而不是把证据推断状态显示成 UNKNOWN 或“0 个差异”。
        caseResults.put("outcomeAvailable", caseResults.path("baseline").path("total").asInt(0) > 0
                || caseResults.path("candidate").path("total").asInt(0) > 0);
        ArrayNode caseResultDiffs = MAPPER.createArrayNode();
        Map<ResultCategory, Integer> resultDiffTally = new LinkedHashMap<>();
        fillCaseResultDiffs(caseResultDiffs, resultDiffTally,
                runDetail.path("baseline"), runDetail.path("candidate"));
        ObjectNode resultDiffCounts = caseResults.putObject("diffs");
        for (ResultCategory category : ResultCategory.values()) {
            resultDiffCounts.put(categoryJsonKey(category),
                    resultDiffTally.getOrDefault(category, 0));
        }
        report.set("caseResultDiffs", caseResultDiffs);

        ObjectNode summary = report.putObject("summary");
        summary.put("totalApis", apis.size());
        summary.put("equal", equal);
        summary.put("withError", withError);
        summary.put("hardFailures", hardFailures);
        summary.put("verdict", overall.name());
        int mismatches = 0;
        int missingFields = 0;
        int extraFields = 0;
        int ignoredFields = 0;
        for (JsonNode api : apis) {
            String verdict = api.path("verdict").asText("");
            for (JsonNode diff : api.path("diffs")) {
                String status = MigrationDiffTaxonomy.ofDiff(
                        diff.path("level").asText(""), diff.path("type").asText(""),
                        diff.path("diffClass").asText(""), diff.path("hardFail").asBoolean(false), verdict);
                switch (status) {
                    case MigrationDiffTaxonomy.MISMATCH -> mismatches++;
                    case MigrationDiffTaxonomy.MISSING -> missingFields++;
                    case MigrationDiffTaxonomy.EXTRA -> extraFields++;
                    case MigrationDiffTaxonomy.IGNORED -> ignoredFields++;
                    default -> { }
                }
            }
        }
        summary.put("mismatch", mismatches);
        summary.put("missing", missingFields);
        summary.put("extra", extraFields);
        summary.put("ignoredFields", ignoredFields);
        summary.put("blockedApis", blockedApis);
        summary.put("baselineRerunCases", rerunCaseCount(baseRunDoc));
        summary.put("targetRerunCases", rerunCaseCount(candRunDoc));

        report.set("apis", apis);

        Files.createDirectories(outDir);
        Path jsonPath = outDir.resolve("migration-report.json");
        Files.writeString(jsonPath, MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(report),
                StandardCharsets.UTF_8);
        String indexHref = reportRoot == null ? "index.html" : relativeIndexHref(outDir, reportRoot);
        MigrationHtmlRenderer renderer = new MigrationHtmlRenderer();
        Path htmlPath = renderer.render(report, outDir, indexHref);
        renderer.renderPages(report, outDir, indexHref);
        if (reportRoot == null) {
            // 兼容手工 --out=<reportRoot> 流程：迁移产物此刻才落盘，RunFinished 时的 index/email
            // 渲染尚探测不到；增量刷新让入口/摘要出现。
            com.hsbc.cmb.hk.dbb.automation.framework.report.render.MigrationArtifactRefresh.refresh(outDir);
        }
        return new Result(report, jsonPath, htmlPath);
    }

    /**
     * 只保留每个用例最终 attempt 的证据；丢弃被 rerun 覆盖的旧 attempt，避免把重试当成多次业务调用。
     * 旧快照没有 {@code caseAttempt} 字段时原样返回，保持兼容。
     */
    private static List<JsonNode> finalAttemptRecords(List<JsonNode> records, ObjectNode runDoc,
                                                      Set<String> infraReasons) {
        if (records == null) {
            return null;
        }
        boolean hasAttempt = false;
        for (JsonNode record : records) {
            if (record.path("caseAttempt").asInt(0) > 0) {
                hasAttempt = true;
                break;
            }
        }
        if (!hasAttempt) {
            return records;
        }
        Map<String, Integer> attemptsByKey = new LinkedHashMap<>();
        Map<String, Integer> maxRecordAttempt = new LinkedHashMap<>();
        for (JsonNode record : records) {
            int attempt = Math.max(1, record.path("caseAttempt").asInt(1));
            for (String key : caseKeys(record)) {
                maxRecordAttempt.merge(key, attempt, Math::max);
            }
        }
        maxRecordAttempt.forEach((key, value) -> attemptsByKey.merge(key, value, Math::max));
        JsonNode runCases = runDoc.path("cases");
        if (runCases.isArray()) {
            for (JsonNode c : runCases) {
                int attempts = c.path("attempts").asInt(0);
                if (attempts <= 0) {
                    continue;
                }
                for (String key : caseKeys(c)) {
                    attemptsByKey.merge(key, attempts, Math::max);
                }
            }
        }
        List<JsonNode> selected = new ArrayList<>();
        Map<String, Integer> maxSelectedAttempt = new LinkedHashMap<>();
        for (JsonNode record : records) {
            int attempt = Math.max(1, record.path("caseAttempt").asInt(1));
            int finalAttempt = attempt;
            for (String key : caseKeys(record)) {
                finalAttempt = Math.max(finalAttempt, attemptsByKey.getOrDefault(key, attempt));
            }
            if (attempt >= finalAttempt) {
                selected.add(record);
                for (String key : caseKeys(record)) {
                    maxSelectedAttempt.merge(key, attempt, Math::max);
                }
            }
        }
        // 最终 attempt 没有任何接口证据，但更早 attempt 有：不能回退旧 attempt，整轮判 FAIL。
        // 每次 attempt 的 caseId 都可能不同（带时间戳），必须按共享逻辑键取"已选最大 attempt"，
        // 不能要求旧 attempt 的专属 caseId 也出现在最终 record 中，否则每次 rerun 都会误报缺口。
        boolean gap = false;
        for (JsonNode record : records) {
            List<String> keys = caseKeys(record);
            if (keys.isEmpty()) {
                continue;
            }
            int expected = 1;
            int present = 0;
            for (String key : keys) {
                expected = Math.max(expected, attemptsByKey.getOrDefault(key, 1));
                present = Math.max(present, maxSelectedAttempt.getOrDefault(key, 0));
            }
            if (present < expected) {
                gap = true;
                break;
            }
        }
        if (gap) {
            infraReasons.add("RERUN_FINAL_ATTEMPT_EVIDENCE_GAP");
        }
        return selected;
    }

    private static List<String> caseKeys(JsonNode node) {
        List<String> keys = new ArrayList<>(3);
        String logical = node.path("logicalCaseKey").asText("");
        String caseId = node.path("caseId").asText("");
        String outcomeId = node.path("outcomeId").asText("");
        if (!logical.isBlank()) {
            keys.add("L:" + logical);
        }
        if (!caseId.isBlank()) {
            keys.add("C:" + caseId);
        }
        if (!outcomeId.isBlank()) {
            keys.add("O:" + outcomeId);
        }
        return keys;
    }

    private static int rerunCaseCount(JsonNode runDoc) {
        if (runDoc == null) {
            return 0;
        }
        JsonNode cases = runDoc.path("cases");
        if (!cases.isArray()) {
            return 0;
        }
        Set<String> rerunKeys = new LinkedHashSet<>();
        for (JsonNode c : cases) {
            if (c.path("attempts").asInt(0) > 1) {
                List<String> keys = caseKeys(c);
                rerunKeys.add(keys.isEmpty() ? c.path("caseId").asText("") : keys.get(0));
            }
        }
        return rerunKeys.size();
    }

    private static String relativeIndexHref(Path outDir, Path reportRoot) {
        Path absoluteOut = outDir.toAbsolutePath().normalize();
        Path absoluteRoot = reportRoot.toAbsolutePath().normalize();
        String depth = "";
        if (absoluteOut.startsWith(absoluteRoot)) {
            int levels = absoluteRoot.relativize(absoluteOut).getNameCount();
            depth = "../".repeat(Math.max(0, levels));
        }
        return depth + "index.html";
    }

    /** 某一侧样本的执行 id；没有证据时为空串，渲染层再退回稳定 logicalKey。 */
    private static String firstCaseId(List<JsonNode> list) {
        return list == null || list.isEmpty() ? "" : list.get(0).path("caseId").asText("");
    }

    /** 单 API 比对；返回该 API 的报告节点（含 baseline / candidate 全量字段与 diffs）。 */
    private ObjectNode compareOne(String key, List<JsonNode> baselineList, List<JsonNode> candidateList,
                                  Path baselineDir, Path candidateDir, boolean crossParadigmIncomparable) {
        ObjectNode api = MAPPER.createObjectNode();
        api.put("stableKey", key);
        JsonNode sample = baselineList != null && !baselineList.isEmpty()
                ? baselineList.get(0)
                : (candidateList != null && !candidateList.isEmpty() ? candidateList.get(0) : null);
        if (sample != null) {
            // 兼容旧消费者：caseId 仍是样本 id；两侧独立 id 另列，供渲染层各自回查 case 事实。
            api.put("caseId", sample.path("caseId").asText(""));
            api.put("baselineCaseId", firstCaseId(baselineList));
            api.put("candidateCaseId", firstCaseId(candidateList));
            api.put("logicalCaseKey", sample.path("logicalCaseKey").asText(""));
            api.put("entityName", sample.path("entityName").asText(""));
            api.put("method", sample.path("method").asText(""));
            api.put("basePath", sample.path("basePath").asText(""));
            api.put("endpoint", sample.path("endpoint").asText(""));
            api.put("occurrenceIndex", sample.path("occurrenceIndex").asInt(0));
        }
        ArrayNode diffs = api.putArray("diffs");

        if ((baselineList == null || baselineList.isEmpty())
                && (candidateList == null || candidateList.isEmpty())) {
            // 两侧都没有记录时不能取 [0]；没有证据可比，判 FAIL。
            api.putNull("baseline");
            api.putNull("candidate");
            addDiff(diffs, "api", "NO_EVIDENCE", ERROR, "absent", "absent");
            return finalizeApi(api, diffs, Verdict.FAIL);
        }
        if (baselineList == null || baselineList.isEmpty()) {
            api.putNull("baseline");
            api.set("candidate", candidateList.get(0));
            addDiff(diffs, "api", "API_EXTRA", failureOnMissing ? ERROR : IGNORE,
                    "absent", candidateList.get(0).path("url").asText(""));
            if (!failureOnMissing) {
                ((ObjectNode) diffs.get(diffs.size() - 1)).put("policySource", "GLOBAL");
            }
            return finalizeApi(api, diffs, crossParadigmIncomparable || failureOnMissing
                    ? Verdict.FAIL : Verdict.EQUAL);
        }
        if (candidateList == null || candidateList.isEmpty()) {
            api.set("baseline", baselineList.get(0));
            api.putNull("candidate");
            addDiff(diffs, "api", "API_MISSING", failureOnMissing ? ERROR : IGNORE,
                    baselineList.get(0).path("url").asText(""), "absent");
            if (!failureOnMissing) {
                ((ObjectNode) diffs.get(diffs.size() - 1)).put("policySource", "GLOBAL");
            }
            return finalizeApi(api, diffs, crossParadigmIncomparable || failureOnMissing
                    ? Verdict.FAIL : Verdict.EQUAL);
        }
        Verdict verdict = Verdict.EQUAL;
        if (baselineList.size() != candidateList.size()) {
            addDiff(diffs, "occurrence", "OCCURRENCE_MISMATCH", failureOnMissing ? ERROR : IGNORE,
                    String.valueOf(baselineList.size()), String.valueOf(candidateList.size()));
            if (!failureOnMissing) {
                ((ObjectNode) diffs.get(diffs.size() - 1)).put("policySource", "GLOBAL");
            }
            // 调用次数不同本身就是差异：不能只记 diff 却让 verdict 停留在 EQUAL 假绿。
            verdict = verdict.worse(failureOnMissing ? Verdict.FAIL : Verdict.EQUAL);
        }

        JsonNode basePolicy = baselineList.get(0).path("comparisonPolicy");
        JsonNode candPolicy = candidateList.get(0).path("comparisonPolicy");
        boolean policyMismatch = false;
        boolean basePolicyMissing = basePolicy.isMissingNode() || basePolicy.isNull();
        boolean candPolicyMissing = candPolicy.isMissingNode() || candPolicy.isNull();
        if (basePolicyMissing && candPolicyMissing) {
            // 老快照两侧都没有策略节点：无可比策略差异，保持存量报告零回归。
        } else if (basePolicyMissing || candPolicyMissing) {
            addDiff(diffs, "comparisonPolicy", "POLICY_SNAPSHOT_MISSING", ERROR,
                    basePolicyMissing ? "absent" : "present",
                    candPolicyMissing ? "absent" : "present");
            policyMismatch = true;
        } else if (!basePolicy.equals(candPolicy)) {
            addDiff(diffs, "comparisonPolicy", "COMPARISON_POLICY_MISMATCH", ERROR,
                    basePolicy.toString(), candPolicy.toString());
            policyMismatch = true;
        }
        EffectivePolicy effective = new EffectivePolicy(policyOf(candPolicy));
        int pairs = Math.min(baselineList.size(), candidateList.size());
        for (int i = 0; i < pairs; i++) {
            JsonNode base = baselineList.get(i);
            JsonNode cand = candidateList.get(i);
            if (i == 0) {
                api.set("baseline", base);
                api.set("candidate", cand);
                // 报告要能直接看"发了什么、回了什么"：请求头/参数/正文、响应状态/头/正文。
                // 正文原文在 sidecar 里，这里按侧摘出来随报告走（有上限，超限截断并标记），
                // 报告 JSON 仍然只带比对结论 + 这一份可读快照，不塞整条记录的内部字段。
                api.put("baselineRequestBody", embed(readBody(baselineDir, base.path("request").path("body"))));
                api.put("candidateRequestBody", embed(readBody(candidateDir, cand.path("request").path("body"))));
                api.put("baselineResponseBody", embed(readBody(baselineDir, base.path("response").path("body"))));
                api.put("candidateResponseBody", embed(readBody(candidateDir, cand.path("response").path("body"))));
            }
            verdict = verdict.worse(diffRecord(base, cand, baselineDir, candidateDir, diffs, effective));
        }
        if (policyMismatch) {
            verdict = Verdict.FAIL;
        }
        return finalizeApi(api, diffs, verdict);
    }

    /**
     * 期望状态码是比对前置条件：任一侧实际状态码不符合用例期望时，该调用不参与字段级比对，
     * 清空调差、判 {@link Verdict#BLOCKED}，并给出期望/实际/违约侧的明确错误。
     */
    private static ObjectNode finalizeApi(ObjectNode api, ArrayNode diffs, Verdict verdict) {
        JsonNode base = api.path("baseline");
        JsonNode cand = api.path("candidate");
        boolean basePresent = base.isObject();
        boolean candPresent = cand.isObject();
        int baseExpected = expectedStatusOf(base);
        int candExpected = expectedStatusOf(cand);
        int expected = baseExpected > 0 ? baseExpected : candExpected;
        int baseCode = statusCodeOf(base);
        int candCode = statusCodeOf(cand);
        if (baseExpected > 0 && candExpected > 0 && baseExpected != candExpected) {
            return blockApi(api, diffs, expected, basePresent, candPresent, baseCode, candCode,
                    "Comparison blocked — conflicting expected status between rounds: baseline "
                            + baseExpected + ", candidate " + candExpected
                            + "; API comparison skipped", List.of());
        }
        boolean baseBad = basePresent && expected > 0 && baseCode != expected;
        boolean candBad = candPresent && expected > 0 && candCode != expected;
        if (baseBad || candBad) {
            List<String> rounds = new ArrayList<>();
            if (baseBad) {
                rounds.add("baseline");
            }
            if (candBad) {
                rounds.add("candidate");
            }
            return blockApi(api, diffs, expected, basePresent, candPresent, baseCode, candCode,
                    "Comparison blocked — test status expectation violated: expected "
                            + expected + ", baseline " + (basePresent ? baseCode : "absent")
                            + ", candidate " + (candPresent ? candCode : "absent")
                            + "; API comparison skipped (" + String.join(" + ", rounds) + ")", rounds);
        }
        api.put("verdict", verdict.name());
        return api;
    }

    private static ObjectNode blockApi(ObjectNode api, ArrayNode diffs, int expected,
                                       boolean basePresent, boolean candPresent,
                                       int baseCode, int candCode, String reason, List<String> rounds) {
        api.put("blocked", true);
        api.put("expectedStatus", expected);
        api.put("baselineStatus", basePresent ? baseCode : 0);
        api.put("candidateStatus", candPresent ? candCode : 0);
        ArrayNode badRounds = api.putArray("blockedRounds");
        rounds.forEach(badRounds::add);
        api.put("blockedReason", reason);
        diffs.removeAll();
        api.put("verdict", Verdict.BLOCKED.name());
        return api;
    }

    private static int expectedStatusOf(JsonNode record) {
        JsonNode node = record == null ? null : record.path("response").path("expectedStatus");
        return node != null && node.isNumber() ? node.asInt() : 0;
    }

    private static int statusCodeOf(JsonNode record) {
        JsonNode node = record == null ? null : record.path("response").path("responseCode");
        return node != null && node.isNumber() ? node.asInt() : 0;
    }

    /** 逐字段比对一条记录；返回本条记录的 verdict。 */
    private Verdict diffRecord(JsonNode base, JsonNode cand, Path baselineDir, Path candidateDir,
                               ArrayNode diffs, EffectivePolicy effective) {
        Verdict verdict = Verdict.EQUAL;
        if (base.path("bodyOverLimit").asBoolean(false) || cand.path("bodyOverLimit").asBoolean(false)) {
            addDiff(diffs, "body", "BODY_OVER_LIMIT", ERROR, "within-limit", "over-limit");
            verdict = Verdict.FAIL;
        }
        if (hasCaptureError(base) || hasCaptureError(cand)) {
            addDiff(diffs, "capture", "CAPTURE_ERROR", ERROR, "ok", "error");
            verdict = Verdict.FAIL;
        }

        // baseUri 刻意不参与逐条比对：两轮 Host 不同正是迁移的常态，逐条记 FIELD_MISMATCH 会把每条 API
        // 都判 FAIL，真正的契约差异被噪音淹没。Host 身份只在报告顶层记一次（见 compare 的 hosts 节点），
        // "两轮同 Host"由 SAME_HOST 单独判定。
        verdict = verdict.worse(diffMap(diffs, "request.headers",
                base.path("request").path("headers"), cand.path("request").path("headers"), true, effective));
        verdict = verdict.worse(diffMap(diffs, "request.pathParams",
                base.path("request").path("pathParams"), cand.path("request").path("pathParams"), false, effective));
        verdict = verdict.worse(diffMap(diffs, "request.queryParams",
                base.path("request").path("queryParams"), cand.path("request").path("queryParams"), false, effective));
        verdict = verdict.worse(diffMap(diffs, "request.formParams",
                base.path("request").path("formParams"), cand.path("request").path("formParams"), false, effective));
        verdict = verdict.worse(diffMap(diffs, "request.cookies",
                base.path("request").path("cookies"), cand.path("request").path("cookies"), false, effective));
        verdict = verdict.worse(diffBody(diffs, "request.body",
                base.path("request").path("body"), cand.path("request").path("body"),
                baselineDir, candidateDir, effective));

        verdict = verdict.worse(diffStatus(diffs,
                base.path("response").path("responseCode"), cand.path("response").path("responseCode")));
        verdict = verdict.worse(diffScalar(diffs, "response.error",
                base.path("response").path("error"), cand.path("response").path("error"),
                "FIELD_MISMATCH", effective));
        // 响应头不启用代码专项头策略：ignoreRequestHeaders / normalizeRequestHeaderValues 只修饰请求侧噪音，
        // 否则响应 Content-Type 等真实回归会被误忽略/归一成假绿。全局易变头仍按 path 生效。
        verdict = verdict.worse(diffMap(diffs, "response.headers",
                base.path("response").path("headers"), cand.path("response").path("headers"), false, effective));
        verdict = verdict.worse(diffMap(diffs, "response.cookies",
                base.path("response").path("cookies"), cand.path("response").path("cookies"), false, effective));
        verdict = verdict.worse(diffCookieStructure(diffs,
                base.path("cookieAttributes"), cand.path("cookieAttributes"), effective));
        verdict = verdict.worse(diffBody(diffs, "response.body",
                base.path("response").path("body"), cand.path("response").path("body"),
                baselineDir, candidateDir, effective));
        return verdict;
    }

    /** status 专用：两侧有效码不同即 FAIL，无效状态码同样是确定失败。 */
    private Verdict diffStatus(ArrayNode diffs, JsonNode base, JsonNode cand) {
        String b = scalarText(base);
        String c = scalarText(cand);
        int bc = intOf(base);
        int cc = intOf(cand);
        // 状态是契约底线：只有两侧是同一个有效 HTTP 码才算相等。脱敏占位（*****）
        // 或非数字不是有效状态码，不能复用 diffScalar 的 masked 判等，必须判 FAIL。
        if (b.equals(c) && bc >= 100 && bc <= 599) {
            return Verdict.EQUAL;
        }
        if (bc >= 100 && bc <= 599 && cc >= 100 && cc <= 599) {
            addHardFailDiff(diffs, "response.responseCode", "STATUS_MISMATCH", b, c);
            return Verdict.FAIL;
        }
        addDiff(diffs, "response.responseCode", "STATUS_INVALID", ERROR, b, c);
        return Verdict.FAIL;
    }

    private static int intOf(JsonNode node) {
        if (node == null || !node.canConvertToInt()) {
            return 0;
        }
        return node.asInt();
    }

    /** 标量比对；两侧都脱敏成 {@code *****} 视为相等。 */
    private Verdict diffScalar(ArrayNode diffs, String path, JsonNode base, JsonNode cand,
                               String type, EffectivePolicy effective) {
        String b = scalarText(base);
        String c = scalarText(cand);
        if (b.equals(c) || (masked(b) && masked(c))) {
            return Verdict.EQUAL;
        }
        String ignoreSource = effective.ignoreSource(path);
        if (!ignoreSource.isEmpty()) {
            addIgnoredDiff(diffs, path, b, c, ignoreSource);
            return Verdict.EQUAL;
        }
        addDiff(diffs, path, type, ERROR, b, c);
        return Verdict.FAIL;
    }

    /**
     * Map 比对：键排序后逐键比；差集记 MISSING/EXTRA。
     *
     * @param codeHeaderPolicy 是否启用代码策略的头值归一/头忽略。仅 request.headers 为 true：
     *                         代码专项策略（如 ignoreRequestHeaders）声明的是请求侧噪音，
     *                         若作用于响应头会把真实回归归一/忽略成假绿。
     */
    private Verdict diffMap(ArrayNode diffs, String prefix, JsonNode base, JsonNode cand,
                            boolean codeHeaderPolicy, EffectivePolicy effective) {
        Map<String, String> b = flatMap(base);
        Map<String, String> c = flatMap(cand);
        Set<String> keys = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        keys.addAll(b.keySet());
        keys.addAll(c.keySet());
        Verdict verdict = Verdict.EQUAL;
        for (String key : keys) {
            String path = prefix + "." + key.toLowerCase(Locale.ROOT);
            boolean inBase = b.containsKey(key);
            boolean inCand = c.containsKey(key);
            if (inBase && inCand) {
                String bv = b.get(key);
                String cv = c.get(key);
                if (codeHeaderPolicy) {
                    bv = effective.normalizeHeaderValue(key, bv);
                    cv = effective.normalizeHeaderValue(key, cv);
                }
                if (bv.equals(cv) || (masked(bv) && masked(cv))) {
                    continue;
                }
                String ignoreSource = effective.ignoreSource(path);
                if (ignoreSource.isEmpty() && codeHeaderPolicy && effective.ignoresHeader(key)) {
                    ignoreSource = "CODE";
                }
                if (!ignoreSource.isEmpty()) {
                    addIgnoredDiff(diffs, path, bv, cv, ignoreSource);
                    continue;
                }
                addDiff(diffs, path, "FIELD_MISMATCH", ERROR, bv, cv);
                verdict = Verdict.FAIL;
                continue;
            }
            String ignoreSource = effective.ignoreSource(path);
            if (ignoreSource.isEmpty() && codeHeaderPolicy && effective.ignoresHeader(key)) {
                ignoreSource = "CODE";
            }
            if (!ignoreSource.isEmpty()) {
                addIgnoredDiff(diffs, path, inBase ? b.get(key) : "absent",
                        inCand ? c.get(key) : "absent", ignoreSource);
                continue;
            }
            String bv = inBase ? b.get(key) : "absent";
            String cv = inCand ? c.get(key) : "absent";
            String type = inBase ? "FIELD_MISSING" : "FIELD_EXTRA";
            addDiff(diffs, path, type, ERROR, bv, cv);
            verdict = verdict.worse(Verdict.FAIL);
        }
        return verdict;
    }

    /** Cookie 结构位比对：值已被 ScrubGate 整值掩码，只能比属性名集合（§8.3）。 */
    private Verdict diffCookieStructure(ArrayNode diffs, JsonNode base, JsonNode cand,
                                        EffectivePolicy effective) {
        if (!cookieStructure) {
            return Verdict.EQUAL;
        }
        return diffMap(diffs, "cookieAttributes", base, cand, false, effective);
    }

    /**
     * 正文比对：sha256 相同即相等；否则按类型分流（JSON 深比对 / 文本逐行 / 二进制摘要）。
     *
     * <p>全程<b>不截断</b>：读的是 sidecar 完整正文，差异定位到 JSON path 或行号。</p>
     */
    private Verdict diffBody(ArrayNode diffs, String prefix, JsonNode base, JsonNode cand,
                             Path baselineDir, Path candidateDir, EffectivePolicy effective) {
        String baseSha = base.path("sha256").asText("");
        String candSha = cand.path("sha256").asText("");
        if (!baseSha.isEmpty() || !candSha.isEmpty()) {
            if (baseSha.equals(candSha)) {
                return Verdict.EQUAL;
            }
        } else if (!hasBodyContent(base) && !hasBodyContent(cand)) {
            // 两侧都没有正文元数据（普通空正文）：无可比内容。
            return Verdict.EQUAL;
        }
        String baseText = readBody(baselineDir, base);
        String candText = readBody(candidateDir, cand);
        if (baseText == null || candText == null) {
            String ignoreSource = effective.ignoreSource(prefix);
            if (!ignoreSource.isEmpty()) {
                addIgnoredDiff(diffs, prefix,
                        baseSha.isEmpty() ? "absent" : baseSha,
                        candSha.isEmpty() ? "absent" : candSha, ignoreSource);
                return Verdict.EQUAL;
            }
            // sidecar 缺失/不可读无法证明契约一致：fail-closed 判 FAIL。
            addDiff(diffs, prefix, "BODY_EVIDENCE_MISSING", ERROR,
                    baseSha.isEmpty() ? "absent" : baseSha, candSha.isEmpty() ? "absent" : candSha);
            return Verdict.FAIL;
        }
        JsonNode baseJson = tryParseJson(baseText);
        JsonNode candJson = tryParseJson(candText);
        if (baseJson != null && candJson != null) {
            List<String[]> jsonDiffs = new ArrayList<>();
            int[] budget = {nodeBudget};
            collectJsonDiff("", canonicalizer.canonicalize(baseJson),
                    canonicalizer.canonicalize(candJson), jsonDiffs, budget);
            if (budget[0] < 0) {
                addDiff(diffs, prefix, "BODY_COMPARE_BUDGET_EXCEEDED", ERROR,
                        String.valueOf(base.path("bytes").asLong(0)), String.valueOf(cand.path("bytes").asLong(0)));
                return Verdict.FAIL;
            }
            if (jsonDiffs.isEmpty()) {
                return Verdict.EQUAL;
            }
            Verdict verdict = Verdict.EQUAL;
            for (String[] d : jsonDiffs) {
                String path = prefix + d[0];
                String ignoreSource = effective.ignoreSource(path);
                if (!ignoreSource.isEmpty()) {
                    addIgnoredDiff(diffs, path, d[1], d[2], ignoreSource);
                    continue;
                }
                // JSON 正文的缺失/多出字段与头/参数差集同口径：同路径值不同才是 Mismatch，
                // 一侧 <absent> 分别归 Missing field / Extra field。
                String type = Canonicalizer.ABSENT.equals(d[1]) ? "FIELD_EXTRA"
                        : Canonicalizer.ABSENT.equals(d[2]) ? "FIELD_MISSING"
                        : "BODY_MISMATCH";
                addDiff(diffs, path, type, ERROR, d[1], d[2]);
                verdict = Verdict.FAIL;
            }
            return verdict;
        }
        // 非 JSON：按规范化文本逐行比较，差异定位到行号与列偏移。
        String[] baseLines = Canonicalizer.canonicalText(baseText).split("\n", -1);
        String[] candLines = Canonicalizer.canonicalText(candText).split("\n", -1);
        int max = Math.max(baseLines.length, candLines.length);
        // 非 JSON 正文同样全量比较，并受统一节点预算约束；超预算显式判 FAIL，绝不静默截断。
        int limit = Math.min(max, nodeBudget);
        Verdict verdict = Verdict.EQUAL;
        for (int i = 0; i < limit; i++) {
            String b = i < baseLines.length ? baseLines[i] : null;
            String c = i < candLines.length ? candLines[i] : null;
            if (b != null && b.equals(c)) {
                continue;
            }
            String bv = b == null ? "absent" : b;
            String cv = c == null ? "absent" : c;
            String linePath = prefix + ".line[" + (i + 1) + "]";
            String ignoreSource = effective.ignoreSource(linePath);
            if (!ignoreSource.isEmpty()) {
                addIgnoredDiff(diffs, linePath, bv, cv, ignoreSource);
                continue;
            }
            if (bv.startsWith("%") || cv.startsWith("%")) {
                addDiff(diffs, linePath, "BODY_BINARY_MISMATCH", ERROR, bv, cv);
            } else {
                addDiff(diffs, linePath, "BODY_MISMATCH", ERROR, bv, cv);
            }
            verdict = Verdict.FAIL;
        }
        if (max > limit) {
            addDiff(diffs, prefix, "BODY_COMPARE_BUDGET_EXCEEDED", ERROR,
                    String.valueOf(baseLines.length), String.valueOf(candLines.length));
            verdict = Verdict.FAIL;
        }
        return verdict;
    }

    /** 递归 JSON diff：把差异写成 {@code [path, baseline, candidate]}；超出预算置负。 */
    private void collectJsonDiff(String path, JsonNode base, JsonNode cand, List<String[]> out, int[] budget) {
        if (--budget[0] < 0) {
            return;
        }
        if (base.isObject() && cand.isObject()) {
            Set<String> fields = new TreeSet<>();
            base.fieldNames().forEachRemaining(fields::add);
            cand.fieldNames().forEachRemaining(fields::add);
            for (String field : fields) {
                JsonNode b = base.get(field);
                JsonNode c = cand.get(field);
                String child = path + "." + field;
                if (b == null) {
                    out.add(new String[]{child, Canonicalizer.ABSENT, textOf(c)});
                } else if (c == null) {
                    out.add(new String[]{child, textOf(b), Canonicalizer.ABSENT});
                } else {
                    collectJsonDiff(child, b, c, out, budget);
                }
                if (budget[0] < 0) {
                    return;
                }
            }
            return;
        }
        if (base.isArray() && cand.isArray()) {
            int max = Math.max(base.size(), cand.size());
            for (int i = 0; i < max; i++) {
                JsonNode b = i < base.size() ? base.get(i) : null;
                JsonNode c = i < cand.size() ? cand.get(i) : null;
                String child = path + "[" + i + "]";
                if (b == null) {
                    out.add(new String[]{child, Canonicalizer.ABSENT, textOf(c)});
                } else if (c == null) {
                    out.add(new String[]{child, textOf(b), Canonicalizer.ABSENT});
                } else {
                    collectJsonDiff(child, b, c, out, budget);
                }
                if (budget[0] < 0) {
                    return;
                }
            }
            return;
        }
        if (!base.equals(cand)) {
            out.add(new String[]{path, textOf(base), textOf(cand)});
        }
    }

    private String readBody(Path dir, JsonNode body) {
        String sidecar = body.path("sidecar").asText("");
        if (!sidecar.isEmpty()) {
            return new BodySidecarStore(dir, previewBytes()).read(dir, sidecar);
        }
        String inline = body.path("text").asText(null);
        return inline;
    }

    /** 正文节点是否仍携带可读正文引用（sidecar 或内联文本）。 */
    private static boolean hasBodyContent(JsonNode body) {
        if (body == null || body.isMissingNode() || body.isNull()) {
            return false;
        }
        return !body.path("sidecar").asText("").isBlank() || !body.path("text").asText("").isBlank();
    }

    /** 报告内嵌正文上限（字符）：超过就截断，报告里标注 truncated，不静默丢。 */
    private static final int EMBED_BODY_MAX_CHARS = 16_384;

    /** 把 sidecar 正文收进报告节点；空正文给空串，超限截断并补标记。 */
    private static String embed(String body) {
        if (body == null) {
            return "";
        }
        if (body.length() <= EMBED_BODY_MAX_CHARS) {
            return body;
        }
        return body.substring(0, EMBED_BODY_MAX_CHARS) + "\n… [truncated at " + EMBED_BODY_MAX_CHARS + " chars]";
    }

    private static JsonNode tryParseJson(String text) {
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

    /**
     * 报告里的值文本化。
     *
     * <p>数值必须走 {@code toPlainString()}：规范化对数字做了 {@code stripTrailingZeros()}，
     * 直接 {@code asText()} 会把 100 渲染成 {@code 1E+2}——金额、笔数在报告里变成科学计数法，
     * 评审人读不出差异。</p>
     */
    private static String textOf(JsonNode node) {
        if (node == null || node.isNull()) {
            return Canonicalizer.ABSENT;
        }
        if (node.isNumber()) {
            return node.decimalValue().toPlainString();
        }
        return node.asText();
    }

    private static boolean masked(String value) {
        return value != null && value.contains("*****");
    }

    /** 采集侧记下的错误标记：非空即判 FAIL（不假绿）。 */
    private static boolean hasCaptureError(JsonNode record) {
        JsonNode node = record.path("captureError");
        return !node.isNull() && !node.isMissingNode() && !node.asText("").isBlank();
    }

    private static String leaf(String path) {
        return path.contains(".") ? path.substring(path.lastIndexOf('.') + 1) : path;
    }

    private static String scalarText(JsonNode node) {
        return node == null || node.isNull() || node.isMissingNode() ? Canonicalizer.ABSENT : node.asText();
    }

    private static Map<String, String> flatMap(JsonNode node) {
        Map<String, String> out = new LinkedHashMap<>();
        if (node == null || !node.isObject()) {
            return out;
        }
        node.properties().forEach(e -> out.put(
                e.getKey().toLowerCase(Locale.ROOT), e.getValue().asText("")));
        return out;
    }

    /** 从快照还原代码专项策略；缺字段一律按空策略，旧快照由调用方记 POLICY_SNAPSHOT_MISSING。 */
    private static ApiComparisonPolicy policyOf(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return ApiComparisonPolicy.empty();
        }
        Map<ValuePattern, Collection<String>> patterns = new LinkedHashMap<>();
        JsonNode headerPatterns = node.path("headerValuePatterns");
        if (headerPatterns.isObject()) {
            headerPatterns.properties().forEach(entry ->
                    patterns.put(ValuePattern.fromToken(entry.getKey()), stringList(entry.getValue())));
        }
        return ApiComparisonPolicy.fromParts(
                stringList(node.path("ignoreFields")),
                stringList(node.path("ignorePaths")),
                stringList(node.path("volatileFields")),
                stringList(node.path("ignoredHeaders")),
                patterns,
                stringList(node.path("redactFields")),
                stringList(node.path("redactPaths")));
    }

    private static List<String> stringList(JsonNode node) {
        List<String> out = new ArrayList<>();
        if (node != null && node.isArray()) {
            node.forEach(item -> {
                String value = item.asText("").trim();
                if (!value.isEmpty()) {
                    out.add(value);
                }
            });
        }
        return out;
    }

    /**
     * Map an API diff type to its explicit category.
     *
     * @param type diff type string
     * @return the category, orthogonal to diffClass (severity)
     */
    private static ResultCategory categoryOf(final String type) {
        return switch (type) {
            case "API_EXTRA", "FIELD_EXTRA" -> ResultCategory.ADDED;
            case "API_MISSING", "FIELD_MISSING" -> ResultCategory.MISSING;
            case "OCCURRENCE_MISMATCH" -> ResultCategory.DUPLICATE;
            case "NO_EVIDENCE", "CAPTURE_ERROR", "STATUS_INCOMPLETE",
                    "BODY_OVER_LIMIT", "BODY_COMPARE_BUDGET_EXCEEDED",
                    "POLICY_SNAPSHOT_MISSING", "COMPARISON_POLICY_MISMATCH"
                    -> ResultCategory.INCOMPLETE_EVIDENCE;
            default -> ResultCategory.MISMATCH;
        };
    }

    private static void addDiff(final ArrayNode diffs, final String path,
                                final String type, final String level,
                                final String baseline, final String candidate) {
        ObjectNode diff = diffs.addObject();
        diff.put("path", path);
        diff.put("type", type);
        diff.put("level", level);
        diff.put("category", categoryOf(type).name());
        diff.put("diffClass", DiffClass.from(level).name());
        diff.put("policySource", "GLOBAL");
        diff.put("hardFail", false);
        diff.put("baseline", baseline);
        diff.put("candidate", candidate);
    }

    private static void addIgnoredDiff(ArrayNode diffs, String path, String baseline, String candidate,
                                       String source) {
        addDiff(diffs, path, "IGNORED", IGNORE, baseline, candidate);
        ObjectNode diff = (ObjectNode) diffs.get(diffs.size() - 1);
        diff.put("policySource", source);
    }

    private static void addHardFailDiff(ArrayNode diffs, String path, String type,
                                        String baseline, String candidate) {
        addDiff(diffs, path, type, ERROR, baseline, candidate);
        ObjectNode diff = (ObjectNode) diffs.get(diffs.size() - 1);
        diff.put("hardFail", true);
        diff.put("policySource", "STATUS");
    }

    private static boolean hasHardFail(ArrayNode diffs) {
        for (JsonNode diff : diffs) {
            if (diff.path("hardFail").asBoolean(false)) {
                return true;
            }
        }
        return false;
    }

    private static int countHardFailures(ArrayNode apis) {
        int count = 0;
        for (JsonNode api : apis) {
            if (hasHardFail((ArrayNode) api.path("diffs"))) {
                count++;
            }
        }
        return count;
    }

    /** 任一非空快照缺少稳定逻辑键时不能再声称跨轮可比。 */
    private static boolean anyMissingLogicalKey(List<JsonNode> records) {
        return records != null && !records.isEmpty()
                && records.stream().anyMatch(r -> !ApiStableKey.hasLogicalKey(r));
    }

    /** 两轮逻辑键分别带 BDD| 与 TDD| 前缀时视为跨范式对比。 */
    private static boolean isCrossParadigm(List<JsonNode> baseline, List<JsonNode> candidate) {
        Set<String> kinds = new java.util.HashSet<>();
        if (baseline != null) {
            baseline.forEach(r -> kinds.add(ApiStableKey.caseKind(r)));
        }
        if (candidate != null) {
            candidate.forEach(r -> kinds.add(ApiStableKey.caseKind(r)));
        }
        kinds.remove("");
        return kinds.contains("BDD") && kinds.contains("TDD");
    }

    private Map<String, List<JsonNode>> index(List<JsonNode> records) {
        Map<String, List<JsonNode>> out = new LinkedHashMap<>();
        for (JsonNode record : records) {
            String key = ApiStableKey.of(record, keyMode == KeyMode.API_ONLY);
            out.computeIfAbsent(key, k -> new ArrayList<>()).add(record);
        }
        // 同键多条：按 url 排序，保证两轮排序口径一致（无序则配对错乱）。
        out.values().forEach(list -> list.sort((a, b) ->
                a.path("url").asText("").compareTo(b.path("url").asText(""))));
        return out;
    }

    /**
     * 该侧是否"有记录、但没有 {@code snapshot.json}"——即这一轮只留下了分片（未正常结束）。
     *
     * <p>目录缺失/无任何记录不在此列：那属于 {@code SNAPSHOT_UNAVAILABLE}，原因不同，不要混在一起报。</p>
     */
    private static boolean hasRecordsButNoFinalSnapshot(Path dir, List<JsonNode> records) {
        return dir != null && records != null && !records.isEmpty()
                && !Files.isRegularFile(dir.resolve("snapshot.json"));
    }

    /** 读快照：优先 {@code snapshot.json}，否则合并 part；都不存在返回 {@code null}。 */
    private List<JsonNode> loadRecords(Path dir) throws IOException {
        if (dir == null || !Files.isDirectory(dir)) {
            return null;
        }
        Path snapshot = dir.resolve("snapshot.json");
        if (Files.isRegularFile(snapshot)) {
            JsonNode array = MAPPER.readTree(Files.readString(snapshot, StandardCharsets.UTF_8));
            return toList(array);
        }
        List<JsonNode> merged = new ArrayList<>();
        boolean any = false;
        try (var stream = Files.list(dir)) {
            for (Path part : stream.filter(p -> p.getFileName().toString().startsWith("snapshot.part-"))
                    .sorted().toList()) {
                any = true;
                for (String line : Files.readAllLines(part, StandardCharsets.UTF_8)) {
                    if (!line.isBlank()) {
                        merged.add(MAPPER.readTree(line));
                    }
                }
            }
        }
        return any ? merged : null;
    }

    private static List<JsonNode> toList(JsonNode array) {
        List<JsonNode> out = new ArrayList<>();
        if (array != null && array.isArray()) {
            array.forEach(out::add);
        }
        return out;
    }

    private static ObjectNode loadMeta(Path dir) {
        if (dir == null) {
            return MAPPER.createObjectNode();
        }
        Path meta = dir.resolve("meta.json");
        if (!Files.isRegularFile(meta)) {
            return MAPPER.createObjectNode();
        }
        try {
            JsonNode node = MAPPER.readTree(Files.readString(meta, StandardCharsets.UTF_8));
            return node.isObject() ? (ObjectNode) node : MAPPER.createObjectNode();
        } catch (IOException ex) {
            return MAPPER.createObjectNode();
        }
    }

    /** 单轮元信息：只写 runId / role / records / 完整性标记，<b>不写目录路径</b>（§9.2 禁止本地路径外泄）。 */
    private static void fillRun(ObjectNode target, ObjectNode meta, ObjectNode runDoc,
                                List<JsonNode> records) {
        target.put("runId", meta.path("runId").asText(""));
        target.put("role", meta.path("role").asText(""));
        target.put("records", meta.has("records")
                ? meta.path("records").asLong() : (records == null ? 0 : records.size()));
        target.put("captureError", captureErrorsOf(meta, runDoc));
        target.put("snapshotComplete", meta.path("snapshotComplete").asBoolean(records != null));
    }

    /** meta 与 run 两处采集错误取较大值，保证报告各视图口径一致。 */
    /**
     * 采集错误计数的统一读取口径：{@code meta.json} 是 {@code MigrationEvidenceSink} 的权威落点，
     * {@code run.json} 的 {@code run.captureError} 只是同一计数的展示副本，不得对两者取 max 或相加，
     * 否则副本不一致时会放大错误数。仅在 meta 缺少该字段时回退 run.json。
     */
    public static long captureErrorsOf(JsonNode meta, JsonNode runDoc) {
        JsonNode metaErrors = meta == null ? null : meta.get("captureError");
        if (metaErrors != null && !metaErrors.isNull() && !metaErrors.isMissingNode()) {
            return metaErrors.asLong(0);
        }
        return runDoc == null ? 0 : runDoc.path("run").path("captureError").asLong(0);
    }

    /**
     * Tally one round's four case-result states.
     *
     * <p>Unrecognised status falls into unknown, never silently into pass.
     *
     * @param target the JSON node to fill
     * @param run    the single-round run view
     */
    private static int fillCaseResultCounts(final ObjectNode target,
                                            final JsonNode run) {
        Map<CaseResult, Integer> tally = new LinkedHashMap<>();
        int inferred = 0;
        for (JsonNode c : run.path("cases")) {
            if (isInferred(c)) {
                inferred++;
                continue;
            }
            tally.merge(caseResult(c), 1, Integer::sum);
        }
        for (CaseResult result : CaseResult.values()) {
            target.put(result.name().toLowerCase(Locale.ROOT),
                    tally.getOrDefault(result, 0));
        }
        target.put("total", tally.values().stream().mapToInt(Integer::intValue).sum());
        return inferred;
    }

    private static boolean isInferred(JsonNode c) {
        return c.path("statusInferred").asBoolean(false);
    }

    /**
     * Inferred evidence-only status is not a test outcome: keep it visible in the run
     * detail but classify it as UNKNOWN so case-result tallies/diffs never claim a
     * real PASS/FAIL that the test runner never reported.
     */
    private static CaseResult caseResult(JsonNode c) {
        return c.path("statusInferred").asBoolean(false)
                ? CaseResult.UNKNOWN : CaseResult.from(c.path("status").asText(""));
    }

    /**
     * Pair case results by stable case key (logical key, then caseId).
     *
     * <p>Categories are exclusive, priority: duplicate &gt; added/missing &gt;
     * unknown status (incomplete evidence) &gt; match/mismatch.
     *
     * @param diffs   output array
     * @param tally   category counters
     * @param baseRun baseline run view
     * @param candRun candidate run view
     */
    private static void fillCaseResultDiffs(
            final ArrayNode diffs,
            final Map<ResultCategory, Integer> tally,
            final JsonNode baseRun, final JsonNode candRun) {
        Map<String, List<JsonNode>> base = groupCasesByStableKey(baseRun);
        Map<String, List<JsonNode>> cand = groupCasesByStableKey(candRun);
        // 证据推断状态不是 runner 结果，不参与跨轮用例结果变化分类。
        Set<String> keys = new TreeSet<>(base.keySet());
        keys.addAll(cand.keySet());
        for (String key : keys) {
            List<JsonNode> b = base.get(key);
            List<JsonNode> c = cand.get(key);
            CaseResult br = b == null || b.isEmpty() ? null : caseResult(b.get(0));
            CaseResult cr = c == null || c.isEmpty() ? null : caseResult(c.get(0));
            ResultCategory category = classifyCaseResult(b, c, br, cr);
            tally.merge(category, 1, Integer::sum);
            ObjectNode d = diffs.addObject();
            d.put("caseKey", key);
            d.put("baseline", br == null ? "" : br.name());
            d.put("candidate", cr == null ? "" : cr.name());
            d.put("category", category.name());
            d.put("baselineOccurrences", b == null ? 0 : b.size());
            d.put("candidateOccurrences", c == null ? 0 : c.size());
        }
    }

    private static ResultCategory classifyCaseResult(final List<JsonNode> b,
                                                     final List<JsonNode> c,
                                                     final CaseResult br,
                                                     final CaseResult cr) {
        if ((b != null && b.size() > 1) || (c != null && c.size() > 1)) {
            return ResultCategory.DUPLICATE;
        }
        if (b == null || b.isEmpty()) {
            return ResultCategory.ADDED;
        }
        if (c == null || c.isEmpty()) {
            return ResultCategory.MISSING;
        }
        if (br == CaseResult.UNKNOWN || cr == CaseResult.UNKNOWN) {
            return ResultCategory.INCOMPLETE_EVIDENCE;
        }
        return br == cr ? ResultCategory.MATCH : ResultCategory.MISMATCH;
    }

    private static Map<String, List<JsonNode>> groupCasesByStableKey(
            final JsonNode run) {
        Map<String, List<JsonNode>> grouped = new LinkedHashMap<>();
        for (JsonNode c : run.path("cases")) {
            if (isInferred(c)) {
                continue;
            }
            String key = c.path("logicalCaseKey").asText("");
            if (key.isEmpty()) {
                key = c.path("caseId").asText("");
            }
            String groupKey = key.isEmpty() ? "-" : key;
            grouped.computeIfAbsent(groupKey, k -> new ArrayList<>()).add(c);
        }
        return grouped;
    }

    private static String categoryJsonKey(final ResultCategory category) {
        if (category == ResultCategory.INCOMPLETE_EVIDENCE) {
            return "incompleteEvidence";
        }
        return category.name().toLowerCase(Locale.ROOT);
    }

    /**
     * 单轮报告节点（schema 3.0）：{@code run} 元信息 + {@code cases[apis[]]} 明细。
     *
     * <p>优先读 {@code run.json}（sink 合并时写的运行级文档，含总线监听的 case 边界）；
     * 只有 v2 的 {@code meta.json} 时退回按证据流聚合，字段该空的就空，不编造。</p>
     */
    private static ObjectNode buildRun(Path dir, List<JsonNode> records) {
        ObjectNode node = MAPPER.createObjectNode();
        ObjectNode runDoc = loadRunDoc(dir);
        JsonNode meta = loadMeta(dir);

        ObjectNode run = node.putObject("run");
        run.put("runId", pick(runDoc.path("run").path("runId"), meta.path("runId")));
        run.put("role", pick(runDoc.path("run").path("role"), meta.path("role")));
        run.put("host", runDoc.path("run").path("host").asText(firstBaseUri(records) == null ? "" : firstBaseUri(records)));
        run.put("startedAt", runDoc.path("run").path("startedAt").asText(""));
        run.put("finishedAt", runDoc.path("run").path("finishedAt").asText(""));
        run.put("durationMs", runDoc.path("run").path("durationMs").asLong(0));
        run.put("records", meta.has("records") ? meta.path("records").asLong() : records.size());
        run.put("captureError", captureErrorsOf(meta, runDoc));
        run.put("snapshotComplete", meta.path("snapshotComplete").asBoolean(true));
        run.put("caseSource", runDoc.path("run").path("caseSource").asText("EVIDENCE"));

        ArrayNode cases = node.putArray("cases");
        // 跨秒重试会生成不同 caseId，但 logicalCaseKey 相同：按稳定键归并，attempt 保留为元数据，
        // 避免 caseResults 把同一次重试判成 DUPLICATE。
        Map<String, List<JsonNode>> grouped = new LinkedHashMap<>();
        Map<String, LinkedHashSet<String>> groupedIds = new LinkedHashMap<>();
        for (JsonNode record : records) {
            String caseId = record.path("caseId").asText("");
            String logical = record.path("logicalCaseKey").asText("");
            String key = logical.isEmpty() ? caseId : logical;
            if (key.isEmpty()) {
                key = "-";
            }
            grouped.computeIfAbsent(key, k -> new ArrayList<>()).add(record);
            // 空白 caseId 不能当代表 id，也不能参与 attempts 推断。
            if (!caseId.isBlank()) {
                groupedIds.computeIfAbsent(key, k -> new LinkedHashSet<>()).add(caseId);
            }
        }
        Map<String, JsonNode> caseMeta = new LinkedHashMap<>();
        Map<String, JsonNode> logicalMeta = new LinkedHashMap<>();
        Map<String, List<JsonNode>> runCaseGroups = new LinkedHashMap<>();
        Map<String, Integer> attemptsIndex = new LinkedHashMap<>();
        JsonNode runCases = runDoc.path("cases");
        for (JsonNode c : runCases) {
            String canonical = c.path("caseId").asText("");
            String outcomeId = c.path("outcomeId").asText("");
            String logical = c.path("logicalCaseKey").asText("");
            if (!canonical.isEmpty()) {
                caseMeta.put(canonical, c);
            }
            // 产物 id（带 -2/-3 后缀）也建索引，兼容旧 run.json 与报告侧按 outcomeId 回查。
            if (!outcomeId.isEmpty()) {
                caseMeta.putIfAbsent(outcomeId, c);
            }
            if (!logical.isEmpty()) {
                logicalMeta.putIfAbsent(logical, c);
            }
            String runKey = logical.isEmpty() ? canonical : logical;
            if (runKey.isEmpty()) {
                runKey = outcomeId;
            }
            if (!runKey.isEmpty()) {
                runCaseGroups.computeIfAbsent(runKey, k -> new ArrayList<>()).add(c);
            }
            // attempts 只认真实元数据：同一逻辑键的多个 run.json case 可能只有其中一条带值。
            int attempts = c.path("attempts").asInt(0);
            if (attempts > 0) {
                accumulateAttempt(attemptsIndex, canonical, attempts);
                accumulateAttempt(attemptsIndex, outcomeId, attempts);
                accumulateAttempt(attemptsIndex, logical, attempts);
            }
        }
        Set<String> represented = new LinkedHashSet<>();
        for (Map.Entry<String, List<JsonNode>> entry : grouped.entrySet()) {
            LinkedHashSet<String> ids = groupedIds.getOrDefault(entry.getKey(), new LinkedHashSet<>());
            JsonNode metaCase = pickCaseMeta(entry.getKey(), ids, caseMeta, logicalMeta);
            appendCase(cases, entry.getKey(), ids, metaCase, entry.getValue(), attemptsIndex);
            represented.add(entry.getKey());
            represented.addAll(ids);
            if (metaCase != null) {
                represented.add(metaCase.path("caseId").asText(""));
                represented.add(metaCase.path("outcomeId").asText(""));
            }
        }
        // 前置失败 / 纯断言 / 跳过且没有 API 证据的 case 只在 run.json 里存在，
        // 必须补进报告，否则 caseResults / caseResultDiffs 与 HTML 都会漏报真实用例结果。
        for (Map.Entry<String, List<JsonNode>> entry : runCaseGroups.entrySet()) {
            if (represented.contains(entry.getKey())) {
                continue;
            }
            LinkedHashSet<String> ids = new LinkedHashSet<>();
            for (JsonNode c : entry.getValue()) {
                String canonical = c.path("caseId").asText("");
                String outcomeId = c.path("outcomeId").asText("");
                String id = canonical.isEmpty() ? outcomeId : canonical;
                if (!id.isEmpty()) {
                    ids.add(id);
                }
            }
            represented.addAll(ids);
            appendCase(cases, entry.getKey(), ids,
                    entry.getValue().get(entry.getValue().size() - 1), List.of(), attemptsIndex);
        }
        return node;
    }

    private static JsonNode pickCaseMeta(String key, Set<String> caseIds,
                                         Map<String, JsonNode> caseMeta,
                                         Map<String, JsonNode> logicalMeta) {
        List<String> ids = new ArrayList<>(caseIds);
        for (int i = ids.size() - 1; i >= 0; i--) {
            JsonNode meta = caseMeta.get(ids.get(i));
            if (meta != null) {
                return meta;
            }
        }
        return logicalMeta.get(key);
    }

    /** 汇总所有违约轮次的已脱敏失败栈；两边都违约时标明轮次，避免丢失任何一侧证据。 */
    private static String blockedFailureStack(JsonNode runDetail, JsonNode api) {
        JsonNode rounds = api.path("blockedRounds");
        List<String> parts = new ArrayList<>();
        for (String role : List.of("baseline", "candidate")) {
            boolean blocked = false;
            for (JsonNode r : rounds) {
                if (role.equals(r.asText())) {
                    blocked = true;
                    break;
                }
            }
            if (!blocked) {
                continue;
            }
            String stack = caseFailureStack(runDetail, role, api);
            if (!stack.isEmpty()) {
                parts.add(rounds.size() > 1 ? role + ": " + stack : stack);
            }
        }
        return String.join("\n\n", parts);
    }

    /** 从该轮的 case 运行事实中取已脱敏的失败栈，按逻辑键或本侧 caseId 精确回查。 */
    private static String caseFailureStack(JsonNode runDetail, String role, JsonNode api) {
        JsonNode cases = runDetail.path(role).path("cases");
        if (!cases.isArray()) {
            return "";
        }
        String logical = api.path("logicalCaseKey").asText("");
        String sideId = "baseline".equals(role)
                ? api.path("baselineCaseId").asText("")
                : api.path("candidateCaseId").asText("");
        String caseId = api.path("caseId").asText("");
        for (JsonNode c : cases) {
            boolean match = (!logical.isEmpty() && logical.equals(c.path("logicalCaseKey").asText("")))
                    || (!sideId.isEmpty() && sideId.equals(c.path("caseId").asText("")))
                    || (!caseId.isEmpty() && caseId.equals(c.path("caseId").asText("")));
            if (match) {
                String stack = c.path("failureStack").asText("");
                if (!stack.isEmpty()) {
                    return stack;
                }
            }
        }
        return "";
    }

    private static void appendCase(ArrayNode cases, String groupKey, Set<String> caseIds,
                                   JsonNode metaCase, List<JsonNode> apiRecords,
                                   Map<String, Integer> attemptsIndex) {
        ObjectNode c = cases.addObject();
        String representative = metaCase == null ? "" : metaCase.path("caseId").asText("");
        if (representative.isBlank() && metaCase != null) {
            representative = metaCase.path("outcomeId").asText("");
        }
        if (representative.isBlank()) {
            for (String id : caseIds) {
                if (!id.isBlank()) {
                    representative = id;
                    break;
                }
            }
        }
        if (representative.isBlank()) {
            representative = groupKey;
        }
        c.put("caseId", representative);
        c.put("outcomeId", metaCase == null ? "" : metaCase.path("outcomeId").asText(""));
        // 有证据时以证据首条为准；无证据时用 run.json 从 L2 身份带下来的稳定键。
        String logical = apiRecords.isEmpty() ? ""
                : apiRecords.get(0).path("logicalCaseKey").asText("");
        if (logical.isEmpty() && metaCase != null) {
            logical = metaCase.path("logicalCaseKey").asText("");
        }
        if (logical.isEmpty()) {
            logical = groupKey;
        }
        c.put("logicalCaseKey", logical);
        ArrayNode ids = c.putArray("caseIds");
        for (String id : caseIds) {
            ids.add(id);
        }
        // 真实 attempt 可能只挂在同组的某一条 run.json case 上，整组取最大值；
        // 没有真实元数据时按单次尝试兜底，绝不用 caseIds.size() 推断。
        int attempts = 0;
        if (metaCase != null) {
            attempts = Math.max(attempts, metaCase.path("attempts").asInt(0));
            attempts = Math.max(attempts, lookupAttempts(attemptsIndex, metaCase.path("caseId").asText("")));
            attempts = Math.max(attempts, lookupAttempts(attemptsIndex, metaCase.path("outcomeId").asText("")));
        }
        attempts = Math.max(attempts, lookupAttempts(attemptsIndex, groupKey));
        for (String id : caseIds) {
            attempts = Math.max(attempts, lookupAttempts(attemptsIndex, id));
        }
        for (JsonNode record : apiRecords) {
            attempts = Math.max(attempts, record.path("caseAttempt").asInt(0));
        }
        c.put("attempts", Math.max(1, attempts));
        c.put("feature", metaCase == null ? "" : metaCase.path("feature").asText(""));
        c.put("scenario", metaCase == null ? "" : metaCase.path("scenario").asText(""));
        c.put("status", metaCase == null ? "" : metaCase.path("status").asText(""));
        // 推断标记必须随 case 一起进报告：没有它，渲染层无法区分真实用例状态与证据兜底。
        c.put("statusSource", metaCase == null ? "EVIDENCE"
                : metaCase.path("statusSource").asText("EVIDENCE"));
        c.put("statusInferred", metaCase == null
                || metaCase.path("statusInferred").asBoolean(false));
        c.put("failureStack", metaCase == null ? "" : metaCase.path("failureStack").asText(""));
        c.put("startedAt", metaCase == null ? "" : metaCase.path("startedAt").asText(""));
        c.put("finishedAt", metaCase == null ? "" : metaCase.path("finishedAt").asText(""));
        c.put("durationMs", metaCase == null ? 0L : metaCase.path("durationMs").asLong(0));
        c.put("records", apiRecords.size());
        ArrayNode apis = c.putArray("apis");
        for (JsonNode record : apiRecords) {
            apis.add(apiSummary(record));
        }
    }

    private static void accumulateAttempt(Map<String, Integer> index, String key, int attempts) {
        if (key == null || key.isBlank() || attempts <= 0) {
            return;
        }
        index.merge(key, attempts, Math::max);
    }

    private static int lookupAttempts(Map<String, Integer> index, String key) {
        if (key == null || key.isBlank()) {
            return 0;
        }
        return index.getOrDefault(key, 0);
    }

    /** 报告里一条 API 的"执行事实"：时间、耗时、状态、体积；正文与请求头留在比对明细里。 */
    private static ObjectNode apiSummary(JsonNode record) {
        ObjectNode api = MAPPER.createObjectNode();
        api.put("order", record.path("order").asLong(0));
        api.put("occurrenceIndex", record.path("occurrenceIndex").asInt(0));
        api.put("method", record.path("method").asText(""));
        api.put("basePath", record.path("basePath").asText(""));
        api.put("endpoint", record.path("endpoint").asText(""));
        api.put("url", record.path("url").asText(""));
        api.put("startedAt", record.path("startedAt").asText(""));
        api.put("finishedAt", record.path("finishedAt").asText(""));
        api.put("elapsedMs", record.path("elapsedMs").asLong(0));
        api.put("responseCode", record.path("response").path("responseCode").asInt(0));
        JsonNode expectedStatus = record.path("response").path("expectedStatus");
        if (expectedStatus.isNumber()) {
            api.put("expectedStatus", expectedStatus.asInt());
        }
        api.put("status", record.path("response").path("status").asText(""));
        api.put("responseBytes", record.path("response").path("body").path("bytes").asLong(0));
        api.put("requestBytes", record.path("request").path("body").path("bytes").asLong(0));
        api.put("sha256", record.path("response").path("body").path("sha256").asText(""));
        api.put("captureError", record.path("captureError").asText(""));
        return api;
    }

    private static String pick(JsonNode primary, JsonNode fallback) {
        String value = primary == null || primary.isMissingNode() ? "" : primary.asText("");
        if (!value.isEmpty()) {
            return value;
        }
        return fallback == null || fallback.isMissingNode() ? "" : fallback.asText("");
    }

    private static ObjectNode loadRunDoc(Path dir) {
        if (dir == null) {
            return MAPPER.createObjectNode();
        }
        Path run = dir.resolve("run.json");
        if (!Files.isRegularFile(run)) {
            return MAPPER.createObjectNode();
        }
        try {
            JsonNode node = MAPPER.readTree(Files.readString(run, StandardCharsets.UTF_8));
            return node.isObject() ? (ObjectNode) node : MAPPER.createObjectNode();
        } catch (IOException ex) {
            return MAPPER.createObjectNode();
        }
    }

    private static boolean equivalentHost(String baselineHost, String candidateHost) {
        if (baselineHost == null || candidateHost == null) {
            return false;
        }
        if (baselineHost.equals(candidateHost)) {
            return true;
        }
        try {
            return ApiCompareConfig.sameBaseUri(baselineHost, candidateHost);
        } catch (IllegalArgumentException ignored) {
            // Legacy/malformed baseUri: fall back to exact string comparison performed above.
            return false;
        }
    }

    private static String firstBaseUri(List<JsonNode> records) {
        if (records == null) {
            return null;
        }
        for (JsonNode record : records) {
            String baseUri = record.path("baseUri").asText("");
            if (!baseUri.isEmpty()) {
                return baseUri;
            }
        }
        return null;
    }

    /**
     * 非敏感生效键摘要：只覆盖比对口径相关的键，且<b>不含</b> {@code FULL_HOST_URL} 或任何 Host 值
     * （设计 §9.2 明确禁止来源字段）。
     */
    private static String configFingerprint() {
        // 取枚举「生效值」而不是原始字符串：api_only 与 API_ONLY 必须算出同一个摘要。
        String seed = KeyMode.CASE_STEP
                + "|true"
                + "|STRUCTURE"
                + "|SIDECAR"
                + "|EXACT";
        return "sha256:" + BodySidecarStore.sha256(seed.getBytes(StandardCharsets.UTF_8));
    }
}
