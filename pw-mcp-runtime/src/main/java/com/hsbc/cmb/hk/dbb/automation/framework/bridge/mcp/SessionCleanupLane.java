package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp;

import java.io.PrintStream;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * 被放弃调用的会话收口车道：一条常驻线程，串行执行关闭动作。
 *
 * <p><b>为什么不是每次新建一条线程</b>：取消/复位是路径上的常事，每次 {@code new Thread} 都要
 * 付创建与栈分配；更麻烦的是它无法登记归属——同一类收口散在 N 条同龄线程里，关闭时只能靠
 * 名字前缀重新捞。一条常驻车道让"谁在做收口"恒定，也让 {@link RuntimeLifecycle#ownedAlive()}
 * 能真的结算到 0。</p>
 *
 * <p><b>串行为什么是必须的</b>：收口动作碰的是 Playwright 会话，而"同一 page 只由一个线程驱动"
 * 是整条桥的前提。串行车道天然满足它，调用方不必再自己加锁。</p>
 *
 * <p><b>等待必须有界</b>：原生 close 可能挂死。{@link #submitAndWait} 只等调用方给的预算，
 * 超时即返回 {@code false}，由调用方置毒并留证——车道线程本身不打断，避免把原生收尾留在半途。</p>
 */
final class SessionCleanupLane implements AutoCloseable {

    /** 车道退出信号；与任务同队列，保证"先跑完已提交的，再退出"。 */
    private static final Runnable POISON = () -> { };

    private static final long CLOSE_JOIN_MILLIS = 2_000L;

    private final BlockingQueue<Runnable> tasks = new LinkedBlockingQueue<>();
    /** 停收、毒丸入队与任务入队必须同一临界区，避免任务排到 POISON 之后。 */
    private final Object lifecycleLock = new Object();
    private final PrintStream err;
    private final Thread worker;
    /** 不再接受新任务（关闭开始）；不代表车道线程已退出。 */
    private volatile boolean stopAccepting;
    /** 车道线程已真正结束：此后页面上没有其他线程，才允许调用方自己动手。 */
    private volatile boolean terminated;

    SessionCleanupLane(PrintStream err, McpMetrics metrics) {
        this.err = err;
        this.worker = McpThreads.newDaemon(McpThreads.CANCEL_CLEANUP, this::run, err, metrics);
        this.worker.start();
    }

    /** 归属登记用：让 lifecycle 记录这条线程，关闭后 {@code ownedAlive()} 才能结算它。 */
    Thread thread() {
        return worker;
    }

    boolean terminated() {
        return terminated;
    }

    /**
     * 提交一次收口并在预算内等它完成。
     *
     * @param task         收口动作（可为 null，等价于无事可做）
     * @param budgetMillis 最多等待时间
     * @return true=在预算内完成（或无事可做）；false=超时，或车道已停止收任务
     */
    boolean submitAndWait(Runnable task, long budgetMillis) {
        if (task == null) {
            return true;
        }
        CountDownLatch done = new CountDownLatch(1);
        boolean accepted;
        synchronized (lifecycleLock) {
            accepted = !stopAccepting;
            if (accepted) {
                tasks.add(() -> {
                    try {
                        task.run();
                    } finally {
                        done.countDown();
                    }
                });
            }
        }
        if (!accepted) {
            //  关闭窗口里的迟到收口。这里只有一个判据：**车道线程是否已经终止**。
            //  · 已终止（close() 正常 join 完）：此刻没有第二个线程在碰 page，可以在调用线程收口——
            //    这也是关闭窗口里唯一还能把被放弃的 page 关掉的路径，丢了它页面就一直挂着。
            //  · 未终止（close() 等超时了）：它可能正卡在一次原生 close 里，此时在调用线程动手就是
            //    两条线程驱动同一个 page。宁可让 page 随进程退出回收，也不并发。
            long bounded = Math.max(1L, Math.min(budgetMillis, CLOSE_JOIN_MILLIS));
            try {
                worker.join(bounded);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (!terminated) {
                McpProtocol.diagWarn(err, "[mcp][warn] session cleanup lane is still running after "
                        + bounded + "ms; refusing to run the abandoned-session cleanup on the caller"
                        + " (that would drive the same page from two threads)");
                return false;
            }
            McpProtocol.diagWarn(err, "[mcp][warn] session cleanup lane has stopped;"
                    + " running the abandoned-session cleanup on the calling worker instead");
            try {
                task.run();
            } catch (Throwable t) {
                McpProtocol.diagError(err, "[mcp][error] cancel cleanup failed: " + t);
            }
            return true;
        }
        try {
            return done.await(budgetMillis, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private void run() {
        try {
            while (true) {
                Runnable task;
                try {
                    task = tasks.take();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                if (task == POISON) {
                    return;
                }
                try {
                    task.run();
                } catch (Throwable t) {
                    //  收口失败不能再抛回线程池：调用方在 finally 里，抛出去会让 leave 之后的现场无人知晓。
                    McpProtocol.diagError(err, "[mcp][error] cancel cleanup failed: " + t);
                }
            }
        } finally {
            terminated = true;
        }
    }

    /**
     * 停止车道：先拒绝新任务，再让队列里已提交的跑完，最后有界等待线程退出。
     *
     * <p>顺序不能反过来：直接打断会让正在做的原生收尾半途而废，而它往往正是"唯一还能把 page
     * 关掉"的那一次调用。</p>
     */
    @Override
    public void close() {
        synchronized (lifecycleLock) {
            stopAccepting = true;
            //  用 add 而不是 put：队列无界，add(offer) 不会阻塞也不会抛 InterruptedException。
            //  put 在"调用线程已带中断标志"时会立即抛异常且毒丸不入队，worker 于是永久停在 take()；
            //  add 保证毒丸必入队，且原样保留调用线程的中断标志。
            tasks.add(POISON);
        }
        //  join 响应中断：调用线程已带中断标志时它会立即抛异常，导致没等到 worker 真正退出。
        //  先清标志拿到确定的 join 语义，等完再把标志恢复，既不吞掉中断也不让车道变成活线程。
        boolean interrupted = Thread.interrupted();
        try {
            worker.join(CLOSE_JOIN_MILLIS);
        } catch (InterruptedException e) {
            interrupted = true;
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
        if (worker.isAlive()) {
            McpProtocol.diagWarn(err, "[mcp][warn] session cleanup lane still running after "
                    + CLOSE_JOIN_MILLIS + "ms; it is a daemon and will be reaped with the process");
            McpThreads.dumpThreads(McpThreads.CANCEL_CLEANUP, err);
        }
    }
}