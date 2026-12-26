package com.hsbc.cmb.hk.dbb.automation.framework.report.migration;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 字段级 API 比对结果的唯一分类口径，供 migration-report / class / case / index / email 共用。
 *
 * <p>内部状态码沿用历史值（{@code BLOCKING}/{@code VOLATILE}/{@code INCONCLUSIVE} 等），
 * 保证既有 HTML 数据属性与筛选契约不变；页面可见文案与定义统一由本类给出：</p>
 * <ul>
 *   <li>Match：同路径且值一致；</li>
 *   <li>Mismatch：同路径字段值不一致（不把缺失/多出字段混入）；</li>
 *   <li>Missing field：基线存在、候选缺失；</li>
 *   <li>Extra field：基线不存在、候选多出；</li>
 *   <li>Dynamic：易变/警告级差异（如时间戳、Date 头）；</li>
 *   <li>Ignored：命中忽略策略；</li>
 *   <li>Incomplete：证据不足，无法判定。</li>
 * </ul>
 *
 * <p>分类只看差异自身的 level / type / diffClass / hardFail，不由所属 API 调用的 verdict 覆盖：
 * 一个 FAIL 调用里的 WARN 易变差异仍归 Dynamic，而不是 Mismatch。</p>
 */
public final class MigrationDiffTaxonomy {

    public static final String EQUAL = "EQUAL";
    public static final String MISMATCH = "BLOCKING";
    public static final String MISSING = "MISSING";
    public static final String EXTRA = "EXTRA";
    public static final String DYNAMIC = "VOLATILE";
    public static final String IGNORED = "IGNORED";
    public static final String INCONCLUSIVE = "INCONCLUSIVE";

    /** 固定的展示顺序：一致 → 实质差异 → 动态/忽略 → 证据不足。 */
    public static final List<String> ORDER = List.of(
            EQUAL, MISMATCH, MISSING, EXTRA, DYNAMIC, IGNORED, INCONCLUSIVE);

    private MigrationDiffTaxonomy() {
    }

    public static String label(String status) {
        return switch (status == null ? "" : status) {
            case MISMATCH -> "Mismatch";
            case MISSING -> "Missing field";
            case EXTRA -> "Extra field";
            case DYNAMIC -> "Dynamic";
            case IGNORED -> "Ignored";
            case INCONCLUSIVE -> "Incomplete";
            default -> "Match";
        };
    }

    public static String definition(String status) {
        return switch (status == null ? "" : status) {
            case EQUAL -> "Same path and value in both rounds";
            case MISMATCH -> "Same path, different value";
            case MISSING -> "Present in baseline, absent in candidate";
            case EXTRA -> "Absent in baseline, present in candidate";
            case DYNAMIC -> "Volatile or warning-level value difference";
            case IGNORED -> "Excluded by configured ignore policy";
            case INCONCLUSIVE -> "Insufficient evidence to compare";
            default -> "Same path and value in both rounds";
        };
    }

    public static String color(String status) {
        return switch (status == null ? "" : status) {
            case EQUAL -> "#16a34a";
            case MISMATCH -> "#dc2626";
            case MISSING -> "#ea580c";
            case EXTRA -> "#d97706";
            case DYNAMIC -> "#0ea5e9";
            case IGNORED -> "#94a3b8";
            case INCONCLUSIVE -> "#8b5cf6";
            default -> "#16a34a";
        };
    }

    /** 单条差异的语义分类：缺失/多出优先于值不一致，忽略优先于全部差异。 */
    public static String ofDiff(String level, String type, String diffClass,
                                boolean hardFail, String verdict) {
        if ("IGNORE".equals(level)) {
            return IGNORED;
        }
        if ("FIELD_MISSING".equals(type) || "API_MISSING".equals(type)) {
            return MISSING;
        }
        if ("FIELD_EXTRA".equals(type) || "API_EXTRA".equals(type)) {
            return EXTRA;
        }
        if ("ERROR".equals(level) || hardFail) {
            return MISMATCH;
        }
        if ("WARN".equals(level) || "VOLATILE".equals(diffClass)) {
            return DYNAMIC;
        }
        return "INCONCLUSIVE".equals(verdict) ? INCONCLUSIVE : MISMATCH;
    }

