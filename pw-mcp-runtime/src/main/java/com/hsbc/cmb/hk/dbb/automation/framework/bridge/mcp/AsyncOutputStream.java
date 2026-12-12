package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp;

import java.io.IOException;
import java.io.OutputStream;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 协议 stdout 的异步写入面。
 *
 * <p>stdout 管道写满时，{@link OutputStream#write} 会阻塞；如果这一步发生在分发线程上，
 * 后续 ping / 取消 / 复位都读不进来，表现为“服务假死”。这里把实际写入移到独立写线程，
 * 分发线程只做有界入队。</p>
 *
 * <p>背压按<b>字节</b>计价，而不是按块数：单帧上限 2,000,000 字符（中文 UTF-8 可达约 6MB），
 * 256 块最坏会常驻约 1.5GB。字节预算耗尽时抛 {@link BudgetRejection}，由上层回 -32603；
 * 预留的小额错误配额仍能写出这条拒绝，不会无限等待，也不会静默丢帧。</p>
 *
 * <p>帧顺序由单个写线程保证；{@link #flush()} 不阻塞，写线程每段都 flush。</p>
 */
final class AsyncOutputStream extends OutputStream {

    private static final int QUEUE_CAPACITY = 256;
    private static final long OFFER_TIMEOUT_MILLIS = 100L;
    private static final long CLOSE_QUEUE_TIMEOUT_MILLIS = 2_000L;
    private static final int DATA_BUDGET_BYTES = McpBoundaries.MAX_STDOUT_QUEUE_BYTES
            - McpBoundaries.RESERVED_STDOUT_ERROR_BYTES;
    private static final byte[] END_BYTES = new byte[0];
    private static final QueuedChunk END = new QueuedChunk(END_BYTES, false);

    private final OutputStream delegate;
    private final BlockingQueue<QueuedChunk> queue = new ArrayBlockingQueue<>(QUEUE_CAPACITY);
    private final Semaphore dataPermits = new Semaphore(DATA_BUDGET_BYTES);
    private final Semaphore criticalPermits =
            new Semaphore(McpBoundaries.RESERVED_STDOUT_ERROR_BYTES);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicReference<BudgetRejection> lastRejection = new AtomicReference<>();
    private final McpMetrics metrics;
    private volatile IOException failure;
    private final Thread writer;

    AsyncOutputStream(OutputStream delegate, String threadName, McpMetrics metrics) {
        this.delegate = delegate;
        this.metrics = metrics;
        this.writer = new Thread(this::drain, threadName);
        this.writer.setDaemon(true);
        this.writer.start();
    }

    /** 输出预算耗尽；调用方据此回 -32603，不能把帧当作“已写出”。 */
    static final class BudgetRejection extends IOException {
        private static final long serialVersionUID = 1L;

        private BudgetRejection(String message) {
            super(message);
        }
    }

    private record QueuedChunk(byte[] bytes, boolean critical) {
    }

    private void drain() {
        try {
            while (true) {
                QueuedChunk chunk = queue.take();
                if (chunk == END) {
                    return;
                }
                try {
                    delegate.write(chunk.bytes());
                    delegate.flush();
                } finally {
                    (chunk.critical() ? criticalPermits : dataPermits).release(chunk.bytes().length);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException e) {
            failure = e;
        }
    }

    @Override
    public void write(int b) throws IOException {
        write(new byte[] {(byte) b}, 0, 1);
    }

    @Override
    public void write(byte[] bytes, int offset, int length) throws IOException {
        byte[] chunk = new byte[length];
        System.arraycopy(bytes, offset, chunk, 0, length);
        enqueue(chunk, false,
                "protocol stdout byte budget exhausted; retry with a smaller response");
    }

    /** 小型控制/错误帧使用预留配额，确保预算耗尽时仍能回 -32603。 */
    void writeCritical(byte[] bytes) throws IOException {
        byte[] chunk = bytes.clone();
        enqueue(chunk, true, "protocol stdout reserved error budget exhausted");
    }

    /** 最近一次预算拒绝；{@code null} 表示本次写出没有触发预算拒绝。 */
    BudgetRejection lastRejection() {
        return lastRejection.get();
    }

    private void enqueue(byte[] chunk, boolean critical, String rejectionMessage)
            throws IOException {
        if (failure != null) {
            throw failure;
        }
        if (closed.get()) {
            throw new IOException("protocol stdout is closed");
        }
        lastRejection.set(null);
        Semaphore permits = critical ? criticalPermits : dataPermits;
        boolean acquired = false;
        try {
            while (!permits.tryAcquire(chunk.length, OFFER_TIMEOUT_MILLIS,
                    TimeUnit.MILLISECONDS)) {
                if (failure != null) {
                    throw failure;
                }
                if (closed.get()) {
                    throw new IOException("protocol stdout is closed");
                }
                throw rejectBudget(rejectionMessage);
            }
            acquired = true;
            long deadline = System.nanoTime()
                    + TimeUnit.MILLISECONDS.toNanos(OFFER_TIMEOUT_MILLIS);
            while (!queue.offer(new QueuedChunk(chunk, critical), OFFER_TIMEOUT_MILLIS,
                    TimeUnit.MILLISECONDS)) {
                if (failure != null) {
                    throw failure;
                }
                if (closed.get()) {
                    throw new IOException("protocol stdout is closed");
                }
                if (System.nanoTime() >= deadline) {
                    throw rejectBudget(rejectionMessage);
                }
            }
            acquired = false;
            if (failure != null) {
                throw failure;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted while queueing protocol output", e);
        } finally {
            if (acquired) {
                permits.release(chunk.length);
            }
        }
    }

    private BudgetRejection rejectBudget(String message) {
        BudgetRejection rejection = new BudgetRejection(message);
        lastRejection.set(rejection);
        metrics.stdoutRejected();
        return rejection;
    }

    @Override
    public void flush() {
        //  写线程每段都 flush；这里不等待，避免把 stdout 背压带回分发线程。
    }

    @Override
    public void close() throws IOException {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        try {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(CLOSE_QUEUE_TIMEOUT_MILLIS);
            while (failure == null
                    && !queue.offer(END, OFFER_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)) {
                if (System.nanoTime() >= deadline) {
                    //  对端一直不读且队列已满：不能把关闭路径无限期挂住，交给 join 超时后中断。
                    writer.interrupt();
                    break;
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            writer.interrupt();
        }
        try {
            writer.join(TimeUnit.SECONDS.toMillis(5));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            writer.interrupt();
        }
        IOException pending = failure;
        if (pending != null) {
            throw pending;
        }
    }
}
