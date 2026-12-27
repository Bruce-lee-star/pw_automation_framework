package com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * WebSocket URL 匹配器：框架层统一处理“用户只写路径、不写 {@code **}”的匹配。
 *
 * <p>String 规则有两种目标：</p>
 * <ul>
 *   <li>包含 {@code ://} 的完整 URL glob：按完整 WebSocket URL 匹配（支持 *, **, ?, {a,b}）；</li>
 *   <li>其余视为路径 glob：按 URL 的 path 部分匹配，忽略 scheme / host / port / query，例如
 *       {@code /ws/echo} 可匹配 {@code ws://127.0.0.1:8900/ws/echo?token=1}；
 *       缺少前导 {@code /} 的普通路径会自动补齐，如 {@code ws/echo} 归一化为 {@code /ws/echo}。</li>
 * </ul>
 *
 * <p>{@link Pattern} 仍按完整 URL 做正则查找，保持高级匹配能力。</p>
 */
final class WebSocketUrlMatcher {

    private final String key;
    private final Pattern compiled;
    private final boolean pathTarget;
    private final boolean regexFind;
    private volatile WebSocketGlobNfa nfa;

    private WebSocketUrlMatcher(String key, Pattern compiled, boolean pathTarget, boolean regexFind) {
        this.key = key;
        this.compiled = compiled;
        this.pathTarget = pathTarget;
        this.regexFind = regexFind;
    }

    /**
     * 编译并校验规则匹配模式（注册阶段调用，失败即 fail-fast）。
     *
     * @throws IllegalArgumentException 模式为空、类型不支持、scheme 非法或 glob 语法非法
     */
    static WebSocketUrlMatcher compile(Object glob) {
        Objects.requireNonNull(glob, "glob");
        if (glob instanceof Pattern pattern) {
            return new WebSocketUrlMatcher(pattern.pattern(), pattern, false, true);
        }
        if (!(glob instanceof String)) {
            throw new IllegalArgumentException("glob must be String or Pattern, got: "
                    + glob.getClass().getName());
        }
        String raw = ((String) glob).trim();
        if (raw.isEmpty()) {
            throw new IllegalArgumentException("WebSocket URL glob must not be blank");
        }
        if (raw.contains("://")) {
            String normalized = normalizeFullUrlScheme(raw);
            return new WebSocketUrlMatcher(normalized, Pattern.compile(globToRegex(normalized)),
                    false, false);
        }
        String pathGlob = normalizePathGlob(raw);
        validatePathQueryAmbiguity(pathGlob);
        return new WebSocketUrlMatcher(pathGlob, Pattern.compile(globToRegex(pathGlob)), true, false);
    }

    /** 归一化后的规则键（路径 glob 已补齐前导 /），用于冲突诊断与展示。 */
    String key() {
        return key;
    }

    /** 判断实际 WebSocket URL 是否命中本规则。 */
    boolean matches(String url) {
        if (url == null) {
            return false;
        }
        String target = pathTarget ? pathOf(url) : url;
        return regexFind ? compiled.matcher(target).find() : compiled.matcher(target).matches();
    }

    /**
     * 判断两条规则是否存在重叠（同能力注册冲突检测用）。
     *
     * <p>String glob 通过 NFA 状态乘积精确判断语言交集是否非空；路径与完整 URL 交叉时先投影
     * 完整 URL 的 path 部分。正则 {@link Pattern} 的语义交集不可判定，按保守策略：涉及正则的
     * 同能力注册直接视为重叠并 fail-fast，避免静默覆盖。</p>
     */
    boolean overlaps(WebSocketUrlMatcher other) {
        if (other == null) {
            return false;
        }
        if (this == other || key.equals(other.key)) {
            return true;
        }
        if (regexFind || other.regexFind) {
            return true;
        }
        if (pathTarget != other.pathTarget) {
            WebSocketUrlMatcher projectedSelf = pathProjection();
            WebSocketUrlMatcher projectedOther = other.pathProjection();
            if (projectedSelf == null || projectedOther == null
                    || !projectedSelf.pathTarget || !projectedOther.pathTarget) {
                return true;
            }
            return projectedSelf.nfa().intersects(projectedOther.nfa());
        }
        return nfa().intersects(other.nfa());
    }

    private WebSocketGlobNfa nfa() {
        WebSocketGlobNfa cached = nfa;
        if (cached == null) {
            cached = WebSocketGlobNfa.compile(key);
            nfa = cached;
        }
        return cached;
    }

    private WebSocketUrlMatcher pathProjection() {
        if (pathTarget) {
            return this;
        }
        if (regexFind || key.indexOf('?') >= 0 || key.indexOf('#') >= 0) {
            return null;
        }
        int schemeSeparator = key.indexOf("://");
        int authorityStart = schemeSeparator >= 0 ? schemeSeparator + 3 : 0;
        int pathStart = key.indexOf('/', authorityStart);
        if (pathStart < 0) {
            return compile("/");
        }
        try {
            return compile(key.substring(pathStart));
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private static String normalizePathGlob(String raw) {
        if (raw.startsWith("/") || raw.startsWith("**")) {
            return raw;
        }
        if (raw.startsWith("{")) {
            return normalizeLeadingBraceGlob(raw);
        }
        return "/" + raw;
    }

    /**
     * 处理以花括号开头的路径 glob：逐个 alternative 判断是否能匹配路径开头的 {@code /}，
     * 不能匹配的 alternative 单独补 {@code /}，避免破坏以单星号加斜杠开头的花括号写法。
     */
    private static String normalizeLeadingBraceGlob(String raw) {
        int close = findClosingBrace(raw);
        if (close < 0) {
            return raw;
        }
        String body = raw.substring(1, close);
        List<String> alternatives = splitAlternatives(body);
        List<String> normalizedAlternatives = new ArrayList<>(alternatives.size());
        boolean changed = false;
        for (String alternative : alternatives) {
            if (alternativeMatchesLeadingSlash(alternative)) {
                normalizedAlternatives.add(alternative);
            } else {
                normalizedAlternatives.add("/" + alternative);
                changed = true;
            }
        }
        if (!changed) {
            return raw;
        }
        return "{" + String.join(",", normalizedAlternatives) + "}" + raw.substring(close + 1);
    }

    private static boolean alternativeMatchesLeadingSlash(String alternative) {
        if (alternative.isEmpty()) {
            return false;
        }
        if (alternative.startsWith("/") || alternative.startsWith("**")) {
            return true;
        }
        if (alternative.startsWith("*")) {
            int stars = 0;
            while (stars < alternative.length() && alternative.charAt(stars) == '*') {
                stars++;
            }
            return stars == 1 && stars < alternative.length()
                    && alternative.charAt(stars) == '/';
        }
        return false;
    }

    private static int findClosingBrace(String glob) {
        for (int i = 1; i < glob.length(); i++) {
            char c = glob.charAt(i);
            if (c == '\\') {
                i++;
                continue;
            }
            if (c == '}') {
                return i;
            }
            if (c == '{') {
                return -1;
            }
        }
        return -1;
    }

    private static List<String> splitAlternatives(String body) {
        List<String> alternatives = new ArrayList<>();
        int start = 0;
        for (int i = 0; i < body.length(); i++) {
            char c = body.charAt(i);
            if (c == '\\') {
                i++;
                continue;
            }
            if (c == ',') {
                alternatives.add(body.substring(start, i));
                start = i + 1;
            }
        }
        alternatives.add(body.substring(start));
        return alternatives;
    }

    private static String normalizeFullUrlScheme(String raw) {
        int separator = raw.indexOf("://");
        String scheme = raw.substring(0, separator);
        if (scheme.indexOf('*') >= 0 || scheme.indexOf('?') >= 0
                || scheme.indexOf('{') >= 0 || scheme.indexOf('}') >= 0) {
            return raw;
        }
        String normalized = scheme.toLowerCase(Locale.ROOT);
        if (!"ws".equals(normalized) && !"wss".equals(normalized)) {
            throw new IllegalArgumentException(
                    "WebSocket URL glob must use ws:// or wss:// scheme: " + raw);
        }
        return normalized + raw.substring(separator);
    }

    private static void validatePathQueryAmbiguity(String pathGlob) {
        int question = findUnescaped(pathGlob, '?', 0);
        if (question < 0) {
            return;
        }
        int equals = findUnescaped(pathGlob, '=', question + 1);
        if (equals > question + 1) {
            throw new IllegalArgumentException(
                    "path glob ignores query string; use full URL glob or Pattern for query matching: "
                            + pathGlob);
        }
    }

    private static int findUnescaped(String value, char target, int start) {
        for (int i = start; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\\') {
                i++;
                continue;
            }
            if (c == target) {
                return i;
            }
        }
        return -1;
    }

    /** 提取 URL path（忽略 scheme / authority / query / fragment），无 path 时返回 {@code /}。 */
    static String pathOf(String url) {
        if (url == null || url.isEmpty()) {
            return "/";
        }
        int schemeSeparator = url.indexOf("://");
        int authorityStart = schemeSeparator >= 0 ? schemeSeparator + 3 : 0;
        int end = url.length();
        int query = url.indexOf('?', authorityStart);
        if (query >= 0 && query < end) {
            end = query;
        }
        int fragment = url.indexOf('#', authorityStart);
        if (fragment >= 0 && fragment < end) {
            end = fragment;
        }
        int pathStart = url.indexOf('/', authorityStart);
        if (pathStart < 0 || pathStart >= end) {
            return "/";
        }
        return url.substring(pathStart, end);
    }

    /** 将 glob 转为完整匹配正则（支持 *, **, ?, {a,b}）。 */
    static String globToRegex(String glob) {
        StringBuilder out = new StringBuilder("^");
        boolean inGroup = false;
        int[] chars = glob.codePoints().toArray();
        for (int i = 0; i < chars.length; i++) {
            int c = chars[i];
            if (c == '\\' && i + 1 < chars.length) {
                out.append(Pattern.quote(new String(Character.toChars(chars[++i]))));
                continue;
            }
            if (c == '*') {
                Integer before = i > 0 ? chars[i - 1] : null;
                int stars = 1;
                while (i + 1 < chars.length && chars[i + 1] == '*') {
                    stars++;
                    i++;
                }
                if (stars > 1) {
                    Integer after = i + 1 < chars.length ? chars[i + 1] : null;
                    if (after != null && after == '/') {
                        if (before != null && before == '/') {
                            out.append("((.+/)|)");
                        } else {
                            out.append("(.*/)");
                        }
                        i++;
                    } else {
                        out.append("(.*)");
                    }
                } else {
                    out.append("([^/]*)");
                }
                continue;
            }
            switch (c) {
                case '{' -> {
                    if (inGroup) {
                        throw new IllegalArgumentException("nested '{' in glob: " + glob);
                    }
                    inGroup = true;
                    out.append('(');
                }
                case '}' -> {
                    if (!inGroup) {
                        throw new IllegalArgumentException("unmatched '}' in glob: " + glob);
                    }
                    inGroup = false;
                    out.append(')');
                }
                case ',' -> out.append(inGroup ? "|" : "\\,");
                case '?' -> out.append("[^/]");
                default -> out.append(Pattern.quote(new String(Character.toChars(c))));
            }
        }
        if (inGroup) {
            throw new IllegalArgumentException("unmatched '{' in glob: " + glob);
        }
        return out.append('$').toString();
    }
}