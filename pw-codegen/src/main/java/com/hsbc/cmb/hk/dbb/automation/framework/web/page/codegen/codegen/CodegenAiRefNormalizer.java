package com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.codegen;

import com.microsoft.playwright.Page;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 把 Playwright AI 模式 aria snapshot 的原生 ref 转为可复制的稳定 locator 代码。
 *
 * <p>链路：{@code page.ariaSnapshot(setMode(AI))} → {@code [ref=e2]} → {@code page.getByRef("e2")}
 * → {@code Locator.normalize().toString()}。ref 只对最近一次快照有效，因此产物只保留 normalize 后的
 * 代码，不把裸 ref 写进生成结果。
 *
 * <p>解析按「role + accessible name」精确匹配；同名同 role 出现多次时视为歧义并丢弃，避免把错误元素
 * 的 locator 代码挂到字段上。这里不做模糊文本匹配，以免把一类元素的补丁写成某个页面的字面量子串。
 */
public final class CodegenAiRefNormalizer {

    private static final Pattern REF = Pattern.compile("\\[ref=([A-Za-z][A-Za-z0-9_-]*)\\]");
    private static final Pattern NODE = Pattern.compile("^-\\s+([A-Za-z][A-Za-z0-9_-]*)\\b(.*)$");
    private static final Pattern NAME = Pattern.compile("\"([^\"]*)\"");

    private CodegenAiRefNormalizer() {
    }

    /**
     * 从 AI 模式 aria snapshot 文本中提取 {@code role + name → ref} 映射。
     *
     * @param ariaSnapshot {@code page.ariaSnapshot(setMode(AI))} 的原文；null / 空白返回空映射
     * @return 非歧义 ref 映射（保持快照顺序）
     */
    public static Map<String, String> refsByRoleAndName(String ariaSnapshot) {
        Map<String, String> refs = new LinkedHashMap<>();
        Set<String> ambiguous = new HashSet<>();
        if (ariaSnapshot == null || ariaSnapshot.isBlank()) {
            return refs;
        }
        for (String rawLine : ariaSnapshot.split("\\r?\\n")) {
            String line = rawLine.trim();
            Matcher node = NODE.matcher(line);
            Matcher refMatcher = REF.matcher(line);
            if (!node.matches() || !refMatcher.find()) {
                continue;
            }
            String role = node.group(1);
            Matcher nameMatcher = NAME.matcher(node.group(2));
            String name = nameMatcher.find() ? nameMatcher.group(1) : "";
            String key = key(role, name);
            if (ambiguous.contains(key)) {
                continue;
            }
            String previous = refs.putIfAbsent(key, refMatcher.group(1));
            if (previous != null && !previous.equals(refMatcher.group(1))) {
                refs.remove(key);
                ambiguous.add(key);
            }
        }
        return refs;
    }

    /**
     * 按 role + accessible name 查找 ref；name 为空时，仅当该 role 在快照中唯一才回退。
     *
     * @return 非歧义 ref；找不到返回 null
     */
    public static String matchRef(Map<String, String> refs, String role, String name) {
        if (refs == null || refs.isEmpty() || role == null || role.isBlank()) {
            return null;
        }
        String safeName = name == null ? "" : name;
        String exact = refs.get(key(role, safeName));
        if (exact != null) {
            return exact;
        }
        if (!safeName.isBlank()) {
            return null;
        }
        String rolePrefix = lower(role) + '\u0000';
        String found = null;
        for (Map.Entry<String, String> entry : refs.entrySet()) {
            if (!entry.getKey().startsWith(rolePrefix)) {
                continue;
            }
            if (found != null) {
                return null;
            }
            found = entry.getValue();
        }
        return found;
    }

    /**
     * 用 Playwright 1.65 的 {@code getByRef().normalize()} 产出稳定 locator 代码。
     *
     * @return 归一化代码；ref 失效 / 引擎不可用时返回 null（best-effort，不阻断生成）
     */
    public static String normalizedLocatorCode(Page page, String ref) {
        if (page == null || ref == null || ref.isBlank()) {
            return null;
        }
        try {
            String code = page.getByRef(ref).normalize().toString();
            if (code == null || code.isBlank()) {
                return null;
            }
            return code.replaceAll("\\r?\\n", " ").trim();
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String key(String role, String name) {
        return lower(role) + '\u0000' + lower(name == null ? "" : name);
    }

    private static String lower(String value) {
        return value.toLowerCase(java.util.Locale.ROOT).trim();
    }
}
