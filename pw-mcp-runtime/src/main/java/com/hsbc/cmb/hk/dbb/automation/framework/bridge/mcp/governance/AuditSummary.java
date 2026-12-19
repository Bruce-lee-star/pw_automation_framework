package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.GovernanceAction;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolRisk;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * JSONL 审计文件的离线汇总：把逐条事件压成"谁、用什么工具、被怎么放行、失败在哪"的计数。
 *
 * <h2>它解决什么问题</h2>
 * <p>{@link JsonlAuditSink} 写出的是<b>追加式流水</b>，运维要看的是结论：本会话放行了多少、拒绝了多少、
 * 审批签发几次真正用了、哪几类失败反复出现。让人用 grep 数这些，既容易数错（一次调用有两条记录时尤其），
 * 也无法复核。汇总器把口径固定成代码，报告才可被评审和 CI 消费。
 *
 * <h2>口径（读侧唯一解释）</h2>
 * <ul>
 *   <li>{@code decision} 为 {@code ALLOW} 才视为"已执行"；{@code ASK} 与 {@code DENY} 从未进入工具执行，
 *       它们的 {@code succeeded=false} 不代表"执行失败"。</li>
 *   <li>带 {@code metadata.auditphase} 的事件按 {@code callid} 配对：intent 只是执行前承诺，
 *       <b>只有 result 计入 executed / tools.calls / approvalUsed</b>；执行失败进 {@code failureReasons}，
 *       未执行即拒绝进 {@code denyReasons}；intent 找不到
 *       配对 result 时单列 {@code unknownOutcome}（报告判脏）。旧事件没有 phase，按 result 兼容。</li>
 *   <li>因此 {@code succeeded + failed == executed}，{@code failed} 仅统计"放行了但执行报错"；
 *       {@code TIMEOUT}（结果未知）既不计入 {@code failed}，也不计入“未执行”，单列 {@code timedOut}。
 *       带 {@code metadata.auditphase=interrupt} 的超时事件只是中断证据：保留 {@code timedOut}，
 *       但不参与 result 配对与工具调用次数；迟到完成的真实 result 才是唯一一次调用记录。</li>
 *   <li>{@code approvalRequested} 统计需要审批（{@code ASK}）的事件；{@code approvalGranted} 统计
 *       {@code APPROVAL_GRANTED} 控制面事件（谁签发了哪个 grant）；{@code approvalUsed} 统计
 *       <b>携带 approvalId 的 ALLOW 事件</b>，即一次性授权真正被消费的次数。
 *       {@code approvalGranted - approvalUsed} 才是签发了但没用上的审批。</li>
 *   <li>畸形行（JSON 解析失败 / 非对象 / 缺 tool / decision 取值未知）不猜、不归入任何桶，只计数：
 *       读侧把未知取值"猜"成 DENY 或 ALLOW 都会让报告撒谎。</li>
 *   <li>失败/拒绝原因<b>不含</b> {@code ASK} 事件：待审批不是失败，其原因是固定提示语，
 *       计入会把真正的失败挤出 TOP N。</li>
 *   <li>{@code RESET} / {@code CANCELLED} / {@code POLICY_CHANGE} 是控制面事件：只进决策/主体/时间窗
 *       与 {@code controlEvents}，不进工具调用与 {@code notExecuted}。</li>
 *   <li>每条 HMAC 链记录按 {@code seq + prevHash + 正文} 验签；升级前的无链前缀按 legacy 处理，
 *       第一条链记录之后的无链行算链损坏，{@code chainFailures} 非 0 时报告不可直接采信。</li>
 * </ul>
 *
 * <p>本类只读文件、不写、不联网、不引入新依赖；字段名与 {@link AuditJson} 共用同一份常量。
 */
public final class AuditSummary {

    /** 单行上限：审计行由本方写入，正常远小于此值；超长只可能是损坏或被拼接的文件。 */
    static final int MAX_LINE_CHARS = 1_048_576;

    static final String UNKNOWN = "unknown";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final List<String> DECISION_ORDER = List.of(
            GovernanceAction.ALLOW.name(), GovernanceAction.ASK.name(), GovernanceAction.DENY.name(),
            GovernanceAction.TIMEOUT.name(), GovernanceAction.CANCELLED.name(),
            GovernanceAction.RESET.name(), GovernanceAction.POLICY_CHANGE.name(),
            GovernanceAction.APPROVAL_GRANTED.name(),
            GovernanceAction.OUTPUT_REJECTED.name(), GovernanceAction.OUTPUT_DELIVERY_FAILED.name());
    private static final List<String> RISK_ORDER = List.of(
            ToolRisk.LOW.name(), ToolRisk.MEDIUM.name(), ToolRisk.HIGH.name(), ToolRisk.CRITICAL.name());
    private static final List<String> SOURCE_ORDER = List.of(
            "local-cli", "browser-host", "page", "server-config");

