package com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.codegen.binding;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 增量更新已存在的 Glue / Steps：<b>只追加缺口，不重写已有方法</b>。
 *
 * <h2>为什么不是"重新生成一遍"</h2>
 * <p>业务仓里的 Glue 与 Steps 是人手改过的：补过断言、绕过过一个时序、加过 {@code // TODO}。
 * 整份覆盖会把这些改动悄悄冲掉，而且冲掉之后测试往往还是绿的——只是那些边角场景的断言没了。
 * 所以这里只做一件极窄的事：把<b>本仓还没有的</b>方法追加到类末尾，已有的一行都不动。</p>
 *
 * <h2>为什么按"句式"和"方法名"两个维度去重</h2>
 * <p>Glue 的重复是<b>句式</b>重复（{@code DuplicateStepDefinition} 看的是 pattern，不是方法名）：
 * 同一句换个方法名照样炸。Steps 的重复是<b>签名</b>重复（同一个类里两个 {@code fillWith} 编译不过）。
 * 两个维度都要查，少查一个就会生成编译不过或注册失败的文件。</p>
 */
public final class ArtifactAugmenter {

    private static final Pattern ANNOTATED_METHOD = Pattern.compile(
            "@(?:Given|When|Then|And|But)\\s*\\(\\s*\"((?:[^\"\\\\]|\\\\.)*)\"");

    private static final Pattern PLAIN_METHOD = Pattern.compile("\\bpublic\\s+void\\s+(\\w+)\\s*\\(");

    /** 页面对象字段：{@code @RoleElement(...)} + {@code public PageElement <name>;}。 */
    private static final Pattern ROLE_FIELD = Pattern.compile(
            "(@RoleElement\\s*\\((?:[^()]|\\([^()]*\\))*\\))[ \\t]*\\R[ \\t]*(?:public|protected)\\s+PageElement\\s+(\\w+)\\s*;");

    private ArtifactAugmenter() {
    }

    /**
     * 合并结果。
     *
     * @param content 合并后的全文（没有缺口时与输入 {@code existing} 完全相同）
     * @param added   追加了的成员（句式或方法名）
     * @param skipped 已有、因此跳过的成员
     */
    public record Merge(String content, List<String> added, List<String> skipped) {
        public Merge {
            added = List.copyOf(added);
            skipped = List.copyOf(skipped);
        }

        public boolean changed() {
            return !added.isEmpty();
        }
    }

    /**
     * 把 {@code desired} 里本仓还没有的 Glue 方法追加到 {@code existing}。
     *
     * @param existing 已存在的类全文（手写或生成物都行）
     * @param desired  本次生成的类全文（只含缺口方法；已有的句式在生成阶段已按 {@link StepRegistry} 跳过）
     * @param banner   追加段落前的说明行（不要带时间戳：同一输入必须得到同一输出）
     */
    public static Merge mergeGlue(String existing, String desired, String banner) {
        return merge(existing, desired, banner, true);
    }

    /** 同 {@link #mergeGlue}，按方法签名去重（Steps 类没有 Cucumber 注解）。 */
    public static Merge mergeSteps(String existing, String desired, String banner) {
        return merge(existing, desired, banner, false);
    }

    /**
     * 页面对象按<b>字段名</b>去重（已有 {@code public PageElement userInput;} 就不再追加一份）。
     *
     * <p>页面对象是人手改得最多的地方：补过描述、加过 {@code visible = YES}、改过 {@code key}。
     * 按字段名去重意味着"这个元素已经在页面对象里表达过了"，生成器就不该再插一遍——
     * 同名静态字段在 Java 里直接编译不过，而换个名字插进去等于把人的修正悄悄旁路掉。</p>
     */
    public static Merge mergeFields(String existing, String desired, String banner) {
        String base = existing == null ? "" : existing;
        List<Member> members = fields(desired == null ? "" : desired);
        if (members.isEmpty()) {
            return new Merge(base, List.of(), List.of());
        }
        Set<String> known = fieldNames(base);
        return append(base, desired == null ? "" : desired, banner, members, known);
    }

    /** 页面对象里的字段：{@code @RoleElement(...)} 那一行（或多行）加上紧随其后的 {@code public PageElement x;}。 */
    private static List<Member> fields(String source) {
        List<Member> out = new ArrayList<>();
        Matcher matcher = ROLE_FIELD.matcher(source);
        while (matcher.find()) {
            out.add(new Member(matcher.group(2), matcher.group(1).stripTrailing()));
        }
        return out;
    }

    private static Set<String> fieldNames(String source) {
        Set<String> names = new LinkedHashSet<>();
        Matcher matcher = ROLE_FIELD.matcher(source == null ? "" : source);
        while (matcher.find()) {
            names.add(matcher.group(2));
        }
        return names;
    }

    /** 追加逻辑的公共部分：已知键里没有的成员按顺序插到类尾最后一个 {@code }} 之前。 */
    private static Merge append(String base, String incoming, String banner, List<Member> members, Set<String> known) {
        Set<String> fixed = new java.util.HashSet<>(known);
        List<String> added = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        List<String> snippets = new ArrayList<>();
        for (Member member : members) {
            if (!fixed.add(member.key())) {
                skipped.add(member.key());
                continue;
            }
            added.add(member.key());
            snippets.add(member.source());
        }
        if (snippets.isEmpty()) {
            return new Merge(base, added, skipped);
        }
        int close = base.lastIndexOf('}');
        if (close < 0) {
            return new Merge(incoming, added, skipped);
        }
        StringBuilder out = new StringBuilder(base.substring(0, close).stripTrailing());
        out.append('\n');
        if (banner != null && !banner.isBlank()) {
            out.append("    // ").append(banner).append('\n');
        }
        out.append('\n');
        for (String snippet : snippets) {
            out.append(snippet).append('\n');
        }
        out.append(base.substring(close));
        return new Merge(out.toString(), added, skipped);
    }

    private static Merge merge(String existing, String desired, String banner, boolean byPattern) {
        String base = existing == null ? "" : existing;
        String incoming = desired == null ? "" : desired;
        if (incoming.isBlank()) {
            return new Merge(base, List.of(), List.of());
        }
        Set<String> known = byPattern ? patterns(base) : StepRegistry.methodNames(base);
        List<String> added = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        List<String> snippets = new ArrayList<>();

        for (Member member : members(incoming, byPattern)) {
            String key = member.key();
            if (known.contains(key)) {
                skipped.add(key);
                continue;
            }
            known.add(key);
            added.add(key);
            snippets.add(member.source());
        }
        if (snippets.isEmpty()) {
            return new Merge(base, added, skipped);
        }

        int close = base.lastIndexOf('}');
        if (close < 0) {
            //  不是类文件（空文件/被截断）：无法安全追加，退回"整份使用生成内容"
            return new Merge(incoming, added, skipped);
        }
        StringBuilder out = new StringBuilder(base.substring(0, close));
        if (!out.isEmpty() && out.charAt(out.length() - 1) != '\n') {
            out.append('\n');
        }
        out.append('\n');
        if (banner != null && !banner.isBlank()) {
            out.append("    // ").append(banner).append('\n');
        }
        out.append('\n');
        for (String snippet : snippets) {
            out.append(snippet).append('\n');
        }
        out.append(base.substring(close));
        return new Merge(out.toString(), added, skipped);
    }

    /** 一个可追加的成员：去重键（句式或方法名）+ 源码片段。 */
    private record Member(String key, String source) {
    }

    private static List<Member> members(String source, boolean byPattern) {
        List<Member> out = new ArrayList<>();
        //  已按句式收进来的片段必须按「范围」记住：方法名扫描的起点在注解下一行，
        //  按起点去重会漏，结果是同一个方法既按句式、又按方法名各追加一次。
        List<int[]> taken = new ArrayList<>();
        if (byPattern) {
            Matcher matcher = ANNOTATED_METHOD.matcher(source);
            while (matcher.find()) {
                int from = source.lastIndexOf('\n', matcher.start()) + 1;
                int brace = source.indexOf('{', matcher.end());
                if (brace < 0) {
                    continue;
                }
                int end = endOfBlock(source, brace);
                if (end < 0 || end <= from) {
                    continue;
                }
                out.add(new Member(unescape(matcher.group(1)), source.substring(from, end).stripTrailing()));
                taken.add(new int[] {from, end});
            }
        }
        Matcher plain = PLAIN_METHOD.matcher(source);
        while (plain.find()) {
            int from = source.lastIndexOf('\n', plain.start()) + 1;
            if (inside(taken, from)) {
                continue;
            }
            int brace = source.indexOf('{', plain.end());
            if (brace < 0) {
                continue;
            }
            int end = endOfBlock(source, brace);
            if (end < 0 || end <= from) {
                continue;
            }
            out.add(new Member(plain.group(1), source.substring(from, end).stripTrailing()));
            taken.add(new int[] {from, end});
        }
        return out;
    }

    private static boolean inside(List<int[]> ranges, int index) {
        for (int[] range : ranges) {
            if (index >= range[0] && index <= range[1]) {
                return true;
            }
        }
        return false;
    }

    /** 从 {@code {} 起做括号配对（跳过字符串、字符与行注释），返回闭合花括号之后的位置。 */
    private static int endOfBlock(String source, int open) {
        int depth = 0;
        boolean inString = false;
        boolean inChar = false;
        boolean inLineComment = false;
        boolean inBlockComment = false;
        for (int i = open; i < source.length(); i++) {
            char c = source.charAt(i);
            char next = i + 1 < source.length() ? source.charAt(i + 1) : '\0';
            if (inLineComment) {
                if (c == '\n') {
                    inLineComment = false;
                }
                continue;
            }
            if (inBlockComment) {
                if (c == '*' && next == '/') {
                    inBlockComment = false;
                    i++;
                }
                continue;
            }
            if (inString) {
                if (c == '\\') {
                    i++;
                } else if (c == '"') {
                    inString = false;
                }
                continue;
            }
            if (inChar) {
                if (c == '\\') {
                    i++;
                } else if (c == '\'') {
                    inChar = false;
                }
                continue;
            }
            if (c == '/' && next == '/') {
                inLineComment = true;
                i++;
                continue;
            }
            if (c == '/' && next == '*') {
                inBlockComment = true;
                i++;
                continue;
            }
            if (c == '"') {
                inString = true;
                continue;
            }
            if (c == '\'') {
                inChar = true;
                continue;
            }
            if (c == '{') {
                depth++;
            } else if (c == '}') {
                depth--;
                if (depth == 0) {
                    return i + 1;
                }
            }
        }
        return -1;
    }

    private static Set<String> patterns(String source) {
        Set<String> out = new LinkedHashSet<>();
        Matcher matcher = ANNOTATED_METHOD.matcher(source == null ? "" : source);
        while (matcher.find()) {
            out.add(unescape(matcher.group(1)));
        }
        return out;
    }

    private static String unescape(String raw) {
        return raw.replace("\\\"", "\"").replace("\\\\", "\\");
    }
}