package com.hsbc.cmb.hk.dbb.automation.framework.common.reporting;

import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/**
 * 代码内声明的 per-API 比对策略。
 *
 * <p>配置文件承载跨 API 的通用噪音；本对象承载 order number、transaction number、
 * 运行时随机请求头等 API / 调用特有的动态值。对象不可变，所有工厂方法返回新实例。</p>
 */
public final class ApiComparisonPolicy {

    private static final ApiComparisonPolicy EMPTY = new ApiComparisonPolicy(
            Set.of(), Set.of(), Set.of(), Set.of(), Map.of(), Set.of(), Set.of());

    private final Set<String> ignoreFields;
    private final Set<String> ignorePaths;
    private final Set<String> volatileFields;
    private final Set<String> ignoredHeaders;
    private final Map<ValuePattern, Set<String>> headerValuePatterns;
    private final Set<String> redactFields;
    private final Set<String> redactPaths;

    private ApiComparisonPolicy(Set<String> ignoreFields, Set<String> ignorePaths,
                                Set<String> volatileFields, Set<String> ignoredHeaders,
                                Map<ValuePattern, Set<String>> headerValuePatterns,
                                Set<String> redactFields, Set<String> redactPaths) {
        this.ignoreFields = ignoreFields;
        this.ignorePaths = ignorePaths;
        this.volatileFields = volatileFields;
        this.ignoredHeaders = ignoredHeaders;
        this.headerValuePatterns = headerValuePatterns;
        this.redactFields = redactFields;
        this.redactPaths = redactPaths;
    }

    public static ApiComparisonPolicy empty() {
        return EMPTY;
    }

    public ApiComparisonPolicy ignoreFields(String... fields) {
        return new ApiComparisonPolicy(merge(ignoreFields, fields), ignorePaths,
                volatileFields, ignoredHeaders, headerValuePatterns, redactFields, redactPaths);
    }

    public ApiComparisonPolicy ignorePaths(String... paths) {
        return new ApiComparisonPolicy(ignoreFields, merge(ignorePaths, paths),
                volatileFields, ignoredHeaders, headerValuePatterns, redactFields, redactPaths);
    }

    public ApiComparisonPolicy volatileFields(String... fields) {
        return new ApiComparisonPolicy(ignoreFields, ignorePaths,
                merge(volatileFields, fields), ignoredHeaders, headerValuePatterns, redactFields, redactPaths);
    }

    public ApiComparisonPolicy ignoreRequestHeaders(String... headers) {
        return new ApiComparisonPolicy(ignoreFields, ignorePaths, volatileFields,
                merge(ignoredHeaders, headers), headerValuePatterns, redactFields, redactPaths);
    }

    /** 代码级脱敏字段：裸字段名匹配任意层级字段，证据落盘前值替换为掩码。 */
    public ApiComparisonPolicy redactFields(String... fields) {
        return new ApiComparisonPolicy(ignoreFields, ignorePaths, volatileFields, ignoredHeaders,
                headerValuePatterns, merge(redactFields, fields), redactPaths);
    }

    /** 代码级脱敏路径：支持 request.body./response.body./request.headers. 等作用域前缀。 */
    public ApiComparisonPolicy redactPaths(String... paths) {
        return new ApiComparisonPolicy(ignoreFields, ignorePaths, volatileFields, ignoredHeaders,
                headerValuePatterns, redactFields, merge(redactPaths, paths));
    }

    public ApiComparisonPolicy normalizeRequestHeaderValues(ValuePattern pattern, String... headers) {
        Objects.requireNonNull(pattern, "pattern");
        Map<ValuePattern, Set<String>> next = new LinkedHashMap<>(headerValuePatterns);
        next.put(pattern, merge(next.getOrDefault(pattern, Set.of()), headers));
        return new ApiComparisonPolicy(ignoreFields, ignorePaths, volatileFields, ignoredHeaders, next,
                redactFields, redactPaths);
    }

    public Set<String> ignoreFields() {
        return copySet(ignoreFields);
    }

    public Set<String> ignorePaths() {
        return copySet(ignorePaths);
    }

    public Set<String> volatileFields() {
        return copySet(volatileFields);
    }

    public Set<String> ignoredHeaders() {
        return copySet(ignoredHeaders);
    }

    /** 不可变映射；键为值形态，值为需要按该形态归一的 header 名集合。 */
    public Map<ValuePattern, Set<String>> headerValuePatterns() {
        Map<ValuePattern, Set<String>> copy = new LinkedHashMap<>();
        for (Map.Entry<ValuePattern, Set<String>> entry : headerValuePatterns.entrySet()) {
            copy.put(entry.getKey(), copySet(entry.getValue()));
        }
        return Collections.unmodifiableMap(copy);
    }