    private final long totalEvents;
    private final long malformedLines;
    private final long blankLines;
    private final long chainFailures;
    private final long controlEvents;
    private final long outputRejected;
    private final long outputRejectedResults;
    private final long outputRejectedErrors;
    private final long outputRejectedSummaryRows;
    private final long outputRejectedSuppressed;
    private final String lastPolicyChange;
    private final String lastConfigSnapshot;
    private final long firstTimestampMillis;
    private final long lastTimestampMillis;
    private final int sessionCount;
    private final Map<String, Long> decisions;
    private final Map<String, Long> risks;
    private final Map<String, Long> sources;
    private final Map<String, Long> principals;
    private final Map<String, ToolCounts> tools;
    private final Map<String, Long> failureReasons;
    private final Map<String, Long> denyReasons;
    private final long executed;
    private final long succeeded;
    private final long failed;
    private final long timedOut;
    private final long unknownOutcome;
    private final long approvalRequested;
    private final long approvalGranted;
    private final long approvalUsed;
    private final long totalArgumentBytes;
    private final long totalResultBytes;
    private final long totalDurationMillis;
    private final long maxDurationMillis;
    private final boolean chainKeyPresent;
    private final boolean anchorUnverifiable;

    private AuditSummary(Accumulator acc) {
        this.totalEvents = acc.totalEvents;
        this.malformedLines = acc.malformedLines;
        this.blankLines = acc.blankLines;
        this.chainFailures = acc.chainFailures;
        this.controlEvents = acc.controlEvents;
        this.outputRejected = acc.outputRejected;
        this.outputRejectedResults = acc.outputRejectedResults;
        this.outputRejectedErrors = acc.outputRejectedErrors;
        this.outputRejectedSummaryRows = acc.outputRejectedSummaryRows;
        this.outputRejectedSuppressed = acc.outputRejectedSuppressed;
        this.lastPolicyChange = acc.lastPolicyChange;
        this.lastConfigSnapshot = acc.lastConfigSnapshot;
        this.firstTimestampMillis = acc.firstTimestampMillis == Long.MAX_VALUE ? 0L : acc.firstTimestampMillis;
        this.lastTimestampMillis = acc.lastTimestampMillis == Long.MIN_VALUE ? 0L : acc.lastTimestampMillis;
        this.sessionCount = acc.sessions.size();
        this.decisions = orderedCounts(acc.decisions, DECISION_ORDER);
        this.risks = orderedCounts(acc.risks, RISK_ORDER);
        this.sources = orderedCounts(acc.sources, SOURCE_ORDER);
        this.principals = orderedCounts(acc.principals, List.of());
        Map<String, ToolCounts> frozenTools = new LinkedHashMap<>();
        for (Map.Entry<String, ToolAcc> entry : acc.tools.entrySet()) {
            frozenTools.put(entry.getKey(), entry.getValue().freeze());
        }
        this.tools = Map.copyOf(frozenTools);
        this.failureReasons = Map.copyOf(acc.failureReasons);
        this.denyReasons = Map.copyOf(acc.denyReasons);
        this.executed = acc.executed;
        this.succeeded = acc.succeeded;
        this.failed = acc.failed;
        this.timedOut = acc.timedOut;
        this.unknownOutcome = acc.unknownOutcome();
        this.approvalRequested = acc.approvalRequested;
        this.approvalGranted = acc.approvalGranted;
        this.approvalUsed = acc.approvalUsed;
        this.totalArgumentBytes = acc.totalArgumentBytes;
        this.totalResultBytes = acc.totalResultBytes;
        this.totalDurationMillis = acc.totalDurationMillis;
        this.maxDurationMillis = acc.maxDurationMillis;
        this.chainKeyPresent = acc.chainKeyPresent;
        this.anchorUnverifiable = acc.anchorUnverifiable;
    }

    /**
     * 读取并汇总审计文件。
     *
     * @throws IOException 文件不存在 / 不可读——读不到就报错，绝不返回"0 事件"的假报告
     */
    public static AuditSummary read(Path file) throws IOException {
        Objects.requireNonNull(file, "audit file");
        Accumulator acc = new Accumulator();
        String key = AuditChain.key(file, false);
        boolean keyPresent = !AuditChain.MISSING_KEY.equals(key);
        acc.chainKeyPresent = keyPresent;
        AuditChain.Anchor anchor = AuditChain.readAnchor(file);
        ChainCursor cursor = new ChainCursor();
        //  链跨轮转连续：从最旧一代读到现役文件，留档代数与 JsonlAuditSink 共用同一常量。
        List<Path> candidates = auditFiles(file);
        //  有没有发生轮转决定了"锚点看不见"该怎么解释：轮转把它淘汰了，还是有人删了记录。
        acc.rotated = candidates.size() > 1;
        for (Path candidate : candidates) {
            try (BufferedReader reader = Files.newBufferedReader(candidate, StandardCharsets.UTF_8)) {
                boolean first = true;
                String line;
                while ((line = reader.readLine()) != null) {
                    if (first) {
                        line = stripBom(line);
                        first = false;
                    }
                    acc.accept(line, key, keyPresent, cursor, anchor);
                }
            }
        }
        acc.verifyAnchor(anchor);
        return new AuditSummary(acc);
    }

    /** 旧 → 新：最旧一代在前，现役文件最后；缺失的代数会让链序号出现断口并被报脏。 */
    private static List<Path> auditFiles(Path file) {
        List<Path> files = new ArrayList<>();
        Path fileName = file.getFileName();
        if (fileName != null) {
            String name = fileName.toString();
            for (int generation = JsonlAuditSink.MAX_GENERATIONS; generation >= 1; generation--) {
                Path older = file.resolveSibling(name + "." + generation);
                if (Files.isRegularFile(older)) {
                    files.add(older);
                }
            }
        }
        files.add(file);
        return files;
    }

    /** 合法事件条数（畸形行与空行不计入）。 */
    public long totalEvents() {
        return totalEvents;
    }

    /** 畸形行条数：报告仍然生成，但调用方必须把它当成"数据面破损"处理。 */
    public long malformedLines() {
        return malformedLines;
    }

