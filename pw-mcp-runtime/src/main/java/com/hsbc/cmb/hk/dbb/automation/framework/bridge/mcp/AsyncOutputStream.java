package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp;

import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 协议 stdout 的异步写入面。
 *
 * <p>stdout 管道写满时，{@link OutputStream#write} 会阻塞；如果这一步发生在分发线程上，
 * 后续 ping / 取消 / 复位都读不进来，表现为“服务假死”。这里把实际写入移到独立写线程，
 * 分发线程只做有界入队。</p>
 *
 * <p><b>每帧一次入队</b>：调用方必须把完整 JSON 帧（含换行）交给 {@link #writeFrame(byte[])}，
 * 不允许把长字符串切块后分多次写；否则预算拒绝会留下半帧，客户端再也无法解析后续帧。
 * 背压按<b>字节</b>计价，单帧还有独立硬上限；拒绝时抛 {@link BudgetRejection}，由上层回 -32603。</p>
 *
 * <p>帧顺序由单个写线程保证；{@link #flush()} 不阻塞，写线程每帧都 flush。</p>
 */
final class AsyncOutputStream extends OutputStream {

    static final int QUEUE_CAPACITY = 256;
    private static final long OFFER_TIMEOUT_MILLIS = 100L;
    private static final long CLOSE_QUEUE_TIMEOUT_MILLIS = 2_000L;
    private static final int DATA_BUDGET_BYTES = McpBoundaries.MAX_STDOUT_QUEUE_BYTES
            - McpBoundaries.RESERVED_STDOUT_ERROR_BYTES
            - McpBoundaries.RESERVED_STDOUT_CONTROL_BYTES;
    private static final byte[] END_BYTES = new byte[0];
    private static final QueuedChunk END = new QueuedChunk(END_BYTES, OutputClass.DATA);
    private static final String QUEUE_FULL_MESSAGE =
            "protocol stdout queue is full; retry with fewer in-flight frames";

    private final OutputStream delegate;
    private final BlockingQueue<QueuedChunk> queue = new ArrayBlockingQueue<>(QUEUE_CAPACITY);
    private final Semaphore dataPermits = new Semaphore(DATA_BUDGET_BYTES);
    private final Semaphore controlPermits =
            new Semaphore(McpBoundaries.RESERVED_STDOUT_CONTROL_BYTES);
    private final Semaphore criticalPermits =
            new Semaphore(McpBoundaries.RESERVED_STDOUT_ERROR_BYTES);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final McpMetrics metrics;
    private volatile IOException failure;
    private final Thread writer;

    AsyncOutputStream(OutputStream delegate, String threadName, McpMetrics metrics) {
        this(delegate, threadName, metrics, null);
    }

    AsyncOutputStream(OutputStream delegate, String threadName, McpMetrics metrics, PrintStream err) {
        this.delegate = delegate;
        this.metrics = metrics;
        this.writer = McpThreads.newDaemon(threadName, this::drain, err, metrics);
        this.writer.start();
    }

    /** 输出预算或队列容量拒绝；调用方据此回 -32603，不能把帧当作“已写出”。 */
    static class BudgetRejection extends IOException {
        private static final long serialVersionUID = 1L;

        BudgetRejection(String message) {
            super(message);
        }
    }

    /**
     * 单帧超过协议硬上限：不是队列临时拥塞，调用方可以改成结构化降帧提示。
     *
     * <p>仍继承 {@link BudgetRejection}，保留既有的 OUTPUT_REJECTED 审计与失败计数口径。</p>
     */
    static final class OversizedFrameRejection extends BudgetRejection {
        private static final long serialVersionUID = 1L;

        OversizedFrameRejection(int frameBytes) {
            super("protocol stdout frame exceeds " + McpBoundaries.MAX_STDOUT_FRAME_BYTES
                    + " bytes (actual " + frameBytes
                    + "); retry with offset/limit paging or a smaller response");
        }
    }

    private enum OutputClass {
        DATA, CONTROL, CRITICAL
    }

    private record QueuedChunk(byte[] bytes, OutputClass outputClass) {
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
                    permits(chunk.outputClass()).release(chunk.bytes().length);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException e) {
            failure = e;
        } catch (RuntimeException | Error e) {
            failure = new IOException("protocol stdout writer terminated abnormally", e);
            throw e;
        }
    }

    @Override
    public void write(int b) throws IOException {
        write(new byte[] {(byte) b}, 0, 1);
    }

    /**
     * 兼容 {@link OutputStream} 的写入面；一次调用仍按一整个待写单元入队。
     *
     * <p>协议帧不要走这里，请用 {@link #writeFrame(byte[])}，以便单帧上限与拒绝语义显式化。</p>
     */
    @Override
    public void write(byte[] bytes, int offset, int length) throws IOException {
        byte[] chunk = new byte[length];
        System.arraycopy(bytes, offset, chunk, 0, length);
        writeFrame(chunk);
    }

    /** 写一个完整协议帧；帧要么整体入队，要么整体拒绝，绝不产生半帧。 */
    void writeFrame(byte[] frame) throws IOException {
        enqueueFrame(frame, OutputClass.DATA,
                "protocol stdout byte budget exhausted; retry with a smaller response");
    }

    /** 控制通知使用独立预留配额，数据预算耗尽时仍能兑现能力声明中的 tools/list_changed。 */
    void writeControl(byte[] frame) throws IOException {
        enqueueFrame(frame, OutputClass.CONTROL,
                "protocol stdout reserved control budget exhausted; retry after draining stdout");
    }

    /**
     * -32603 错误回执使用独立预留配额。
     *
     * <p>预留不是无限兜底：连续拒绝且写线程不前进时同样会耗尽，此时 {@link BudgetRejection}
     * 会继续上抛并由分发循环记日志，不能假设错误帧一定送达。</p>
     */
    void writeCritical(byte[] frame) throws IOException {
        enqueueFrame(frame, OutputClass.CRITICAL,
                "protocol stdout reserved error budget exhausted");
    }

    private void enqueueFrame(byte[] frame, OutputClass outputClass, String budgetMessage)
            throws IOException {
        if (failure != null) {
            throw failure;
        }
        if (closed.get()) {
            throw new IOException("protocol stdout is closed");
        }
        if (frame.length == 0) {
            throw new IOException("protocol stdout frame is empty");
        }
        if (frame.length > McpBoundaries.MAX_STDOUT_FRAME_BYTES) {
            OversizedFrameRejection rejection = new OversizedFrameRejection(frame.length);
            metrics.stdoutRejected();
            throw rejection;
        }
        Semaphore permits = permits(outputClass);
        boolean acquired = false;
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(OFFER_TIMEOUT_MILLIS);
        try {
            while (!permits.tryAcquire(frame.length, remainingNanos(deadline), TimeUnit.NANOSECONDS)) {
                if (failure != null) {
                    throw failure;
                }
                if (closed.get()) {
                    throw new IOException("protocol stdout is closed");
                }
                if (System.nanoTime() >= deadline) {
                    throw rejectBudget(budgetMessage);
                }
            }
            acquired = true;
            while (!queue.offer(new QueuedChunk(frame, outputClass), remainingNanos(deadline),
                    TimeUnit.NANOSECONDS)) {
                if (failure != null) {
                    throw failure;
                }
                if (closed.get()) {
                    throw new IOException("protocol stdout is closed");
                }
                if (System.nanoTime() >= deadline) {
                    throw rejectBudget(QUEUE_FULL_MESSAGE);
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
                permits.release(frame.length);
            }
        }
    }

    private Semaphore permits(OutputClass outputClass) {
        return switch (outputClass) {
            case DATA -> dataPermits;
            case CONTROL -> controlPermits;
            case CRITICAL -> criticalPermits;
        };
    }

    private static long remainingNanos(long deadline) {
        return Math.max(1L, deadline - System.nanoTime());
    }

    private BudgetRejection rejectBudget(String message) {
        BudgetRejection rejection = new BudgetRejection(message);
        metrics.stdoutRejected();
        return rejection;
    }

    @Override
    public void flush() {
        //  写线程每帧都 flush；这里不等待，避免把 stdout 背压带回分发线程。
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
