package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.GovernanceAction;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolCallAuditEvent;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolRisk;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.AuditSink;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/**
 * 桥内线程治理的单元级证据：结束信号、代际池、异步审计、前缀转储。
 *
 * <p>这些断言都落在“可观测状态”上（terminated 标志、代际号、收到的事件数），
 * 不做 sleep 赌时序；唯一的时间上限是“关闭必须有界”。</p>
 */
public class McpThreadManagementTest {

    private static PrintStream errStream(ByteArrayOutputStream buffer) {
        return new PrintStream(buffer, true, StandardCharsets.UTF_8);
    }

    private static McpMetrics metrics() {
        return new McpMetrics();
    }

    private static ToolCallAuditEvent event(String tool) {
        return new ToolCallAuditEvent("event-" + tool, 1_700_000_000_000L, "session", "user", tool,
                "mcp-server", ToolRisk.MEDIUM, GovernanceAction.ALLOW, "allowed", "", true, "",
                10, 20, 1L, "fp", "rf", Map.of("k", "v"));
    }

    @Test
    public void stdinReaderMarksTerminatedAndClosesQueueOnEof() throws Exception {
        CountDownLatch neverSupply = new CountDownLatch(1);
        McpMetrics metrics = metrics();
        InboundQueue queue = new InboundQueue(4, metrics);
        StdinReader reader = new StdinReader(() -> {
            try {
                neverSupply.await();
            } catch (InterruptedException e) {
                throw new IOException("interrupted", e);
            }
            return null;
        }, queue, line -> queue.put(Inbound.request(null)), errStream(new ByteArrayOutputStream()), metrics);

        reader.start();
        assertFalse("启动后不应已终止", reader.isTerminated());
        reader.close(100L);
        assertTrue("close 后必须给出确定的终止信号", reader.isTerminated());
        assertNull("队列关闭后 take 必须返回 null，而不是永久阻塞", queue.take());
        assertFalse("关闭后不得再接受新帧", queue.put(Inbound.request(null)));
    }

    @Test
    public void stdinReaderReportsUnexpectedPipeFailureInsteadOfSilentlySwallowingIt() {
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        StdinReader reader = new StdinReader(() -> {
            throw new IOException("pipe closed unexpectedly");
        }, new InboundQueue(4, metrics()), line -> true, errStream(err), metrics());

        reader.start();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (!reader.isTerminated() && System.nanoTime() < deadline) {
            Thread.yield();
        }
        assertTrue("管道读失败后必须进入确定终态", reader.isTerminated());
        assertNotNull("失败原因必须可诊断，不能只留注释", reader.readFailure());
        assertTrue("非关闭路径的管道读失败必须留 WARN:\n" + err.toString(StandardCharsets.UTF_8),
                err.toString(StandardCharsets.UTF_8).contains("stdin read failed"));
        reader.close(100L);
    }

    @Test
    public void inboundQueueBackpressuresAndSurfacesDepth() {
        McpMetrics metrics = metrics();
        InboundQueue queue = new InboundQueue(2, metrics);
        assertTrue(queue.put(Inbound.request(null)));
        assertTrue(queue.put(Inbound.request(null)));
        assertEquals("水位应反映真实积压", 2, queue.depth());
        assertEquals(2, queue.maxDepth());
        assertNotNull(queue.poll(0L));
        assertEquals(1, queue.depth());
        queue.markClosed();
        assertFalse("关闭后不得再接受新帧", queue.put(Inbound.request(null)));
        assertNotNull("关闭只拒绝新输入，已入队帧仍要被分发（否则丢调用）", queue.poll(0L));
        assertNull("队列已空且已关闭，才是可判定终态", queue.poll(0L));
    }