    /**
     * 读侧是否找到了链密钥。
     *
     * <p>{@code chainFailures > 0 && !chainKeyPresent} 几乎总是"密钥文件被删/换了位置"，
     * 而不是审计被人改过；两者共用同一个指标会让排障方向完全跑偏。</p>
     */
    public boolean chainKeyPresent() {
        return chainKeyPresent;
    }

    /**
     * 锚点序号早于留档窗口、无法交叉验证。
     *
     * <p>这<b>不是</b>破损：审计写得足够久、锚点推进到被轮转淘汰的那一段就会这样。单独给出，
     * 免得把它和"锚点对不上"混成同一个告警。</p>
     */
    public boolean anchorUnverifiable() {
        return anchorUnverifiable;
    }

    /** 空行条数（不算畸形：没有承载记录，只是排版噪声）。 */
    public long blankLines() {
        return blankLines;
    }

    /** 哈希链校验失败条数（改行、删行、重排或密钥缺失）；0 表示链完整。 */
    public long chainFailures() {
        return chainFailures;
    }

    /** 控制面事件条数（RESET / CANCELLED / POLICY_CHANGE）；不计入工具执行次数。 */
    public long controlEvents() {
        return controlEvents;
    }

    /**
     * 逐条落盘的交付证据条数（不含限流汇总行）；工具本身仍按执行结果计数。
     *
     * <p>这是<b>明细</b>数不是总丢失数：限流期一个窗口只留一条汇总，
     * 真实次数下界是 {@code outputRejected() + outputRejectedSuppressed()}。</p>
     */
    public long outputRejected() {
        return outputRejected;
    }

    /** 其中 metadata.framekind=result 的条数：工作可能已完成但模型没看到结果。 */
    public long outputRejectedResults() {
        return outputRejectedResults;
    }

    /** 其中 metadata.framekind=error 的条数：客户端没收到拒绝原因，可安全重发。 */
    public long outputRejectedErrors() {
        return outputRejectedErrors;
    }

    /** 限流汇总行的条数：每行代表一个窗口里被折叠的一批丢失，不计入明细。 */
    public long outputRejectedSummaryRows() {
        return outputRejectedSummaryRows;
    }

    /** 汇总行报出的最大折叠条数：真实丢失 ≥ 明细数 + 该值。 */
    public long outputRejectedSuppressed() {
        return outputRejectedSuppressed;
    }

    /** 旧事件没有 framekind 标注时的未分类条数。 */
    public long outputRejectedUnclassified() {
        return outputRejected - outputRejectedResults - outputRejectedErrors;
    }

    /** 最后一条通过链校验的 browserWrite 策略值；无有效记录时为 {@code null}。 */
    public String lastPolicyChange() {
        return lastPolicyChange;
    }

    /** 最后一条通过链校验的治理配置快照；旧事件没有时为 {@code null}。 */
    public String lastConfigSnapshot() {
        return lastConfigSnapshot;
    }

    /**
     * 文件整体是否可信（无畸形行、无链损坏、无 intent/result 缺口）；
     * false 时 CLI 以非 0 退出码提示人工核查。
     */
    public boolean clean() {
        return malformedLines == 0L && chainFailures == 0L && unknownOutcome == 0L;
    }

    /** 最早事件时间（epoch millis）；无合法事件时为 0。 */
    public long firstTimestampMillis() {
        return firstTimestampMillis;
    }

    /** 最晚事件时间（epoch millis）；无合法事件时为 0。 */
    public long lastTimestampMillis() {
        return lastTimestampMillis;
    }

    /** 出现过的会话数。 */
    public int sessionCount() {
        return sessionCount;
    }

    /** 决策分布，按 ALLOW / ASK / DENY / TIMEOUT 顺序，未出现的取值为 0。返回只读副本。 */
    public Map<String, Long> decisions() {
        return copy(decisions);
    }

    /** 风险分布，按 LOW / MEDIUM / HIGH / CRITICAL 顺序。返回只读副本。 */
    public Map<String, Long> risks() {
        return copy(risks);
    }

    /** 工具来源分布（local-cli / browser-host / page）。返回只读副本。 */
    public Map<String, Long> sources() {
        return copy(sources);
    }

    /** 调用主体分布。返回只读副本。 */
    public Map<String, Long> principals() {
        return copy(principals);
    }

    /** 每个工具的调用 / 成功 / 失败 / 未执行计数。返回只读副本。 */
    public Map<String, ToolCounts> tools() {
        return copy(tools);
    }

    /** 真正执行后失败的原因明细（只含 ALLOW 且 succeeded=false），不含 ASK 固定提示语。 */
    public Map<String, Long> failureReasons() {
        return copy(failureReasons);
    }

    /** 未执行就被拒绝的原因明细（DENY / TIMEOUT 等），不与执行失败混算。 */
    public Map<String, Long> denyReasons() {
        return copy(denyReasons);
    }

    /** 决策分布（固定顺序 ALLOW → ASK → DENY），供报告渲染直接沿用。 */
    public List<Map.Entry<String, Long>> decisionsInOrder() {
        return orderedEntries(decisions, DECISION_ORDER);
    }

    /** 风险分布（固定顺序 LOW → MEDIUM → HIGH → CRITICAL）。 */
    public List<Map.Entry<String, Long>> risksInOrder() {
        return orderedEntries(risks, RISK_ORDER);
    }

