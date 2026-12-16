package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 桥内线程与背压计数（进程内，仅用于观测，不做决策）。
 *
 * <p>存在的理由：{@code pw/inflight/reset} 最多 3 次、worker 被遗弃后线程仍可能活着——
 * 这些约束如果只写在注释里就等于没有。关闭时打一行汇总，把“被遗弃但仍活着的线程”
 * 从口头约束变成可核对的事实。</p>
 */
final class McpMetrics {

    private final AtomicInteger workerLive = new AtomicInteger();
    private final AtomicInteger workerAbandoned = new AtomicInteger();
    private final AtomicInteger workerOrphanedThreads = new AtomicInteger();
    private final AtomicInteger workerCrashed = new AtomicInteger();
    private final AtomicLong workerStartMaxMillis = new AtomicLong();
    private final AtomicInteger resetCount = new AtomicInteger();
    private final AtomicBoolean readerTerminated = new AtomicBoolean();
    private final AtomicInteger inboundDepth = new AtomicInteger();
    private final AtomicInteger inboundMax = new AtomicInteger();
    private final AtomicLong outboundDropped = new AtomicLong();
    private final AtomicLong outboundDeferred = new AtomicLong();
    private final AtomicLong stdoutRejected = new AtomicLong();
    private final AtomicLong callTimeout = new AtomicLong();
    private final AtomicInteger auditDepth = new AtomicInteger();
    private final AtomicLong auditDegraded = new AtomicLong();
    private final AtomicLong auditWriteFailures = new AtomicLong();
    private final AtomicLong threadUncaught = new AtomicLong();

    void workerStarted() {
        workerLive.incrementAndGet();
    }

    void workerTerminated() {
        workerLive.updateAndGet(v -> Math.max(0, v - 1));
    }

    void workerAbandoned() {
        workerAbandoned.incrementAndGet();
    }

    void orphanedThreads(int live) {
        workerOrphanedThreads.set(live);
    }

    void workerCrashed() {
        workerCrashed.incrementAndGet();
    }

    int workerCrashedValue() {
        return workerCrashed.get();
    }

    /**
     * 任务从 submit 到真正开始执行的时延上限。
     *
     * <p>这是“调用还没开始就被 deadline 判超时”的唯一先兆：线程池已创建线程，但调度器还没给它时间片。</p>
     */
    void workerStartLatency(long millis) {
        workerStartMaxMillis.accumulateAndGet(Math.max(0L, millis), Math::max);
    }

    void reset() {
        resetCount.incrementAndGet();
    }

    int resets() {
        return resetCount.get();
    }

    void readerTerminated() {
        readerTerminated.set(true);
    }

    boolean readerTerminatedFlag() {
        return readerTerminated.get();
    }

    void inboundDepth(int depth) {
        inboundDepth.set(depth);
        inboundMax.accumulateAndGet(depth, Math::max);
    }

    int inboundDepthValue() {
        return inboundDepth.get();
    }

    void outboundDropped() {
        outboundDropped.incrementAndGet();
    }

    long outboundDroppedValue() {
        return outboundDropped.get();
    }

    /** 控制通知因预留配额耗尽被放回队首，等待下一轮排空。 */
    void outboundDeferred() {
        outboundDeferred.incrementAndGet();
    }

    long outboundDeferredValue() {
        return outboundDeferred.get();
    }

    /** 输出队列字节预算耗尽：该次调用被拒绝，帧没有被静默丢弃。 */
    void stdoutRejected() {
        stdoutRejected.incrementAndGet();
    }

    long stdoutRejectedValue() {
        return stdoutRejected.get();
    }

    void callTimeout() {
        callTimeout.incrementAndGet();
    }

    long callTimeoutValue() {
        return callTimeout.get();
    }

    void auditDepth(int depth) {
        auditDepth.set(depth);
    }

    /** 队列满时降级为同步写：事件没丢，但“异步”这条路径退化了一次。 */
    void auditDegraded() {
        auditDegraded.incrementAndGet();
    }

    void auditWriteFailure() {
        auditWriteFailures.incrementAndGet();
    }

    void threadUncaught() {
        threadUncaught.incrementAndGet();
    }

    long threadUncaughtValue() {
        return threadUncaught.get();
    }

    /** 关闭时的一行汇总：字段名固定，便于日志采集侧直接解析。 */
    String summary() {
        return "workers=" + workerLive.get() + "(abandoned=" + workerAbandoned.get()
                + ",alive=" + workerOrphanedThreads.get() + ",crashed=" + workerCrashed.get()
                + ",startMax=" + workerStartMaxMillis.get() + "ms)"
                + " resets=" + resetCount.get()
                + " reader=" + (readerTerminated.get() ? "terminated" : "alive")
                + " inbound=" + inboundDepth.get() + "/" + inboundMax.get()
                + " outboundDropped=" + outboundDropped.get()
                + " outboundDeferred=" + outboundDeferred.get()
                + " stdoutRejected=" + stdoutRejected.get()
                + " timeouts=" + callTimeout.get()
                + " audit=" + auditDepth.get() + "(degraded=" + auditDegraded.get()
                + ",failures=" + auditWriteFailures.get() + ")"
                + " uncaught=" + threadUncaught.get();
    }
}