    public Set<String> redactFields() {
        return copySet(redactFields);
    }

    public Set<String> redactPaths() {
        return copySet(redactPaths);
    }

    private static Set<String> copySet(Set<String> source) {
        if (source == null || source.isEmpty()) {
            return Set.of();
        }
        return Collections.unmodifiableSet(new TreeSet<>(source));
    }

    public boolean ignoresField(String path) {
        return path != null && ignoreFields.contains(leaf(path));
    }

    public boolean ignoresHeader(String header) {
        return header != null && ignoredHeaders.contains(header.toLowerCase(Locale.ROOT));
    }

    public boolean isVolatileField(String path) {
        return path != null && volatileFields.contains(leaf(path));
    }

    /**
     * 若 header 名与值形态都命中，返回归一标记；否则返回原值。
     *
     * <p>只在两侧 header 都存在时由比较器调用；缺失/多余 header 不走归一。</p>
     */
    public String normalizeHeaderValue(String header, String value) {
        if (header == null || value == null) {
            return value;
        }
        for (Map.Entry<ValuePattern, Set<String>> entry : headerValuePatterns.entrySet()) {
            Set<String> headers = entry.getValue();
            if (headers.contains(header.toLowerCase(Locale.ROOT)) && entry.getKey().matches(value)) {
                return "<" + entry.getKey().token().toLowerCase(Locale.ROOT) + ">";
            }
        }
        return value;
    }

    public boolean isEmpty() {
        return ignoreFields.isEmpty() && ignorePaths.isEmpty() && volatileFields.isEmpty()
                && ignoredHeaders.isEmpty() && headerValuePatterns.isEmpty()
                && redactFields.isEmpty() && redactPaths.isEmpty();
    }

    private static Set<String> merge(Set<String> source, String... additions) {
        if (additions == null || additions.length == 0) {
            return source;
        }
        TreeSet<String> out = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        out.addAll(source);
        for (String item : additions) {
            if (item != null && !item.isBlank()) {
                out.add(item.trim().toLowerCase(Locale.ROOT));
            }
        }
        return Collections.unmodifiableSet(out);
    }

    static Set<String> mergeForSnapshot(Collection<String> source) {
        TreeSet<String> out = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        if (source != null) {
            for (String item : source) {
                if (item != null && !item.isBlank()) {
                    out.add(item.trim().toLowerCase(Locale.ROOT));
                }
            }
        }
        return Collections.unmodifiableSet(out);
    }

    /** 供快照反序列化使用；返回不可变策略。 */
    public static ApiComparisonPolicy fromParts(Collection<String> ignoreFields,
                                                 Collection<String> ignorePaths,
                                                 Collection<String> volatileFields,
                                                 Collection<String> ignoredHeaders,
                                                 Map<ValuePattern, Collection<String>> headerValuePatterns) {
        return fromParts(ignoreFields, ignorePaths, volatileFields, ignoredHeaders, headerValuePatterns,
                List.of(), List.of());
    }

    /** 含代码级脱敏字段/路径的反序列化入口。 */
    public static ApiComparisonPolicy fromParts(Collection<String> ignoreFields,
                                                 Collection<String> ignorePaths,
                                                 Collection<String> volatileFields,
                                                 Collection<String> ignoredHeaders,
                                                 Map<ValuePattern, Collection<String>> headerValuePatterns,
                                                 Collection<String> redactFields,
                                                 Collection<String> redactPaths) {
        Map<ValuePattern, Set<String>> patterns = new LinkedHashMap<>();
        if (headerValuePatterns != null) {
            for (Map.Entry<ValuePattern, Collection<String>> entry : headerValuePatterns.entrySet()) {
                patterns.put(entry.getKey(), mergeForSnapshot(entry.getValue()));
            }
        }
        return new ApiComparisonPolicy(
                mergeForSnapshot(ignoreFields), mergeForSnapshot(ignorePaths),
                mergeForSnapshot(volatileFields), mergeForSnapshot(ignoredHeaders),
                Collections.unmodifiableMap(patterns),
                mergeForSnapshot(redactFields), mergeForSnapshot(redactPaths));
    }

    private static String leaf(String path) {
        int dot = path.lastIndexOf('.');
        String value = dot < 0 ? path : path.substring(dot + 1);
        int bracket = value.indexOf('[');
        return bracket < 0 ? value : value.substring(0, bracket);
    }

    /** 便于快照/报告展示稳定列表。 */
    public static List<String> sorted(Set<String> values) {
        return values == null ? List.of() : List.copyOf(new TreeSet<>(values));
    }
}