    /** 来源分布（固定顺序 local-cli → browser-host → page）。 */
    public List<Map.Entry<String, Long>> sourcesInOrder() {
        return orderedEntries(sources, SOURCE_ORDER);
    }

    /** 主体分布，按次数降序、同次数按名称升序。 */
    public List<Map.Entry<String, Long>> principalsByCount() {
        List<Map.Entry<String, Long>> rows = new ArrayList<>(principals.entrySet());
        rows.sort(Comparator
                .comparingLong((Map.Entry<String, Long> e) -> e.getValue()).reversed()
                .thenComparing(Map.Entry::getKey));
        return List.copyOf(rows);
    }

    /** 放行并进入执行的次数。 */
    public long executed() {
        return executed;
    }

    /** 放行且执行成功的次数。 */
    public long succeeded() {
        return succeeded;
    }

    /** 放行但执行失败的次数。 */
    public long failed() {
        return failed;
    }

    /** 执行超过 deadline、结果未知的次数（既不算成功，也不算“没执行”）。 */
    public long timedOut() {
        return timedOut;
    }

    /** 写了 intent 却没有配对 result 的调用数：执行是否发生无法从审计证明。 */
    public long unknownOutcome() {
        return unknownOutcome;
    }

    /** 离线报告能观测到的审计缺口；当前与 {@link #unknownOutcome()} 同义。 */
    public long auditGaps() {
        return unknownOutcome;
    }

    /** 需要审批（ASK）的次数：是请求数，不等于签发数。 */
    public long approvalRequested() {
        return approvalRequested;
    }

    /** 桥外签发的一次性授权数（APPROVAL_GRANTED 控制面事件）。 */
    public long approvalGranted() {
        return approvalGranted;
    }

    /** 一次性审批真正被消费的次数（携带 approvalId 的放行）。 */
    public long approvalUsed() {
        return approvalUsed;
    }

    public long totalArgumentBytes() {
        return totalArgumentBytes;
    }

    public long totalResultBytes() {
        return totalResultBytes;
    }

    public long totalDurationMillis() {
        return totalDurationMillis;
    }

    public long maxDurationMillis() {
        return maxDurationMillis;
    }

    /**
     * 机器可读口径（稳定契约）：{@code --json} 直接输出本方法结果。
     *
     * @param top 失败原因保留条数（按出现次数降序）；小于 0 视为 0
     */
    public String toJson(int top) {
        int limit = Math.max(0, top);
        ObjectNode root = MAPPER.createObjectNode();

        ObjectNode window = root.putObject("window");
        window.put("firstTimestampMillis", firstTimestampMillis);
        window.put("lastTimestampMillis", lastTimestampMillis);
        window.put("firstAt", iso(firstTimestampMillis));
        window.put("lastAt", iso(lastTimestampMillis));

        ObjectNode events = root.putObject("events");
        events.put("total", totalEvents);
        events.put("malformed", malformedLines);
        events.put("blankLines", blankLines);
        events.put("chainFailures", chainFailures);
        events.put("controlEvents", controlEvents);
        events.put("outputRejected", outputRejected);
        events.put("outputRejectedResults", outputRejectedResults);
        events.put("outputRejectedErrors", outputRejectedErrors);
        events.put("outputRejectedSummaryRows", outputRejectedSummaryRows);
        events.put("outputRejectedSuppressed", outputRejectedSuppressed);
        events.put("sessions", sessionCount);
        events.put("clean", clean());
        events.put("auditGaps", unknownOutcome);

        ObjectNode outcomes = root.putObject("outcomes");
        outcomes.put("executed", executed);
        outcomes.put("succeeded", succeeded);
        outcomes.put("failed", failed);
        outcomes.put("timedOut", timedOut);
        outcomes.put("unknownOutcome", unknownOutcome);
        outcomes.put("approvalRequested", approvalRequested);
        outcomes.put("approvalGranted", approvalGranted);
        outcomes.put("approvalUsed", approvalUsed);

        root.set("decisions", countsNode(decisionsInOrder()));
        root.set("risks", countsNode(risksInOrder()));
        root.set("sources", countsNode(sourcesInOrder()));
        root.set("principals", countsNode(principalsByCount()));

        ArrayNode toolRows = root.putArray("tools");
        for (Map.Entry<String, ToolCounts> entry : toolsByCalls()) {
            ObjectNode row = toolRows.addObject();
            row.put("tool", entry.getKey());
            row.put("calls", entry.getValue().calls());
            row.put("succeeded", entry.getValue().succeeded());
            row.put("failed", entry.getValue().failed());
            row.put("notExecuted", entry.getValue().notExecuted());
            row.put("timedOut", entry.getValue().timedOut());
        }

        List<Map.Entry<String, Long>> reasons = failureReasonsByCount();
        ArrayNode reasonRows = root.putArray("failureReasons");
        for (int i = 0; i < Math.min(limit, reasons.size()); i++) {
            ObjectNode row = reasonRows.addObject();
            row.put("reason", reasons.get(i).getKey());
            row.put("count", reasons.get(i).getValue());
        }
        root.put("failureReasonKinds", reasons.size());
        root.put("failureReasonsTruncated", reasons.size() > limit);

        List<Map.Entry<String, Long>> denials = denyReasonsByCount();
        ArrayNode denyRows = root.putArray("denyReasons");
        for (int i = 0; i < Math.min(limit, denials.size()); i++) {
            ObjectNode row = denyRows.addObject();
            row.put("reason", denials.get(i).getKey());
            row.put("count", denials.get(i).getValue());
        }
        root.put("denyReasonKinds", denials.size());
        root.put("denyReasonsTruncated", denials.size() > limit);

        ObjectNode budgets = root.putObject("budgets");
        budgets.put("argumentBytes", totalArgumentBytes);
        budgets.put("resultBytes", totalResultBytes);
        budgets.put("durationMillis", totalDurationMillis);
        budgets.put("maxDurationMillis", maxDurationMillis);

        try {
            return MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(root);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("failed to render audit summary", e);
        }
    }

