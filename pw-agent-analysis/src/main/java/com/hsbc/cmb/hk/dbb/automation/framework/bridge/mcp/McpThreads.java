package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp;

import java.io.PrintStream;

/**
 * 桥内线程创建与转储的唯一入口。
 *
 * <p>为什么必须收口：线程名是排障时唯一的“坐标”。裸 {@code new Thread(...)} 散落在各处时，
 * 关闭宽限期超时只能看到一堆 {@code pool-N-thread-M}，无法判断是读线程还是某一代 worker。
 * 因此本模块内的线程一律经此创建，并统一带上前缀、daemon 属性与未捕获异常处理。</p>
 */
final class McpThreads {

    static final String STDIN_READER = "pw-mcp-stdin-reader";
    static final String WORKER_PREFIX = "pw-mcp-tool-worker-";
    static final String AUDIT_WRITER = "pw-mcp-audit-writer";

    private McpThreads() {
    }

    /**
     * 创建一个 daemon 线程：未捕获异常写 stderr 并计数，绝不静默消失。
     *
     * @param name 线程名（调用方负责带前缀与代际号）
     * @param body 线程体
     * @param err  诊断输出（协议 stdout 已被占用）
     * @param metrics 可为 null；非空时累计 {@code mcp.thread.uncaught}
     */
    static Thread newDaemon(String name, Runnable body, PrintStream err, McpMetrics metrics) {
        Thread thread = new Thread(body, name);
        thread.setDaemon(true);
        thread.setPriority(Thread.NORM_PRIORITY);
        thread.setUncaughtExceptionHandler((t, e) -> {
            if (metrics != null) {
                metrics.threadUncaught();
            }
            if (err != null) {
                err.println("[mcp] thread '" + t.getName() + "' terminated abnormally: " + e);
            }
        });
        return thread;
    }

    /**
     * 只转储指定前缀的线程（名字、状态、栈），避免把整个 JVM 的线程刷进日志。
     *
     * @return 匹配到的线程数；0 表示没有残留
     */
    static int dumpThreads(String namePrefix, PrintStream out) {
        if (out == null) {
            return 0;
        }
        int matched = 0;
        for (Thread thread : Thread.getAllStackTraces().keySet()) {
            if (!thread.getName().startsWith(namePrefix)) {
                continue;
            }
            matched++;
            out.println("[mcp] thread-dump " + thread.getName() + " state=" + thread.getState()
                    + " daemon=" + thread.isDaemon());
            for (StackTraceElement element : thread.getStackTrace()) {
                out.println("[mcp]     at " + element);
            }
        }
        return matched;
    }
}
