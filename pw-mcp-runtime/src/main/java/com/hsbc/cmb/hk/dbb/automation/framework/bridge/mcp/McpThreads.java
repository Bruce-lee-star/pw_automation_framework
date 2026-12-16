package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp;

import java.io.PrintStream;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 桥内线程创建与转储的唯一入口。
 *
 * <p>为什么必须收口：线程名是排障时唯一的“坐标”。裸 {@code new Thread(...)} 散落在各处时，
 * 关闭宽限期超时只能看到一堆 {@code pool-N-thread-M}，无法判断是读线程还是某一代 worker。
 * 因此本模块内的线程一律经此创建，并统一带上前缀、daemon 属性与未捕获异常处理。</p>
 *
 * <p><b>实例归属</b>：每个 {@link McpServerRuntime} 拥有独立 {@link ThreadGroup}，创建/收尾时
 * 通过 {@link #enterGroup(ThreadGroup)} 把当前线程绑定到该组；组内新建的线程（含
 * {@code InheritableThreadLocal} 传播到的 worker / 清理线程）都落在这个组里。这样
 * {@link #joinThreadsWithPrefix} 与 {@link #dumpThreads} 只看见“本实例”的线程，
 * 同 JVM 多桥（测试/嵌入式）不会互相把对方的 worker 算进关闭预算。</p>
 */
final class McpThreads {

    static final String STDIN_READER = "pw-mcp-stdin-reader";
    static final String STDOUT_WRITER = "pw-mcp-stdout-writer";
    static final String WORKER_PREFIX = "pw-mcp-tool-worker-";
    static final String AUDIT_WRITER = "pw-mcp-audit-writer";
    static final String AUDIT_LIMITER_FLUSH = "pw-mcp-audit-limiter-flush";
    static final String CANCEL_CLEANUP = "pw-mcp-cancel-cleanup";

    private static final InheritableThreadLocal<ThreadGroup> CURRENT_GROUP = new InheritableThreadLocal<>();
    private static final AtomicInteger GROUP_SEQUENCE = new AtomicInteger();

    private McpThreads() {
    }

    /** 为一个 runtime 创建独立的线程组；不要设为 daemon 组，否则空组会被自动销毁、后续建线程失败。 */
    static ThreadGroup newRuntimeThreadGroup() {
        return new ThreadGroup("pw-mcp-runtime-" + GROUP_SEQUENCE.incrementAndGet());
    }

    /** 绑定当前线程到指定 runtime 组，返回之前的绑定（可为 null）。 */
    static ThreadGroup enterGroup(ThreadGroup group) {
        ThreadGroup previous = CURRENT_GROUP.get();
        if (group == null) {
            CURRENT_GROUP.remove();
        } else {
            CURRENT_GROUP.set(group);
        }
        return previous;
    }

    /** 恢复之前的绑定；null 表示清除，避免线程复用（如 ForkJoinPool）把实例归属带出去。 */
    static void exitGroup(ThreadGroup previous) {
        if (previous == null) {
            CURRENT_GROUP.remove();
        } else {
            CURRENT_GROUP.set(previous);
        }
    }

    static ThreadGroup currentGroup() {
        return CURRENT_GROUP.get();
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
        ThreadGroup group = CURRENT_GROUP.get();
        Thread thread = group == null ? new Thread(body, name) : new Thread(group, body, name);
        thread.setDaemon(true);
        thread.setPriority(Thread.NORM_PRIORITY);
        //  先落日志再计数：计数是"这条告警已经可见"的证据。
        //  反过来（先计数后打印）会让观察方在 stderr 尚未写出时就判定"已告警"，
        //  一个真实的线程崩溃现场会被读成"静默消失"。
        thread.setUncaughtExceptionHandler((t, e) -> {
            if (err != null) {
                McpProtocol.diagError(err, "[mcp][error] thread '" + t.getName() + "' terminated abnormally: " + e);
            }
            if (metrics != null) {
                metrics.threadUncaught();
            }
        });
        return thread;
    }

    /**
     * 关桥时等待某一类线程收尾：按前缀逐个 {@code join}，总预算 {@code millis}。
     *
     * <p>只用于进程收尾（EOF / SIGTERM）：调用方需要“让在途 worker 把最后一条审计写完”
     * 再关审计 sink。预算必须有界——Playwright 原生调用不响应中断，等不到就留证退出。</p>
     *
     * @return 仍然存活的匹配线程数（0 表示已全部结束）
     */
    static int joinThreadsWithPrefix(String namePrefix, long millis) {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(
                Math.max(0L, millis));
        int alive = 0;
        ThreadGroup group = CURRENT_GROUP.get();
        for (Thread thread : candidateThreads(group)) {
            if (!thread.getName().startsWith(namePrefix) || thread == Thread.currentThread()) {
                continue;
            }
            if (group != null && thread.getThreadGroup() != group) {
                //  别的 runtime 实例的同名 worker 不在本实例关闭预算里。
                continue;
            }
            long remaining = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
            if (remaining <= 0L) {
                alive++;
                continue;
            }
            try {
                thread.join(remaining);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return alive + 1;
            }
            if (thread.isAlive()) {
                alive++;
            }
        }
        return alive;
    }

    /**
     * 有界执行一个关闭动作：关闭链里的原生调用可能挂死，进程退出不能被它拖住。
     *
     * @return true=在预算内完成；false=超时（线程仍在跑，调用方据此留证/降级）
     */
    static boolean runBounded(String name, long millis, Runnable body, PrintStream err) {
        Thread thread = newDaemon(name, () -> {
            try {
                body.run();
            } catch (Throwable t) {
                if (err != null) {
                    McpProtocol.diagError(err, "[mcp][error] bounded task '" + name + "' failed: " + t);
                }
            }
        }, err, null);
        thread.start();
        try {
            thread.join(Math.max(0L, millis));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (thread.isAlive()) {
            if (err != null) {
                McpProtocol.diagWarn(err, "[mcp][warn] bounded task '" + name + "' still running after " + millis
                        + "ms; giving up on it so the process can exit");
            }
            dumpThreads(name, err);
            return false;
        }
        return true;
    }

    /**
     * 只转储指定前缀的线程（名字、状态、栈），避免把整个 JVM 的线程刷进日志。
     *
     * @return 匹配到的线程数；0 表示没有残留
     */    static int dumpThreads(String namePrefix, PrintStream out) {
        if (out == null) {
            return 0;
        }
        int matched = 0;
        ThreadGroup group = CURRENT_GROUP.get();
        for (Thread thread : candidateThreads(group)) {
            if (!thread.getName().startsWith(namePrefix)) {
                continue;
            }
            if (group != null && thread.getThreadGroup() != group) {
                continue;
            }
            matched++;
            out.println("[mcp][info] thread-dump " + thread.getName() + " state=" + thread.getState()
                    + " daemon=" + thread.isDaemon());
            for (StackTraceElement element : thread.getStackTrace()) {
                out.println("[mcp][info]     at " + element);
            }
        }
        return matched;
    }

    /**
     * 收尾时要检查的线程集合。
     *
     * <p>生产路径只枚举本实例的 {@link ThreadGroup}：{@code Thread.getAllStackTraces()} 会为全 JVM
     * 每条线程抓一次栈，一次关闭就要触发一次全量 safepoint，宿主里线程越多越慢，而结果里 99%
     * 的线程随后会被过滤掉。只有没有 runtime 上下文时（单测直接调静态方法）才回退到全量枚举，
     * 行为与以前一致。</p>
     */
    private static java.util.List<Thread> candidateThreads(ThreadGroup group) {
        if (group == null) {
            return new java.util.ArrayList<>(Thread.getAllStackTraces().keySet());
        }
        //  enumerate 的语义是"先给数量、再按容量装"：收尾阶段线程集合还在变，重试几轮取稳定快照。
        java.util.List<Thread> threads = new java.util.ArrayList<>();
        for (int attempt = 0; attempt < 4; attempt++) {
            threads.clear();
            Thread[] buffer = new Thread[Math.max(8, group.activeCount() * 2 + 4)];
            int count = group.enumerate(buffer, true);
            for (int index = 0; index < count; index++) {
                threads.add(buffer[index]);
            }
            if (count < buffer.length) {
                break;
            }
        }
        return threads;
    }
}