    /**
     * 工具计数（不可变）。{@code notExecuted} 只含 DENY 与 ASK：两者都<b>没有</b>进入工具执行，
     * 把它们并进 {@code failed} 会把"被治理拦住"误读成"工具出错"。{@code timedOut} 单独一列：
     * 超时既不能断言动作已生效，也不能断言没生效。
     */
    public record ToolCounts(long calls, long succeeded, long failed, long notExecuted, long timedOut) {
    }

    // ------------------------------------------------------------------
    // 内部：排序与序列化
    // ------------------------------------------------------------------

    /** 按调用次数降序、同次数按名称升序——JSON 与文本报告共用同一排序，避免两个口径。 */
    public List<Map.Entry<String, ToolCounts>> toolsByCalls() {
        List<Map.Entry<String, ToolCounts>> rows = new ArrayList<>(tools.entrySet());
        rows.sort(Comparator
                .comparingLong((Map.Entry<String, ToolCounts> e) -> e.getValue().calls()).reversed()
                .thenComparing(Map.Entry::getKey));
        return List.copyOf(rows);
    }

    /** 失败原因按出现次数降序、同次数按文本升序。 */
    public List<Map.Entry<String, Long>> failureReasonsByCount() {
        return ranked(failureReasons);
    }

    /** 拒绝原因的排序口径与失败原因一致，报表可以并排呈现。 */
    public List<Map.Entry<String, Long>> denyReasonsByCount() {
        return ranked(denyReasons);
    }

    private static List<Map.Entry<String, Long>> ranked(Map<String, Long> counts) {
        List<Map.Entry<String, Long>> rows = new ArrayList<>(counts.entrySet());
        rows.sort(Comparator
                .comparingLong((Map.Entry<String, Long> e) -> e.getValue()).reversed()
                .thenComparing(Map.Entry::getKey));
        return List.copyOf(rows);
    }

    private static ObjectNode countsNode(List<Map.Entry<String, Long>> entries) {
        ObjectNode node = MAPPER.createObjectNode();
        for (Map.Entry<String, Long> entry : entries) {
            node.put(entry.getKey(), entry.getValue());
        }
        return node;
    }

    /** 固定顺序在前、其余按名称升序在后——JSON 与文本报告共用同一排序。 */
    private static List<Map.Entry<String, Long>> orderedEntries(Map<String, Long> counts, List<String> order) {
        List<Map.Entry<String, Long>> rows = new ArrayList<>();
        for (String key : order) {
            rows.add(Map.entry(key, counts.getOrDefault(key, 0L)));
        }
        List<String> rest = new ArrayList<>(counts.keySet());
        rest.removeAll(order);
        rest.sort(Comparator.naturalOrder());
        for (String key : rest) {
            rows.add(Map.entry(key, counts.get(key)));
        }
        return List.copyOf(rows);
    }

    private static Map<String, Long> orderedCounts(Map<String, Long> counts, List<String> order) {
        Map<String, Long> frozen = new LinkedHashMap<>();
        for (Map.Entry<String, Long> entry : orderedEntries(counts, order)) {
            frozen.put(entry.getKey(), entry.getValue());
        }
        return Map.copyOf(frozen);
    }

    private static String iso(long millis) {
        return millis <= 0L ? "" : Instant.ofEpochMilli(millis).toString();
    }

    /** 只读副本：调用方手里的对象与内部状态无关，改不动已生成的汇总结果。 */
    private static <V> Map<String, V> copy(Map<String, V> source) {
        return Collections.unmodifiableMap(new LinkedHashMap<>(source));
    }

    private static String stripBom(String line) {
        return !line.isEmpty() && line.charAt(0) == '\uFEFF' ? line.substring(1) : line;
    }

    // ------------------------------------------------------------------
    // 内部：逐行累加
    // ------------------------------------------------------------------

