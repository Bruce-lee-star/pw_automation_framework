package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp;

import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.AuditSink;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolCallAuditEvent;

import java.io.IOException;
import java.io.PrintStream;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 异步审计：单写线程 + 有界快队列 + 溢出队列 + 关闭排空。
 *
 * <p>为什么值得多一个线程：审计写在 worker 线程里同步落盘，会把文件锁与 {@code force()}
 * 的耗时算进工具预算；读线程做审计时更糟——它本该只做 stdin 阻塞读。把唯一写点挪到一条
 * 命名线程后，“谁写审计”变成确定的，关闭时也有明确的 drain 点。</p>
 *
 * <p><b>不丢事件、也不把 force 塞回业务线程</b>：快队列 200ms 塞不进时转入溢出队列，
 * 仍由同一个写线程落盘；只有在溢出队列也达到硬上限这种双重饱和下才同步写（保命兜底）。
 * 降级次数计入 {@code mcp.audit.degraded}；只有写失败才计 {@code mcp.audit.failures}。</p>
 */
final class AsyncAuditSink implements AuditSink {

    private static final Object POISON = new Object();
    /**
     * "溢出队列有新事件"的唤醒哨兵。
     *
     * <p>没有它时写线程只能靠 {@code poll(50ms)} 空转来发现溢出队列——空闲期 20 次/秒的唤醒，
     * 常驻进程一整天空转 170 万次。哨兵只投进主队列，容量满时投递失败恰好说明写线程正忙、
     * 它下一次循环就会看到溢出队列，不会丢唤醒。</p>
     */
    private static final Object OVERFLOW_SIGNAL = new Object();
    private static final long OFFER_TIMEOUT_MILLIS = 200L;
    private static final long CLOSE_JOIN_MILLIS = 1_000L;
    /** 溢出队列硬上限：按单窗口最大调用数（默认 200）留足余量；超出才退回同步写。 */
    private static final int OVERFLOW_CAPACITY = 4_096;

    private final AuditSink delegate;
    private final BlockingQueue<Object> queue;
    private final ConcurrentLinkedQueue<ToolCallAuditEvent> overflow = new ConcurrentLinkedQueue<>();
    private final PrintStream err;
    private final McpMetrics metrics;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final CountDownLatch quiesceFinished = new CountDownLatch(1);
    private final AtomicBoolean delegateClosed = new AtomicBoolean();
    private final AtomicLong lostEvents = new AtomicLong();
    private final AtomicLong rejectedWrites = new AtomicLong();
    private final Thread writer;

    AsyncAuditSink(AuditSink delegate, int capacity, PrintStream err, McpMetrics metrics) {
        this.delegate = delegate;
        this.queue = new ArrayBlockingQueue<>(Math.max(1, capacity));
        this.err = err;
        this.metrics = metrics;
        this.writer = McpThreads.newDaemon(McpThreads.AUDIT_WRITER, this::writeLoop, err, metrics);
        this.writer.start();
        //  不在这里登记 shutdown hook：进程级收口由 McpServerRuntime 负责（它本身就是唯一钩子）。
        //  两处各登记一个钩子会让“排空审计”和“关浏览器/治理”在 SIGTERM 下并发执行，
        //  顺序不可控；而钩子本身又很难在正常关闭后可靠注销。
    }

