package com.hsbc.cmb.hk.dbb.automation.framework.report.migration;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 字段级 API 比对结果的唯一分类口径，供 migration-report / class / case / index / email 共用。
 *
 * <p>精确值口径：报告只展示 Mismatch / Missing field / Extra field / Ignored fields 四类差异，
 * 不展示 Match，也不存在内置 Dynamic 或 Incomplete 中间态。只有用户策略显式声明不参与对比的字段
 * 才归 {@code IGNORED}，报告只列字段名与来源，不展示值差异；证据缺失等异常一律判 FAIL。
 * {@code EQUAL} 仅保留为内部无差异判定，不进入展示分类。</p>
 */
public final class MigrationDiffTaxonomy {

    public static final String EQUAL = "EQUAL";
    public static final String BLOCKED = "BLOCKED";
    public static final String MISMATCH = "BLOCKING";
    public static final String MISSING = "MISSING";
    public static final String EXTRA = "EXTRA";
    public static final String IGNORED = "IGNORED";

    /** 报告固定的四类展示顺序：不展示 Match。 */
    public static final List<String> ORDER = List.of(
            MISMATCH, MISSING, EXTRA, IGNORED);

    /**
     * 饼图与分类表口径：只含实际参与比对的三类差异。
     * Ignored fields 是用户策略排除项，不进饼图分母、不稀释真实差异占比。
     */
    public static final List<String> COMPARISON_ORDER = List.of(
            MISMATCH, MISSING, EXTRA);

    private MigrationDiffTaxonomy() {
    }

    public static String label(String status) {
        return switch (status == null ? "" : status) {
            case MISMATCH -> "Mismatch";
            case MISSING -> "Missing field";
            case EXTRA -> "Extra field";
            case IGNORED -> "Ignored fields";
            default -> "Match";
        };
    }

    public static String definition(String status) {
        return switch (status == null ? "" : status) {
            case EQUAL -> "Same path and value in both rounds";
            case MISMATCH -> "Same path, different value";
            case MISSING -> "Present in baseline, absent in candidate";
            case EXTRA -> "Absent in baseline, present in candidate";
            case IGNORED -> "Excluded from comparison by user policy";
            default -> "Same path and value in both rounds";
        };
    }

    public static String color(String status) {
        return switch (status == null ? "" : status) {
            case EQUAL -> "#16a34a";
            case MISMATCH -> "#dc2626";
            case MISSING -> "#ea580c";
            case EXTRA -> "#7c3aed";
            case IGNORED -> "#94a3b8";
            default -> "#16a34a";
        };
    }

    /** 单条差异的语义分类：仅用户显式忽略（IGNORE）或全局忽略名单才归 IGNORED。 */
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
        return MISMATCH;
    }

    /**
     * 无差异条目的分类：BLOCKED 是门禁资格态，不参与字段级比对；
     * 其余非 EQUAL（含未知 verdict）按 FAIL 处理，比对完成且两侧齐全才为 Match。
     */
    public static String ofNoDiff(String verdict, boolean hasBaseline,
                                  boolean hasCandidate, boolean compare) {
        if (BLOCKED.equals(verdict)) {
            return BLOCKED;
        }
        if (!compare || !EQUAL.equals(verdict) || !hasBaseline || !hasCandidate) {
            return MISMATCH;
        }
        return EQUAL;
    }

    /**
     * 从 migration-report.json 聚合字段级分类计数与展示行。
     * 未知 verdict 的 API 调用按 FAIL 计入（fail-closed），不产生 Incomplete 分类。
     */
    public static Map<String, Object> breakdown(JsonNode report) {
        Map<String, Integer> countsByCode = new LinkedHashMap<>();
        for (String code : ORDER) {
            countsByCode.put(code, 0);
        }
        Map<String, Map<String, Object>> ignoredFields = new LinkedHashMap<>();
        JsonNode apis = report == null ? null : report.path("apis");
        if (apis != null && apis.isArray()) {
            for (JsonNode api : apis) {
                String verdict = api.path("verdict").asText("");
                JsonNode diffs = api.path("diffs");
                if (!diffs.isArray() || diffs.isEmpty()) {
                    String status = ofNoDiff(verdict,
                            api.path("hasBaseline").asBoolean(true),
                            api.path("hasCandidate").asBoolean(true), true);
                    if (!BLOCKED.equals(status)) {
                        countsByCode.merge(status, 1, Integer::sum);
                    }
                    continue;
                }
                for (JsonNode diff : diffs) {
                    String status = ofDiff(diff.path("level").asText(""),
                            diff.path("type").asText(""),
                            diff.path("diffClass").asText(""),
                            diff.path("hardFail").asBoolean(false), verdict);
                    countsByCode.merge(status, 1, Integer::sum);
                    if (IGNORED.equals(status)) {
                        String path = diff.path("path").asText("");
                        if (!path.isEmpty()) {
                            ignoredFields.computeIfAbsent(path, p -> {
                                Map<String, Object> field = new LinkedHashMap<>();
                                field.put("path", p);
                                field.put("source", diff.path("policySource").asText(""));
                                return field;
                            });
                        }
                    }
                }
            }
        }
        return breakdown(countsByCode, new ArrayList<>(ignoredFields.values()));
    }

    /** 由逐类计数构造 index / email 共用的分类展示模型。 */
    public static Map<String, Object> breakdown(Map<String, Integer> countsByCode) {
        return breakdown(countsByCode, List.of());
    }

    private static Map<String, Object> breakdown(Map<String, Integer> countsByCode,
                                                 List<Map<String, Object>> ignoredFields) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (String code : ORDER) {
            out.put(keyOf(code), countsByCode.getOrDefault(code, 0));
        }
        int total = 0;
        List<Map<String, Object>> rows = new ArrayList<>();
        for (String code : COMPARISON_ORDER) {
            int count = countsByCode.getOrDefault(code, 0);
            total += count;
            String key = keyOf(code);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("code", code);
            row.put("key", key);
            row.put("label", label(code));
            row.put("definition", definition(code));
            row.put("color", color(code));
            row.put("count", count);
            rows.add(row);
        }
        for (Map<String, Object> row : rows) {
            int count = (Integer) row.get("count");
            row.put("pct", total == 0 ? 0 : (int) Math.round(count * 100.0 / total));
        }
        out.put("total", total);
        out.put("differences", total);
        out.put("ignoredFields", ignoredFields);
        out.put("rows", rows);
        return out;
    }

    private static String keyOf(String code) {
        return switch (code) {
            case EQUAL -> "match";
            case MISMATCH -> "mismatch";
            case MISSING -> "missing";
            case EXTRA -> "extra";
            default -> "ignored";
        };
    }
}