    /** 一次读取的累加器；只在 {@link #read} 内使用，构造完成后不再变化。 */
    private static final class Accumulator {
        private long totalEvents;
        private long malformedLines;
        private long blankLines;
        private long chainFailures;
        private long maxChainSeq;
        private boolean anchorMatched;
        /** 锚点序号是否真的落在本次留档窗口里：false 表示"无法交叉验证"，不是"被篡改"。 */
        private boolean anchorSeen;
        private boolean anchorUnverifiable;
        /** 本次读取是否跨了轮转世代：决定"锚点看不见"是轮转淘汰还是被人删掉。 */
        private boolean rotated;
        /** 读侧是否找到了链密钥；与 chainFailures 一起才能区分"密钥丢了"和"链被改过"。 */
        private boolean chainKeyPresent;
        private AuditChain.Tail firstChainTail;
        private long controlEvents;
        private long outputRejected;
        private long outputRejectedResults;
        private long outputRejectedErrors;
        private long outputRejectedSummaryRows;
        private long outputRejectedSuppressed;
        private String lastPolicyChange;
        private String lastConfigSnapshot;
        private long firstTimestampMillis = Long.MAX_VALUE;
        private long lastTimestampMillis = Long.MIN_VALUE;
        private final Set<String> sessions = new HashSet<>();
        private final Map<String, Long> decisions = new LinkedHashMap<>();
        private final Map<String, Long> risks = new LinkedHashMap<>();
        private final Map<String, Long> sources = new LinkedHashMap<>();
        private final Map<String, Long> principals = new LinkedHashMap<>();
        private final Map<String, ToolAcc> tools = new LinkedHashMap<>();
        private final Map<String, Long> failureReasons = new LinkedHashMap<>();
        private final Map<String, Long> denyReasons = new LinkedHashMap<>();
        private long executed;
        private long succeeded;
        private long failed;
        private long timedOut;
        private final Set<String> intentCallIds = new HashSet<>();
        private final Set<String> resultCallIds = new HashSet<>();
        /** intent 的 callId → rpcId；中断事件用 rpcId 也能找到被放弃的意图。 */
        private final Map<String, String> intentRpcIds = new HashMap<>();
        private final Set<String> interruptedCallIds = new HashSet<>();
        private final Set<String> interruptedRpcIds = new HashSet<>();
        private long approvalRequested;
        private long approvalGranted;
        private long approvalUsed;
        private long totalArgumentBytes;
        private long totalResultBytes;
        private long totalDurationMillis;
        private long maxDurationMillis;

        /**
         * 既没有 result、也没有中断证据的 intent 才算未知结果。
         *
         * <p>超时/取消/复位留下的 TIMEOUT/CANCELLED/RESET 事件已经说明"这次调用没有正常结算"，
         * 再把它算进 unknownOutcome 会让每次超时永久污染此后所有报告。</p>
         */
        long unknownOutcome() {
            return intentCallIds.stream()
                    .filter(id -> !resultCallIds.contains(id))
                    .filter(id -> !interruptedCallIds.contains(id))
                    .filter(id -> {
                        String rpcId = intentRpcIds.get(id);
                        return rpcId == null || rpcId.isEmpty() || !interruptedRpcIds.contains(rpcId);
                    })
                    .count();
        }

        /** 控制面事件和已结算的调用结果各算一次决策；intent/interrupt 只是过程证据。 */
        private void countDecision(GovernanceAction action) {
            decisions.merge(action.name(), 1L, Long::sum);
        }

