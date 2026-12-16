package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp;

import com.fasterxml.jackson.databind.JsonNode;

import java.io.PrintStream;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 一代工具 worker：一个线程 + 一个有界任务队列 + 明确的代际号与状态。
 *
 * <p>任务队列容量为 1（不是无界队列）：{@code InFlight} 已做“同一时刻只允许一次调用”的语义闸门，
 * 队列只作为防御性缓冲——即使有人绕过闸门，也不会静默把第二个调用排进去等上几分钟。
 * 满时直接拒绝（{@link ThreadPoolExecutor.AbortPolicy}），映射为“上一次调用未结束”。</p>
 *
 * <p>“被遗弃线程”无法根除：Playwright 调用不响应 interrupt，只能 {@code shutdown()} 后让它自己跑完，
 * 但此处保证它<b>可观测</b>（线程名带代际号）且<b>有界</b>（遗弃槽位进入 {@link ToolWorkerPool} 的列表）。</p>
 */
final class ToolWorkerSlot implements AutoCloseable {

    enum State {
        CREATED, IDLE, RUNNING, ORPHANED, TERMINATED
    }

    private final long generation;
    private final PrintStream err;
    private final McpMetrics metrics;
    private final ThreadPoolExecutor executor;
    private volatile Thread workerThread;
    private volatile State state = State.CREATED;

    ToolWorkerSlot(long generation, McpMetrics metrics, PrintStream err) {
        this.generation = generation;
        this.err = err;
        this.metrics = metrics;
        AtomicInteger sequence = new AtomicInteger();
        this.executor = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(1),
                runnable -> {
                    Thread thread = McpThreads.newDaemon(
                            McpThreads.WORKER_PREFIX + generation + "-" + sequence.incrementAndGet(),
                            runnable, err, metrics);
                    workerThread = thread;
                    return thread;
                },
                new ThreadPoolExecutor.AbortPolicy()) {
            @Override
            protected void afterExecute(Runnable task, Throwable thrown) {
                //  FutureTask 把任务异常交回 Future：afterExecute 的 thrown 只覆盖执行器自身故障。
                //  两类都要进 crashed 指标，否则“任务异常”会被永久统计为 0。
                Throwable crash = thrown;
                if (crash == null && task instanceof FutureTask<?> future && future.isDone()) {
                    try {
                        future.get();
                    } catch (CancellationException ignored) {
                        //  主动取消不是 worker 崩溃：这里刻意不计数，也不改变代际状态。
                        if (err != null) {
                            McpProtocol.diagWarn(err, "[mcp][warn] tool worker task was cancelled in generation " + generation);
                        }
                    } catch (ExecutionException e) {
                        crash = e.getCause() == null ? e : e.getCause();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                if (crash != null && metrics != null) {
                    metrics.workerCrashed();
                }
                super.afterExecute(task, thrown);
            }

            @Override
            protected void terminated() {
                state = State.TERMINATED;
                if (metrics != null) {
                    metrics.workerTerminated();
                }
            }
        };
        //  预先创建核心线程：否则第一次调用要把“建线程 + 线程启动”算进工具预算，
        //  在线程调度紧张时会出现“调用还没开始执行就被判超时”。预启动后首调只等地调度。
        executor.prestartCoreThread();
        if (metrics != null) {
            metrics.workerStarted();
        }
    }

    /** 任务体自行捕获的 Throwable 不会走 Future/afterExecute，需在此显式计入崩溃指标。 */
    void recordTaskCrash() {
        if (metrics != null) {
            metrics.workerCrashed();
        }
    }

    long generation() {
        return generation;
    }

    State state() {
        return state;
    }

    /**
     * 投递一次调用。
     *
     * @throws RejectedExecutionException 队列已满 / 已 shutdown（调用方据此返回“worker 不可用”）
     */
    Future<JsonNode> submit(Callable<JsonNode> task) {
        State previous;
        synchronized (this) {
            previous = state;
            if (previous == State.ORPHANED || previous == State.TERMINATED) {
                throw new RejectedExecutionException("tool worker generation " + generation + " is " + previous);
            }
            state = State.RUNNING;
        }
        try {
            return executor.submit(() -> {
                synchronized (ToolWorkerSlot.this) {
                    //  submit 与 abandon 可能重叠：已放弃的代际不能被任务体把状态翻回 RUNNING。
                    if (state != State.ORPHANED) {
                        state = State.RUNNING;
                    }
                }
                try {
                    return task.call();
                } finally {
                    synchronized (ToolWorkerSlot.this) {
                        if (state == State.RUNNING) {
                            state = State.IDLE;
                        }
                    }
                }
            });
        } catch (RejectedExecutionException e) {
            //  被拒（队列满 / 已 shutdown）不能把状态留在 RUNNING：那会让 describe/汇总
            //  把“什么都没跑”报成“正在跑”，下一次 reset 还会误以为有在途调用。
            synchronized (this) {
                if (previous != State.RUNNING && state == State.RUNNING) {
                    state = previous;
                }
            }
            throw e;
        }
    }

    /** 放弃本代：不再接收新任务，在途任务自然跑完（不 shutdownNow、不破坏半开连接）。 */
    void abandon() {
        synchronized (this) {
            state = State.ORPHANED;
        }
        executor.shutdown();
    }

    /** 正常关闭：不再接收新任务，等待在途任务结束。 */
    void beginShutdown() {
        executor.shutdown();
    }

    boolean awaitTermination(long millis) {
        try {
            return executor.awaitTermination(Math.max(0L, millis), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    int liveThreads() {
        Thread thread = workerThread;
        return thread != null && thread.isAlive() ? 1 : 0;
    }

    /** 供关闭汇总使用：本代是否仍有活线程。 */
    boolean hasLiveThread() {
        return liveThreads() > 0;
    }

    Thread thread() {
        return workerThread;
    }

    String describe() {
        return "gen=" + generation + " state=" + state + " live=" + liveThreads();
    }

    @Override
    public void close() {
        beginShutdown();
        awaitTermination(200L);
    }
}
