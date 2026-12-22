package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp;

import java.util.ArrayDeque;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 有界入站队列：读线程 {@code put} 满时阻塞（stdin 背压），分发线程阻塞取帧。
 *
 * <p>与旧实现的差别：结束信号不再依赖“队列里的 EOF 哨兵”。{@link #markClosed()} 与
 * {@link #take()} 共用同一把锁与条件变量，因此“读线程已结束 + 队列已空”一定是可判定的终态：
 * 关闭后 {@code take()} 返回 {@code null}，分发循环据此收敛，不会空转也不会永久阻塞。</p>
 */
final class InboundQueue {

    private final ReentrantLock lock = new ReentrantLock();
    private final Condition notEmpty = lock.newCondition();
    private final Condition notFull = lock.newCondition();
    private final ArrayDeque<Inbound> items;
    private final int capacity;
    private final McpMetrics metrics;
    private boolean closed;
    private int maxDepth;

    InboundQueue(int capacity, McpMetrics metrics) {
        this.capacity = capacity;
        this.items = new ArrayDeque<>(capacity);
        this.metrics = metrics;
        publishDepth();
    }

    /**
     * 阻塞投递（满时背压）。关闭后立即返回 {@code false}，绝不把新帧塞进正在收尾的队列。
     */
    boolean put(Inbound item) {
        lock.lock();
        try {
            while (!closed && items.size() >= capacity) {
                notFull.await();
            }
            if (closed) {
                return false;
            }
            items.addLast(item);
            publishDepth();
            notEmpty.signal();
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } finally {
            lock.unlock();
        }
    }

    /** 阻塞取帧；队列已关闭且为空时返回 {@code null}（终态）。 */
    Inbound take() {
        lock.lock();
        try {
            while (items.isEmpty()) {
                if (closed) {
                    return null;
                }
                notEmpty.await();
            }
            return removeFirst();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } finally {
            lock.unlock();
        }
    }

    /**
     * 限时取帧。
     *
     * @param millis 0 表示只看一眼（非阻塞）
     */
    Inbound poll(long millis) {
        lock.lock();
        try {
            if (items.isEmpty()) {
                if (closed || millis <= 0L) {
                    return null;
                }
                long nanos = java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(millis);
                while (items.isEmpty() && !closed && nanos > 0L) {
                    nanos = notEmpty.awaitNanos(nanos);
                }
                if (items.isEmpty()) {
                    return null;
                }
            }
            return removeFirst();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } finally {
            lock.unlock();
        }
    }

    /** 关闭队列：不再接收新帧，唤醒所有等待者。 */
    void markClosed() {
        lock.lock();
        try {
            closed = true;
            notEmpty.signalAll();
            notFull.signalAll();
        } finally {
            lock.unlock();
        }
    }

    boolean isClosed() {
        lock.lock();
        try {
            return closed;
        } finally {
            lock.unlock();
        }
    }

    boolean isEmpty() {
        lock.lock();
        try {
            return items.isEmpty();
        } finally {
            lock.unlock();
        }
    }

    int depth() {
        lock.lock();
        try {
            return items.size();
        } finally {
            lock.unlock();
        }
    }

    int maxDepth() {
        lock.lock();
        try {
            return maxDepth;
        } finally {
            lock.unlock();
        }
    }

    private Inbound removeFirst() {
        Inbound item = items.removeFirst();
        publishDepth();
        notFull.signal();
        return item;
    }

    private void publishDepth() {
        if (metrics == null) {
            return;
        }
        maxDepth = Math.max(maxDepth, items.size());
        metrics.inboundDepth(items.size());
    }

    /**
     * 统一待处理预算：覆盖 {@code inbound} / {@code liveFrames} / {@code queuedInbound} 三段
     * 业务帧，按既有单段上限的聚合值放行以保持吞吐，超限时显式拒绝并回错误帧而非静默丢弃。
     *
     * <p>控制帧（notifications/cancelled、pw/inflight/reset、ping）不占这份预算，因此即便
     * 业务帧把三段都填满，取消与复位也不会被饿死。预算在 stdin 准入时预订，在帧被分发或
     * 显式拒绝时释放；计数从不为负。</p>
     */
    static final class PendingBudget {
        /** 现有三段各自的上限之和，保持既有整体吞吐。 */
        static final int MAX_PENDING_BUSINESS = 3 * McpStdioServer.MAX_QUEUED_INBOUND;

        private final AtomicInteger businessPending = new AtomicInteger();

        boolean tryReserveBusiness() {
            int current;
            do {
                current = businessPending.get();
                if (current >= MAX_PENDING_BUSINESS) {
                    return false;
                }
            } while (!businessPending.compareAndSet(current, current + 1));
            return true;
        }

        void releaseBusiness() {
            businessPending.updateAndGet(value -> value > 0 ? value - 1 : 0);
        }

        int businessPending() {
            return businessPending.get();
        }

        int maxPendingBusiness() {
            return MAX_PENDING_BUSINESS;
        }
    }
}