        void accept(String line, String key, boolean keyPresent, ChainCursor cursor,
                    AuditChain.Anchor anchor) {
            if (line.isBlank()) {
                blankLines++;
                return;
            }
            AuditChain.Tail tail = AuditChain.tail(line);
            if (line.length() > MAX_LINE_CHARS) {
                malformedLines++;
                markChainBreak(cursor, tail, keyPresent);
                return;
            }
            JsonNode node = parse(line);
            if (node == null) {
                malformedLines++;
                markChainBreak(cursor, tail, keyPresent);
                return;
            }

            //  迁移边界：第一条带链字段的记录之前是无链历史前缀，按原口径读；
            //  从第一条链记录起，任何无链行都算链损坏。不能只凭“密钥存在”就把历史行全判脏：
            //  密钥已是用户级共享信任锚，别的审计文件也会让它存在。
            boolean strictLegacy = cursor.chainStarted();
            long expectedSeq = cursor.nextSeq == null
                    ? (tail.chained() ? tail.seq() : 1L) : cursor.nextSeq;
            String expectedPrev = cursor.seen
                    ? cursor.prev : (tail.chained() ? tail.prevHash() : AuditChain.GENESIS);
            AuditChain.Verification verification =
                    AuditChain.verify(key, strictLegacy, line, expectedSeq, expectedPrev);
            if (!verification.valid()) {
                chainFailures++;
                resync(cursor, tail);
                return;
            }
            if (verification.chained()) {
                if (firstChainTail == null) {
                    firstChainTail = new AuditChain.Tail(
                            verification.seq(), verification.prevHash(), verification.hash());
                }
                cursor.nextSeq = verification.seq() + 1L;
                cursor.prev = verification.hash();
                cursor.seen = true;
                maxChainSeq = Math.max(maxChainSeq, verification.seq());
                if (anchor != null && anchor.seq() == verification.seq()) {
                    anchorSeen = true;
                    //  锚点来自磁盘：缺字段的旧锚点会给出 null hash/keyId，
                    //  直接 .equals 会让一次读链变成 NPE，而这里本该只是"对不上"。
                    anchorMatched = Objects.equals(anchor.hash(), verification.hash())
                            && Objects.equals(anchor.keyId(), text(node, AuditChain.FIELD_KEY_ID));
                }
            }

            String tool = text(node, AuditJson.TOOL);
            String decision = text(node, AuditJson.DECISION);
            GovernanceAction action = parseAction(decision);
            if (tool.isEmpty() || action == null) {
                malformedLines++;
                return;
            }

            totalEvents++;
            String sessionId = text(node, AuditJson.SESSION_ID);
            if (!sessionId.isEmpty()) {
                sessions.add(sessionId);
            }

            long timestamp = node.path(AuditJson.TIMESTAMP_MILLIS).asLong(0L);
            if (timestamp > 0L) {
                firstTimestampMillis = Math.min(firstTimestampMillis, timestamp);
                lastTimestampMillis = Math.max(lastTimestampMillis, timestamp);
            }

            //  控制面事件只进决策/主体/时间窗，绝不混进工具调用次数或风险/来源面。
            //  策略状态只从「带链字段且通过校验」的行恢复：legacy 前缀里的无链 POLICY_CHANGE
            //  可以是任意人塞进去的，不能据此抑制下一次策略审计。
            if (tail.chained()) {
                String policyChange = policyChange(node);
                if (policyChange != null) {
                    lastPolicyChange = policyChange;
                }
                String configSnapshot = text(node.path(AuditJson.METADATA), "configsnapshot");
                if (!configSnapshot.isEmpty()) {
                    lastConfigSnapshot = configSnapshot;
                }
            }
            JsonNode metadata = node.path(AuditJson.METADATA);
            if (action.isControlPlane()) {
                principals.merge(orUnknown(text(node, AuditJson.PRINCIPAL)), 1L, Long::sum);
                countDecision(action);
                controlEvents++;
                if (action == GovernanceAction.APPROVAL_GRANTED
                        && !text(node, AuditJson.APPROVAL_ID).isEmpty()) {
                    approvalGranted++;
                }
                if (action == GovernanceAction.CANCELLED || action == GovernanceAction.RESET) {
                    //  取消/复位控制事件必须作为"意图已结算"的证据；否则有 callId 也仍会被
                    //  当成悬空 intent，报告每次都脏。
                    String cancelCallId = metadataText(metadata, AuditJson.CALL_ID, "callId");
                    String cancelRpcId = metadataText(metadata, AuditJson.RPC_ID, "rpcId");
                    interruptedCallIds.add(cancelCallId.isEmpty()
                            ? text(node, AuditJson.EVENT_ID) : cancelCallId);
                    if (!cancelRpcId.isEmpty()) {
                        interruptedRpcIds.add(cancelRpcId);
                    }
                }
                if (action == GovernanceAction.OUTPUT_REJECTED) {
                    if ("true".equals(text(metadata, AuditJson.OUTPUT_REJECTION_SUMMARY))) {
                        //  汇总行代表一批被折叠的丢失：单独计数，不能当成一次交付失败。
                        outputRejectedSummaryRows++;
                        outputRejectedSuppressed = Math.max(outputRejectedSuppressed,
                                metadataLong(metadata, AuditJson.SUPPRESSED));
                    } else {
                        outputRejected++;
                        String frameKind = text(metadata, AuditJson.FRAME_KIND);
                        if (AuditJson.FRAME_KIND_ERROR.equals(frameKind)) {
                            outputRejectedErrors++;
                        } else if (AuditJson.FRAME_KIND_RESULT.equals(frameKind)) {
                            outputRejectedResults++;
                        }
                    }
                }
                return;
            }

            String phase = metadataText(metadata, AuditJson.AUDIT_PHASE, "auditPhase");
            boolean intent = "intent".equalsIgnoreCase(phase);
            boolean interrupt = "interrupt".equalsIgnoreCase(phase);
            String callId = metadataText(metadata, AuditJson.CALL_ID, "callId");
            String rpcId = metadataText(metadata, AuditJson.RPC_ID, "rpcId");
            if (callId.isEmpty()) {
                callId = text(node, AuditJson.EVENT_ID);
            }
            if (intent && !rpcId.isEmpty()) {
                intentRpcIds.put(callId, rpcId);
            }
            if (interrupt) {
                //  超时/中断证据保留独立指标，但不冒充 result：迟到真实结果才是唯一一次调用。
                interruptedCallIds.add(callId);
                if (!rpcId.isEmpty()) {
                    interruptedRpcIds.add(rpcId);
                }
                if (action == GovernanceAction.TIMEOUT) {
                    timedOut++;
                    countDecision(GovernanceAction.TIMEOUT);
                    tools.computeIfAbsent(tool, toolName -> new ToolAcc()).timedOut++;
                }
                return;
            }
            if (intent) {
                intentCallIds.add(callId);
            } else {
                //  无 phase 的旧事件与 result 一样按一次已观测到的调用处理。
                resultCallIds.add(callId);
            }
            if (intent) {
                //  intent 只是执行前承诺；风险/来源/主体也只在配对的 result 上结算一次，
                //  否则一次调用会在报告里被读成两倍的风险面。
                return;
            }
            risks.merge(orUnknown(text(node, AuditJson.RISK), "UNKNOWN"), 1L, Long::sum);
            sources.merge(orUnknown(text(node, AuditJson.SOURCE)), 1L, Long::sum);
            principals.merge(orUnknown(text(node, AuditJson.PRINCIPAL)), 1L, Long::sum);
            countDecision(action);

            int argumentBytes = node.path(AuditJson.ARGUMENT_BYTES).asInt(0);
            int resultBytes = node.path(AuditJson.RESULT_BYTES).asInt(0);
            long duration = node.path(AuditJson.DURATION_MILLIS).asLong(0L);
            totalArgumentBytes += argumentBytes;
            totalResultBytes += resultBytes;
            totalDurationMillis += duration;
            maxDurationMillis = Math.max(maxDurationMillis, duration);

            boolean ok = node.path(AuditJson.SUCCEEDED).asBoolean(false);
            ToolAcc toolAcc = tools.computeIfAbsent(tool, toolName -> new ToolAcc());
            toolAcc.calls++;
            if (action == GovernanceAction.ALLOW) {
                executed++;
                if (ok) {
                    succeeded++;
                    toolAcc.succeeded++;
                } else {
                    failed++;
                    toolAcc.failed++;
                }
            } else if (action == GovernanceAction.TIMEOUT) {
                timedOut++;
                toolAcc.timedOut++;
            } else {
                toolAcc.notExecuted++;
            }
            if (action == GovernanceAction.ASK) {
                approvalRequested++;
            }
            if (action == GovernanceAction.ALLOW && !text(node, AuditJson.APPROVAL_ID).isEmpty()) {
                approvalUsed++;
            }

            String failureReason = text(node, AuditJson.FAILURE_REASON);
            if (!failureReason.isEmpty()) {
                //  执行失败与"根本没执行"必须分账：否则 failureReasons 总数会超过 failed，
                //  报表读者会把治理拒绝当成工具故障率。
                if (action == GovernanceAction.ALLOW && !ok) {
                    failureReasons.merge(failureReason, 1L, Long::sum);
                } else if (action != GovernanceAction.ASK) {
                    denyReasons.merge(failureReason, 1L, Long::sum);
                }
            }
        }

