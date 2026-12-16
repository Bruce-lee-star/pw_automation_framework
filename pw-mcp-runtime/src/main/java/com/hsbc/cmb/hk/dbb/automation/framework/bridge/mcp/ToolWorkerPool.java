package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp;

import java.io.PrintStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 代际化的工具 worker 池：当前代 + 被遗弃代（{@code pw/inflight/reset} 产生）。
 *
 * <p>把原来散在 {@code AtomicReference<ExecutorService>} 里的语义收敛到这里：代际号递增、
 * 旧代 {@code abandon()} 后登记、关闭时按“宽限 → 中断 → 转储”三级处理。遗弃数量上限仍由
 * {@code MAX_INFLIGHT_RESETS} 决定，本类不自行增加逃生通道。</p>
 */
final class ToolWorkerPool implements AutoCloseable {

    private static final long ABANDONED_JOIN_MILLIS = 100L;
    /** 与被遗弃代际的硬上限保持一致：每次 reset 都会留下一个可能仍握着 page 的 daemon 线程。 */
    private static final int MAX_ABANDONED_GENERATIONS = 3;

    private final McpMetrics metrics;
    private final PrintStream err;
    private final AtomicLong generation = new AtomicLong();
    private final List<ToolWorkerSlot> abandoned = new CopyOnWriteArrayList<>();
    private volatile ToolWorkerSlot current;

    ToolWorkerPool(McpMetrics metrics, PrintStream err) {
        this.metrics = metrics;
        this.err = err;
        this.current = create();
    }

    ToolWorkerSlot current() {
        return current;
    }

    /**
     * 换代：放弃当前 slot（在途调用自然跑完）并返回新 slot。
     *
     * <p>只在 {@code pw/inflight/reset} 路径调用；调用方必须已确认确有在途调用。</p>
     */
    ToolWorkerSlot nextGeneration() {
        //  防御性上限：调用方（pw/inflight/reset）已经按 3 次拒绝，这里再守一层，
        //  避免未来新增调用点绕过计数，把“遗弃线程 ≤3”的约束悄悄破坏掉。
        if (abandoned.size() >= MAX_ABANDONED_GENERATIONS) {
            throw new IllegalStateException("refusing to abandon more than "
                    + MAX_ABANDONED_GENERATIONS + " tool worker generations in one process");
        }
        ToolWorkerSlot previous = current;
        ToolWorkerSlot next = create();
        current = next;
        previous.abandon();
        abandoned.add(previous);
        if (metrics != null) {
            metrics.workerAbandoned();
        }
        return next;
    }

    List<ToolWorkerSlot> abandoned() {
        return new ArrayList<>(abandoned);
    }

    int abandonedCount() {
        return abandoned.size();
    }

    /**
     * 关闭：当前代给足宽限期，遗弃代只做短等（它们可能卡在原生调用里，等也没用）。
     *
     * <p><b>宽限期后不中断</b>：{@code Thread.interrupt()} 只会把“可中断的阻塞”（例如
     * 测试里的 latch、{@code sleep}）打断，让这次调用的真实审计与页面收口一起消失；对真正的
     * Playwright 原生调用又无效。这与“取消由持有它的 worker 收口”的既有语义冲突，因此这里
     * 只做 {@code shutdown()} + 有界等待 + 转储留证，线程本身是 daemon，由进程退出兜底。</p>
     */
    void close(long graceMillis) {
        ToolWorkerSlot currentSlot = current;
        currentSlot.beginShutdown();
        boolean terminated = currentSlot.awaitTermination(graceMillis);
        if (!terminated) {
            if (err != null) {
                McpProtocol.diagWarn(err, "[mcp][warn] tool worker (gen=" + currentSlot.generation() + ") still running after "
                        + graceMillis + "ms; left to finish on its own (late audit and page cleanup stay intact)");
            }
            McpThreads.dumpThreads(McpThreads.WORKER_PREFIX, err);
        }
        for (ToolWorkerSlot slot : abandoned) {
            slot.beginShutdown();
            slot.awaitTermination(ABANDONED_JOIN_MILLIS);
        }
        if (metrics != null) {
            metrics.orphanedThreads((int) abandoned.stream().filter(ToolWorkerSlot::hasLiveThread).count()
                    + (currentSlot.hasLiveThread() ? 1 : 0));
        }
        if (err != null && abandoned.stream().anyMatch(ToolWorkerSlot::hasLiveThread)) {
            abandoned.stream().filter(ToolWorkerSlot::hasLiveThread)
                    .forEach(slot -> McpProtocol.diagWarn(err, "[mcp][warn] abandoned tool worker still alive: " + slot.describe()));
        }
    }

    @Override
    public void close() {
        close(2_000L);
    }

    private ToolWorkerSlot create() {
        return new ToolWorkerSlot(generation.incrementAndGet(), metrics, err);
    }

    //  供关闭汇总读取（与 slot 自身统计一致）。
    int liveThreads() {
        int live = current.hasLiveThread() ? 1 : 0;
        for (ToolWorkerSlot slot : abandoned) {
            live += slot.liveThreads();
        }
        return live;
    }
}
