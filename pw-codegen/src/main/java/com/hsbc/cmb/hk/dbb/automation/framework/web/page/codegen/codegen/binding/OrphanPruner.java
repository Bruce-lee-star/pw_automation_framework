package com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.codegen.binding;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 删除孤儿资产：没有任何 feature 再引用的步骤定义、没人引用的页面字段。
 *
 * <p>两个约束决定它必须这么实现：</p>
 * <ul>
 *   <li><b>先归档再改</b>：原文件整份复制到 {@code changes/previous/}，删除不是不可逆操作；</li>
 *   <li><b>按块删，不按行删</b>：方法要按花括号配平整块摘掉（半截方法比不删更糟），
 *       字段要连注解一起摘掉（留下 {@code @RoleElement} 悬空编译不过）。</li>
 * </ul>
 * <p>只在调用方显式要求时执行（{@code --prune-orphans}），默认只报告不动手。</p>
 */
public final class OrphanPruner {

    /** 一个文件被删掉了哪些符号。 */
    public record Pruned(String file, List<String> symbols) {
        public Pruned {
            symbols = List.copyOf(symbols);
        }
    }

    private static final Pattern ANNOTATION_LINE = Pattern.compile(
            "^\\s*@(?:Given|When|Then|And|But)\\s*\\(\\s*\"((?:[^\"\\\\]|\\\\.)*)\"");

    private OrphanPruner() {}

    private static String fileName(Path file) {
        Path name = file.getFileName();
        return name == null ? "unnamed" : name.toString();
    }

    /**
     * 执行删除。
     *
     * @param items      资产动作清单（只处理 {@code DELETE}）
     * @param archiveDir 归档目录（整份原文件复制到这里，按相对源码根的路径还原层级）
     * @param javaRoot   源码根；用于还原归档目录层级，避免同名文件互相覆盖
     * @return 每个被改动的文件及删掉的符号
     * @throws IOException 读写失败
     */
    public static List<Pruned> prune(List<AssetImpact.Item> items, Path archiveDir, Path javaRoot)
            throws IOException {
        Map<String, List<AssetImpact.Item>> byFile = new LinkedHashMap<>();
        for (AssetImpact.Item item : items) {
            if (item.action() != AssetImpact.Action.DELETE || item.file().isEmpty()) {
                continue;
            }
            byFile.computeIfAbsent(item.file(), k -> new ArrayList<>()).add(item);
        }
        List<Pruned> pruned = new ArrayList<>();
        for (Map.Entry<String, List<AssetImpact.Item>> entry : byFile.entrySet()) {
            Path file = Path.of(entry.getKey());
            if (!Files.isRegularFile(file)) {
                continue;
            }
            String original = Files.readString(file, StandardCharsets.UTF_8);
            String text = original;
            List<String> removed = new ArrayList<>();
            for (AssetImpact.Item item : entry.getValue()) {
                String next = item.role().equals("pageObject")
                        ? removeField(text, item.symbol())
                        : removeMethod(text, item.symbol());
                if (!next.equals(text)) {
                    text = next;
                    removed.add(item.symbol());
                }
            }
            if (removed.isEmpty()) {
                continue;
            }
            Path relative = javaRoot == null ? Path.of(fileName(file))
                    : javaRoot.toAbsolutePath().normalize()
                            .relativize(file.toAbsolutePath().normalize());
            Path archived = archiveDir.resolve(relative);
            Path parent = archived.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            } else {
                Files.createDirectories(archiveDir);
            }
            Files.writeString(archived, original, StandardCharsets.UTF_8);
            Files.writeString(file, text, StandardCharsets.UTF_8);
            pruned.add(new Pruned(entry.getKey(), removed));
        }
        return pruned;
    }

    /**
     * 摘掉标注了该句式的方法（含它前面的 Javadoc）。
     *
     * <p>注解句式里的 {@code {string}} 和方法体字符串里的 {@code "{"} 都是字面量，不是代码块边界；
     * 花括号配平必须在遮罩掉字面量与注释后的文本上做。匹配不唯一或找不到完整方法体时保持原文，
     * 让上层把"判定要删、实际没删"报成显式失败，而不是静默留下一个没有注解的方法。</p>
     */
    static String removeMethod(String text, String phrase) {
        String[] lines = text.split("\\R", -1);
        String[] structural = JavaSource.maskNonCode(text).split("\\R", -1);
        int start = -1;
        for (int i = 0; i < lines.length; i++) {
            var matcher = ANNOTATION_LINE.matcher(lines[i]);
            if (matcher.find() && unescape(matcher.group(1)).equals(phrase)) {
                if (start >= 0) {
                    return text;
                }
                start = i;
            }
        }
        if (start < 0 || start >= structural.length) {
            return text;
        }
        int open = -1;
        for (int i = start; i < structural.length; i++) {
            if (structural[i].indexOf('{') >= 0) {
                open = i;
                break;
            }
            if (structural[i].trim().endsWith(";")) {
                return text;
            }
        }
        if (open < 0) {
            return text;
        }
        int depth = 0;
        int end = -1;
        for (int i = open; i < structural.length; i++) {
            for (char c : structural[i].toCharArray()) {
                if (c == '{') {
                    depth++;
                } else if (c == '}') {
                    depth--;
                }
            }
            if (depth == 0) {
                end = i;
                break;
            }
        }
        if (end < open) {
            return text;
        }
        int from = start;
        while (from > 0 && isJavadocLine(lines[from - 1])) {
            from--;
        }
        return join(lines, from, end);
    }

    /**
     * 摘掉该字段的注解与声明行。
     *
     * <p>{@code @RoleElement(...)} 允许跨行，修饰符允许 {@code private static final} 这类组合；
     * 只要注解与声明之间还是注解/空白就继续找，找到字段声明才整块删。找不到就原样返回，
     * 避免"impact 说删、pruner 没删"的静默不一致。</p>
     */
    static String removeField(String text, String field) {
        String[] lines = text.split("\\R", -1);
        Pattern declaration = Pattern.compile("\\b" + Pattern.quote(field) + "\\s*[;=]");
        for (int i = 0; i < lines.length; i++) {
            if (!lines[i].contains("@RoleElement")) {
                continue;
            }
            //  注解块：从 @RoleElement 起，括号未闭合就继续读参数行；闭合后
            //  紧接的声明行（可能再叠注解）必须是目标字段，否则放弃这个注解。
            int parens = count(lines[i], '(') - count(lines[i], ')');
            int k = i + 1;
            while (parens > 0 && k < Math.min(i + 12, lines.length)) {
                parens += count(lines[k], '(') - count(lines[k], ')');
                k++;
            }
            for (int m = k; m < Math.min(k + 3, lines.length); m++) {
                if (declaration.matcher(lines[m]).find()) {
                    return join(lines, i, m);
                }
                if (!lines[m].trim().startsWith("@") && !lines[m].trim().isEmpty()) {
                    break;
                }
            }
        }
        return text;
    }

    private static int count(String text, char c) {
        int total = 0;
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) == c) {
                total++;
            }
        }
        return total;
    }

    private static boolean isJavadocLine(String line) {
        String trimmed = line.trim();
        return trimmed.startsWith("*") || trimmed.startsWith("/*") || trimmed.startsWith("*/");
    }

    private static String join(String[] lines, int from, int to) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < lines.length; i++) {
            if (i >= from && i <= to) {
                continue;
            }
            out.append(lines[i]);
            if (i < lines.length - 1) {
                out.append('\n');
            }
        }
        return out.toString();
    }

    private static String unescape(String raw) {
        return raw.replace("\\\"", "\"").replace("\\\\", "\\");
    }
}