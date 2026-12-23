package com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.codegen.binding;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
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

    /** 判定要删、实际没删的一项及原因。 */
    public record Skipped(String file, String symbol, String reason) {
    }

    /**
     * 三方对账：请求删了多少、真删了多少、哪些没删以及原因。
     *
     * <p>差集必须上报——impact 报告列在 DELETE 里却一行没动，是最容易骗过 review 的失败。</p>
     */
    public record PruneOutcome(List<Pruned> pruned, List<Skipped> skipped) {
        public PruneOutcome {
            pruned = List.copyOf(pruned);
            skipped = List.copyOf(skipped);
        }

        public int removed() {
            return pruned.stream().mapToInt(p -> p.symbols().size()).sum();
        }

        public int requested() {
            return removed() + skipped.size();
        }
    }

    /** 一次摘除尝试：成功后的文本；失败时原文与原因。 */
    private record Removal(String text, String reason) {
        static Removal done(String text) {
            return new Removal(text, null);
        }

        static Removal fail(String text, String reason) {
            return new Removal(text, reason);
        }
    }

    /** 一行原文与它原本的行尾：删块时不能把 CRLF 文件改写成 LF，否则 diff 全是噪音。 */
    private record Line(String text, String eol) {
    }

    /** 与判定端同源，见 {@link JavaSource#STEP_ANNOTATION}。 */
    private static final Pattern ANNOTATION_LINE = JavaSource.STEP_ANNOTATION;

    private OrphanPruner() {}

    private static String fileName(Path file) {
        Path name = file.getFileName();
        return name == null ? "unnamed" : name.toString();
    }

    /** 兼容旧调用：只要删除明细。 */
    public static List<Pruned> prune(List<AssetImpact.Item> items, Path archiveDir, Path javaRoot)
            throws IOException {
        return pruneWithOutcome(items, archiveDir, javaRoot).pruned();
    }

    /**
     * 执行删除并给出三方对账。
     *
     * @param items      资产动作清单（只处理 {@code DELETE}）
     * @param archiveDir 归档目录（整份原文件复制到这里，按相对源码根的路径还原层级）
     * @param javaRoot   源码根；用于还原归档目录层级，避免同名文件互相覆盖
     * @throws IOException 读写失败
     */
    public static PruneOutcome pruneWithOutcome(List<AssetImpact.Item> items, Path archiveDir,
                                                Path javaRoot) throws IOException {
        Map<String, List<AssetImpact.Item>> byFile = new LinkedHashMap<>();
        for (AssetImpact.Item item : items) {
            if (item.action() != AssetImpact.Action.DELETE) {
                continue;
            }
            byFile.computeIfAbsent(item.file(), k -> new ArrayList<>()).add(item);
        }
        List<Pruned> pruned = new ArrayList<>();
        List<Skipped> skipped = new ArrayList<>();
        for (Map.Entry<String, List<AssetImpact.Item>> entry : byFile.entrySet()) {
            String path = entry.getKey();
            if (path.isEmpty()) {
                for (AssetImpact.Item item : entry.getValue()) {
                    skipped.add(new Skipped(path, item.symbol(), "no-file-path"));
                }
                continue;
            }
            Path file = Path.of(path);
            Path relative;
            try {
                relative = javaRoot == null ? Path.of(fileName(file))
                        : javaRoot.toAbsolutePath().normalize()
                                .relativize(file.toAbsolutePath().normalize());
            } catch (IllegalArgumentException e) {
                for (AssetImpact.Item item : entry.getValue()) {
                    skipped.add(new Skipped(path, item.symbol(), "outside-java-root"));
                }
                continue;
            }
            Path archived = archiveDir.resolve(relative);
            Path normalizedArchive = archiveDir.toAbsolutePath().normalize();
            Path normalizedArchived = archived.toAbsolutePath().normalize();
            if (!normalizedArchived.startsWith(normalizedArchive)) {
                for (AssetImpact.Item item : entry.getValue()) {
                    skipped.add(new Skipped(path, item.symbol(), "outside-java-root"));
                }
                continue;
            }
            if (hasSymlink(javaRoot, file) || hasSymlink(normalizedArchive, normalizedArchived)) {
                for (AssetImpact.Item item : entry.getValue()) {
                    skipped.add(new Skipped(path, item.symbol(), "symbolic-link"));
                }
                continue;
            }
            if (!Files.isRegularFile(file)) {
                for (AssetImpact.Item item : entry.getValue()) {
                    skipped.add(new Skipped(path, item.symbol(), "not-a-regular-file"));
                }
                continue;
            }
            String original = Files.readString(file, StandardCharsets.UTF_8);
            String text = original;
            List<String> removed = new ArrayList<>();
            for (AssetImpact.Item item : entry.getValue()) {
                Removal next = item.role().equals("pageObject")
                        ? removeFieldDetailed(text, item.symbol())
                        : removeMethodDetailed(text, item.symbol());
                if (next.text().equals(text)) {
                    skipped.add(new Skipped(path, item.symbol(),
                            next.reason() == null ? "unchanged" : next.reason()));
                } else {
                    text = next.text();
                    removed.add(item.symbol());
                }
            }
            if (removed.isEmpty()) {
                continue;
            }
            Path parent = archived.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            } else {
                Files.createDirectories(archiveDir);
            }
            atomicWrite(archived, original);
            atomicWrite(file, text);
            pruned.add(new Pruned(path, removed));
        }
        return new PruneOutcome(pruned, skipped);
    }

    /**
     * 检查受管路径（{@code base} 以下部分）是否存在符号链接；只查受管段，不误伤系统临时目录的目录联接。
     *
     * <p>拒绝符号链接而不跟随：{@link Files#isRegularFile} 会穿越链接，若目标位于受管源码树之外，
     * 读取/归档/改写会越界读到或动到外部文件；原子替换还会直接抹掉链接本身。
     */
    private static boolean hasSymlink(Path base, Path target) {
        Path absTarget = target.toAbsolutePath().normalize();
        Path absBase = base == null ? absTarget.getRoot() : base.toAbsolutePath().normalize();
        if (absBase == null) {
            absBase = absTarget;
        }
        Path relative;
        try {
            relative = absBase.relativize(absTarget);
        } catch (IllegalArgumentException e) {
            return true;   // 跨盘符：无法判定为受管路径，fail-closed
        }
        if (relative.isAbsolute() || relative.startsWith("..")) {
            return true;
        }
        Path current = absBase;
        for (Path segment : relative) {
            current = current.resolve(segment);
            if (Files.isSymbolicLink(current)) {
                return true;
            }
        }
        return false;
    }

    /** 临时文件 + 原子替换：两个 pw gen 并发删同一文件时不会互相写出半截源码。 */
    private static void atomicWrite(Path file, String content) throws IOException {
        Path dir = file.getParent();
        Path tmp = Files.createTempFile(dir == null ? Path.of(".") : dir, ".prune-", ".tmp");
        try {
            Files.writeString(tmp, content, StandardCharsets.UTF_8);
            try {
                Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    /**
     * 摘掉标注了该句式的方法（含它前面的 Javadoc）。
     *
     * <p>注解句式里的 {@code {string}} 和方法体字符串里的 {@code "{"} 都是字面量，不是代码块边界；
     * 花括号配平必须在遮罩掉字面量与注释后的文本上做。匹配不唯一或找不到完整方法体时保持原文，
     * 并把原因交给上层报成显式失败，而不是静默留下一个没有注解的方法。</p>
     */
    static String removeMethod(String text, String phrase) {
        return removeMethodDetailed(text, phrase).text();
    }

    static Removal removeMethodDetailed(String text, String phrase) {
        List<Line> lines = splitLines(text);
        List<Line> structural = splitLines(JavaSource.maskNonCode(text));
        if (structural.size() != lines.size()) {
            return Removal.fail(text, "line-mask-mismatch");
        }
        int start = -1;
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i).text();
            Matcher matcher = ANNOTATION_LINE.matcher(line);
            if (!matcher.find() || !unescape(matcher.group(1)).equals(phrase)) {
                continue;
            }
            //  注释/字符串里的 @Then(...) 在遮罩文本里不是 '@'，不能当成定义
            String structuralLine = structural.get(i).text();
            int pos = matcher.start();
            if (pos >= structuralLine.length() || structuralLine.charAt(pos) != '@') {
                continue;
            }
            //  inline 只允许跟在修饰符之后：同一行还有别的代码时整行摘除会误伤，宁可报 skipped
            String prefix = line.substring(0, pos);
            if (!prefix.isBlank() && !prefix.matches(
                    "\\s*(?:(?:public|private|protected|static|final|synchronized|abstract|native|default|strictfp)\\s+)*")) {
                return Removal.fail(text, "unsupported-inline-form");
            }
            if (start >= 0) {
                return Removal.fail(text, "ambiguous");
            }
            start = i;
        }
        if (start < 0) {
            return Removal.fail(text, "no-matching-annotation");
        }
        int open = -1;
        for (int i = start; i < structural.size(); i++) {
            String line = structural.get(i).text();
            if (line.indexOf('{') >= 0) {
                open = i;
                break;
            }
            if (line.trim().endsWith(";")) {
                return Removal.fail(text, "declaration-not-found");
            }
        }
        if (open < 0) {
            return Removal.fail(text, "method-body-not-found");
        }
        int depth = 0;
        int end = -1;
        for (int i = open; i < structural.size(); i++) {
            for (char c : structural.get(i).text().toCharArray()) {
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
            return Removal.fail(text, "method-body-not-found");
        }
        int from = start;
        while (from > 0 && isJavadocLine(lines.get(from - 1).text())) {
            from--;
        }
        String result = join(lines, from, end);
        if (!structurallySound(text, result)) {
            return Removal.fail(text, "structure-check-failed");
        }
        return Removal.done(result);
    }

    /**
     * 摘掉该字段的注解与声明行。
     *
     * <p>{@code @RoleElement(...)} 允许跨行，修饰符允许 {@code private static final} 这类组合；
     * 只要注解与声明之间还是注解/空白就继续找，找到字段声明才整块删。找不到就原样返回并给出原因。</p>
     */
    static String removeField(String text, String field) {
        return removeFieldDetailed(text, field).text();
    }

    static Removal removeFieldDetailed(String text, String field) {
        List<Line> lines = splitLines(text);
        Pattern declaration = Pattern.compile("\\b" + Pattern.quote(field) + "\\s*[;=]");
        int from = -1;
        int to = -1;
        int matches = 0;
        for (int i = 0; i < lines.size(); i++) {
            if (!lines.get(i).text().contains("@RoleElement")) {
                continue;
            }
            int parens = count(lines.get(i).text(), '(') - count(lines.get(i).text(), ')');
            int k = i + 1;
            while (parens > 0 && k < Math.min(i + 12, lines.size())) {
                parens += count(lines.get(k).text(), '(') - count(lines.get(k).text(), ')');
                k++;
            }
            for (int m = k; m < Math.min(k + 3, lines.size()); m++) {
                String candidate = lines.get(m).text();
                if (declaration.matcher(candidate).find()) {
                    matches++;
                    if (matches == 1) {
                        from = i;
                        to = m;
                    }
                    break;
                }
                if (!candidate.trim().startsWith("@") && !candidate.trim().isEmpty()) {
                    break;
                }
            }
        }
        if (matches == 0) {
            return Removal.fail(text, "declaration-not-found");
        }
        //  同文件同名字段：只删一条会让孤儿继续活着，必须当成 ambiguous 上报
        if (matches > 1) {
            return Removal.fail(text, "ambiguous");
        }
        String result = join(lines, from, to);
        if (!structurallySound(text, result)) {
            return Removal.fail(text, "structure-check-failed");
        }
        return Removal.done(result);
    }

    /** 删完必须仍是一个结构完整的 Java 文件，否则宁可报 skipped 也不写坏源码。 */
    private static boolean structurallySound(String original, String result) {
        String masked = JavaSource.maskNonCode(result);
        if (!balanced(masked, '{', '}') || !balanced(masked, '(', ')') || !balanced(masked, '[', ']')) {
            return false;
        }
        Pattern type = Pattern.compile("\\b(?:class|interface|enum|record)\\s+[A-Za-z_$][\\w$]*");
        if (countMatches(type, original) != countMatches(type, result)) {
            return false;
        }
        return masked.stripTrailing().endsWith("}");
    }

    private static boolean balanced(String text, char open, char close) {
        int depth = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == open) {
                depth++;
            } else if (c == close && --depth < 0) {
                return false;
            }
        }
        return depth == 0;
    }

    private static int countMatches(Pattern pattern, String text) {
        int total = 0;
        Matcher matcher = pattern.matcher(text);
        while (matcher.find()) {
            total++;
        }
        return total;
    }

    /** 按行尾切片：每行记住自己的 CRLF / LF / CR，删块时其余行一个字节都不动。 */
    private static List<Line> splitLines(String text) {
        List<Line> lines = new ArrayList<>();
        int i = 0;
        while (i < text.length()) {
            int j = i;
            while (j < text.length() && text.charAt(j) != '\n' && text.charAt(j) != '\r') {
                j++;
            }
            String content = text.substring(i, j);
            String eol = "";
            if (j < text.length()) {
                if (text.charAt(j) == '\r' && j + 1 < text.length() && text.charAt(j + 1) == '\n') {
                    eol = "\r\n";
                    j += 2;
                } else {
                    eol = String.valueOf(text.charAt(j));
                    j++;
                }
            }
            lines.add(new Line(content, eol));
            i = j;
        }
        return lines;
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

    /** 删掉 [from, to]，并消掉因此产生的连续空行；其余行连同原行尾原样拼回。 */
    private static String join(List<Line> lines, int from, int to) {
        int extra = -1;
        if (from > 0 && to + 1 < lines.size()
                && lines.get(from - 1).text().isBlank()
                && lines.get(to + 1).text().isBlank()) {
            extra = to + 1;
        }
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < lines.size(); i++) {
            if ((i >= from && i <= to) || i == extra) {
                continue;
            }
            Line line = lines.get(i);
            out.append(line.text()).append(line.eol());
        }
        return out.toString();
    }

    private static String unescape(String raw) {
        return raw.replace("\\\"", "\"").replace("\\\\", "\\");
    }
}