    /** 无差异条目的分类：非比对模式或证据缺失时为 Incomplete，否则为 Match。 */
    public static String ofNoDiff(String verdict, boolean hasBaseline,
                                  boolean hasCandidate, boolean compare) {
        if (!compare || "INCONCLUSIVE".equals(verdict) || !hasBaseline || !hasCandidate) {
            return INCONCLUSIVE;
        }
        return EQUAL;
    }

    /**
     * 从 migration-report.json 聚合字段级分类计数与展示行。
     * 未知 verdict 的 API 调用不参与统计（fail-closed），与 Comparison result 饼图口径一致。
     */
    public static Map<String, Object> breakdown(JsonNode report) {
        Map<String, Integer> countsByCode = new LinkedHashMap<>();
        for (String code : ORDER) {
            countsByCode.put(code, 0);
        }
        JsonNode apis = report == null ? null : report.path("apis");
        if (apis != null && apis.isArray()) {
            for (JsonNode api : apis) {
                String verdict = api.path("verdict").asText("");
                if (!isKnownVerdict(verdict)) {
                    continue;
                }
                JsonNode diffs = api.path("diffs");
                if (!diffs.isArray() || diffs.isEmpty()) {
                    String status = ofNoDiff(verdict,
                            api.path("hasBaseline").asBoolean(true),
                            api.path("hasCandidate").asBoolean(true), true);
                    countsByCode.merge(status, 1, Integer::sum);
                    continue;
                }
                for (JsonNode diff : diffs) {
                    String status = ofDiff(diff.path("level").asText(""),
                            diff.path("type").asText(""),
                            diff.path("diffClass").asText(""),
                            diff.path("hardFail").asBoolean(false), verdict);
                    countsByCode.merge(status, 1, Integer::sum);
                }
            }
        }
        return breakdown(countsByCode);
    }

    /** 由逐类计数构造 index / email 共用的分类展示模型。 */
    public static Map<String, Object> breakdown(Map<String, Integer> countsByCode) {
        Map<String, Object> out = new LinkedHashMap<>();
        int[] counts = new int[ORDER.size()];
        int total = 0;
        for (int i = 0; i < ORDER.size(); i++) {
            counts[i] = countsByCode.getOrDefault(ORDER.get(i), 0);
            total += counts[i];
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        for (int i = 0; i < ORDER.size(); i++) {
            String code = ORDER.get(i);
            String key = keyOf(code);
            out.put(key, counts[i]);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("code", code);
            row.put("key", key);
            row.put("label", label(code));
            row.put("definition", definition(code));
            row.put("color", color(code));
            row.put("count", counts[i]);
            row.put("pct", total == 0 ? 0 : (int) Math.round(counts[i] * 100.0 / total));
            rows.add(row);
        }
        out.put("total", total);
        out.put("differences", counts[ORDER.indexOf(MISMATCH)]
                + counts[ORDER.indexOf(MISSING)] + counts[ORDER.indexOf(EXTRA)]);
        out.put("rows", rows);
        return out;
    }

    private static boolean isKnownVerdict(String verdict) {
        return "EQUAL".equals(verdict) || "PASS_WITH_WARN".equals(verdict)
                || "FAIL".equals(verdict) || "INCONCLUSIVE".equals(verdict);
    }

    private static String keyOf(String code) {
        return switch (code) {
            case EQUAL -> "match";
            case MISMATCH -> "mismatch";
            case MISSING -> "missing";
            case EXTRA -> "extra";
            case DYNAMIC -> "dynamic";
            case IGNORED -> "ignored";
            default -> "incomplete";
        };
    }
}
