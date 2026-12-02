package com.hsbc.cmb.hk.dbb.automation.framework.testsupport;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 框架<b>形态守卫</b>：把"决策权只能属于某个类"这类约束写成可执行的源码扫描。
 *
 * <p><b>为什么用形态规则而不是逐点断言</b>：线程优先级错配、时间源旁路这类问题表现为
 * "某处在某负载/某测试下才异常"，无法用单点用例覆盖；而"谁有权决定"是可枚举的形态约束。
 * 写成守卫后，未来新增代码若绕过出口会立即失败，而不是等下一次抖动。</p>
 *
 * <p>当前守卫两条：
 * <ol>
 *   <li>{@link #assertPriorityOnlyByPolicyClass}：优先级只能由 {@code FrameworkThreads} 决定；</li>
 *   <li>{@link #assertTimeOnlyByPolicyClass}：当前时间只能由 {@code FrameworkClock} 读取。</li>
 * </ol>
 *
 * <p><b>@apiNote framework-internal（仅测试使用；经 test-jar 供各模块测试复用）</b>。</p>
 */
public final class FrameworkSourceScan {

    /** 允许决定线程优先级的类。 */
    public static final String THREAD_POLICY_CLASS = "FrameworkThreads.java";

    /** 允许读系统时间的类。 */
    public static final String TIME_POLICY_CLASS = "FrameworkClock.java";

    private static final String SOURCE_ROOT = "src/main/java";

    private static final String[] PRIORITY_FORBIDDEN = {"setPriority\\("};

    /** 只匹配真正的无参系统时钟读取；注入的 {@code Clock} 实例不算旁路。 */
    private static final String[] TIME_FORBIDDEN = {
            "System\\.nanoTime\\(\\s*\\)", "System\\.currentTimeMillis\\(\\s*\\)",
            "Instant\\.now\\(\\s*\\)", "LocalDateTime\\.now\\(\\s*\\)"
    };

    private FrameworkSourceScan() {
    }

    /** 当前模块的生产源码根（Surefire 会设置 {@code basedir}；IDE 下 cwd 即模块目录）。 */
    public static Path moduleSourceRoot() {
        return Path.of(System.getProperty("basedir", "."), SOURCE_ROOT);
    }

    /**
     * 断言优先级只由 {@link #THREAD_POLICY_CLASS} 决定。
     *
     * @param sourceRoot          生产源码根
     * @param mustContainFileName 该模块必有的源文件名：证明扫描根没指错
     */
    public static void assertPriorityOnlyByPolicyClass(Path sourceRoot, String mustContainFileName) {
        scan(sourceRoot, mustContainFileName, THREAD_POLICY_CLASS, "线程优先级", PRIORITY_FORBIDDEN);
    }

    /**
     * 断言当前时间只由 {@link #TIME_POLICY_CLASS} 读取。
     *
     * @param sourceRoot          生产源码根
     * @param mustContainFileName 该模块必有的源文件名：证明扫描根没指错
     */
    public static void assertTimeOnlyByPolicyClass(Path sourceRoot, String mustContainFileName) {
        scan(sourceRoot, mustContainFileName, TIME_POLICY_CLASS, "当前时间", TIME_FORBIDDEN);
    }

    private static void scan(Path sourceRoot, String sentinel, String policyClass,
                            String label, String[] forbidden) {
        if (!Files.isDirectory(sourceRoot)) {
            throw new AssertionError(label + "守卫：扫描根不存在 -> " + sourceRoot.toAbsolutePath());
        }
        List<String> violations = new ArrayList<>();
        boolean[] sentinelSeen = {false};
        try (Stream<Path> files = Files.walk(sourceRoot)) {
            files.filter(p -> p.toString().endsWith(".java"))
                    .sorted()
                    .forEach(p -> scanFile(p, sentinel, policyClass, forbidden, violations, sentinelSeen));
        } catch (IOException e) {
            throw new UncheckedIOException("cannot scan " + sourceRoot.toAbsolutePath(), e);
        }
        if (!sentinelSeen[0]) {
            throw new AssertionError(label + "守卫：在 " + sourceRoot.toAbsolutePath()
                    + " 下找不到 " + sentinel + "，扫描根可能错位");
        }
        if (!violations.isEmpty()) {
            throw new AssertionError(label + "必须只由 " + policyClass + " 决定，但发现旁路：\n  "
                    + String.join("\n  ", violations));
        }
    }

    private static void scanFile(Path file, String sentinel, String policyClass, String[] forbidden,
                                 List<String> violations, boolean[] sentinelSeen) {
        Path fileNamePart = file.getFileName();
        String fileName = fileNamePart == null ? "" : fileNamePart.toString();
        if (fileName.equals(sentinel)) {
            sentinelSeen[0] = true;
        }
        if (policyClass.equals(fileName)) {
            return;
        }
        List<String> lines;
        try {
            lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read " + file.toAbsolutePath(), e);
        }
        List<Pattern> rules = new ArrayList<>();
        for (String pattern : forbidden) {
            rules.add(Pattern.compile(pattern));
        }
        // 注释只是说明政策，不是绕过政策；字符串字面量也要保留在代码视图内，避免误报 URL 中的 //。
        List<String> codeLines = stripComments(lines);
        for (int i = 0; i < codeLines.size(); i++) {
            String line = codeLines.get(i);
            for (Pattern rule : rules) {
                if (rule.matcher(line).find()) {
                    violations.add(file + ":" + (i + 1) + "  " + line.trim());
                    break;
                }
            }
        }
    }

    /** 把行注释与块注释替换成空白，保留字符串 / 字符字面量与行号。 */
    private static List<String> stripComments(List<String> lines) {
        List<String> result = new ArrayList<>(lines.size());
        boolean inBlock = false;
        for (String line : lines) {
            StringBuilder code = new StringBuilder(line.length());
            boolean inString = false;
            boolean inChar = false;
            for (int i = 0; i < line.length(); i++) {
                char c = line.charAt(i);
                char next = i + 1 < line.length() ? line.charAt(i + 1) : '\0';
                if (inBlock) {
                    code.append(' ');
                    if (c == '*' && next == '/') {
                        inBlock = false;
                        i++;
                        code.append(' ');
                    }
                    continue;
                }
                if (inString || inChar) {
                    code.append(c);
                    if (c == '\\' && next != '\0') {
                        code.append(next);
                        i++;
                    } else if ((inString && c == '"') || (inChar && c == '\'')) {
                        inString = false;
                        inChar = false;
                    }
                    continue;
                }
                if (c == '/' && next == '/') {
                    break;
                }
                if (c == '/' && next == '*') {
                    inBlock = true;
                    code.append("  ");
                    i++;
                    continue;
                }
                code.append(c);
                if (c == '"') {
                    inString = true;
                } else if (c == '\'') {
                    inChar = true;
                }
            }
            result.add(code.toString());
        }
        return result;
    }
}