        /**
         * 校验外部锚点：审计文件可以比锚点新（写审计后、更新锚点前崩溃），
         * 但不能比锚点短，也不能在锚点序号上给出不同的 hash / keyId。
         */
        void verifyAnchor(AuditChain.Anchor anchor) {
            if (anchor == null) {
                return;
            }
            if (!anchor.valid() || maxChainSeq < anchor.seq()) {
                //  锚点自身无效，或审计文件比锚点短：这才是"文件被动过"的形状。
                chainFailures++;
                return;
            }
            if (!anchorSeen) {
                //  锚点序号落在留档窗口之外。轮转把它淘汰了，就是"无法交叉验证"——
                //  以前一律判脏，于是"审计写得足够久"这件事本身会变成告警，链明明是好的。
                anchorUnverifiable = true;
                if (!rotated) {
                    //  没轮转却看不到该序号：记录被删或被截断，仍按破损处理。
                    chainFailures++;
                }
                return;
            }
            if (!anchorMatched) {
                chainFailures++;
                return;
            }
            if (chainFailures == 0L && anchor.hasStart()
                    && !anchor.startMatches(firstChainTail)) {
                chainFailures++;
            }
        }

        /** 无法解析但有链字段：既是畸形行，也是链破损；能读出序号就据此重同步。 */
        private void markChainBreak(ChainCursor cursor, AuditChain.Tail tail, boolean keyPresent) {
            if (keyPresent && tail.chained()) {
                chainFailures++;
                resync(cursor, tail);
            }
        }

        /** 出错行之后的记录仍可独立校验；不让一处破损把后续所有行都算成失败。 */
        private static void resync(ChainCursor cursor, AuditChain.Tail tail) {
            if (tail.chained()) {
                cursor.nextSeq = tail.seq() + 1L;
                cursor.prev = tail.hash();
                cursor.seen = true;
            }
        }

        private static JsonNode parse(String line) {
            try {
                JsonNode node = MAPPER.readTree(line);
                return node != null && node.isObject() ? node : null;
            } catch (JsonProcessingException e) {
                return null;
            }
        }

        private static GovernanceAction parseAction(String value) {
            for (GovernanceAction action : GovernanceAction.values()) {
                if (action.name().equals(value)) {
                    return action;
                }
            }
            return null;
        }

        private static String text(JsonNode node, String field) {
            JsonNode value = node.get(field);
            return value == null || value.isNull() ? "" : value.asText("").trim();
        }

        /** metadata 键同时兼容落盘后的小写形式和直接构造事件时的驼峰形式。 */
        private static String metadataText(JsonNode metadata, String... fields) {
            for (String field : fields) {
                String value = text(metadata, field);
                if (!value.isEmpty()) {
                    return value;
                }
            }
            return "";
        }

        /** metadata 里的计数字段；缺失或畸形按 0 处理，不让一条脏行带偏整份报告。 */
        private static long metadataLong(JsonNode metadata, String field) {
            String value = text(metadata, field);
            if (value.isEmpty()) {
                return 0L;
            }
            try {
                return Long.parseLong(value);
            } catch (NumberFormatException e) {
                return 0L;
            }
        }

        /** 与启动侧同一口径取 browserWrite 策略值；键名兼容脱敏后的小写形式。 */
        private static String policyChange(JsonNode node) {
            if (!GovernanceAction.POLICY_CHANGE.name().equals(text(node, AuditJson.DECISION))) {
                return null;
            }
            JsonNode metadata = node.path(AuditJson.METADATA);
            String policy = text(metadata, "browserwritepolicy");
            return policy.isEmpty() ? text(metadata, "browserWritePolicy") : policy;
        }

        private static String orUnknown(String value) {
            return orUnknown(value, UNKNOWN);
        }

        private static String orUnknown(String value, String fallback) {
            return value.isEmpty() ? fallback : value;
        }
    }

    /** 一次读取内的链游标；旧格式文件不推进它，第一条链记录按自身位置自举。 */
    private static final class ChainCursor {
        private Long nextSeq;
        private String prev = AuditChain.GENESIS;
        private boolean seen;

        /** 是否已经越过 legacy 前缀；这是唯一的链迁移边界。 */
        boolean chainStarted() {
            return seen;
        }
    }

    /** 单个工具的累加器，冻结为 {@link ToolCounts}。 */
    private static final class ToolAcc {
        private long calls;
        private long succeeded;
        private long failed;
        private long notExecuted;
        private long timedOut;

        ToolCounts freeze() {
            return new ToolCounts(calls, succeeded, failed, notExecuted, timedOut);
        }
    }
}
