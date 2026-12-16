package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp;

import java.io.PrintStream;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 一轮 runtime 的生命周期：状态机 + 有序有界的关停链 + 线程归属登记。
 *
 * <p><b>为什么需要它</b>：分发循环原先用三层嵌套的 {@code try/finally} 手工编排
 * "排空出站 → 停读线程 → 停 worker → 关输出" 的顺序，顺序只活在注释里；任何一个新组件
 * 加进来都得回头看那四行。这里把顺序变成数据（{@link Stage#order()}），把预算变成数据
 * （{@link Stage#budgetMillis()}），关停结果变成可读的 {@link #summary()}。</p>
 *
 * <p><b>状态机</b>：{@code NEW → RUNNING → STOPPING → STOPPED}。重复 {@code close()} 是幂等的：
 * 后到的调用方等前一个关停者走完，不会并发跑两遍关停链。</p>
 *
 * <p><b>线程归属</b>：{@link #own(Thread)} 登记"这条线程属于本轮 runtime"。关闭后
 * {@link #ownedAlive()} 应当为 0——这是线程泄漏门禁的判据，而不是靠肉眼看日志。</p>
 */
final class RuntimeLifecycle implements AutoCloseable {

    /** 关停阶段：{@code order} 越小越先关；每个阶段独立预算，前一个超时不影响后一个。 */
    record Stage(int order, String name, long budgetMillis, Runnable action) {
        Stage {
            if (name == null || name.isBlank()) {
                throw new IllegalArgumentException("shutdown stage needs a name");
            }
            if (budgetMillis <= 0L) {
                throw new IllegalArgumentException("shutdown stage '" + name + "' needs a positive budget");
            }
        }
    }

    /** 生命周期状态。 */
    enum Status { NEW, RUNNING, STOPPING, STOPPED }

    private final String name;
    private final PrintStream err;
    private final List<Stage> stages = new ArrayList<>();
    private final Set<Thread> threads = ConcurrentHashMap.newKeySet();
    private final AtomicReference<Status> status = new AtomicReference<>(Status.NEW);
    private final CountDownLatch stopped = new CountDownLatch(1);
    /** {@link #awaitStopped()} 的上界：并发关停时后到者等前一个关停者的最长时间。 */
    private final long awaitStopMillis;

    RuntimeLifecycle(String name, PrintStream err) {
        this(name, err, 30_000L);
    }

    RuntimeLifecycle(String name, PrintStream err, long awaitStopMillis) {
        this.name = name == null || name.isBlank() ? "pw-mcp-runtime" : name;
        this.err = err;
        this.awaitStopMillis = awaitStopMillis > 0L ? awaitStopMillis : 30_000L;
    }

    Status status() {
        return status.get();
    }

    /** NEW → RUNNING；重复调用是空操作（便于"先 start 再用"的写法）。 */
    void start() {
        status.compareAndSet(Status.NEW, Status.RUNNING);
    }

    /** 登记一条属于本轮 runtime 的线程；返回入参便于链式使用。 */
    <T extends Thread> T own(T thread) {
        if (thread != null) {
            //  先清掉已经终止的登记：每次工具调用都会建一条 pump 线程，只加不减会让集合
            //  随调用数线性增长，并把它闭包里的入站队列、结果队列一并钉在堆上。
            threads.removeIf(dead -> !dead.isAlive());
            threads.add(thread);
        }
        return thread;
    }

    /**
     * 终态线程数不该被计入"当前归属"：{@link #own(Thread)} 会在下一次登记时清理，
     * 但读取断面时也必须先清一遍，否则健康断面报的是"历史登记数"而不是"现有线程数"。
     */
    private void pruneTerminated() {
        threads.removeIf(dead -> !dead.isAlive());
    }

    /**
     * 追加一个关停阶段。
     *
     * <p>关停链一旦开始就拒绝追加：那说明有组件在收尾过程中才被创建，顺序已不可控，
     * 静默接受只会让"谁最后关"变成随机。</p>
     */
    void onClose(int order, String stageName, long budgetMillis, Runnable action) {
        if (action == null) {
            throw new IllegalArgumentException("shutdown stage '" + stageName + "' needs an action");
        }
        synchronized (stages) {
            if (status.get() != Status.NEW && status.get() != Status.RUNNING) {
                throw new IllegalStateException("cannot add shutdown stage '" + stageName
                        + "' while " + status.get());
            }
            stages.add(new Stage(order, stageName, budgetMillis, action));
        }
    }

    /** 登记过且仍然存活的线程数；关停完成后应为 0。 */
    int ownedAlive() {
        pruneTerminated();
        int alive = 0;
        for (Thread thread : threads) {
            if (thread.isAlive()) {
                alive++;
            }
        }
        return alive;
    }

    /** 当前仍归属本轮的线程数（含尚未启动的）；已终止的登记会被清掉，不随时间增长。 */
    int ownedRegistered() {
        pruneTerminated();
        return threads.size();
    }

    /**
     * 执行关停链并按 order 升序逐阶段收尾，每个阶段独立预算。
     *
     * @return 仍然存活的归属线程数（0 表示收干净）
     */
    int shutdown() {
        Status current = status.get();
        if (current == Status.STOPPED) {
            return ownedAlive();
        }
        if (current == Status.STOPPING) {
            //  另一个线程正在关：等它走完即可，绝不并发跑第二遍关停链。
            awaitStopped();
            return ownedAlive();
        }
        if (!status.compareAndSet(current, Status.STOPPING)) {
            awaitStopped();
            return ownedAlive();
        }
        try {
            List<Stage> ordered;
            synchronized (stages) {
                ordered = new ArrayList<>(stages);
            }
            ordered.sort(Comparator.comparingInt(Stage::order));
            for (Stage stage : ordered) {
                boolean done = McpThreads.runBounded(name + "-close-" + stage.name(),
                        stage.budgetMillis(), stage.action(), err);
                if (!done && err != null) {
                    //  runBounded 已经打过超时与线程转储；这里补一句"是哪个阶段超的"。
                    McpProtocol.diagWarn(err, "[mcp][warn] shutdown stage '" + stage.name() + "' exceeded "
                            + stage.budgetMillis() + "ms; continuing with the remaining stages");
                }
            }
            return ownedAlive();
        } finally {
            status.set(Status.STOPPED);
            stopped.countDown();
        }
    }

    private void awaitStopped() {
        try {
            stopped.await(awaitStopMillis, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** 一行可读断面：状态 + 归属线程 + 关停阶段数。 */
    String summary() {
        int total;
        synchronized (stages) {
            total = stages.size();
        }
        pruneTerminated();
        return "lifecycle=" + name + " status=" + status.get() + " ownedThreads=" + threads.size()
                + " aliveThreads=" + ownedAlive() + " stages=" + total;
    }

    @Override
    public void close() {
        shutdown();
    }
}