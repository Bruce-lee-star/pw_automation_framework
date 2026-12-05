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
 *   <li>因此 {@code succeeded + failed == executed}，{@code failed} 仅统计"放行了但执行报错"；
 *       {@code TIMEOUT}（结果未知）既不计入 {@code failed}，也不计入"未执行"，单列 {@code timedOut}。</li>
 *   <li>{@code approvalRequested} 统计需要审批（{@code ASK}）的事件；{@code approvalUsed} 统计
 *       <b>携带 approvalId 的 ALLOW 事件</b>，即一次性授权真正被消费的次数。两者之差 = 签发了但没用上的审批。</li>
 *   <li>畸形行（JSON 解析失败 / 非对象 / 缺 tool / decision 取值未知）不猜、不归入任何桶，只计数：
 *       读侧把未知取值"猜"成 DENY 或 ALLOW 都会让报告撒谎。</li>
 *   <li>失败/拒绝原因<b>不含</b> {@code ASK} 事件：待审批不是失败，其原因是固定提示语，
 *       计入会把真正的失败挤出 TOP N。</li>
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
            GovernanceAction.TIMEOUT.name());
    private static final List<String> RISK_ORDER = List.of(
            ToolRisk.LOW.name(), ToolRisk.MEDIUM.name(), ToolRisk.HIGH.name(), ToolRisk.CRITICAL.name());
    private static final List<String> SOURCE_ORDER = List.of("local-cli", "browser-host", "page");

    private final long totalEvents;
    private final long malformedLines;
    private final long blankLines;
    private final long firstTimestampMillis;
    private final long lastTimestampMillis;
    private final int sessionCount;
    private final Map<String, Long> decisions;
    private final Map<String, Long> risks;
    private final Map<String, Long> sources;
    private final Map<String, Long> principals;
    private final Map<String, ToolCounts> tools;
    private final Map<String, Long> failureReasons;
    private final long executed;
    private final long succeeded;
    private final long failed;
    private final long timedOut;
    private final long approvalRequested;
    private final long approvalUsed;
    private final long totalArgumentBytes;
    private final long totalResultBytes;
    private final long totalDurationMillis;
    private final long maxDurationMillis;

    private AuditSummary(Accumulator acc) {
        this.totalEvents = acc.totalEvents;
        this.malformedLines = acc.malformedLines;
        this.blankLines = acc.blankLines;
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
        this.executed = acc.executed;
        this.succeeded = acc.succeeded;
        this.failed = acc.failed;
        this.timedOut = acc.timedOut;
        this.approvalRequested = acc.approvalRequested;
        this.approvalUsed = acc.approvalUsed;
        this.totalArgumentBytes = acc.totalArgumentBytes;
        this.totalResultBytes = acc.totalResultBytes;
        this.totalDurationMillis = acc.totalDurationMillis;
        this.maxDurationMillis = acc.maxDurationMillis;
    }

    /**
     * 读取并汇总审计文件。
     *
     * @throws IOException 文件不存在 / 不可读——读不到就报错，绝不返回"0 事件"的假报告
     */
    public static AuditSummary read(Path file) throws IOException {
        Objects.requireNonNull(file, "audit file");
        Accumulator acc = new Accumulator();
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            boolean first = true;
            String line;
            while ((line = reader.readLine()) != null) {
                if (first) {
                    line = stripBom(line);
                    first = false;
                }
                acc.accept(line);
            }
        }
        return new AuditSummary(acc);
    }

    /** 合法事件条数（畸形行与空行不计入）。 */
    public long totalEvents() {
        return totalEvents;
    }

    /** 畸形行条数：报告仍然生成，但调用方必须把它当成"数据面破损"处理。 */
    public long malformedLines() {
        return malformedLines;
    }

    /** 空行条数（不算畸形：没有承载记录，只是排版噪声）。 */
    public long blankLines() {
        return blankLines;
    }

    /** 文件整体是否可信（无畸形行）；false 时 CLI 以非 0 退出码提示人工核查。 */
    public boolean clean() {
        return malformedLines == 0L;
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

    /** 失败原因（含拒绝原因）明细计数，未截断；不含 ASK 的固定提示语。返回只读副本。 */
    public Map<String, Long> failureReasons() {
        return copy(failureReasons);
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

    /** 需要审批（ASK）的次数，即签发的审批数。 */
    public long approvalRequested() {
        return approvalRequested;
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
        events.put("sessions", sessionCount);
        events.put("clean", clean());

        ObjectNode outcomes = root.putObject("outcomes");
        outcomes.put("executed", executed);
        outcomes.put("succeeded", succeeded);
        outcomes.put("failed", failed);
        outcomes.put("timedOut", timedOut);
        outcomes.put("approvalRequested", approvalRequested);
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
        List<Map.Entry<String, Long>> rows = new ArrayList<>(failureReasons.entrySet());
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
        private long firstTimestampMillis = Long.MAX_VALUE;
        private long lastTimestampMillis = Long.MIN_VALUE;
        private final Set<String> sessions = new HashSet<>();
        private final Map<String, Long> decisions = new LinkedHashMap<>();
        private final Map<String, Long> risks = new LinkedHashMap<>();
        private final Map<String, Long> sources = new LinkedHashMap<>();
        private final Map<String, Long> principals = new LinkedHashMap<>();
        private final Map<String, ToolAcc> tools = new LinkedHashMap<>();
        private final Map<String, Long> failureReasons = new LinkedHashMap<>();
        private long executed;
        private long succeeded;
        private long failed;
        private long timedOut;
        private long approvalRequested;
        private long approvalUsed;
        private long totalArgumentBytes;
        private long totalResultBytes;
        private long totalDurationMillis;
        private long maxDurationMillis;

        void accept(String line) {
            if (line.isBlank()) {
                blankLines++;
                return;
            }
            if (line.length() > MAX_LINE_CHARS) {
                malformedLines++;
                return;
            }
            JsonNode node = parse(line);
            if (node == null) {
                malformedLines++;
                return;
            }
            String tool = text(node, AuditJson.TOOL);
            String decision = text(node, AuditJson.DECISION);
            GovernanceAction action = parseAction(decision);
            if (tool.isEmpty() || action == null) {
                malformedLines++;
                return;
            }

            totalEvents++;
            decisions.merge(action.name(), 1L, Long::sum);
            risks.merge(orUnknown(text(node, AuditJson.RISK), "UNKNOWN"), 1L, Long::sum);
            sources.merge(orUnknown(text(node, AuditJson.SOURCE)), 1L, Long::sum);
            principals.merge(orUnknown(text(node, AuditJson.PRINCIPAL)), 1L, Long::sum);
            String sessionId = text(node, AuditJson.SESSION_ID);
            if (!sessionId.isEmpty()) {
                sessions.add(sessionId);
            }

            long timestamp = node.path(AuditJson.TIMESTAMP_MILLIS).asLong(0L);
            if (timestamp > 0L) {
                firstTimestampMillis = Math.min(firstTimestampMillis, timestamp);
                lastTimestampMillis = Math.max(lastTimestampMillis, timestamp);
            }

            int argumentBytes = node.path(AuditJson.ARGUMENT_BYTES).asInt(0);
            int resultBytes = node.path(AuditJson.RESULT_BYTES).asInt(0);
            long duration = node.path(AuditJson.DURATION_MILLIS).asLong(0L);
            totalArgumentBytes += argumentBytes;
            totalResultBytes += resultBytes;
            totalDurationMillis += duration;
            maxDurationMillis = Math.max(maxDurationMillis, duration);

            boolean ok = node.path(AuditJson.SUCCEEDED).asBoolean(false);
            ToolAcc toolAcc = tools.computeIfAbsent(tool, key -> new ToolAcc());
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
            if (action != GovernanceAction.ASK && !failureReason.isEmpty()) {
                failureReasons.merge(failureReason, 1L, Long::sum);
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

        private static String orUnknown(String value) {
            return orUnknown(value, UNKNOWN);
        }

        private static String orUnknown(String value, String fallback) {
            return value.isEmpty() ? fallback : value;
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
