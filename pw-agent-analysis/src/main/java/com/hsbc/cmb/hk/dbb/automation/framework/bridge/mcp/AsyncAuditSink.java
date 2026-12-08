package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp;

import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.AuditSink;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolCallAuditEvent;

import java.io.IOException;
import java.io.PrintStream;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 异步审计：单写线程 + 有界队列 + 关闭排空。
 *
 * <p>为什么值得多一个线程：审计写在 worker 线程里同步落盘，会把文件锁与 {@code force()}
 * 的耗时算进工具预算；读线程做审计时更糟——它本该只做 stdin 阻塞读。把唯一写点挪到一条
 * 命名线程后，“谁写审计”变成确定的，关闭时也有明确的 drain 点。</p>
 *
 * <p><b>不丢事件</b>：队列满或关闭时降级为调用线程同步写（HSBC 合规口径下审计缺失比慢更严重），
 * 降级次数计入 {@code mcp.audit.degraded}；只有写失败才计 {@code mcp.audit.failures}。</p>
 */
final class AsyncAuditSink implements AuditSink {

    private static final Object POISON = new Object();
    private static final long OFFER_TIMEOUT_MILLIS = 200L;
    private static final long CLOSE_JOIN_MILLIS = 1_000L;

    private final AuditSink delegate;
    private final BlockingQueue<Object> queue;
    private final PrintStream err;
    private final McpMetrics metrics;
    private final AtomicBoolean closed = new AtomicBoolean();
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
            delegate.write(event);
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
            //  降级：宁可让调用线程慢一次，也不让审计缺一条（合规优先于吞吐）。
            degrade(event);
        }
        publishDepth();
    }

    /**
     * 关闭：毒丸 → join(1000) → 剩余事件由调用线程同步写出 → delegate.close()。
     *
     * <p>幂等：治理器的 close() 也会走到这里，重复调用不得二次关闭 delegate。</p>
     */
    @Override
    public void close() throws IOException {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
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
            err.println("[mcp] audit writer did not stop within " + CLOSE_JOIN_MILLIS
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
        if (McpThreads.hasLiveThreadWithPrefix(McpThreads.WORKER_PREFIX)) {
            //  仍有 worker 在跑：它返回时要写“迟到完成/取消”审计。此时关掉底层文件，
            //  这条记录就必然失败（JsonlAuditSink 对已关闭文件直接抛 IOException）。
            //  保持打开：closed=true 已让后续写入走同步直写，而 JsonlAuditSink 每条都 force，
            //  进程退出前落盘的记录不会因缺少 close 而丢。fd 由进程退出统一回收。
            if (err != null) {
                err.println("[mcp] audit sink left open: tool worker still running; late audit"
                        + " will be written synchronously until the process exits");
            }
            return;
        }
        delegate.close();
    }

    /** 关闭后仍留在队列里的事件：逐条同步写，写失败只计数不抛出（关闭路径不能反过来中断收尾）。 */
    private void drainSynchronously() {
        while (true) {
            Object item = queue.poll();
            if (item == null) {
                publishDepth();
                return;
            }
            if (item == POISON) {
                continue;
            }
            writeDirect((ToolCallAuditEvent) item);
        }
    }

    private void writeLoop() {
        while (true) {
            Object item;
            try {
                item = queue.take();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            if (item == POISON) {
                return;
            }
            writeDirect((ToolCallAuditEvent) item);
            publishDepth();
        }
    }

    private void writeDirect(ToolCallAuditEvent event) {
        try {
            delegate.write(event);
        } catch (IOException | RuntimeException e) {
            if (metrics != null) {
                metrics.auditWriteFailure();
            }
            if (err != null) {
                err.println("[mcp] audit write failed (event kept only in memory): " + e);
            }
        }
    }

    private void degrade(ToolCallAuditEvent event) {
        if (metrics != null) {
            metrics.auditDegraded();
        }
        writeDirect(event);
    }

    private void publishDepth() {
        if (metrics != null) {
            metrics.auditDepth(queue.size());
        }
    }
}