    @Test
    public void workerPoolAbandonsOldGenerationAndKeepsNewOneUsable() throws Exception {
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        McpMetrics metrics = metrics();
        ToolWorkerPool pool = new ToolWorkerPool(metrics, errStream(err));
        CountDownLatch blocked = new CountDownLatch(1);
        CountDownLatch entered = new CountDownLatch(1);

        Future<?> stuck = pool.current().submit(() -> {
            entered.countDown();
            try {
                blocked.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return null;
        });
        assertTrue("第一代必须真的开始执行", entered.await(2, TimeUnit.SECONDS));
        long firstGeneration = pool.current().generation();

        ToolWorkerSlot next = pool.nextGeneration();
        assertEquals("换代必须递增代际号", firstGeneration + 1, next.generation());
        assertEquals("旧代必须进入遗弃清单", 1, pool.abandonedCount());
        assertEquals(ToolWorkerSlot.State.ORPHANED, pool.abandoned().get(0).state());

        Future<?> quick = pool.current().submit(() -> null);
        assertEquals("新代必须可用", null, quick.get(2, TimeUnit.SECONDS));

        long start = System.nanoTime();
        pool.close(120L);
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertTrue("关闭必须有界（旧代卡在 latch 上也不能无限等），实测 " + elapsedMs + "ms",
                elapsedMs < 2_000L);
        assertTrue("被遗弃代仍卡在任务里，必须能观测到活线程", pool.abandoned().get(0).hasLiveThread());
        blocked.countDown();
        stuck.get(2, TimeUnit.SECONDS);
    }

    @Test
    public void fullQueueDegradesToOverflowWithoutBlockingCallerOnForce() throws Exception {
        List<ToolCallAuditEvent> received = new ArrayList<>();
        CountDownLatch writerBusy = new CountDownLatch(1);
        CountDownLatch releaseWriter = new CountDownLatch(1);
        AuditSink delegate = new AuditSink() {
            @Override
            public void write(ToolCallAuditEvent event) {
                writerBusy.countDown();
                try {
                    releaseWriter.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                synchronized (received) {
                    received.add(event);
                }
            }

            @Override
            public void close() {
            }
        };
        AsyncAuditSink sink = new AsyncAuditSink(delegate, 1, errStream(new ByteArrayOutputStream()), metrics());
        try {
            sink.write(event("first"));
            assertTrue("写线程必须先进入 delegate", writerBusy.await(5, TimeUnit.SECONDS));

            sink.write(event("second")); // 占满容量为 1 的快队列
            long start = System.nanoTime();
            sink.write(event("overflow")); // 触发降级：旧实现会在这里同步写并卡住
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertTrue("降级不得在调用线程等 delegate 的 force，实测 " + elapsedMs + "ms",
                    elapsedMs < 1_000L);
        } finally {
            releaseWriter.countDown();
            sink.close();
        }
        synchronized (received) {
            assertEquals("三条事件都不得丢失", 3, received.size());
        }
    }

    @Test
    public void threadGroupScopesJoinAndDumpToOwningRuntime() throws Exception {
        ThreadGroup runtimeA = McpThreads.newRuntimeThreadGroup();
        ThreadGroup runtimeB = McpThreads.newRuntimeThreadGroup();
        ThreadGroup previous = McpThreads.enterGroup(runtimeA);
        CountDownLatch hold = new CountDownLatch(1);
        Thread worker = McpThreads.newDaemon(McpThreads.WORKER_PREFIX + "7-1", () -> {
            try {
                hold.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, null, metrics());
        try {
            worker.start();
            assertEquals("本实例必须看见自己的 worker", 1,
                    McpThreads.joinThreadsWithPrefix(McpThreads.WORKER_PREFIX, 0L));

            ThreadGroup previousB = McpThreads.enterGroup(runtimeB);
            try {
                assertEquals("另一个 runtime 的同名 worker 不得被算进本实例关闭预算", 0,
                        McpThreads.joinThreadsWithPrefix(McpThreads.WORKER_PREFIX, 300L));
                ByteArrayOutputStream dump = new ByteArrayOutputStream();
                assertEquals("线程转储同样只能看见本实例", 0,
                        McpThreads.dumpThreads(McpThreads.WORKER_PREFIX, errStream(dump)));
            } finally {
                McpThreads.exitGroup(previousB);
            }
        } finally {
            hold.countDown();
            worker.join(2_000L);
            McpThreads.exitGroup(previous);
        }
        assertTrue("worker 必须由本实例的组收尾", !worker.isAlive());
    }

    @Test
    public void asyncAuditSinkDeliversAllEventsAndDrainsOnClose() throws Exception {
        List<ToolCallAuditEvent> received = new ArrayList<>();
        AtomicInteger closeCount = new AtomicInteger();
        AuditSink delegate = new AuditSink() {
            @Override
            public void write(ToolCallAuditEvent event) {
                synchronized (received) {
                    received.add(event);
                }
            }

            @Override
            public void close() {
                closeCount.incrementAndGet();
            }
        };
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        AsyncAuditSink sink = new AsyncAuditSink(delegate, 16, errStream(err), metrics());
        for (int i = 0; i < 5; i++) {
            sink.write(event("tool-" + i));
        }
        sink.close();
        synchronized (received) {
            assertEquals("关闭必须排空全部事件", 5, received.size());
        }
        assertEquals("delegate 必须在关闭时被关闭一次", 1, closeCount.get());
        sink.close();
        assertEquals("重复关闭不得再次调用 delegate.close", 1, closeCount.get());
        synchronized (received) {
            assertEquals("重复关闭不得重复写入事件", 5, received.size());
        }
    }

    @Test
    public void threadDumpOnlyPrintsMatchingPrefix() throws Exception {
        CountDownLatch hold = new CountDownLatch(1);
        Thread probe = McpThreads.newDaemon("pw-mcp-test-probe-1", () -> {
            try {
                hold.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, errStream(new ByteArrayOutputStream()), metrics());
        probe.start();
        try {
            ByteArrayOutputStream dump = new ByteArrayOutputStream();
            int matched = McpThreads.dumpThreads("pw-mcp-test-probe", errStream(dump));
            assertTrue("必须命中探针线程", matched >= 1);
            assertTrue("转储必须包含线程名与状态",
                    dump.toString(StandardCharsets.UTF_8).contains("pw-mcp-test-probe-1"));
        } finally {
            hold.countDown();
            probe.join(2_000L);
        }
    }

    @Test
    public void rejectedSubmitOnAbandonedGenerationIsVisible() throws Exception {        McpMetrics metrics = metrics();
        ToolWorkerPool pool = new ToolWorkerPool(metrics, errStream(new ByteArrayOutputStream()));
        ToolWorkerSlot orphan = pool.current();
        orphan.abandon();
        java.util.concurrent.RejectedExecutionException rejected = assertThrows(
                java.util.concurrent.RejectedExecutionException.class,
                () -> orphan.submit(() -> null));
        assertTrue("拒绝信息必须带代际与状态，便于排障",
                rejected.getMessage().contains("generation")
                        && (rejected.getMessage().contains("ORPHANED")
                        || rejected.getMessage().contains("TERMINATED")));
        pool.close(50L);
        assertEquals(0, pool.abandonedCount());
    }

    @Test
    public void workerThreadIsPrestartedBeforeFirstSubmit() throws Exception {
        ToolWorkerSlot slot = new ToolWorkerSlot(42L, metrics(), errStream(new ByteArrayOutputStream()));
        try {
            long deadline = System.currentTimeMillis() + 1_000L;
            while (!slot.hasLiveThread() && System.currentTimeMillis() < deadline) {
                Thread.sleep(2L);
            }
            assertTrue("预启动必须在线程池构造时就建好 worker 线程", slot.hasLiveThread());
            assertTrue("线程名必须带代际号，排障时才能定位是哪一代",
                    slot.thread().getName().startsWith(McpThreads.WORKER_PREFIX + "42-"));
            assertEquals("预启动不得改变状态机初值", ToolWorkerSlot.State.CREATED, slot.state());
        } finally {
            slot.close();
        }
        long closeDeadline = System.currentTimeMillis() + 1_000L;
        while (slot.hasLiveThread() && System.currentTimeMillis() < closeDeadline) {
            Thread.sleep(2L);
        }
        assertFalse("close 后不得留下活线程", slot.hasLiveThread());
    }

    @Test
    public void auditSinkCanQuiesceWhileToolWorkerStillRuns() throws Exception {
        List<ToolCallAuditEvent> received = new ArrayList<>();
        boolean[] delegateClosed = {false};
        AuditSink delegate = new AuditSink() {
            @Override
            public void write(ToolCallAuditEvent event) {
                synchronized (received) {
                    received.add(event);
                }
            }

            @Override
            public void close() {
                delegateClosed[0] = true;
            }
        };
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        AsyncAuditSink sink = new AsyncAuditSink(delegate, 16, errStream(err), metrics());
        CountDownLatch hold = new CountDownLatch(1);
        Thread worker = McpThreads.newDaemon(McpThreads.WORKER_PREFIX + "9-1", () -> {
            try {
                hold.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, null, metrics());
        worker.start();
        try {
            sink.quiesce();
            assertFalse("worker 还活着时关底层文件，迟到审计必丢", delegateClosed[0]);
            assertTrue("必须把“只停异步写线程”这件事写进 stderr:\n" + err.toString(StandardCharsets.UTF_8),
                    err.toString(StandardCharsets.UTF_8).contains("quiesced"));
            sink.write(event("late"));
            synchronized (received) {
                assertEquals("关闭后写入必须同步落到仍打开的 delegate", 1, received.size());
            }
        } finally {
            hold.countDown();
            worker.join(2_000L);
        }
    }

    @Test
    public void quiesceDoesNotInterruptAnAuditWriteInProgress() throws Exception {
        //  回归 P1-1：写线程正在 delegate.write 里时，quiesce 的兜底 interrupt 会命中
        //  JsonlAuditSink 的常驻 FileChannel（可中断通道），导致这一条审计丢失。
        CountDownLatch writeEntered = new CountDownLatch(1);
        CountDownLatch releaseWrite = new CountDownLatch(1);
        AtomicInteger interruptedWrites = new AtomicInteger();
        AuditSink delegate = new AuditSink() {
            @Override
            public void write(ToolCallAuditEvent event) {
                writeEntered.countDown();
                try {
                    releaseWrite.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    interruptedWrites.incrementAndGet();
                    Thread.currentThread().interrupt();
                }
            }

            @Override
            public void close() {
            }
        };
        AsyncAuditSink sink = new AsyncAuditSink(delegate, 8,
                errStream(new ByteArrayOutputStream()), metrics());
        Thread quiescer = new Thread(sink::quiesce, "test-audit-quiescer");
        quiescer.setDaemon(true);
        try {
            sink.write(event("in-progress"));
            assertTrue("写线程必须先进入 delegate", writeEntered.await(5, TimeUnit.SECONDS));
            quiescer.start();
            quiescer.join(5_000L);
            assertFalse("quiesce 必须在有界时间内返回", quiescer.isAlive());
            assertEquals("写盘途中不得打断写线程（会关掉审计通道并丢这条事件）",
                    0, interruptedWrites.get());
        } finally {
            releaseWrite.countDown();
            quiescer.join(5_000L);
        }
    }

    @Test
    public void closeDoesNotRaceWithAnInFlightQuiesce() throws Exception {
        boolean[] delegateClosed = {false};
        CountDownLatch writerBusy = new CountDownLatch(1);
        CountDownLatch releaseWriter = new CountDownLatch(1);
        AuditSink delegate = new AuditSink() {
            @Override
            public void write(ToolCallAuditEvent event) {
                writerBusy.countDown();
                while (releaseWriter.getCount() > 0L) {
                    try {
                        releaseWriter.await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.interrupted();
                    }
                }
            }

            @Override
            public void close() {
                delegateClosed[0] = true;
            }
        };
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        AsyncAuditSink sink = new AsyncAuditSink(delegate, 8, errStream(err), metrics());
        Thread quiescer = new Thread(sink::quiesce, "test-audit-quiescer");
        quiescer.setDaemon(true);
        try {
            sink.write(event("blocking"));
            assertTrue("写线程必须先进入 delegate", writerBusy.await(5, TimeUnit.SECONDS));
            quiescer.start();
            long ownerDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (!sink.isClosed() && System.nanoTime() < ownerDeadline) {
                Thread.sleep(1L);
            }
            assertTrue("quiesce 线程必须先取得状态迁移所有权", sink.isClosed());
            long start = System.nanoTime();
            sink.close();
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertFalse("排空仍在写文件时，close 不得关闭 delegate", delegateClosed[0]);
            assertTrue("关闭等待必须有界，实测 " + elapsedMs + "ms", elapsedMs < 3_000L);
        } finally {
            releaseWriter.countDown();
            quiescer.join(5_000L);
        }
        sink.close();
        assertTrue("排空结束后仍要关闭 delegate", delegateClosed[0]);
    }

    @Test
    public void oversizedFrameRejectionCarriesPagingHint() throws Exception {
        AsyncOutputStream out = new AsyncOutputStream(new ByteArrayOutputStream(),
                "test-oversized-frame", metrics());
        try {
            AsyncOutputStream.OversizedFrameRejection rejection = assertThrows(
                    AsyncOutputStream.OversizedFrameRejection.class,
                    () -> out.writeFrame(new byte[McpBoundaries.MAX_STDOUT_FRAME_BYTES + 1]));
            assertTrue("拒绝文案必须告诉模型怎么重试: " + rejection.getMessage(),
                    rejection.getMessage().contains("offset/limit"));
        } finally {
            out.close();
        }
    }

    @Test
    public void oversizedToolResultIsDowngradedToStructuredPagingHint() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        ObjectNode frame = mapper.createObjectNode();
        frame.put("jsonrpc", "2.0");
        frame.put("id", 7);
        ObjectNode result = frame.putObject("result");
        result.put(McpProtocol.TOOL_RESULT_MARKER, true);
        result.putArray("content").addObject().put("text",
                "x".repeat(McpBoundaries.MAX_STDOUT_FRAME_BYTES + 1));

        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        McpStdioServer.emitGuarded(new PrintStream(buffer, true, StandardCharsets.UTF_8),
                frame, null, null, null, new ProtocolLimiters());

        JsonNode written = mapper.readTree(buffer.toString(StandardCharsets.UTF_8).trim());
        assertEquals(7, written.path("id").asInt());
        assertTrue("降级后仍是结构化 tool result，而不是裸 -32603",
                written.at("/result/toolResult").asBoolean());
        assertTrue(written.at("/result/isError").asBoolean());
        assertTrue("提示必须给出可执行的翻页方向",
                written.at("/result/content/0/text").asText().contains("offset/limit"));
        assertTrue("结构化字段也要声明原因", written.at("/result/structuredContent/tooLarge").asBoolean());
        assertTrue("structuredContent 必须自带 outputSchema 的变体标记，否则严格客户端判协议违规",
                written.at("/result/structuredContent/" + McpProtocol.TOOL_RESULT_MARKER).asBoolean());
    }

    @Test
    public void stdoutWriterStaysInRuntimeThreadGroup() throws Exception {
        ThreadGroup group = McpThreads.newRuntimeThreadGroup();
        ThreadGroup previous = McpThreads.enterGroup(group);
        AsyncOutputStream out = null;
        try {
            out = new AsyncOutputStream(new ByteArrayOutputStream(), McpThreads.STDOUT_WRITER,
                    metrics(), errStream(new ByteArrayOutputStream()));
            ByteArrayOutputStream dump = new ByteArrayOutputStream();
            assertEquals("stdout writer 必须由本 runtime 的线程组收尾与转储", 1,
                    McpThreads.dumpThreads(McpThreads.STDOUT_WRITER, errStream(dump)));
        } finally {
            if (out != null) {
                try {
                    out.close();
                } catch (IOException ignored) {
                    //  测试夹具的 writer 未发生底层写故障。
                }
            }
            McpThreads.exitGroup(previous);
        }
    }

    @Test
    public void stdoutWriterCrashIsCountedAndFailsLaterFrames() throws Exception {
        McpMetrics local = metrics();
        ByteArrayOutputStream errBytes = new ByteArrayOutputStream();
        OutputStream broken = new OutputStream() {
            @Override
            public void write(int b) {
                throw new IllegalStateException("stdout writer boom");
            }
        };
        AsyncOutputStream out = new AsyncOutputStream(broken, "test-crash-writer", local,
                errStream(errBytes));
        try {
            out.writeFrame("{\"id\":1}\n".getBytes(StandardCharsets.UTF_8));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (local.threadUncaughtValue() == 0L && System.nanoTime() < deadline) {
                Thread.sleep(1L);
            }
            assertEquals("写线程异常终止必须计入 uncaught", 1L, local.threadUncaughtValue());
            assertTrue("写线程异常必须落到 stderr，不能静默消失",
                    errBytes.toString(StandardCharsets.UTF_8).contains("terminated abnormally"));
            assertThrows(IOException.class,
                    () -> out.writeFrame("{\"id\":2}\n".getBytes(StandardCharsets.UTF_8)));
        } finally {
            try {
                out.close();
            } catch (IOException ignored) {
                //  writer 已失败，close 只负责回收线程。
            }
        }
    }

    @Test
    public void workerCrashIsCountedInMetrics() throws Exception {
        McpMetrics local = metrics();
        try (ToolWorkerSlot slot = new ToolWorkerSlot(
                7, local, errStream(new ByteArrayOutputStream()))) {
            Future<JsonNode> result = slot.submit(() -> {
                throw new IllegalStateException("worker boom");
            });
            assertThrows(ExecutionException.class, () -> result.get(2, TimeUnit.SECONDS));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (local.workerCrashedValue() == 0 && System.nanoTime() < deadline) {
                Thread.sleep(1L);
            }
            assertEquals("worker 崩溃必须与审计可核对", 1, local.workerCrashedValue());
        }
    }
}
