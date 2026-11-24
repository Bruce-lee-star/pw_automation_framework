package com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen;

import com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.codegen.CodegenMarkers;
import com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.codegen.MultiPageCodegen;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 把面板里「只能看」的三栏产物落成可直接拷进工程的 {@code .java} 文件。
 *
 * <p>面板是只读 Monaco 编辑器且会话结束后句柄释放，产物没有出口（评审 P0-6）。这里按
 * {@link MultiPageCodegen.CodeBlock} 的标签（类名）逐块写文件：一个块 = 一个 Java 文件，
 * 不使用拼接的 {@code pageCode}（那里面可能有多个 public class，单文件放不下）。
 *
 * <p>文件名一律净化为 {@code [A-Za-z0-9_]}，杜绝由页面 URL / 类名拼出路径穿越；重名追加序号，
 * 绝不覆盖同一轮里已写出的文件。写盘使用 UTF-8 无 BOM，与本仓 Java 源码一致。
 */
final class CodegenExporter {

    private CodegenExporter() {
    }

    /**
     * 导出最近一次生成结果。
     *
     * @param result 生成结果（{@code null} 表示尚未生成）
     * @param dir    目标目录；不存在时自动创建（含父目录）
     * @return 实际写入的目录
     * @throws IllegalStateException 尚无产物
     * @throws IOException           目录创建 / 写盘失败
     */
    static Path export(MultiPageCodegen.MultiPageResult result, Path dir) throws IOException {
        if (result == null) throw new IllegalStateException("no generated code yet - start a session first");
        if (dir == null) throw new IllegalArgumentException("export dir must not be null");
        Files.createDirectories(dir);

        List<MultiPageCodegen.CodeBlock> blocks = new ArrayList<>();
        append(blocks, result.pageBlocks);
        append(blocks, result.stepBlocks);
        append(blocks, result.assertBlocks);

        Set<String> used = new HashSet<>();
        int written = 0;
        for (MultiPageCodegen.CodeBlock b : blocks) {
            if (b == null || b.code == null || b.code.isBlank()) continue;
            // P2-04：Java 要求 public 类名 == 文件名。文件名必须以源码里的 public class 名为准，
            // 不能只净化 label（label 含中文/空格时会被 sanitize 成下划线，产物拷进工程即编译失败）。
            // 类名是合法 Java 标识符（可含 Unicode 字母），不含路径分隔符，直接用作文件名是安全的。
            String className = publicClassName(b.code);
            String base = (className != null && !className.isBlank()) ? className : sanitize(b.label);
            Path pkgDir = packageDir(dir, b.code);
            Files.createDirectories(pkgDir);
            String name = uniqueName(base, used, pkgDir);
            // R5-20：文件名若因重名变成 Foo_2.java，源码里的 public class 必须同步改成 Foo_2，
            // 否则拷进工程类名与文件名不一致，整包编译失败。
            String code = (className != null && !className.equals(name))
                    ? renamePublicClass(b.code, className, name) : b.code;
            Files.writeString(pkgDir.resolve(name + ".java"), code, StandardCharsets.UTF_8);
            written++;
        }
        if (written == 0) throw new IllegalStateException("generated code is empty - nothing to export");
        return dir;
    }

    /**
     * 从源码首部的 {@code package} 声明推出子目录（{@code a.b.c → dir/a/b/c}），
     * 使产物拷进 {@code src/main/java} 后路径与包名一致，无需手工归位（评审 N-06）。
     *
     * <p>只接受合法 Java 标识符段：{@code package ../../evil;} 这类声明一律视为「无包」，
     * 产物仍写在 {@code dir} 根部——导出内容里出现的字符串绝不参与路径拼接。
     */
    static Path packageDir(Path dir, String code) {
        String pkg = packageOf(code);
        if (pkg.isEmpty()) return dir;
        Path p = dir;
        for (String seg : pkg.split("\\.")) p = p.resolve(seg);
        return p;
    }

    /**
     * 取源码里的 {@code public class/interface/enum 名}（P2-04）：文件名必须与之同名。
     * 只接受合法 Java 标识符（可含 Unicode 字母），杜绝由注释/字符串里的伪造声明参与命名。
     */
    static String publicClassName(String code) {
        if (code == null) return null;
        // 注释/字符串里的伪声明不能参与文件名决策：先把这些区域按行结构抹掉。
        String scan = codeOnly(code);
        for (String line : scan.split("\\R")) {
            String t = line.trim();
            for (String kw : new String[]{"public class ", "public interface ", "public enum "}) {
                if (!t.startsWith(kw)) continue;
                String rest = t.substring(kw.length()).trim();
                int end = 0;
                while (end < rest.length() && (Character.isJavaIdentifierPart(rest.charAt(end))
                        || rest.charAt(end) == '$')) end++;
                String name = rest.substring(0, end);
                if (!name.isEmpty() && Character.isJavaIdentifierStart(name.charAt(0))) return name;
            }
        }
        return null;
    }

