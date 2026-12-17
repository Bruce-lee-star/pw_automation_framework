package com.hsbc.cmb.hk.dbb.automation.framework.report.migration;

import com.hsbc.cmb.hk.dbb.automation.framework.common.config.ConfigRegistry;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;

/**
 * 迁移比对的"忽略路径"集合：命中即整条差异丢弃，既不进 blocking 计数也不影响 verdict。
 *
 * <p>与 {@code api.migration.volatile.fields} 的分工：易变字段是"确实变了，但业务上可以接受"，
 * 仍然出报告、降为 WARN；忽略路径是"这个字段不参与比对"，连 WARN 都不算。前者用于
 * {@code Date} / {@code X-Request-Id} 这类每次都不一样的值，后者用于断言无关、或有独立
 * 校验手段的字段（金额、分页游标、外部生成的 id 等）。</p>
 *
 * <p>匹配规则（大小写不敏感）：</p>
 * <ul>
 *   <li>精确匹配：{@code response.headers.content-length}</li>
 *   <li>前缀匹配：{@code response.body} 命中该方法下所有正文差异</li>
 *   <li>叶子匹配：不带点的 {@code date} 等价于任意层级下的 {@code date}</li>
 *   <li>通配：{@code response.body.data.*.id}、{@code request.headers.x-*} 中的 {@code *}
 *       匹配任意字符</li>
 * </ul>
 */
final class MigrationIgnorePaths {

    private final List<String> patterns;
    private final List<String> regexes;

    private MigrationIgnorePaths(List<String> patterns) {
        this.patterns = patterns;
        this.regexes = new ArrayList<>();
        for (String pattern : patterns) {
            if (pattern.indexOf('*') >= 0) {
                regexes.add(globToRegex(pattern));
            }
        }
    }

    static MigrationIgnorePaths empty() {
        return new MigrationIgnorePaths(List.of());
    }

    /** 用代码策略里的路径构造匹配器；空项按与配置相同的口径丢弃。 */
    static MigrationIgnorePaths fromPatterns(Collection<String> patterns) {
        List<String> cleaned = new ArrayList<>();
        if (patterns != null) {
            for (String item : patterns) {
                if (item == null) {
                    continue;
                }
                String value = item.trim().toLowerCase(Locale.ROOT);
                if (!value.isEmpty()) {
                    cleaned.add(value);
                }
            }
        }
        return cleaned.isEmpty() ? empty() : new MigrationIgnorePaths(cleaned);
    }

    /** 读配置；空串 / 非法项一律丢弃，不影响比对。 */
    static MigrationIgnorePaths fromConfig() {
        List<String> raw = ConfigRegistry.API_MIGRATION_IGNORE_PATHS.listValue();
        List<String> cleaned = new ArrayList<>();
        for (String item : raw) {
            if (item == null) {
                continue;
            }
            String value = item.trim().toLowerCase(Locale.ROOT);
            if (!value.isEmpty()) {
                cleaned.add(value);
            }
        }
        return cleaned.isEmpty() ? empty() : new MigrationIgnorePaths(cleaned);
    }

    /** 报告里原样列出生效的忽略路径，避免"为什么这里没比"无从解释。 */
    List<String> patterns() {
        return patterns;
    }

    boolean isEmpty() {
        return patterns.isEmpty();
    }

    /**
     * 差异路径是否被忽略。
     *
     * @param path 比对器内部的差异路径，形如 {@code response.headers.date}、
     *             {@code response.body.data.items[0].id}
     */
    boolean matches(String path) {
        if (patterns.isEmpty() || path == null || path.isEmpty()) {
            return false;
        }
        String normalized = path.toLowerCase(Locale.ROOT);
        for (String pattern : patterns) {
            if (pattern.indexOf('*') >= 0) {
                continue;
            }
            if (normalized.equals(pattern)
                    || normalized.startsWith(pattern + ".")
                    || normalized.startsWith(pattern + "[")
                    || (!pattern.contains(".") && leafMatches(normalized, pattern))) {
                return true;
            }
        }
        for (String regex : regexes) {
            if (normalized.matches(regex)) {
                return true;
            }
        }
        return false;
    }

    /** 不带点的模式按"任意层级下的同名键"处理：{@code date} 命中 {@code response.headers.date}。 */
    private static boolean leafMatches(String path, String pattern) {
        int dot = path.lastIndexOf('.');
        String leaf = dot < 0 ? path : path.substring(dot + 1);
        int bracket = leaf.indexOf('[');
        if (bracket >= 0) {
            leaf = leaf.substring(0, bracket);
        }
        return leaf.equals(pattern);
    }

    private static String globToRegex(String pattern) {
        StringBuilder out = new StringBuilder("^");
        for (int i = 0; i < pattern.length(); i++) {
            char c = pattern.charAt(i);
            if (c == '*') {
                out.append(".*");
            } else if ("\\.[]{}()+-^$|?".indexOf(c) >= 0) {
                out.append('\\').append(c);
            } else {
                out.append(c);
            }
        }
        return out.append('$').toString();
    }
}