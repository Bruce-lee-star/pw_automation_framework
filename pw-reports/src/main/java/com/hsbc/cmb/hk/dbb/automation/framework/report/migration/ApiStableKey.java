package com.hsbc.cmb.hk.dbb.automation.framework.report.migration;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 稳定键：跨轮配对同一 API 的键。
 *
 * <pre>
 * CASE_STEP: caseId | entityName | METHOD | basePath | endpoint | occurrenceIndex
 * API_ONLY : entityName | METHOD | basePath | endpoint        （occurrenceIndex 置 0，含 caseId 维度）
 * </pre>
 *
 * <p>{@code caseId} 是 v2 新增维度：同一实体在一个测试类里被多个用例调用时，仅靠
 * "实体 + 方法 + 路径 + 序号"会跨用例碰撞。带上 caseId 后，并行乱序也不会串味——同用例内的
 * {@code occurrenceIndex} 才是确定的。</p>
 *
 * <p>路径归一化把 {@code /users/1} 与 {@code /users/2} 折成同一 API（{@code /users/{param}}），
 * 否则按 id 取值不同的调用会被判成"只在一轮出现"。</p>
 */
public final class ApiStableKey {

    /** 纯数字段：资源 id。 */
    private static final Pattern NUMERIC_SEGMENT = Pattern.compile("\\d+");

    /** UUID 段：幂等键 / 关联号。 */
    private static final Pattern UUID_SEGMENT = Pattern.compile(
            "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

    /** 已有占位符（{@code {id}} / {@code :id} / {@code ${id}}）不重复归一。 */
    private static final Pattern PLACEHOLDER_SEGMENT = Pattern.compile("^(?:\\{.*}|:.*|\\$\\{.*})$");

    private ApiStableKey() {
    }

    /**
     * 按键模式计算稳定键。
     *
     * @param record 快照记录（JSON 对象）
     * @param apiOnly true = 不含 caseId 与序号（API 级多重集比较）
     */
    public static String of(JsonNode record, boolean apiOnly) {
        String entity = text(record, "entityName");
        String method = text(record, "method").toUpperCase(Locale.ROOT);
        String basePath = normalizePath(text(record, "basePath"));
        String endpoint = normalizePath(text(record, "endpoint"));
        String occurrence = apiOnly ? "0" : String.valueOf(record.path("occurrenceIndex").asInt(0));
        if (apiOnly) {
            return String.join("|", entity, method, basePath, endpoint, occurrence);
        }
        return String.join("|", text(record, "caseId"), entity, method, basePath, endpoint, occurrence);
    }

    /**
     * 路径归一化：去前后斜杠、压缩重复斜杠、数字段与 UUID 段替换为 {@code {param}}。
     *
     * @param path 原始路径；{@code null} 视为空串
     */
    public static String normalizePath(String path) {
        if (path == null || path.isBlank()) {
            return "";
        }
        String trimmed = path.trim().replaceAll("/{2,}", "/");
        String[] segments = trimmed.split("/");
        StringBuilder out = new StringBuilder();
        for (String segment : segments) {
            if (segment.isEmpty()) {
                continue;
            }
            out.append('/');
            if (PLACEHOLDER_SEGMENT.matcher(segment).matches()
                    || !(NUMERIC_SEGMENT.matcher(segment).matches()
                    || UUID_SEGMENT.matcher(segment).matches())) {
                out.append(segment);
            } else {
                out.append("{param}");
            }
        }
        return out.length() == 0 ? "/" : out.toString();
    }

    private static String text(JsonNode record, String field) {
        JsonNode node = record.get(field);
        return node == null || node.isNull() ? "" : node.asText("");
    }
}