    /** 抹掉注释与字符/字符串字面量内容，保留换行与代码区原样，供声明扫描和标识符替换共用。 */
    private static String codeOnly(String code) {
        StringBuilder out = new StringBuilder(code.length());
        boolean lineComment = false, blockComment = false, inString = false, inChar = false;
        for (int i = 0; i < code.length(); ) {
            char c = code.charAt(i);
            char n = i + 1 < code.length() ? code.charAt(i + 1) : '\0';
            if (lineComment) {
                if (c == '\n') { lineComment = false; out.append(c); } else out.append(' ');
                i++;
            } else if (blockComment) {
                if (c == '*' && n == '/') { blockComment = false; out.append("  "); i += 2; }
                else { out.append(c == '\n' ? '\n' : ' '); i++; }
            } else if (inString || inChar) {
                char quote = inString ? '"' : '\'';
                if (c == '\\' && n != '\0') { out.append("  "); i += 2; }
                else if (c == quote) { out.append(c); i++; if (inString) inString = false; else inChar = false; }
                else { out.append(c == '\n' ? '\n' : ' '); i++; }
            } else if (c == '/' && n == '/') {
                lineComment = true; out.append("  "); i += 2;
            } else if (c == '/' && n == '*') {
                blockComment = true; out.append("  "); i += 2;
            } else if (c == '"') {
                inString = true; out.append(c); i++;
            } else if (c == '\'') {
                inChar = true; out.append(c); i++;
            } else {
                out.append(c); i++;
            }
        }
        return out.toString();
    }

    /** 源码首部的 package 声明；没有声明或声明非法时返回空串。 */
    static String packageOf(String code) {
        if (code == null) return "";
        for (String line : code.split("\\R")) {
            String t = line.trim();
            if (!t.startsWith("package ")) continue;
            if (!t.endsWith(";")) return "";
            String pkg = t.substring("package ".length(), t.length() - 1).trim();
            // 严格白名单：段必须是 Java 标识符，杜绝 ".." / 绝对路径 / 分隔符注入。
            return pkg.matches("[A-Za-z_$][A-Za-z0-9_$]*(\\.[A-Za-z_$][A-Za-z0-9_$]*)*")
                    ? pkg : "";
        }
        return "";
    }

    private static void append(List<MultiPageCodegen.CodeBlock> out,
                               List<MultiPageCodegen.CodeBlock> blocks) {
        if (blocks != null) out.addAll(blocks);
    }

    /** 类名可能含中文 / 空格 / 路径分隔符，一律落成安全的 ASCII 文件名。 */
    static String sanitize(String label) {
        if (label == null || label.isBlank()) return "GeneratedCode";
        String cleaned = label.replaceAll("[^A-Za-z0-9_]", "_");
        // 类名不能以数字开头（Java 文件名通常与类名一致）
        if (cleaned.isEmpty()) return "GeneratedCode";
        if (Character.isDigit(cleaned.charAt(0))) cleaned = "Code_" + cleaned;
        return cleaned.toLowerCase(Locale.ROOT).endsWith(".java")
                ? cleaned.substring(0, cleaned.length() - 5) : cleaned;
    }

    private static String uniqueName(String base, Set<String> used, Path pkgDir) {
        String candidate = base;
        int n = 2;
        // N-07：同批重名仍要让位；磁盘上已有的「本工具生成」文件允许覆盖更新，
        // 但无 GENERATED_MARKER 的用户文件绝不动（首行标记即冲突判据）。
        while (used.contains(candidate) || !canOverwrite(pkgDir.resolve(candidate + ".java"))) {
            candidate = base + "_" + n++;
        }
        used.add(candidate);
        return candidate;
    }

    private static boolean canOverwrite(Path file) {
        if (!Files.exists(file)) return true;
        try (var lines = Files.lines(file, StandardCharsets.UTF_8)) {
            return lines.limit(10).anyMatch(line -> line.contains(CodegenMarkers.GENERATED_MARKER));
        } catch (IOException e) {
            return false; // 读不了就当作用户文件，保守让位
        }
    }

    /** 类名改名：同步替换声明、构造器与所有类型引用（跳过注释/字面量，保留标识符边界）。 */
    private static String renamePublicClass(String code, String oldName, String newName) {
        if (code == null || oldName == null || newName == null) return code;
        String scan = codeOnly(code);
        Pattern token = Pattern.compile("(?<![\\w$])" + Pattern.quote(oldName) + "(?![\\w$])");
        Matcher m = token.matcher(scan);
        StringBuilder out = new StringBuilder(code.length());
        int last = 0;
        while (m.find()) {
            out.append(code, last, m.start()).append(newName);
            last = m.end();
        }
        if (last == 0) return code;
        return out.append(code, last, code.length()).toString();
    }
}
