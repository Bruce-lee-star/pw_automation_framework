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
     * @param archiveDir 归档目录（整份原文件复制到这里）
     * @return 每个被改动的文件及删掉的符号
     * @throws IOException 读写失败
     */
    public static List<Pruned> prune(List<AssetImpact.Item> items, Path archiveDir) throws IOException {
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
            Files.createDirectories(archiveDir);
            Files.writeString(archiveDir.resolve(fileName(file)), original, StandardCharsets.UTF_8);
            Files.writeString(file, text, StandardCharsets.UTF_8);
            pruned.add(new Pruned(entry.getKey(), removed));
        }
        return pruned;
    }

    /** 摘掉标注了该句式的方法（含它前面的 Javadoc）。找不到就原样返回。 */
    static String removeMethod(String text, String phrase) {
        String[] lines = text.split("\\R", -1);
        int start = -1;
        for (int i = 0; i < lines.length; i++) {
            var matcher = ANNOTATION_LINE.matcher(lines[i]);
            if (matcher.find() && unescape(matcher.group(1)).equals(phrase)) {
                start = i;
                break;
            }
        }
        if (start < 0) {
            return text;
        }
        int open = -1;
        for (int i = start; i < lines.length; i++) {
            if (lines[i].contains("{")) {
                open = i;
                break;
            }
            if (lines[i].trim().endsWith(";")) {
                return text;
            }
        }
        if (open < 0) {
            return text;
        }
        int depth = 0;
        int end = -1;
        for (int i = open; i < lines.length; i++) {
            for (char c : lines[i].toCharArray()) {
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
        if (end < 0) {
            return text;
        }
        int from = start;
        while (from > 0 && isJavadocLine(lines[from - 1])) {
            from--;
        }
        return join(lines, from, end);
    }

    /** 摘掉该字段的注解与声明行。 */
    static String removeField(String text, String field) {
        String[] lines = text.split("\\R", -1);
        Pattern declaration = Pattern.compile("^\\s*(?:private|protected|public)?\\s*[\\w.<>\\[\\]]+\\s+"
                + Pattern.quote(field) + "\\s*[;=]");
        for (int i = 0; i < lines.length; i++) {
            if (!lines[i].contains("@RoleElement")) {
                continue;
            }
            for (int j = i; j < Math.min(i + 4, lines.length); j++) {
                if (declaration.matcher(lines[j]).find()) {
                    return join(lines, i, j);
                }
                if (lines[j].trim().startsWith("@") && j > i) {
                    break;
                }
            }
        }
        return text;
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