    @Override
    public void write(ToolCallAuditEvent event) throws IOException {
        if (event == null) {
            return;
        }
        if (closed.get()) {
            try {
                delegate.write(event);
            } catch (IOException | RuntimeException e) {
                recordLoss(e, "[mcp][error] closed-path audit write failed");
                throw e;
            }
            return;
        }
        boolean queued;
        try {
            queued = queue.offer(event, OFFER_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            queued = false;
        }
        if (!queued) {
            //  快队列满：转入由同一写线程消费的溢出队列——绝不在业务线程做 force()。
            degrade(event);
        } else if (closed.get() && queue.remove(event)) {
            //  M4：closed 判定与入队之间，quiesce 可能已经排空并停掉了写线程；这时事件会
            //  永久留在队列里且无人计数。入队后复查 closed，能取回就自己同步写（关闭路径允许
            //  force）；取不回说明写线程/quiesce 已经接手，不重复写。
            writeDirect(event);
        }
        publishDepth();
    }

    /**
     * 执行前意图审计的同步通道：绕过快队列，直接落盘并把失败抛回调用方。
     *
     * <p>delegate 自身按审计文件加锁且 {@code write} 同步，业务线程与后台写线程并发调用是安全的。</p>
     */
    @Override
    public void writeSync(ToolCallAuditEvent event) throws IOException {
        if (event == null) {
            return;
        }
        try {
            delegate.write(event);
        } catch (IOException | RuntimeException e) {
            rejectedWrites.incrementAndGet();
            if (metrics != null) {
                metrics.auditWriteFailure();
            }
            if (err != null) {
                err.println("[mcp][error] intent audit write failed: " + e);
            }
            throw e;
        }
    }

    /** 包内观察点：测试需要确认 quiesce 线程已经取得状态迁移所有权。 */
    boolean isClosed() {
        return closed.get();
    }

    @Override
    public long lostEvents() {
        return lostEvents.get();
    }

    @Override
    public long rejectedWrites() {
        return rejectedWrites.get();
    }

    /**
     * 关闭：毒丸 → join(1000) → 剩余事件由调用线程同步写出 → delegate.close()。
     *
     * <p>幂等：治理器的 close() 也会走到这里，重复调用不得二次关闭 delegate。</p>
     */
    @Override
    public void close() throws IOException {
        //  quiesce 可能为 false（之前已为迟到 worker 调过）：这里要等那次排空真正结束。
        quiesce();
        try {
            if (!quiesceFinished.await(CLOSE_JOIN_MILLIS, TimeUnit.MILLISECONDS)) {
                if (err != null) {
                    err.println("[mcp][warn] audit sink delegate left open: quiesce has not finished;"
                            + " avoiding concurrent close with a late audit write");
                }
                return;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
        }
        if (delegateClosed.compareAndSet(false, true)) {
            delegate.close();
        }
    }

    /**
     * 只停异步写线程并排空队列，不关底层文件。
     *
     * <p>给“仍有 tool worker 存活”的关闭路径用：worker 返回后要写迟到审计，底层文件这时
     * 必须还能写。之后 {@link #close()} 幂等返回，不会有人在治理器收尾时把它又关掉。</p>
     *
     * @return true=本次调用完成了状态迁移；false=已经关闭过（幂等）
     */
    boolean quiesce() {
        if (!closed.compareAndSet(false, true)) {
            return false;
        }
        try {
            boolean poisoned;
            try {
                //  队列可能正好满：给写线程 200ms 腾一个槽；腾不出来也不能在这里永久阻塞。
                poisoned = queue.offer(POISON, OFFER_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                poisoned = false;
            }
            try {
                writer.join(CLOSE_JOIN_MILLIS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (writer.isAlive() && err != null) {
                err.println("[mcp][warn] audit writer did not stop within " + CLOSE_JOIN_MILLIS
                        + "ms (poison=" + poisoned + "); remaining events are written synchronously");
            }
            drainSynchronously();
            if (writer.isAlive()) {
                //  排空后队列已空：写线程只剩 take() 这一个阻塞点，可以安全打断，避免 close 拖满 join 预算。
                writer.interrupt();
                try {
                    writer.join(200L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            if (err != null) {
                //  正常收尾不该报 warn：每个进程都留一条假告警，warn 级别就没人看了。
                //  只有 POISON 没能及时入队（说明写线程当时是堵住的）才值得 warn。
                err.println((poisoned ? "[mcp][warn] " : "[mcp][info] ")
                        + "audit sink quiesced; delegate left open for late tool-worker audits");
            }
            return true;
        } finally {
            quiesceFinished.countDown();
        }
    }

    /** 关闭后仍留在队列里的事件：逐条同步写，写失败只计数不抛出（关闭路径不能反过来中断收尾）。 */
    private void drainSynchronously() {
        while (true) {
            Object item = queue.poll();
            if (item == null) {
                break;
            }
            if (item == POISON) {
                continue;
            }
            if (item == OVERFLOW_SIGNAL) {
                continue;
            }
            writeDirect((ToolCallAuditEvent) item);
        }
        ToolCallAuditEvent overflowed;
        while ((overflowed = overflow.poll()) != null) {
            writeDirect(overflowed);
        }
        publishDepth();
    }

    private void writeLoop() {
        while (true) {
            //  快队列优先；只在它空闲时才看溢出队列，避免溢出事件长期饥饿。
            ToolCallAuditEvent overflowed = overflow.poll();
            if (overflowed != null) {
                writeDirect(overflowed);
                publishDepth();
                continue;
            }
            Object item;
            try {
                //  阻塞取，而不是 poll(50ms)：唤醒只来自"有新事件""有溢出事件""关闭"三个来源。
                item = queue.take();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            if (item == POISON) {
                return;
            }
            if (item == OVERFLOW_SIGNAL) {
                //  只是提示：下一轮从 loop 顶部先把溢出队列排掉。
                continue;
            }
            writeDirect((ToolCallAuditEvent) item);
            publishDepth();
        }
    }

    private void writeDirect(ToolCallAuditEvent event) {
        try {
            delegate.write(event);
        } catch (IOException | RuntimeException e) {
            recordLoss(e, "[mcp][error] async audit write failed (event kept only in memory)");
        }
    }

    private void recordLoss(Throwable cause, String message) {
        lostEvents.incrementAndGet();
        if (metrics != null) {
            metrics.auditWriteFailure();
        }
        if (err != null) {
            err.println(message + ": " + cause);
        }
    }

    private void degrade(ToolCallAuditEvent event) {
        if (metrics != null) {
            metrics.auditDegraded();
        }
        if (overflow.size() >= OVERFLOW_CAPACITY) {
            //  双重饱和（极少）：同步写是最后保命，记录在 failures 之外由 degraded 计数体现。
            writeDirect(event);
            return;
        }
        overflow.add(event);
        //  醒来写线程去排溢出队列：主队列满而溢出队列有新事件是常态，不唤醒就只能靠定时轮询。
        queue.offer(OVERFLOW_SIGNAL);
        if (closed.get() && overflow.remove(event)) {
            //  同 write()：quiesce 已经排空 overflow 之后才加入的事件必须由当前线程补写。
            writeDirect(event);
        }
    }

    private void publishDepth() {
        if (metrics != null) {
            metrics.auditDepth(queue.size() + overflow.size());
        }
    }
}
