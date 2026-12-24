package com.hsbc.cmb.hk.dbb.automation.framework.report.event;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.hsbc.cmb.hk.dbb.automation.framework.common.config.ApiCompareConfig;
import com.hsbc.cmb.hk.dbb.automation.framework.common.reporting.ApiComparisonPolicy;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * API 对比脱敏规则：合并公开配置 {@code api.compare.redact} 与代码级
 * {@link ApiComparisonPolicy#redactFields()} / {@link ApiComparisonPolicy#redactPaths()}。
 *
 * <p>支持条目形态：</p>
 * <ul>
 *   <li>裸字段名：{@code idCard}，匹配 JSON 任意层级字段及请求/响应参数同名键；</li>
 *   <li>JSON 路径：{@code customer.idCard}、{@code items[*].cardNo}，默认同时作用于请求与响应正文；</li>
 *   <li>作用域前缀：{@code request.body.}/{@code response.body.}、
 *       {@code request.headers.}/{@code response.headers.}、
 *       {@code query.}/{@code form.}/{@code path.}/{@code cookies.}/{@code response.cookies.}。</li>
 * </ul>
 */
final class ApiRedactionRules {

    static final ApiRedactionRules NONE = new ApiRedactionRules(List.of());

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String REDACTED = ScrubGate.MASK;

    private final Set<String> leafFields;
    private final List<BodyPathRule> bodyPaths;
    private final Set<String> requestHeaders;
    private final Set<String> responseHeaders;
    private final Set<String> queryParams;
    private final Set<String> formParams;
    private final Set<String> pathParams;
    private final Set<String> cookies;
    private final Set<String> responseCookies;

    private ApiRedactionRules(List<String> rawRules) {
        Set<String> leaves = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        List<BodyPathRule> paths = new ArrayList<>();
        Set<String> reqHeaders = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        Set<String> respHeaders = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        Set<String> queries = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        Set<String> forms = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        Set<String> pathKeys = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        Set<String> reqCookies = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        Set<String> respCookies = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        for (String item : rawRules) {
            if (item == null || item.isBlank()) {
                continue;
            }
            String raw = item.trim().toLowerCase(Locale.ROOT);
            if (raw.startsWith("request.body.")) {
                addBodyRule(paths, raw.substring("request.body.".length()), false);
            } else if (raw.startsWith("response.body.")) {
                addBodyRule(paths, raw.substring("response.body.".length()), true);
            } else if (raw.startsWith("request.headers.")) {
                addKey(reqHeaders, raw.substring("request.headers.".length()));
            } else if (raw.startsWith("response.headers.")) {
                addKey(respHeaders, raw.substring("response.headers.".length()));
            } else if (raw.startsWith("request.query.") || raw.startsWith("query.")) {
                addKey(queries, stripPrefix(raw, "request.query.", "query."));
            } else if (raw.startsWith("request.form.") || raw.startsWith("form.")) {
                addKey(forms, stripPrefix(raw, "request.form.", "form."));
            } else if (raw.startsWith("request.path.") || raw.startsWith("path.")) {
                addKey(pathKeys, stripPrefix(raw, "request.path.", "path."));
            } else if (raw.startsWith("response.cookies.")) {
                addKey(respCookies, raw.substring("response.cookies.".length()));
            } else if (raw.startsWith("request.cookies.") || raw.startsWith("cookies.")) {
                addKey(reqCookies, stripPrefix(raw, "request.cookies.", "cookies."));
            } else if (raw.contains(".") || raw.contains("[")) {
                addBodyRule(paths, raw, null);
            } else {
                leaves.add(raw);
            }
        }
        this.leafFields = Collections.unmodifiableSet(leaves);
        this.bodyPaths = List.copyOf(paths);
        this.requestHeaders = Collections.unmodifiableSet(reqHeaders);
        this.responseHeaders = Collections.unmodifiableSet(respHeaders);
        this.queryParams = Collections.unmodifiableSet(queries);
        this.formParams = Collections.unmodifiableSet(forms);
        this.pathParams = Collections.unmodifiableSet(pathKeys);
        this.cookies = Collections.unmodifiableSet(reqCookies);
        this.responseCookies = Collections.unmodifiableSet(respCookies);
    }

    /** 合并公开配置与单条证据携带的代码策略。 */
    static ApiRedactionRules forEvidence(ApiComparisonPolicy policy) {
        List<String> rules = new ArrayList<>(ApiCompareConfig.redactRules());
        if (policy != null) {
            rules.addAll(policy.redactFields());
            rules.addAll(policy.redactPaths());
        }
        return rules.isEmpty() ? NONE : new ApiRedactionRules(rules);
    }

    static ApiRedactionRules of(List<String> rawRules) {
        return rawRules == null || rawRules.isEmpty() ? NONE : new ApiRedactionRules(rawRules);
    }

    private static void addBodyRule(List<BodyPathRule> rules, String path, Boolean responseOnly) {
        if (path == null || path.isBlank()) {
            return;
        }
        rules.add(new BodyPathRule(path.trim(), responseOnly, toRegex(path.trim())));
    }

    private static void addKey(Set<String> target, String key) {
        if (key != null && !key.isBlank()) {
            target.add(key.trim());
        }
    }

    private static String stripPrefix(String raw, String preferred, String fallback) {
        if (raw.startsWith(preferred)) {
            return raw.substring(preferred.length());
        }
        return raw.substring(fallback.length());
    }

    boolean isEmpty() {
        return leafFields.isEmpty() && bodyPaths.isEmpty() && requestHeaders.isEmpty()
                && responseHeaders.isEmpty() && queryParams.isEmpty() && formParams.isEmpty()
                && pathParams.isEmpty() && cookies.isEmpty() && responseCookies.isEmpty();
    }

    boolean redactsHeader(String name, boolean response) {
        if (name == null) {
            return false;
        }
        String key = name.toLowerCase(Locale.ROOT);
        return leafFields.contains(key)
                || (response ? responseHeaders : requestHeaders).contains(key);
    }

    boolean redactsQuery(String name) {
        if (name == null) {
            return false;
        }
        String key = name.toLowerCase(Locale.ROOT);
        return leafFields.contains(key) || queryParams.contains(key);
    }

    boolean redactsForm(String name) {
        if (name == null) {
            return false;
        }
        String key = name.toLowerCase(Locale.ROOT);
        return leafFields.contains(key) || formParams.contains(key);
    }

    boolean redactsPathParam(String name) {
        if (name == null) {
            return false;
        }
        String key = name.toLowerCase(Locale.ROOT);
        return leafFields.contains(key) || pathParams.contains(key);
    }

    boolean redactsCookie(String name, boolean response) {
        if (name == null) {
            return false;
        }
        String key = name.toLowerCase(Locale.ROOT);
        return leafFields.contains(key)
                || (response ? responseCookies : cookies).contains(key);
    }

    /** 对 JSON 正文按字段/路径脱敏；非 JSON 或未命中时原样返回。 */
    String redactBody(String raw, boolean response) {
        if (raw == null || raw.isBlank() || (leafFields.isEmpty() && bodyPaths.isEmpty())) {
            return raw;
        }
        try {
            JsonNode root = MAPPER.readTree(raw);
            if (root == null || (!root.isObject() && !root.isArray())) {
                return raw;
            }
            boolean changed = maskNode(root, "", response);
            return changed ? MAPPER.writeValueAsString(root) : raw;
        } catch (Exception ignored) {
            return raw;
        }
    }

    private boolean maskNode(JsonNode node, String path, boolean response) {
        boolean changed = false;
        if (node.isObject()) {
            ObjectNode object = (ObjectNode) node;
            for (String name : iterableNames(object)) {
                String childPath = path.isEmpty() ? name : path + "." + name;
                JsonNode child = object.get(name);
                if (leafFields.contains(name) || matchesBody(childPath, response)) {
                    object.set(name, TextNode.valueOf(REDACTED));
                    changed = true;
                } else if (child != null && (child.isObject() || child.isArray())) {
                    changed |= maskNode(child, childPath, response);
                }
            }
        } else if (node.isArray()) {
            for (int i = 0; i < node.size(); i++) {
                String childPath = path + "[" + i + "]";
                JsonNode child = node.get(i);
                if (matchesBody(childPath, response)) {
                    ((com.fasterxml.jackson.databind.node.ArrayNode) node).set(i, TextNode.valueOf(REDACTED));
                    changed = true;
                } else if (child != null && (child.isObject() || child.isArray())) {
                    changed |= maskNode(child, childPath, response);
                }
            }
        }
        return changed;
    }

    private List<String> iterableNames(ObjectNode object) {
        List<String> names = new ArrayList<>();
        object.fieldNames().forEachRemaining(names::add);
        return names;
    }

    private boolean matchesBody(String path, boolean response) {
        String normalized = path.toLowerCase(Locale.ROOT);
        for (BodyPathRule rule : bodyPaths) {
            if (rule.responseOnly != null && rule.responseOnly != response) {
                continue;
            }
            if (rule.regex.matcher(normalized).matches()) {
                return true;
            }
        }
        return false;
    }

    private static Pattern toRegex(String pattern) {
        StringBuilder out = new StringBuilder("^");
        for (int i = 0; i < pattern.length(); i++) {
            char c = pattern.charAt(i);
            if (c == '*') {
                out.append("[^.]*");
            } else if ("\\.[]{}()+-^$|?".indexOf(c) >= 0) {
                out.append('\\').append(c);
            } else {
                out.append(c);
            }
        }
        return Pattern.compile(out.append('$').toString());
    }

    private static final class BodyPathRule {
        private final Boolean responseOnly;
        private final Pattern regex;

        private BodyPathRule(String path, Boolean responseOnly, Pattern regex) {
            this.responseOnly = responseOnly;
            this.regex = regex;
        }
    }
}