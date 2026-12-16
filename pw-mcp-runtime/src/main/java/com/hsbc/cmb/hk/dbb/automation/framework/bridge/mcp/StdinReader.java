package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp;

import java.io.IOException;
import java.io.PrintStream;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;

/**
 * stdin 阻塞读线程的句柄：{@code start()} / {@code isTerminated()} / {@code close(joinMs)}。
 *
 * <p><b>结束信号与队列解耦</b>：旧实现靠“往队列里塞 EOF 哨兵”通知分发循环，而关闭路径
 * 一定会 interrupt 读线程——哨兵的 {@code put} 被打断就送不到，分发循环会一直等。
 * 现在结束事实记在 {@link #isTerminated()} 上（volatile），队列用 {@code markClosed()}
 * 负责唤醒等待者；两者都不依赖读线程“自然死亡”这一隐式信号。</p>
 */
final class StdinReader implements AutoCloseable {

    /** 单行来源：返回 {@code null} 表示输入结束。 */
    interface BlockingLineReader {
        String nextLine() throws IOException;
    }

    /** 默认关闭等待上限：读线程若卡在管道读上，只能靠进程退出兜底。 */
    static final long DEFAULT_CLOSE_JOIN_MILLIS = 200L;

    private final BlockingLineReader source;
    private final InboundQueue queue;
    private final Predicate<String> lineSink;
    private final PrintStream err;
    private final McpMetrics metrics;
    private final AtomicBoolean closed = new AtomicBoolean();
    private volatile boolean terminated;
    private volatile Thread thread;
    private volatile boolean leaked;
    /** 非预期管道读失败的原因；正常 EOF / 主动关闭均为 null。 */
    private volatile IOException readFailure;

    StdinReader(BlockingLineReader source, InboundQueue queue, Predicate<String> lineSink,
                PrintStream err, McpMetrics metrics) {
        this.source = Objects.requireNonNull(source, "source");
        this.queue = Objects.requireNonNull(queue, "queue");
        this.lineSink = Objects.requireNonNull(lineSink, "lineSink");
        this.err = err;
        this.metrics = metrics;
    }

    /** 启动唯一读线程（daemon，命名固定，见 {@link McpThreads#STDIN_READER}）。 */
    synchronized void start() {
        if (thread != null) {
            return;
        }
        Thread worker = McpThreads.newDaemon(McpThreads.STDIN_READER, this::readLoop, err, metrics);
        thread = worker;
        worker.start();
    }

    /** 读线程是否已结束（EOF / IOException / 异常 / 被关闭），与队列是否为空解耦。 */
    boolean isTerminated() {
        return terminated;
    }

    /** 关闭后仍卡在管道读上的读线程被标记为 leaked（用于关闭汇总）。 */
    boolean isLeaked() {
        return leaked;
    }

    /** 管道读失败原因（正常 EOF / 主动关闭为 null），供诊断与关闭汇总核对。 */
    IOException readFailure() {
        return readFailure;
    }

    /** 幂等关闭：{@code markClosed → interrupt → join(joinMs)}；仍存活只记 WARN，不再等。 */
    void close(long joinMs) {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        queue.markClosed();
        Thread worker = thread;
        if (worker == null) {
            terminated = true;
            if (metrics != null) {
                metrics.readerTerminated();
            }
            return;
        }
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(0L, joinMs));
        worker.interrupt();
        while (worker.isAlive()) {
            long remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
            if (remaining <= 0L) {
                break;
            }
            try {
                worker.join(remaining);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        if (worker.isAlive()) {
            leaked = true;
            if (err != null) {
                McpProtocol.diagWarn(err, "[mcp][warn] stdin reader still alive after " + joinMs
                        + "ms join (blocked in pipe read); it will be reclaimed on process exit");
            }
        }
    }

    @Override
    public void close() {
        close(DEFAULT_CLOSE_JOIN_MILLIS);
    }

    private void readLoop() {
        try {
            while (!closed.get()) {
                String line = source.nextLine();
                if (line == null) {
                    return;
                }
                if (!lineSink.test(line)) {
                    return;
                }
            }
        } catch (IOException e) {
            //  管道读失败等价于输入结束：记录失败原因并留 WARN，再由 finally 标记终态。
            readFailure = e;
            if (!closed.get() && err != null) {
                McpProtocol.diagError(err, "[mcp][error] stdin read failed, treating as end of input: " + e.getMessage());
            }
        } catch (Throwable t) {
            if (err != null) {
                McpProtocol.diagError(err, "[mcp][error] stdin reader terminated abnormally: " + t);
            }
        } finally {
            terminated = true;
            if (metrics != null) {
                metrics.readerTerminated();
            }
            //  先标记终态，再关队列：分发循环看到 terminated 时，队列状态已经是确定的。
            queue.markClosed();
        }
    }
}
