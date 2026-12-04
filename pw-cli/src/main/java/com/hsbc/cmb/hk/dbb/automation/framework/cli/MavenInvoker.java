package com.hsbc.cmb.hk.dbb.automation.framework.cli;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/**
 * 启动一次 Maven 子进程并把输出重定向到日志文件。
 *
 * <p>为什么不让调用方各自 {@code ProcessBuilder}：`run` 与 `check` 都要回答同一组问题——
 * 找不到 mvn 怎么报、日志写到哪、被中断了算什么。两处各写一遍，迟早出现"这边说环境不就绪、
 * 那边说执行失败"的分叉。</p>
 *
 * <p>输出直接重定向到文件而不是接管道：Maven 会打几十 MB，读得慢的管道会把子进程写阻塞，
 * 表现就是"卡住不动"。</p>
 */
final class MavenInvoker {

    /** 无法启动（找不到可执行文件 / 被中断）时的哨兵退出码。 */
    static final int CANNOT_START = Integer.MIN_VALUE;

    private MavenInvoker() {
    }

    record Outcome(int exitCode, long durationMs) {

        boolean started() {
            return exitCode != CANNOT_START;
        }
    }

    static Outcome invoke(Path workingDir, List<String> command, Path log, PrintStream err) {
        long startNanos = System.nanoTime();
        Process process;
        try {
            process = new ProcessBuilder(command)
                    .directory(workingDir.toFile())
                    .redirectErrorStream(true)
                    .redirectOutput(log.toFile())
                    .start();
        } catch (IOException e) {
            err.println("无法启动 Maven：" + e.getMessage());
            err.println("提示：用 --mvn <全路径> 指定（Windows 通常是 mvn.cmd）。");
            return new Outcome(CANNOT_START, elapsedMillis(startNanos));
        }
        try {
            return new Outcome(process.waitFor(), elapsedMillis(startNanos));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            err.println("执行被中断，Maven 子进程的退出码未知。");
            return new Outcome(CANNOT_START, elapsedMillis(startNanos));
        }
    }

    /** 平台默认的 mvn 可执行文件：Windows 上是批处理，必须带扩展名才能被 CreateProcess 找到。 */
    static String defaultExecutable() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win") ? "mvn.cmd" : "mvn";
    }

    private static long elapsedMillis(long startNanos) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
    }
}
