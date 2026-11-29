package com.hsbc.cmb.hk.dbb.automation.framework.testsupport;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/**
 * 线程优先级策略的<b>源码层形态守卫</b>：断言生产代码里除 {@code FrameworkThreads} 外无人直接
 * 调用 {@link Thread#setPriority(int)}。
 *
 * <p><b>为什么用形态规则而不是逐点断言</b>：优先级错配表现为"某线程在某负载下被饿死"，
 * 无法用单点用例覆盖；而"谁有权决定优先级"是可枚举的形态约束。把它写成守卫后，
 * 未来新增线程若绕过角色（重新手写 {@code new Thread} + {@code setPriority}）会立即失败。</p>
 *
 * <p><b>@apiNote framework-internal（仅测试使用；经 test-jar 供各模块测试复用）</b>。</p>
 */
public final class ThreadPolicyScan {

    /** 唯一允许调用 {@code setPriority} 的类（策略真值来源，位于 pw-core）。 */
    public static final String POLICY_CLASS = "FrameworkThreads.java";

    private static final String SOURCE_ROOT = "src/main/java";
    private static final String FORBIDDEN = "setPriority(";

    private ThreadPolicyScan() {
    }

    /** 当前模块的生产源码根（Surefire 会设置 {@code basedir}；IDE 下 cwd 即模块目录）。 */
    public static Path moduleSourceRoot() {
        return Path.of(System.getProperty("basedir", "."), SOURCE_ROOT);
    }

    /**
     * 扫描 {@code sourceRoot} 下全部生产源码，断言优先级只由策略类决定。
     *
     * @param sourceRoot          生产源码根（通常是 {@code <module>/src/main/java}）
     * @param mustContainFileName 该模块必有的一个源文件名：用于证明扫描根没指错。
     *                            没有这道校验时，路径错位会让守卫静默通过、退化成装饰。
     */
    public static void assertOnlyPolicyClassSetsPriority(Path sourceRoot, String mustContainFileName) {
        if (!Files.isDirectory(sourceRoot)) {
            throw new AssertionError("线程策略守卫：扫描根不存在 -> " + sourceRoot.toAbsolutePath());
        }
        List<String> violations = new ArrayList<>();
        boolean[] sentinelSeen = {false};
        try (Stream<Path> files = Files.walk(sourceRoot)) {
            files.filter(p -> p.toString().endsWith(".java"))
                    .sorted()
                    .forEach(p -> scan(p, mustContainFileName, violations, sentinelSeen));
        } catch (IOException e) {
            throw new UncheckedIOException("cannot scan " + sourceRoot.toAbsolutePath(), e);
        }
        if (!sentinelSeen[0]) {
            throw new AssertionError("线程策略守卫：在 " + sourceRoot.toAbsolutePath()
                    + " 下找不到 " + mustContainFileName + "，扫描根可能错位");
        }
        if (!violations.isEmpty()) {
            throw new AssertionError("线程优先级必须只由 " + POLICY_CLASS + " 按角色决定，但发现直接设置：\n  "
                    + String.join("\n  ", violations));
        }
    }

    private static void scan(Path file, String sentinel, List<String> violations, boolean[] sentinelSeen) {
        Path fileNamePart = file.getFileName();
        String fileName = fileNamePart == null ? "" : fileNamePart.toString();
        if (fileName.equals(sentinel)) {
            sentinelSeen[0] = true;
        }
        if (POLICY_CLASS.equals(fileName)) {
            return;
        }
        List<String> lines;
        try {
            lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read " + file.toAbsolutePath(), e);
        }
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).contains(FORBIDDEN)) {
                violations.add(file + ":" + (i + 1) + "  " + lines.get(i).trim());
            }
        }
    }
}
