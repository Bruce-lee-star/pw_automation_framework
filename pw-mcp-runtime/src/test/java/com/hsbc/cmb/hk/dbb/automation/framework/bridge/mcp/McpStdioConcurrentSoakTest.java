package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * 双实例并发大帧稳定性回归/浸泡用例。
 *
 * <p>默认只跑 {@value #DEFAULT_SECONDS} 秒，作为每次构建都能承受的回归门槛；
 * 需要长时浸泡时用 {@code -Dpw.mcp.soak.seconds=1800} 放大时长。两个实例在同一 JVM 里
 * 各自反复执行同一批帧：initialize、tools/list、接近帧上限的大参数 tools/call、
 * 超过硬上限的超大帧、ping、pw/inflight/reset，并同时校验：</p>
 * <ul>
 *   <li>每个实例的响应帧数等于 handled，且每一行都是合法 JSON-RPC 帧；</li>
 *   <li>超大帧被拒绝但不会吞掉后续正常帧；</li>
 *   <li>两实例并发结束后不残留新的 {@code pw-mcp-*} 线程。</li>
 * </ul>
 */
public class McpStdioConcurrentSoakTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int DEFAULT_SECONDS = 2;
    private static final int EXPECTED_FRAMES = 6;
    private static final int WORKERS = 2;
    private static final long PAUSE_MILLIS = 20L;

    @Test(timeout = 2_100_000L)
    public void twoInstancesHandleLargeFramesConcurrentlyWithoutLeaking() throws Exception {
        int seconds = Integer.getInteger("pw.mcp.soak.seconds", DEFAULT_SECONDS);
        assertTrue("pw.mcp.soak.seconds must be positive", seconds > 0);
        byte[] batch = requestBatch();

        Set<String> baselineThreads = mcpThreads();
        CountDownLatch start = new CountDownLatch(1);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        List<SoakWorker> workers = new ArrayList<>();
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < WORKERS; i++) {
            SoakWorker worker = new SoakWorker("soak-" + i, batch, deadline, start);
            workers.add(worker);
            Thread thread = new Thread(worker, "mcp-soak-worker-" + i);
            thread.setDaemon(true);
            threads.add(thread);
            thread.start();
        }
        start.countDown();
        for (Thread thread : threads) {
            thread.join(TimeUnit.SECONDS.toMillis(seconds) + 60_000L);
            assertFalse("soak worker did not finish in time", thread.isAlive());
        }

        int totalIterations = 0;
        for (SoakWorker worker : workers) {
            if (worker.failure != null) {
                throw new AssertionError("soak worker " + worker.name + " failed after "
                        + worker.iterations.get() + " iterations", worker.failure);
            }
            assertTrue("worker " + worker.name + " completed no iteration", worker.iterations.get() > 0);
            totalIterations += worker.iterations.get();
        }
        assertTrue("total iterations must cover both workers", totalIterations >= WORKERS);

        List<String> leaked = waitForNoNewMcpThreads(baselineThreads);
        assertTrue("soak left pw-mcp-* threads alive: " + leaked, leaked.isEmpty());

        Runtime runtime = Runtime.getRuntime();
        long usedMb = (runtime.totalMemory() - runtime.freeMemory()) / (1024L * 1024L);
        System.out.println("[soak] seconds=" + seconds + " iterations=" + totalIterations
                + " frames=" + (totalIterations * EXPECTED_FRAMES) + " usedHeapMb=" + usedMb);
    }

    private static byte[] requestBatch() {
        String bigInput = "x".repeat(McpBoundaries.MAX_INPUT_CHARS + 50_000);
        String oversized = "x".repeat(McpBoundaries.MAX_FRAME_CHARS + 1);
        String batch = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\"}\n"
                + "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}\n"
                + "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\",\"params\":{\"name\":\"check\","
                + "\"arguments\":{\"payload\":\"" + bigInput + "\"}}}\n"
                + oversized + "\n"
                + "{\"jsonrpc\":\"2.0\",\"id\":5,\"method\":\"ping\"}\n"
                + "{\"jsonrpc\":\"2.0\",\"id\":6,\"method\":\"pw/inflight/reset\"}\n";
        return batch.getBytes(StandardCharsets.UTF_8);
    }

    private static final class SoakWorker implements Runnable {
        private final String name;
        private final byte[] batch;
        private final long deadline;
        private final CountDownLatch start;
        private final AtomicInteger iterations = new AtomicInteger();
        private volatile Throwable failure;

        private SoakWorker(String name, byte[] batch, long deadline, CountDownLatch start) {
            this.name = name;
            this.batch = batch;
            this.deadline = deadline;
            this.start = start;
        }

        @Override
        public void run() {
            try {
                start.await();
                while (System.nanoTime() < deadline && failure == null) {
                    runIteration();
                    int count = iterations.incrementAndGet();
                    if (count % 500 == 0) {
                        System.out.println("[soak] " + name + " iterations=" + count);
                    }
                    Thread.sleep(PAUSE_MILLIS);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                if (failure == null) {
                    failure = e;
                }
            } catch (Throwable t) {
                failure = t;
            }
        }

        private void runIteration() throws Exception {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ByteArrayOutputStream err = new ByteArrayOutputStream();
            int handled;
            try (PrintStream protocolOut = new PrintStream(out, true, StandardCharsets.UTF_8);
                 PrintStream diagnostics = new PrintStream(err, true, StandardCharsets.UTF_8)) {
                handled = McpStdioServer.run(
                        new ByteArrayInputStream(batch),
                        protocolOut,
                        diagnostics,
                        new SkeletonToolAdapter(),
                        BrowserToolAdapter.unavailable(),
                        ApiToolAdapter.unavailable(),
                        GovernanceTestSupport.allowAll(GovernanceTestSupport.auditSink()),
                        GovernanceTestSupport.context(),
                        120_000L);
            }
            List<JsonNode> frames = new ArrayList<>();
            for (String line : out.toString(StandardCharsets.UTF_8).split("\n")) {
                if (!line.isBlank()) {
                    frames.add(MAPPER.readTree(line));
                }
            }
            assertEquals(name + ": handled must match response frames", handled, frames.size());
            assertEquals(name + ": expected response frames", EXPECTED_FRAMES, frames.size());
            for (JsonNode frame : frames) {
                assertEquals(name + ": response must be JSON-RPC 2.0", "2.0", frame.path("jsonrpc").asText());
            }
            assertTrue(name + ": initialize must succeed",
                    frames.stream().anyMatch(f -> f.path("id").asInt(-1) == 1 && f.has("result")));
            assertTrue(name + ": tools/list must return tools",
                    frames.stream().anyMatch(f -> f.path("id").asInt(-1) == 2
                            && f.at("/result/tools").isArray()));
            assertTrue(name + ": oversized frame must be rejected with INVALID_REQUEST",
                    frames.stream().anyMatch(f -> f.path("error").path("code").asInt(Integer.MIN_VALUE)
                            == McpProtocol.INVALID_REQUEST
                            && f.path("error").path("message").asText().contains("frame exceeds")));
            assertTrue(name + ": ping after oversized frame must still be served",
                    frames.stream().anyMatch(f -> f.path("id").asInt(-1) == 5 && f.has("result")));
            assertTrue(name + ": reset must be served",
                    frames.stream().anyMatch(f -> f.path("id").asInt(-1) == 6 && f.has("result")));
            JsonNode oversizedError = frames.stream()
                    .filter(f -> f.path("error").path("code").asInt(Integer.MIN_VALUE)
                            == McpProtocol.INVALID_REQUEST)
                    .findFirst().orElse(null);
            assertNotNull(name + ": oversized frame error frame missing", oversizedError);
            assertNull(name + ": oversized frame must not carry a result", oversizedError.get("result"));
            assertFalse(name + ": diagnostics must not report abnormal thread exit",
                    err.toString(StandardCharsets.UTF_8).contains("terminated abnormally"));
        }
    }

    private static Set<String> mcpThreads() {
        Set<String> names = new HashSet<>();
        for (Thread thread : Thread.getAllStackTraces().keySet()) {
            if (thread.isAlive() && thread.getName().startsWith("pw-mcp-")) {
                names.add(thread.getName() + "#" + thread.threadId());
            }
        }
        return names;
    }

    private static List<String> waitForNoNewMcpThreads(Set<String> baseline) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        List<String> leaked;
        do {
            leaked = new ArrayList<>();
            for (String thread : mcpThreads()) {
                if (!baseline.contains(thread)) {
                    leaked.add(thread);
                }
            }
            if (leaked.isEmpty()) {
                return leaked;
            }
            Thread.sleep(50L);
        } while (System.nanoTime() < deadline);
        return leaked;
    }
}