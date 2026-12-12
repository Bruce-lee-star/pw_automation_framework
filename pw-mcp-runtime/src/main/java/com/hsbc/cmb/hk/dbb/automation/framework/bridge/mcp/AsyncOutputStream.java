package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp;

import java.io.IOException;
import java.io.OutputStream;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 协议 stdout 的异步写入面。
 *
 * <p>stdout 管道写满时，{@link OutputStream#write} 会阻塞；如果这一步发生在分发线程上，
 * 后续 ping / 取消 / 复位都读不进来，表现为“服务假死”。这里把实际写入移到独立写线程，
 * 分发线程只做有界入队。队列满时仍然阻塞（协议帧不能丢），但只有持续背压才会触发，
 * 单帧大响应不会立即钉死分发循环。</p>
 *
 * <p>帧顺序由单个写线程保证；{@link #flush()} 不阻塞，写线程每段都 flush。</p>
 */
final class AsyncOutputStream extends OutputStream {

    private static final int QUEUE_CAPACITY = 256;
    private static final long OFFER_TIMEOUT_MILLIS = 100L;
    private static final long CLOSE_QUEUE_TIMEOUT_MILLIS = 2_000L;
    private static final byte[] END = new byte[0];

    private final OutputStream delegate;
    private final BlockingQueue<byte[]> queue = new ArrayBlockingQueue<>(QUEUE_CAPACITY);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private volatile IOException failure;
    private final Thread writer;

    AsyncOutputStream(OutputStream delegate, String threadName) {
        this.delegate = delegate;
        this.writer = new Thread(this::drain, threadName);
        this.writer.setDaemon(true);
        this.writer.start();
    }

    private void drain() {
        try {
            while (true) {
                byte[] chunk = queue.take();
                if (chunk == END) {
                    return;
                }
                delegate.write(chunk);
                delegate.flush();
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
        if (failure != null) {
            throw failure;
        }
        if (closed.get()) {
            throw new IOException("protocol stdout is closed");
        }
        byte[] chunk = new byte[length];
        System.arraycopy(bytes, offset, chunk, 0, length);
        try {
            while (!queue.offer(chunk, OFFER_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)) {
                if (failure != null) {
                    throw failure;
                }
                if (closed.get()) {
                    throw new IOException("protocol stdout is closed");
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted while queueing protocol output", e);
        }
        if (failure != null) {
            throw failure;
        }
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
