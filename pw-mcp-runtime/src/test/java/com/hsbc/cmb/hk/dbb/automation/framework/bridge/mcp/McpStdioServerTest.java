package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.browser.BrowserToolHost;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.BrowserCommandChannel;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.Command;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.CommandResult;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.Snapshot;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.StepPlan;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.StepVerificationResult;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.AgentGovernanceHarness;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.GovernanceAction;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.GovernanceDecision;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolCallAuditEvent;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolCallRequest;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolRisk;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.observation.PageObservation;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.observation.PageObservationProvider;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.AuditJson;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.AuditSummary;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.GovernanceContext;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.JsonlAuditSink;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/** stdio 帧协议契约：帧纯净、notification 静默、错误码与工具目录边界。 */
public class McpStdioServerTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static String previousSchemes;
    private static String previousFileRoots;

    /** 这些帧契约使用固定 fixture；生产默认仍只有 http/https。 */
    @BeforeClass
    public static void allowFixtureTargetsForProtocolTests() {
        previousSchemes = System.getProperty(McpConfig.OUTBOUND_SCHEMES_PROPERTY);
        previousFileRoots = System.getProperty(McpConfig.OUTBOUND_FILE_ROOTS_PROPERTY);
        System.setProperty(McpConfig.OUTBOUND_SCHEMES_PROPERTY, "http,https,file");
        System.setProperty(McpConfig.OUTBOUND_FILE_ROOTS_PROPERTY, "/fixture.html");
    }

    @AfterClass
    public static void restoreOutboundTargetPolicy() {
        restoreProperty(McpConfig.OUTBOUND_SCHEMES_PROPERTY, previousSchemes);
        restoreProperty(McpConfig.OUTBOUND_FILE_ROOTS_PROPERTY, previousFileRoots);
    }


    private static void restoreProperty(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }

    @Test
    public void asyncOutputStreamBoundsQueuedBytesAndKeepsCriticalReply() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        OutputStream blocked = new OutputStream() {
            @Override
            public void write(int b) throws IOException {
                write(new byte[] {(byte) b}, 0, 1);
            }

            @Override
            public void write(byte[] bytes, int offset, int length) throws IOException {
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("blocked writer interrupted", e);
                }
            }
        };
        McpMetrics metrics = new McpMetrics();
        AsyncOutputStream stream = new AsyncOutputStream(blocked, "budget-test-writer", metrics);
        try {
            int capacity = McpBoundaries.MAX_STDOUT_QUEUE_BYTES
                    - McpBoundaries.RESERVED_STDOUT_ERROR_BYTES
                    - McpBoundaries.RESERVED_STDOUT_CONTROL_BYTES;
            byte[] chunk = new byte[64 * 1024];
            for (int written = 0; written < capacity; written += chunk.length) {
                stream.write(chunk, 0, chunk.length);
            }

            AsyncOutputStream.BudgetRejection rejection = assertThrows(
                    AsyncOutputStream.BudgetRejection.class, () -> stream.write(chunk, 0, 1));
            assertTrue(rejection.getMessage().contains("byte budget"));
            assertEquals(1L, metrics.stdoutRejectedValue());
            stream.writeCritical("-32603\n".getBytes(StandardCharsets.UTF_8));
        } finally {
            release.countDown();
            stream.close();
        }
    }

    @Test
    public void asyncOutputStreamKeepsControlBudgetWhenDataBudgetIsExhausted() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        OutputStream blocked = new OutputStream() {
            @Override
            public void write(int b) throws IOException {
                write(new byte[] {(byte) b}, 0, 1);
            }

            @Override
            public void write(byte[] bytes, int offset, int length) throws IOException {
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("blocked writer interrupted", e);
                }
            }
        };
        McpMetrics metrics = new McpMetrics();
        AsyncOutputStream stream = new AsyncOutputStream(blocked, "control-budget-writer", metrics);
        byte[] chunk = new byte[64 * 1024];
        int dataCapacity = McpBoundaries.MAX_STDOUT_QUEUE_BYTES
                - McpBoundaries.RESERVED_STDOUT_ERROR_BYTES
                - McpBoundaries.RESERVED_STDOUT_CONTROL_BYTES;
        try {
            for (int written = 0; written < dataCapacity; written += chunk.length) {
                stream.write(chunk, 0, chunk.length);
            }
            stream.writeControl("notifications/tools/list_changed\n".getBytes(StandardCharsets.UTF_8));
            assertThrows(AsyncOutputStream.BudgetRejection.class,
                    () -> stream.write(chunk, 0, 1));
            stream.writeCritical("-32603\n".getBytes(StandardCharsets.UTF_8));
        } finally {
            release.countDown();
            stream.close();
        }
    }

    @Test
    public void asyncOutputStreamWritesWholeFramesWithoutSlicing() throws Exception {
        List<byte[]> writes = new CopyOnWriteArrayList<>();
        OutputStream collector = new OutputStream() {
            @Override
            public void write(int b) {
                writes.add(new byte[] {(byte) b});
            }

            @Override
            public void write(byte[] bytes, int offset, int length) {
                writes.add(Arrays.copyOfRange(bytes, offset, offset + length));
            }
        };
        McpMetrics metrics = new McpMetrics();
        AsyncOutputStream stream = new AsyncOutputStream(collector, "frame-test-writer", metrics);
        byte[] shortFrame = "{\"jsonrpc\":\"2.0\",\"id\":1}\n".getBytes(StandardCharsets.UTF_8);
        byte[] longFrame = ("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/progress\",\"params\":\""
                + "x".repeat(20_000) + "\"}\n").getBytes(StandardCharsets.UTF_8);
        try {
            stream.writeFrame(shortFrame);
            stream.writeFrame(longFrame);
        } finally {
            stream.close();
        }
        assertEquals(2, writes.size());
        assertArrayEquals(shortFrame, writes.get(0));
        assertArrayEquals(longFrame, writes.get(1));
    }

    @Test
    public void asyncOutputStreamRejectsOversizedFrameWithoutEnqueue() throws Exception {
        List<byte[]> writes = new CopyOnWriteArrayList<>();
        OutputStream collector = new OutputStream() {
            @Override
            public void write(int b) {
                writes.add(new byte[] {(byte) b});
            }

            @Override
            public void write(byte[] bytes, int offset, int length) {
                writes.add(Arrays.copyOfRange(bytes, offset, offset + length));
            }
        };
        McpMetrics metrics = new McpMetrics();
        AsyncOutputStream stream = new AsyncOutputStream(collector, "oversize-test-writer", metrics);
        try {
            byte[] oversized = new byte[McpBoundaries.MAX_STDOUT_FRAME_BYTES + 1];
            AsyncOutputStream.BudgetRejection rejection = assertThrows(
                    AsyncOutputStream.BudgetRejection.class, () -> stream.writeFrame(oversized));
            assertTrue(rejection.getMessage().contains("frame exceeds"));
            assertTrue(writes.isEmpty());
            assertEquals(1L, metrics.stdoutRejectedValue());
        } finally {
            stream.close();
        }
    }

    @Test
    public void oversizedFrameOnPlainStreamCountsStdoutRejected() throws Exception {
        McpMetrics metrics = new McpMetrics();
        PrintStream plain = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8);
        ObjectNode oversized = MAPPER.createObjectNode();
        oversized.put("blob", "x".repeat(McpBoundaries.MAX_STDOUT_FRAME_BYTES));

        assertThrows(AsyncOutputStream.OversizedFrameRejection.class,
                () -> McpStdioServer.emitGuarded(plain, oversized, null, null, metrics,
                        new ProtocolLimiters()));
        assertEquals("非 ProtocolOut 的大帧拒绝必须同口径计数", 1L,
                metrics.stdoutRejectedValue());
    }

    @Test
    public void asyncOutputStreamDistinguishesQueueFullFromByteBudget() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger writes = new AtomicInteger();
        OutputStream blocked = new OutputStream() {
            @Override
            public void write(int b) throws IOException {
                write(new byte[] {(byte) b}, 0, 1);
            }

            @Override
            public void write(byte[] bytes, int offset, int length) throws IOException {
                writes.incrementAndGet();
                entered.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("blocked writer interrupted", e);
                }
            }
        };
        McpMetrics metrics = new McpMetrics();
        AsyncOutputStream stream = new AsyncOutputStream(blocked, "queue-full-test-writer", metrics);
        try {
            stream.writeFrame(new byte[] {1});
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            for (int i = 0; i < AsyncOutputStream.QUEUE_CAPACITY; i++) {
                stream.writeFrame(new byte[] {2});
            }
            AsyncOutputStream.BudgetRejection rejection = assertThrows(
                    AsyncOutputStream.BudgetRejection.class, () -> stream.writeFrame(new byte[] {3}));
            assertTrue(rejection.getMessage().contains("queue is full"));
            assertEquals(1L, metrics.stdoutRejectedValue());
        } finally {
            release.countDown();
            stream.close();
        }
        assertEquals(AsyncOutputStream.QUEUE_CAPACITY + 1, writes.get());
    }

    /**
     * 工具结果帧与校验拒绝的 error 帧被输出预算拒绝时，都必须补一条按 callId 配对的
     * OUTPUT_REJECTED，并让客户端看到带真实拒绝原因的 -32603。
     */
    @Test
    public void rejectedResponseFramesAuditDeliveryWithRealBudgetReason() throws Exception {
        CountDownLatch writerEntered = new CountDownLatch(1);
        CountDownLatch releaseWriter = new CountDownLatch(1);
        ByteArrayOutputStream delivered = new ByteArrayOutputStream();
        OutputStream blocked = new OutputStream() {
            @Override
            public void write(int b) throws IOException {
                write(new byte[] {(byte) b}, 0, 1);
            }

            @Override
            public void write(byte[] bytes, int offset, int length) throws IOException {
                writerEntered.countDown();
                try {
                    if (!releaseWriter.await(5, TimeUnit.SECONDS)) {
                        throw new IOException("test writer was not released");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("test writer interrupted", e);
                }
                //  预算填充块不是协议帧，只保留短的 -32603 回执供断言。
                if (length < 4096) {
                    delivered.write(bytes, offset, length);
                }
            }
        };
        McpMetrics metrics = new McpMetrics();
        AsyncOutputStream stream = new AsyncOutputStream(blocked, "output-rejection-test-writer", metrics);
        PrintStream out = new McpStdioServer.ProtocolOut(stream);
        GovernanceTestSupport.ListAuditSink audits = GovernanceTestSupport.auditSink();
        AgentGovernanceHarness governance = GovernanceTestSupport.allowAll(audits);
        GovernanceContext context = GovernanceTestSupport.context();
        try {
            int dataCapacity = McpBoundaries.MAX_STDOUT_QUEUE_BYTES
                    - McpBoundaries.RESERVED_STDOUT_ERROR_BYTES
                    - McpBoundaries.RESERVED_STDOUT_CONTROL_BYTES;
            byte[] chunk = new byte[64 * 1024];
            for (int written = 0; written < dataCapacity; written += chunk.length) {
                stream.write(chunk, 0, chunk.length);
            }
            assertTrue(writerEntered.await(5, TimeUnit.SECONDS));

            JsonNode request = MAPPER.readTree("{\"jsonrpc\":\"2.0\",\"id\":77,"
                    + "\"method\":\"tools/call\",\"params\":{\"name\":\"nls\","
                    + "\"arguments\":{\"op\":\"reload\"}}}");
            JsonNode result = McpProtocol.handle(request, new SkeletonToolAdapter(),
                    BrowserToolAdapter.unavailable(), ApiToolAdapter.unavailable(),
                    governance, context, null, new ProtocolLimiters());
            //  emitGuarded 自己吞掉数据预算拒绝，留下审计与 -32603，不向上抛给分发循环。
            McpStdioServer.emitGuarded(out, result, governance, context, null,
                    new ProtocolLimiters());

            ToolCallAuditEvent intent = audits.events().stream()
                    .filter(event -> "intent".equals(event.metadata().get("auditphase")))
                    .findFirst().orElseThrow();
            ToolCallAuditEvent rejected = audits.events().stream()
                    .filter(event -> "true".equals(event.metadata().get("outputrejected")))
                    .filter(event -> AuditJson.FRAME_KIND_RESULT.equals(
                            event.metadata().get(AuditJson.FRAME_KIND)))
                    .findFirst().orElseThrow();
            assertEquals(1L, audits.events().stream()
                    .filter(event -> "true".equals(event.metadata().get("outputrejected"))).count());
            assertNotNull(intent.metadata().get("callid"));
            assertEquals(intent.metadata().get("callid"), rejected.metadata().get("callid"));
            assertEquals("77", rejected.metadata().get("rpcid"));
            assertEquals(GovernanceAction.OUTPUT_REJECTED, rejected.decision());
            assertTrue(rejected.decisionReason().contains("byte budget exhausted"));
            assertTrue(rejected.failureReason().contains("response frame"));
            assertFalse(rejected.decisionReason().contains("queue is full"));

            long beforeErrorFrame = audits.events().stream()
                    .filter(event -> "true".equals(event.metadata().get("outputrejected"))).count();
            JsonNode validationRequest = MAPPER.readTree("{\"jsonrpc\":\"2.0\",\"id\":88,"
                    + "\"method\":\"tools/call\",\"params\":{\"name\":\"unknown-tool\","
                    + "\"arguments\":{}}}");
            JsonNode validationFrame = McpProtocol.handle(validationRequest, new SkeletonToolAdapter(),
                    BrowserToolAdapter.unavailable(), ApiToolAdapter.unavailable(),
                    governance, context, null, new ProtocolLimiters());
            McpStdioServer.emitGuarded(out, validationFrame, governance, context, null,
                    new ProtocolLimiters());

            assertEquals(beforeErrorFrame + 1, audits.events().stream()
                    .filter(event -> "true".equals(event.metadata().get("outputrejected"))).count());
            ToolCallAuditEvent validationRejected = audits.events().stream()
                    .filter(event -> "true".equals(event.metadata().get("outputrejected")))
                    .filter(event -> "88".equals(event.metadata().get("rpcid")))
                    .filter(event -> AuditJson.FRAME_KIND_ERROR.equals(
                            event.metadata().get(AuditJson.FRAME_KIND)))
                    .findFirst().orElseThrow();
            ToolCallAuditEvent validationAudit = audits.events().stream()
                    .filter(event -> "true".equals(event.metadata().get("validation")))
                    .findFirst().orElseThrow();
            assertEquals(validationAudit.metadata().get("callid"),
                    validationRejected.metadata().get("callid"));
            assertEquals("88", validationRejected.metadata().get("rpcid"));
            assertTrue(validationRejected.failureReason().contains("response frame"));
            assertFalse(validationRejected.metadata().containsKey("rejectedFrameBytes"));
        } finally {
            releaseWriter.countDown();
            stream.close();
        }
        String stdout = delivered.toString(StandardCharsets.UTF_8);
        assertTrue(stdout.contains("\"code\":-32603"));
        assertTrue(stdout.contains("byte budget exhausted"));
        assertFalse(stdout.contains("queue is full"));
    }

    @Test
    public void ordinaryStdoutFailureAuditsDeliveryWithoutBudgetRejection() throws Exception {
        OutputStream broken = new OutputStream() {
            @Override
            public void write(int b) throws IOException {
                throw new IOException("stdout pipe closed");
            }

            @Override
            public void write(byte[] bytes, int offset, int length) throws IOException {
                throw new IOException("stdout pipe closed");
            }
        };
        try (PrintStream out = new PrintStream(broken, true, StandardCharsets.UTF_8)) {
            GovernanceTestSupport.ListAuditSink audits = GovernanceTestSupport.auditSink();
            AgentGovernanceHarness governance = GovernanceTestSupport.allowAll(audits);
            GovernanceContext context = GovernanceTestSupport.context();
            JsonNode request = MAPPER.readTree("{\"jsonrpc\":\"2.0\",\"id\":91,\"method\":\"tools/call\","
                    + "\"params\":{\"name\":\"nls\",\"arguments\":{\"op\":\"reload\"}}}");
            JsonNode result = McpProtocol.handle(request, new SkeletonToolAdapter(),
                    BrowserToolAdapter.unavailable(), ApiToolAdapter.unavailable(), governance, context,
                    null, new ProtocolLimiters());

            assertThrows(IOException.class,
                    () -> McpStdioServer.emitGuarded(out, result, governance, context, null,
                            new ProtocolLimiters()));

            ToolCallAuditEvent intent = audits.events().stream()
                    .filter(event -> "intent".equals(event.metadata().get("auditphase")))
                    .findFirst().orElseThrow();
            ToolCallAuditEvent failure = audits.events().stream()
                    .filter(event -> event.decision() == GovernanceAction.OUTPUT_DELIVERY_FAILED)
                    .findFirst().orElseThrow();
            assertNull("普通 I/O 失败不得冒充预算拒绝",
                    failure.metadata().get(AuditJson.OUTPUT_REJECTED_FLAG));
            assertEquals(intent.metadata().get("callid"), failure.metadata().get("callid"));
            assertEquals("91", failure.metadata().get("rpcid"));
            assertTrue(failure.decisionReason().contains("protocol stdout write failed"));
            assertTrue(failure.failureReason().contains("stdout"));
            assertEquals(0L, audits.events().stream()
                    .filter(event -> event.decision() == GovernanceAction.OUTPUT_REJECTED).count());
        }
    }

    @Test
    public void outputRejectionAuditIsLimitedAndSummarized() throws Exception {
        GovernanceTestSupport.ListAuditSink audits = GovernanceTestSupport.auditSink();
        AgentGovernanceHarness governance = GovernanceTestSupport.allowAll(audits);
        GovernanceContext context = GovernanceTestSupport.context();
        IOException cause = new IOException("protocol stdout byte budget exhausted");

        ProtocolLimiters limiters = new ProtocolLimiters();
        int attempts = McpProtocol.AuditLimiter.MAX_PER_CATEGORY + 2;
        for (int i = 0; i < attempts; i++) {
            McpOutputAudit.auditOutputRejected(governance, context, rejectedFrame(i),
                    "call-" + i, cause, limiters);
        }

        List<ToolCallAuditEvent> rejections = audits.events().stream()
                .filter(event -> "true".equals(event.metadata().get("outputrejected")))
                .toList();
        assertEquals("超额的两条只留一条汇总：首条抑制即落，第二条静默",
                McpProtocol.AuditLimiter.MAX_PER_CATEGORY + 1L, rejections.size());
        assertEquals(McpProtocol.AuditLimiter.MAX_PER_CATEGORY, rejections.stream()
                .filter(event -> event.metadata().containsKey("callid")).count());
        ToolCallAuditEvent summary = rejections.get(rejections.size() - 1);
        assertEquals("true", summary.metadata().get(AuditJson.OUTPUT_REJECTION_SUMMARY));
        assertEquals("1", summary.metadata().get(AuditJson.SUPPRESSED));
        assertNull(summary.metadata().get("callid"));
        assertNull(summary.metadata().get("rpcid"));
        assertEquals(AuditJson.FRAME_KIND_ERROR, summary.metadata().get(AuditJson.FRAME_KIND));
    }

    @Test
    public void outputRejectionAuditCarriesPreviousWindowSuppression() throws Exception {
        GovernanceTestSupport.ListAuditSink audits = GovernanceTestSupport.auditSink();
        AgentGovernanceHarness governance = GovernanceTestSupport.allowAll(audits);
        GovernanceContext context = GovernanceTestSupport.context();
        IOException cause = new IOException("protocol stdout byte budget exhausted");
        AtomicLong clock = new AtomicLong();
        ProtocolLimiters limiters = new ProtocolLimiters(clock::get);

        for (int i = 0; i < McpProtocol.AuditLimiter.MAX_PER_CATEGORY; i++) {
            McpOutputAudit.auditOutputRejected(governance, context, rejectedFrame(i),
                    "call-" + i, cause, limiters);
        }
        //  第 N+1 条只留汇总：本窗口从这里开始折叠 1 条。
        McpOutputAudit.auditOutputRejected(governance, context, rejectedFrame(999),
                "call-999", cause, limiters);
        int beforeRollover = audits.events().size();

        clock.addAndGet(TimeUnit.MINUTES.toNanos(1) + 1L);
        McpOutputAudit.auditOutputRejected(governance, context, rejectedFrame(1000),
                "call-1000", cause, limiters);

        List<ToolCallAuditEvent> rolled = audits.events()
                .subList(beforeRollover, audits.events().size());
        assertEquals("窗口翻转：先补结转汇总，再写本窗口第一条明细", 2, rolled.size());
        ToolCallAuditEvent carry = rolled.get(0);
        assertEquals("true", carry.metadata().get(AuditJson.OUTPUT_REJECTION_SUMMARY));
        assertEquals("上一窗口折叠的条数不能被本条明细覆盖", "1", carry.metadata().get(AuditJson.SUPPRESSED));
        assertNull(carry.metadata().get("callid"));
        assertEquals("call-1000", rolled.get(1).metadata().get("callid"));
        assertNull("明细行不得挂汇总标记",
                rolled.get(1).metadata().get(AuditJson.OUTPUT_REJECTION_SUMMARY));
    }

    private static JsonNode rejectedFrame(int id) throws Exception {
        return McpProtocol.error(MAPPER.readTree(Integer.toString(id)),
                McpProtocol.INVALID_PARAMS, "rejected");
    }

    @Test
    public void validationRejectionFramesAlsoRegisterCallId() throws Exception {
        GovernanceTestSupport.ListAuditSink audits = GovernanceTestSupport.auditSink();
        JsonNode request = MAPPER.readTree("{\"jsonrpc\":\"2.0\",\"id\":88,"
                + "\"method\":\"tools/call\",\"params\":{\"name\":\"unknown-tool\","
                + "\"arguments\":{}}}");
        JsonNode frame = McpProtocol.handle(request, new SkeletonToolAdapter(),
                BrowserToolAdapter.unavailable(), ApiToolAdapter.unavailable(),
                GovernanceTestSupport.allowAll(audits), GovernanceTestSupport.context(),
                null, new ProtocolLimiters());
        String callId = McpResultCallIds.take(frame);

        assertNotNull(callId);
        ToolCallAuditEvent validation = audits.events().stream()
                .filter(event -> "true".equals(event.metadata().get("validation")))
                .findFirst().orElseThrow();
        assertEquals(callId, validation.metadata().get("callid"));
        assertNull("票据取走后不得留在表里供下一轮误配", McpResultCallIds.take(frame));
    }

    @Test
    public void resultCallIdRegistryEvictsOldestTicketOnOverflow() {
        PrintStream originalErr = System.err;
        ByteArrayOutputStream diagnostics = new ByteArrayOutputStream();
        List<JsonNode> frames = new ArrayList<>();
        try {
            System.setErr(new PrintStream(diagnostics, true, StandardCharsets.UTF_8));
            for (int i = 0; i <= McpResultCallIds.MAX_RESULT_CALL_IDS; i++) {
                JsonNode frame = MAPPER.createObjectNode();
                ToolCallRequest request = new ToolCallRequest("check", "test", ToolRisk.LOW,
                        "s", "u", Map.of("_callId", "call-" + i), Map.of());
                McpResultCallIds.register(frame, request);
                frames.add(frame);
            }
            assertNull("有序淘汰必须淘汰最早登记的票据",
                    McpResultCallIds.take(frames.get(0)));
            assertEquals("call-" + McpResultCallIds.MAX_RESULT_CALL_IDS,
                    McpResultCallIds.take(frames.get(frames.size() - 1)));
            assertEquals("call-" + (McpResultCallIds.MAX_RESULT_CALL_IDS - 1),
                    McpResultCallIds.take(frames.get(frames.size() - 2)));
        } finally {
            for (JsonNode frame : frames) {
                McpResultCallIds.take(frame);
            }
            System.setErr(originalErr);
        }
        assertTrue(diagnostics.toString(StandardCharsets.UTF_8)
                .contains("result call-id registry overflowed"));
    }

    @Test
    public void initializeReturnsProtocolVersionAndCapabilities() throws Exception {
        JsonNode frame = one("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\","
                + "\"params\":{\"protocolVersion\":\"2024-11-05\"}}");

        assertEquals("老客户端请求的版本必须被回显（不必为新服务端改配置）",
                "2024-11-05", frame.at("/result/protocolVersion").asText());
        assertTrue(frame.at("/result/capabilities/tools").isObject());
        assertEquals("pw-agent-driver-mcp", frame.at("/result/serverInfo/name").asText());
        assertEquals("1", frame.at("/id").asText());
        assertTrue("桥只做协议与门禁，必须明示零 LLM 调用",
                frame.at("/result/instructions").asText().toLowerCase().contains("never calls an llm"));
    }

    @Test
    public void initializeNegotiatesProtocolVersion() throws Exception {
        JsonNode latest = one("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\","
                + "\"params\":{\"protocolVersion\":\"2025-11-25\"}}");
        JsonNode unsupported = one("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"initialize\","
                + "\"params\":{\"protocolVersion\":\"2099-01-01\"}}");
        JsonNode missing = one("{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"initialize\"}");

        assertEquals("2025-11-25", latest.at("/result/protocolVersion").asText());
        assertEquals("不兼容时回退到服务端自己的版本（不静默降级到旧版）",
                McpProtocol.PROTOCOL_VERSION, unsupported.at("/result/protocolVersion").asText());
        assertEquals("未声明时回退到服务端自己的版本",
                McpProtocol.PROTOCOL_VERSION, missing.at("/result/protocolVersion").asText());
        assertEquals(McpProtocol.SUPPORTED_PROTOCOL_VERSIONS.get(0), McpProtocol.PROTOCOL_VERSION);
    }

    @Test
    public void toolsListExposesApprovedToolsOnly() throws Exception {
        JsonNode frame = one("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}");
        JsonNode tools = frame.at("/result/tools");
        assertTrue(tools.isArray());
        Set<String> names = new LinkedHashSet<>();
        for (JsonNode tool : tools) {
            names.add(tool.at("/name").asText());
            assertEquals("inputSchema 必须拒绝额外参数（防路径/白名单注入）",
                    false, tool.at("/inputSchema/additionalProperties").asBoolean(true));
            JsonNode properties = tool.at("/inputSchema/properties");
            for (String forbidden : List.of("origins", "sources", "out", "features", "keepValues")) {
                assertFalse("不得暴露参数: " + forbidden, properties.has(forbidden));
            }
        }
        assertEquals(Set.of("prompt", "check", "analyze_requirement", "plan_requirement", "verify_plan",
                "nls"), names);
        assertFalse("impact 不得出现在 tools/list", names.contains("impact"));
    }

    @Test
    public void toolsCarryAnnotationsAndActionEnum() throws Exception {
        JsonNode tools = MAPPER.valueToTree(McpToolCatalog.tools(true));
        JsonNode prompt = null;
        JsonNode perform = null;
        JsonNode openPage = null;
        JsonNode webCall = null;
        JsonNode nls = null;
        for (JsonNode tool : tools) {
            switch (tool.at("/name").asText()) {
                case "analyze_requirement" -> prompt = tool;
                case "perform_action" -> perform = tool;
                case "open_page" -> openPage = tool;
                case "call_webmcp_tool" -> webCall = tool;
                case "nls" -> nls = tool;
                default -> { }
            }
        }
        assertNotNull(prompt);
        assertNotNull(perform);
        assertNotNull(openPage);
        assertNotNull(webCall);
        assertNotNull(nls);
        assertTrue("只读工具必须标 readOnlyHint，客户端才能自动放行",
                prompt.at("/annotations/readOnlyHint").asBoolean(false));
        assertFalse("analyze_requirement 不写任何文件，不得标 destructiveHint",
                prompt.at("/annotations/destructiveHint").asBoolean(true));
        assertFalse("写工具不得谎报 readOnlyHint",
                perform.at("/annotations/readOnlyHint").asBoolean(true));
        assertTrue("写工具必须声明破坏性",
                perform.at("/annotations/destructiveHint").asBoolean(false));
        assertFalse("open_page 会改变会话并访问网络，不得标只读",
                openPage.at("/annotations/readOnlyHint").asBoolean(true));
        assertTrue("页面工具可能有副作用，不得标幂等",
                webCall.at("/annotations/destructiveHint").asBoolean(false));
        assertFalse("页面工具可能有副作用，不得标幂等",
                webCall.at("/annotations/idempotentHint").asBoolean(true));
        assertFalse("nls op=reload 会重读并替换进程内文案表，不得标只读",
                nls.at("/annotations/readOnlyHint").asBoolean(true));
        JsonNode actionEnum = perform.at("/inputSchema/properties/action/enum");
        assertTrue("action 必须给枚举，模型拼错可在 schema 层拒掉", actionEnum.isArray());
        assertEquals(Command.ActionType.values().length, actionEnum.size());
        assertTrue("枚举必须与浏览器白名单一致",
                MAPPER.writeValueAsString(actionEnum).contains("ASSERT_VISIBLE")
                        && MAPPER.writeValueAsString(actionEnum).contains("CLICK"));
    }

    @Test
    public void initializeDeclaresOnlyImplementedCapabilities() throws Exception {
        JsonNode init = one("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\"}");
        JsonNode capabilities = init.at("/result/capabilities");
        assertEquals("工具面会随置毒变化，必须声明 listChanged",
                true, capabilities.at("/tools/listChanged").asBoolean(false));
        assertFalse("未实现 logging/setLevel 与 notifications/message，不得假声明",
                capabilities.has("logging"));
        assertFalse("progress 由 _meta.progressToken 触发，不是 capability 键",
                capabilities.has("progress"));
        String instructions = init.at("/result/instructions").asText();
        assertTrue(instructions.contains("progressToken"));
        assertTrue("必须声明只有开始/结束两个进度点，避免客户端期待中间百分比",
                instructions.contains("0/1 only, no intermediate percentage"));
        assertTrue(instructions.contains("notifications/cancelled"));
        assertTrue(instructions.contains("pw/inflight/reset"));
        assertTrue(instructions.contains("notifications/tools/list_changed"));
        assertTrue("必须声明不支持 batch，避免客户端误发数组帧", instructions.contains("batch"));
        assertTrue("必须说明取消后的迟到结果语义", instructions.contains("ignore any late result"));
    }

    @Test
    public void initializeInstructionsComeFromTheSameToolCatalog() throws Exception {
        JsonNode init = one("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\"}");
        String instructions = init.at("/result/instructions").asText();

        StringBuilder expected = new StringBuilder("Tools: ");
        int index = 0;
        for (JsonNode tool : McpToolCatalog.tools(false)) {
            if (index++ > 0) {
                expected.append(", ");
            }
            expected.append(tool.path("name").asText());
        }
        assertTrue("instructions 必须与未装配浏览器时的 tools/list 同源: " + instructions,
                instructions.startsWith(expected + "."));
    }

    @Test
    public void inputSchemaAndAllowedArgumentsStayInSync() throws Exception {
        JsonNode tools = MAPPER.valueToTree(McpToolCatalog.tools(true));
        for (JsonNode tool : tools) {
            String name = tool.path("name").asText();
            Set<String> schemaFields = new TreeSet<>();
            tool.path("inputSchema").path("properties").fieldNames().forEachRemaining(schemaFields::add);
            assertEquals(name + " 的 inputSchema 与 allowedArguments 不能分叉",
                    new TreeSet<>(McpToolCatalog.allowedArguments(name)), schemaFields);
            assertEquals(name, false, tool.path("inputSchema").path("additionalProperties").asBoolean(true));

            JsonNode outputSchema = tool.path("outputSchema");
            assertTrue(name + " 必须声明结构化结果 schema", outputSchema.path("anyOf").isArray());
            for (String marker : List.of(McpProtocol.TOOL_RESULT_MARKER, "timedOut", "busy",
                    "cancelled", "browserToolsDisabled", "decision")) {
                assertTrue(name + " 的 outputSchema 缺少标记 " + marker,
                        outputSchema.toString().contains("\"" + marker + "\""));
            }
            JsonNode plainSuccess = McpProtocol.simpleToolResult(MAPPER.valueToTree(1), "ok", false);
            assertStructuredMatchesOutputSchema(name, outputSchema,
                    plainSuccess.at("/result/structuredContent"));
        }
    }

    @Test
    public void goldenFramesMatchNormalizedProtocolContract() throws Exception {
        String input = String.join("\n", List.of(
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\","
                        + "\"params\":{\"protocolVersion\":\"2025-11-25\"}}",
                "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}",
                "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\",\"params\":{"
                        + "\"name\":\"nls\",\"arguments\":{\"op\":\"reload\"}}}")) + "\n";
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        McpStdioServer.run(new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)),
                new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                new SkeletonToolAdapter(), BrowserToolAdapter.unavailable(),
                GovernanceTestSupport.allowAll(GovernanceTestSupport.auditSink()),
                GovernanceTestSupport.context());
        List<JsonNode> frames = framesOf(out);
        assertEquals(3, frames.size());

        JsonNode init = frames.get(0).deepCopy();
        ((ObjectNode) init.path("result").path("serverInfo")).put("version", "<version>");
        ((ObjectNode) init.path("result")).put("instructions", "<instructions>");
        assertEquals(MAPPER.readTree("""
                {"jsonrpc":"2.0","id":1,"result":{
                  "protocolVersion":"2025-11-25",
                  "capabilities":{"tools":{"listChanged":true}},
                  "serverInfo":{"name":"pw-agent-driver-mcp","version":"<version>"},
                  "instructions":"<instructions>"}}
                """), init);

        JsonNode listed = frames.get(1).deepCopy();
        List<String> names = new ArrayList<>();
        listed.path("result").path("tools").forEach(tool -> names.add(tool.path("name").asText()));
        names.sort(String::compareTo);
        ((ObjectNode) listed.path("result")).set("tools", MAPPER.valueToTree(names));
        assertEquals(MAPPER.readTree("""
                {"jsonrpc":"2.0","id":2,"result":{"tools":[
                  "analyze_requirement","check","nls","plan_requirement","prompt","verify_plan"]}}
                """), listed);

        JsonNode called = frames.get(2).deepCopy();
        ((ObjectNode) called.path("result").path("content").get(0)).put("text", "<text>");
        assertEquals(MAPPER.readTree("""
                {"jsonrpc":"2.0","id":3,"result":{
                  "content":[{"type":"text","text":"<text>"}],"isError":false,
                  "structuredContent":{"toolResult":true,"isError":false}}}
                """), called);
    }

    @Test
    public void nlsReloadOperationIsRecordedInAudit() throws Exception {
        GovernanceTestSupport.ListAuditSink sink = GovernanceTestSupport.auditSink();
        ObjectNode request = MAPPER.createObjectNode();
        request.put("jsonrpc", "2.0");
        request.put("id", 9);
        request.put("method", "tools/call");
        ObjectNode params = request.putObject("params");
        params.put("name", "nls");
        params.putObject("arguments").put("op", "reload");

        JsonNode frame = McpProtocol.handle(request, new SkeletonToolAdapter(),
                BrowserToolAdapter.unavailable(), ApiToolAdapter.unavailable(),
                GovernanceTestSupport.allowAll(sink), GovernanceTestSupport.context(),
                null, new ProtocolLimiters());
        assertNotNull(frame);
        assertFalse(frame.at("/result/isError").asBoolean());
        List<ToolCallAuditEvent> results = sink.events().stream()
                .filter(event -> "result".equals(event.metadata().get("auditphase")))
                .toList();
        assertEquals(1, results.size());
        ToolCallAuditEvent event = results.get(0);
        assertEquals("reload", event.metadata().get("nlsOp"));
        assertTrue(event.metadata().containsKey("nlsBefore"));
        assertTrue(event.metadata().containsKey("nlsAfter"));
    }

    @Test
    public void progressTokenEmitsStandardProgressNotifications() throws Exception {
        assertProgressTokenPreserved("\"tok-1\"", MAPPER.readTree("\"tok-1\""));
    }

    @Test
    public void numericProgressTokenIsPreserved() throws Exception {
        assertProgressTokenPreserved("7", MAPPER.readTree("7"));
    }

    @Test
    public void invalidProgressTokenIsRejectedBeforeAudit() throws Exception {
        JsonNode frame = one("{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"plan_requirement\","
                + "\"arguments\":{\"requirementText\":\"URL: https://example.test/app\"},"
                + "\"_meta\":{\"progressToken\":true}}}\n");
        assertEquals(McpProtocol.INVALID_PARAMS, frame.at("/error/code").asInt());
        assertTrue(frame.at("/error/message").asText().contains("progressToken"));
    }

    @Test
    public void validationRejectionsAreAuditedWithoutExecuting() throws Exception {
        GovernanceTestSupport.ListAuditSink sink = GovernanceTestSupport.auditSink();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        String request = "{\"jsonrpc\":\"2.0\",\"id\":17,\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"__unknown_tool__\",\"arguments\":{}}}\n";
        McpStdioServer.run(
                new ByteArrayInputStream(request.getBytes(StandardCharsets.UTF_8)),
                new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8),
                new SkeletonToolAdapter(), BrowserToolAdapter.unavailable(),
                GovernanceTestSupport.allowAll(sink), GovernanceTestSupport.context());
        List<JsonNode> frames = framesOf(out);
        assertEquals(1, frames.size());
        assertEquals(McpProtocol.INVALID_PARAMS, frames.get(0).at("/error/code").asInt());

        List<ToolCallAuditEvent> events = sink.events();
        assertEquals("校验拒绝也必须留痕", 1, events.size());
        ToolCallAuditEvent denial = events.get(0);
        assertEquals(GovernanceAction.DENY, denial.decision());
        assertEquals("result", denial.metadata().get("auditphase"));
        assertEquals("true", denial.metadata().get("validation"));
        assertEquals("unknown-tool", denial.metadata().get("validationCategory"));
        assertFalse("校验阶段没有执行副作用", denial.succeeded());
    }

    @Test
    public void validationAuditLimiterRollsWindowAndExposesSuppression() throws Exception {
        long[] now = {0L};
        ProtocolLimiters windows = new ProtocolLimiters(() -> now[0]);
        GovernanceTestSupport.ListAuditSink sink = GovernanceTestSupport.auditSink();
        for (int i = 0; i < 64; i++) {
            runValidationRejection(sink, "__unknown_" + i + "__", windows);
        }
        List<ToolCallAuditEvent> events = sink.events();
        assertEquals("窗口内每个类别最多记 64 条明文事件", 64, events.size());
        assertFalse("不同畸形载荷必须产生不同指纹",
                events.get(0).requestFingerprint().equals(events.get(63).requestFingerprint()));

        runValidationRejection(sink, "__unknown_overflow_1__", windows);
        runValidationRejection(sink, "__unknown_overflow_2__", windows);
        events = sink.events();
        assertEquals("首次抑制必须落一条汇总，之后按批次汇总", 65, events.size());
        ToolCallAuditEvent summary = events.get(64);
        assertEquals("true", summary.metadata().get("validationAuditSummary"));
        assertEquals("true", summary.metadata().get("validationAuditTruncated"));
        assertEquals("1", summary.metadata().get("validationAuditSuppressed"));

        now[0] = TimeUnit.MINUTES.toNanos(2);
        runValidationRejection(sink, "__unknown_next_window__", windows);
        events = sink.events();
        assertEquals("新窗口首条恢复明文审计，并带走上窗口的抑制数", 67, events.size());
        assertTrue(events.stream().anyMatch(event ->
                "2".equals(event.metadata().get("validationAuditSuppressed"))));
    }

    @Test
    public void validationSuppressionDrainUsesPlaceholderToolNotCategory() throws Exception {
        long[] now = {0L};
        ProtocolLimiters windows = new ProtocolLimiters(() -> now[0]);
        GovernanceTestSupport.ListAuditSink sink = GovernanceTestSupport.auditSink();
        AgentGovernanceHarness governance = GovernanceTestSupport.allowAll(sink);
        GovernanceContext context = GovernanceTestSupport.context();
        JsonNode node = MAPPER.readTree("{\"jsonrpc\":\"2.0\",\"id\":17,\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"__unknown__\",\"arguments\":{}}}");
        int attempts = McpProtocol.AuditLimiter.MAX_PER_CATEGORY + 2;
        for (int i = 0; i < attempts; i++) {
            McpProtocol.handle(node, new SkeletonToolAdapter(), BrowserToolAdapter.unavailable(),
                    ApiToolAdapter.unavailable(), governance, context, null, windows);
        }
        int beforeDrain = sink.events().size();
        McpProtocol.drainAllValidationAuditSuppressions(governance, context, windows);
        List<ToolCallAuditEvent> events = sink.events();
        assertEquals("结转必须补一条汇总", beforeDrain + 1, events.size());
        ToolCallAuditEvent summary = events.get(events.size() - 1);
        assertEquals("汇总行的 tool 字段是固定占位名，不是类别名",
                "pw/bridge/validation", summary.tool());
        assertEquals("unknown-tool", summary.metadata().get("validationCategory"));
        assertEquals("2", summary.metadata().get("validationAuditSuppressed"));
    }

    @Test
    public void invalidRequestIdsAreRejectedAsInvalidRequest() throws Exception {
        List<JsonNode> frames = exchange(
                "{\"jsonrpc\":\"2.0\",\"id\":null,\"method\":\"ping\"}",
                "{\"jsonrpc\":\"2.0\",\"id\":{},\"method\":\"ping\"}",
                "{\"jsonrpc\":\"2.0\",\"id\":1.5,\"method\":\"ping\"}");

        assertEquals(3, frames.size());
        for (JsonNode frame : frames) {
            assertEquals("非法 id 必须是 Invalid Request", McpProtocol.INVALID_REQUEST,
                    frame.at("/error/code").asInt());
        }
        assertTrue("显式 null 不能当通知丢弃", frames.get(0).has("id"));
        assertTrue("对象 id 不原样回显", frames.get(1).path("id").isNull());
        assertEquals("可读标量 id 仍保留以便对账", 1.5D,
                frames.get(2).path("id").asDouble(), 0.0D);
    }

    @Test
    public void timedOutCallSuppressesLateProgressFrames() throws Exception {
        McpStdioServer.Call call = new McpStdioServer.Call("check", "1");
        List<String> emitted = new ArrayList<>();
        JsonNode token = MAPPER.readTree("\"tok-timeout\"");
        McpProtocol.ProgressSink sink = McpStdioServer.callProgress(call,
                (frameToken, progress, total, message) -> emitted.add(progress + ":" + frameToken.asText()));

        sink.onProgress(token, 0, 1, "started");
        call.settleProgress();
        sink.onProgress(token, 1, 1, "finished");

        assertEquals("超时后结束的调用不得再发进度帧", List.of("0:tok-timeout"), emitted);
    }

    @Test
    public void abandonedCallSuppressesLateProgressFrames() throws Exception {
        McpStdioServer.InFlight inFlight = new McpStdioServer.InFlight();
        McpStdioServer.Call call = inFlight.enter("check", "1");
        List<String> emitted = new ArrayList<>();
        JsonNode token = MAPPER.readTree("\"tok-cancel\"");
        McpProtocol.ProgressSink sink = McpStdioServer.callProgress(call,
                (frameToken, progress, total, message) -> emitted.add(progress + ":" + frameToken.asText()));

        sink.onProgress(token, 0, 1, "started");
        assertNotNull("取消必须认领当前票据", inFlight.abandonCurrent("1", "cancel"));
        sink.onProgress(token, 1, 1, "finished");

        assertEquals("取消后结束的调用不得再发进度帧", List.of("0:tok-cancel"), emitted);
    }

    @Test
    public void notificationShapedToolCallDoesNotExecuteOrRespond() throws Exception {
        String call = "{\"jsonrpc\":\"2.0\",\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"plan_requirement\","
                + "\"arguments\":{\"requirementText\":\"URL: https://example.test/app\"}}}\n";
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        McpStdioServer.run(new ByteArrayInputStream(call.getBytes(StandardCharsets.UTF_8)),
                new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8),
                new SkeletonToolAdapter(), BrowserToolAdapter.unavailable(),
                GovernanceTestSupport.allowAll(GovernanceTestSupport.auditSink()),
                GovernanceTestSupport.context());

        List<JsonNode> frames = new ArrayList<>();
        for (String line : out.toString(StandardCharsets.UTF_8).split("\n")) {
            if (!line.isBlank()) {
                frames.add(MAPPER.readTree(line));
            }
        }
        assertTrue("无 id 的 tools/call 不得产生响应帧",
                frames.stream().noneMatch(frame -> frame.has("id")));
        assertTrue("无 id 的 tools/call 不得产生进度帧",
                frames.stream().noneMatch(frame -> frame.has("method")));
    }

    private static void assertProgressTokenPreserved(String tokenJson, JsonNode expectedToken)
            throws Exception {
        String call = "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"plan_requirement\","
                + "\"arguments\":{\"requirementText\":\"URL: https://example.test/app\"},"
                + "\"_meta\":{\"progressToken\":" + tokenJson + "}}}\n";
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        McpStdioServer.run(new ByteArrayInputStream(call.getBytes(StandardCharsets.UTF_8)),
                new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8),
                new SkeletonToolAdapter(), BrowserToolAdapter.unavailable(),
                GovernanceTestSupport.allowAll(GovernanceTestSupport.auditSink()),
                GovernanceTestSupport.context());
        List<JsonNode> frames = new ArrayList<>();
        for (String line : out.toString(StandardCharsets.UTF_8).split("\n")) {
            if (!line.isBlank()) {
                frames.add(MAPPER.readTree(line));
            }
        }
        JsonNode result = frames.stream().filter(frame -> frame.has("id")).findFirst().orElseThrow();
        assertFalse(result.has("error"));
        List<JsonNode> progress = frames.stream()
                .filter(frame -> "notifications/progress".equals(frame.path("method").asText()))
                .toList();
        assertEquals("一次工具调用应有一对开始/结束进度帧", 2, progress.size());
        assertEquals(expectedToken, progress.get(0).at("/params/progressToken"));
        assertEquals(expectedToken, progress.get(1).at("/params/progressToken"));
        assertEquals(0, progress.get(0).at("/params/progress").asInt());
        assertEquals(1, progress.get(0).at("/params/total").asInt());
        assertEquals(1, progress.get(1).at("/params/progress").asInt());
        assertEquals(1, progress.get(1).at("/params/total").asInt());
    }

    @Test
    public void standardCancelClosesSessionWithoutPoisoningBrowser() throws Exception {
        BlockingCancelHost host = new BlockingCancelHost();
        String planJson = """
                {"schemaVersion":1,"planId":"cancel-plan",
                 "scope":{"url":{"allow":["file:///fixture.html"]}},
                 "steps":[{"action":"NAVIGATE","params":{"url":"file:///fixture.html"},"scope":{}}]}
                """;
        String call = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{"
                + "\"name\":\"run_plan\",\"arguments\":{\"planJson\":" + MAPPER.writeValueAsString(planJson)
                + ",\"targetUrl\":\"file:///fixture.html\"}}}";
        String cancel = "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\","
                + "\"params\":{\"requestId\":1}}";
        String list = "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}";
        String input = String.join("\n", call, cancel, list) + "\n";
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        long start = System.nanoTime();
        long testStartAt = System.currentTimeMillis();
        McpStdioServer.run(new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)),
                new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8),
                new SkeletonToolAdapter(), new BrowserToolAdapter(host),
                GovernanceTestSupport.allowAll(GovernanceTestSupport.auditSink()),
                GovernanceTestSupport.context(), 5_000L);
        long runReturnedAt = System.currentTimeMillis();
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        List<JsonNode> frames = new ArrayList<>();
        for (String line : out.toString(StandardCharsets.UTF_8).split("\n")) {
            if (!line.isBlank()) {
                frames.add(MAPPER.readTree(line));
            }
        }
        JsonNode cancelled = frames.stream()
                .filter(frame -> frame.path("id").asInt() == 1).findFirst().orElseThrow();
        assertTrue(cancelled.at("/result/isError").asBoolean());
        JsonNode payload = MAPPER.readTree(cancelled.at("/result/content/0/text").asText());
        assertTrue(payload.path("cancelled").asBoolean());
        assertFalse("取消回执不得冒充“页面已关闭”", payload.path("sessionClosed").asBoolean());
        assertTrue("必须如实说明关闭已延后到 worker 返回", payload.path("sessionCloseDeferred").asBoolean());
        assertFalse("标准取消不得置毒整桥", payload.path("browserPoisoned").asBoolean());
        assertTrue("取消必须在 deadline 前生效: " + elapsedMs + "ms", elapsedMs < 3_000L);
        //  取消不再由读线程关页面：页面由“真正在跑这条调用的 worker”在它返回时关闭，
        //  所以这里等的是收口完成，而不是“取消回执发出时页面已经关好”。
        //  事件驱动等待（而不是 20ms 轮询）：等待窗取 stub 自身 5s 阻塞的两倍，失败才说明真的没收口。
        if (!host.awaitClosed(10, TimeUnit.SECONDS)) {
            //  失败时留下现场，而不是只给一句“没收口”：worker 线程栈里能直接看出它卡在哪一层。
            ByteArrayOutputStream dump = new ByteArrayOutputStream();
            McpThreads.dumpThreads(McpThreads.WORKER_PREFIX, new PrintStream(dump, true, StandardCharsets.UTF_8));
            throw new AssertionError("取消后会话必须由拥有者线程收口：closed=" + host.closed
                    + "，run 返回于 " + (runReturnedAt - testStartAt) + "ms"
                    + "，runPlan 进入于 " + (host.enteredAtMillis == 0 ? -1 : host.enteredAtMillis - testStartAt) + "ms"
                    + "，runPlan 离开于 " + (host.exitedAtMillis == 0 ? -1 : host.exitedAtMillis - testStartAt) + "ms"
                    + "，close 于 " + (host.closedAtMillis == 0 ? -1 : host.closedAtMillis - testStartAt) + "ms"
                    + "，工具 worker 线程现场:\n" + dump.toString(StandardCharsets.UTF_8));
        }
        JsonNode listed = frames.stream()
                .filter(frame -> frame.path("id").asInt() == 2).findFirst().orElseThrow();
        assertTrue("取消后浏览器工具仍可用",
                listed.at("/result/tools").toString().contains("perform_action"));
    }

    /**
     * 工具已经进入等待后投递取消：帧必须先唤醒在途等待，而不是躺在队列里等工具自然结束。
     *
     * <p>这里用真实 stdin 泵复现“帧在分发线程 poll 之后到达”的路径；如果 waiter 在 poll
     * 之后才捕获，取消会被睡到下一次结果事件，端到端耗时就会贴着 5s deadline。</p>
     */
    @Test
    public void cancelFrameQueuedAfterToolStartsIsNotLostByWaiterRace() throws Exception {
        BlockingCancelHost host = new BlockingCancelHost();
        String planJson = """
                {"schemaVersion":1,"planId":"waiter-race-plan",
                 "scope":{"url":{"allow":["file:///fixture.html"]}},
                 "steps":[{"action":"NAVIGATE","params":{"url":"file:///fixture.html"},"scope":{}}]}
                """;
        String call = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{"
                + "\"name\":\"run_plan\",\"arguments\":{\"planJson\":" + MAPPER.writeValueAsString(planJson)
                + ",\"targetUrl\":\"file:///fixture.html\"}}}";
        String cancel = "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\","
                + "\"params\":{\"requestId\":1}}";
        PipedInputStream stdin = new PipedInputStream(8192);
        PipedOutputStream feed = new PipedOutputStream(stdin);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        AtomicReference<Throwable> writerFailure = new AtomicReference<>();
        Thread writer = new Thread(() -> {
            try {
                feed.write((call + "\n").getBytes(StandardCharsets.UTF_8));
                feed.flush();
                if (!host.awaitEntered(5, TimeUnit.SECONDS)) {
                    throw new AssertionError("tool worker never entered run_plan");
                }
                feed.write((cancel + "\n").getBytes(StandardCharsets.UTF_8));
                feed.flush();
                feed.close();
            } catch (Throwable t) {
                writerFailure.set(t);
            }
        }, "waiter-race-writer");
        writer.start();
        long start = System.nanoTime();
        McpStdioServer.run(stdin,
                new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                new SkeletonToolAdapter(), new BrowserToolAdapter(host),
                GovernanceTestSupport.allowAll(GovernanceTestSupport.auditSink()),
                GovernanceTestSupport.context(), 5_000L);
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        writer.join(5_000L);
        if (writerFailure.get() != null) {
            throw new AssertionError("cancel writer failed", writerFailure.get());
        }
        JsonNode cancelled = framesOf(out).stream()
                .filter(frame -> frame.path("id").asInt() == 1).findFirst().orElseThrow();
        //  丢唤醒会让取消一直睡到工具 5s 超时；正常路径还包含 stdin/worker 的收口宽限。
        assertTrue("取消回执必须先于 5s deadline 到达: " + elapsedMs + "ms", elapsedMs < 3_000L);
        assertTrue(MAPPER.readTree(cancelled.at("/result/content/0/text").asText())
                .path("cancelled").asBoolean());
        assertTrue("被取消的 worker 仍要收口页面", host.awaitClosed(5, TimeUnit.SECONDS));
    }

    @Test
    public void utf8BomOnFirstFrameDoesNotBreakHandshake() throws Exception {
        List<JsonNode> frames = exchange(
                "\uFEFF{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\"}",
                "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}");

        assertEquals(2, frames.size());
        assertFalse("带 BOM 的 initialize 首帧不得回 parse error", frames.get(0).has("error"));
        assertEquals("无 params 的 initialize 也回服务端版本",
                McpProtocol.PROTOCOL_VERSION,
                frames.get(0).at("/result/protocolVersion").asText());
    }

    @Test
    public void jsonRpcEnvelopeAndParamsAreValidated() throws Exception {
        List<JsonNode> frames = exchange(
                "{\"id\":1,\"method\":\"tools/list\"}",
                "{\"jsonrpc\":\"1.0\",\"id\":2,\"method\":\"tools/list\"}",
                "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\",\"params\":[]}");

        assertEquals(3, frames.size());
        assertEquals(McpProtocol.INVALID_REQUEST, frames.get(0).at("/error/code").asInt());
        assertEquals(McpProtocol.INVALID_REQUEST, frames.get(1).at("/error/code").asInt());
        assertEquals(McpProtocol.INVALID_PARAMS, frames.get(2).at("/error/code").asInt());
        assertTrue(frames.get(0).at("/error/message").asText().contains("jsonrpc"));
        assertTrue(frames.get(2).at("/error/message").asText().contains("params"));
    }

    @Test
    public void notificationDoesNotProduceFrame() throws Exception {
        assertTrue(exchange("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}")
                .isEmpty());
    }

    @Test
    public void unknownMethodAndMalformedJsonProduceRpcErrors() throws Exception {
        List<JsonNode> frames = exchange(
                "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"nope\"}",
                "not json at all",
                "[1,2,3]");

        assertEquals(3, frames.size());
        assertEquals(McpProtocol.METHOD_NOT_FOUND, frames.get(0).at("/error/code").asInt());
        assertEquals("无法解析的文本仍是 Parse Error", McpProtocol.PARSE_ERROR,
                frames.get(1).at("/error/code").asInt());
        assertEquals("合法 JSON 但不是请求对象必须是 Invalid Request", McpProtocol.INVALID_REQUEST,
                frames.get(2).at("/error/code").asInt());
        assertEquals("2.0", frames.get(0).at("/jsonrpc").asText());
    }

    @Test
    public void internalErrorCarriesRootCauseForStdioClients() throws Exception {
        AgentGovernanceHarness boom = new AgentGovernanceHarness() {
            @Override
            public GovernanceDecision decide(ToolCallRequest request) {
                throw new IllegalStateException("boom while deciding prompt");
            }

            @Override
            public void audit(ToolCallAuditEvent event) {
            }
        };
        ObjectNode request = MAPPER.createObjectNode();
        request.put("jsonrpc", "2.0");
        request.put("id", 41);
        request.put("method", "tools/call");
        ObjectNode params = request.putObject("params");
        params.put("name", "prompt");
        params.putObject("arguments").put("skeletonJson", "{}");

        JsonNode frame = McpProtocol.handle(request, new SkeletonToolAdapter(),
                BrowserToolAdapter.unavailable(), ApiToolAdapter.unavailable(), boom,
                GovernanceTestSupport.context(), null, new ProtocolLimiters());

        assertEquals(McpProtocol.INTERNAL_ERROR, frame.at("/error/code").asInt());
        assertTrue(frame.at("/error/message").asText().contains("boom while deciding prompt"));
        assertEquals("request dispatch", frame.at("/error/data/phase").asText());
        assertEquals("IllegalStateException", frame.at("/error/data/type").asText());
        assertTrue(frame.at("/error/data/reason").asText().contains("boom while deciding prompt"));
        assertFalse("不能让客户端只能去读 stderr", frame.at("/error/message").asText().contains("see server stderr"));
    }

    @Test
    public void capabilityProbesAndPingAreServedWithoutFramesLeaking() throws Exception {
        List<JsonNode> frames = exchange(
                "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"ping\"}",
                "{\"jsonrpc\":\"2.0\",\"id\":5,\"method\":\"resources/list\"}",
                "{\"jsonrpc\":\"2.0\",\"id\":6,\"method\":\"prompts/list\"}");

        assertEquals(3, frames.size());
        assertTrue(frames.get(0).at("/result").isObject());
        assertEquals("未声明 resources/prompts 能力，就不能回成功空列表",
                McpProtocol.METHOD_NOT_FOUND, frames.get(1).at("/error/code").asInt());
        assertEquals(McpProtocol.METHOD_NOT_FOUND, frames.get(2).at("/error/code").asInt());
        assertTrue(frames.get(1).at("/error/message").asText().contains("not implemented"));
    }

    @Test
    public void initializeDeclaresUnsupportedLifecycleAndCapabilityBoundaries() throws Exception {
        String instructions = one("{\"jsonrpc\":\"2.0\",\"id\":10,\"method\":\"initialize\"}")
                .at("/result/instructions").asText();

        assertTrue("必须说明 stdio 桥如何停止，而不是让客户端猜 shutdown: " + instructions,
                instructions.contains("shutdown/exit are not implemented"));
        assertTrue("未声明的能力不得回成功空列表: " + instructions,
                instructions.contains("resources/list"));
        assertTrue(instructions.contains("METHOD_NOT_FOUND"));
    }

    @Test
    public void unimplementedLifecycleAndCapabilityMethodsAreExplicit() throws Exception {
        List<JsonNode> frames = exchange(
                "{\"jsonrpc\":\"2.0\",\"id\":11,\"method\":\"shutdown\"}",
                "{\"jsonrpc\":\"2.0\",\"id\":12,\"method\":\"resources/read\"}",
                "{\"jsonrpc\":\"2.0\",\"id\":13,\"method\":\"prompts/get\"}");

        assertEquals(3, frames.size());
        for (JsonNode frame : frames) {
            assertEquals(McpProtocol.METHOD_NOT_FOUND, frame.at("/error/code").asInt());
            assertTrue("未实现方法必须给出可行动提示: " + frame,
                    frame.at("/error/message").asText().contains("not implemented"));
        }
        assertTrue(frames.get(0).at("/error/message").asText().contains("close stdin"));
    }

    @Test
    public void oversizedFrameIsRejectedBeforeJsonParsing() throws Exception {
        String huge = "x".repeat(McpBoundaries.MAX_FRAME_CHARS + 1);
        List<JsonNode> frames = exchange(
                huge,
                "{\"jsonrpc\":\"2.0\",\"id\":9,\"method\":\"ping\"}");

        assertEquals("超长帧不读进 JSON 解析器，但仍要回一帧错误", 2, frames.size());
        assertEquals(McpProtocol.INVALID_REQUEST, frames.get(0).at("/error/code").asInt());
        assertTrue(frames.get(0).at("/error/message").asText().contains("frame exceeds"));
        assertTrue("超限行之后的正常帧不能被吞掉", frames.get(1).at("/result").isObject());
    }

    /**
     * 工具调用卡住时读循环不能被拖死：ping 仍要回帧，卡住的那次调用回超时错误并写审计。
     *
     * <p>用阻塞的治理器模拟"工具执行很慢"（真实浏览器不可在单测里可靠地卡住），
     * 并把 deadline 设到 300ms 让测试快速返回。</p>
     */
    @Test
    public void slowToolCallIsCancelledWithoutInterruptAndBlockedByCircuitBreaker() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch lateAudited = new CountDownLatch(1);
        List<ToolCallAuditEvent> audits = new CopyOnWriteArrayList<>();
        AgentGovernanceHarness slow = new AgentGovernanceHarness() {
            @Override
            public GovernanceDecision decide(ToolCallRequest request) {
                entered.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    throw new IllegalStateException("worker must not be interrupted on timeout", e);
                }
                return GovernanceDecision.deny("late result");
            }

            @Override
            public void audit(ToolCallAuditEvent event) {
                audits.add(event);
                if ("true".equals(event.metadata().get("lateCompletion"))) {
                    lateAudited.countDown();
                }
            }
        };
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        String input = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"check\",\"arguments\":{\"skeletonJson\":\"{}\",\"suggestionText\":\"ok\"}}}\n"
                + "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"ping\"}\n"
                + "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"check\",\"arguments\":{\"skeletonJson\":\"{}\",\"suggestionText\":\"ok\"}}}\n";
        int handled = McpStdioServer.run(
                new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)),
                new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                new SkeletonToolAdapter(), BrowserToolAdapter.unavailable(), slow,
                GovernanceTestSupport.context(), 200L);

        List<JsonNode> frames = new ArrayList<>();
        for (String line : out.toString(StandardCharsets.UTF_8).split("\n")) {
            if (!line.isBlank()) {
                frames.add(MAPPER.readTree(line));
            }
        }
        assertTrue("治理器必须真的进入阻塞", entered.await(2, TimeUnit.SECONDS));
        assertEquals("卡住的工具 + ping + 熔断回帧", 3, handled);
        assertEquals(3, frames.size());
        //  ping 现在不参与工具保序（bounded 生产下也要能立即回应），因此不能再按
        //  “输入顺序 = 输出顺序”取帧；按 id 定位才是真的验证行为。
        JsonNode timedOutFrame = frames.stream()
                .filter(frame -> frame.path("id").asInt() == 1).findFirst().orElseThrow();
        JsonNode pingFrame = frames.stream()
                .filter(frame -> frame.path("id").asInt() == 2).findFirst().orElseThrow();
        JsonNode busyFrame = frames.stream()
                .filter(frame -> frame.path("id").asInt() == 3).findFirst().orElseThrow();
        assertFalse("超时不回 JSON-RPC 错误帧", timedOutFrame.has("error"));
        assertTrue(timedOutFrame.at("/result").isObject());
        assertTrue("超时结果必须标记 isError", timedOutFrame.at("/result/isError").asBoolean());
        JsonNode timedOutContent = MAPPER.readTree(
                timedOutFrame.at("/result/content/0/text").asText());
        assertTrue("模型侧必须能读到 timedOut", timedOutContent.path("timedOut").asBoolean());
        assertTrue("模型侧必须能读到 resultUnknown", timedOutContent.path("resultUnknown").asBoolean());
        assertEquals(200L, timedOutContent.path("timeoutMillis").asLong());
        assertTrue("超时结果必须说明结果未知",
                timedOutContent.path("message").asText().contains("result is unknown"));
        assertTrue("结构化内容同样要带这两个标记",
                timedOutFrame.at("/result/structuredContent/timedOut").asBoolean());
        assertTrue(timedOutFrame.at("/result/structuredContent/resultUnknown").asBoolean());
        assertTrue("ping 不能被卡住的工具拖死", pingFrame.at("/result").isObject());
        assertFalse("busy 是可恢复状态，不是 JSON-RPC 内部错误", busyFrame.has("error"));
        JsonNode busyContent = MAPPER.readTree(
                busyFrame.at("/result/content/0/text").asText());
        assertTrue("模型侧必须能读到 busy", busyContent.path("busy").asBoolean());
        long retry = busyContent.path("retryAfterMillis").asLong();
        assertTrue("重试时间必须在工具预算内且为正数: " + retry, retry > 0 && retry <= 200L);
        assertTrue("必须给出逃生舱说明",
                busyContent.path("message").asText().contains("pw/inflight/reset"));
        assertTrue("结构化内容同样要带 busy 标记",
                busyFrame.at("/result/structuredContent/busy").asBoolean());
        assertEquals("超时与 busy 拒绝都要留痕", 2, audits.size());
        assertEquals("true", audits.get(0).metadata().get("resultUnknown"));
        assertEquals("超时不得写成 DENY（DENY 断言动作没发生）",
                GovernanceAction.TIMEOUT, audits.get(0).decision());
        assertEquals("风险等级取工具实际等级，不写死 CRITICAL",
                ToolRisk.MEDIUM, audits.get(0).risk());
        assertTrue("busy 拒绝也必须有审计记录",
                audits.stream().anyMatch(event -> "true".equals(event.metadata().get("busy"))));

        release.countDown();
        assertTrue("worker 迟到完成仍要写真实审计", lateAudited.await(2, TimeUnit.SECONDS));
        assertEquals(3, audits.size());
        assertEquals("true", audits.get(2).metadata().get("lateCompletion"));
    }

    @Test
    public void lateCompletionPairsIntentAndResultWithoutAuditGap() throws Exception {
        Path auditFile = Files.createTempFile("pw-mcp-late-audit-", ".jsonl");
        JsonlAuditSink sink = new JsonlAuditSink(auditFile);
        try {
            CountDownLatch entered = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            CountDownLatch lateResult = new CountDownLatch(1);
            List<ToolCallAuditEvent> events = new CopyOnWriteArrayList<>();

            final class RecordingHarness implements AgentGovernanceHarness,
                    McpProtocol.IntentAuditCapable {
                @Override
                public GovernanceDecision decide(ToolCallRequest request) {
                    entered.countDown();
                    try {
                        if (!release.await(5, TimeUnit.SECONDS)) {
                            throw new IllegalStateException("test did not release the worker");
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(e);
                    }
                    return GovernanceDecision.allow("late allowed");
                }

                @Override
                public void audit(ToolCallAuditEvent event) {
                    persist(event);
                    if ("true".equals(event.metadata().get("lateCompletion"))) {
                        lateResult.countDown();
                    }
                }

                @Override
                public void auditIntent(ToolCallRequest request, GovernanceDecision decision,
                                        ToolCallAuditEvent event) {
                    persist(event);
                }

                private void persist(ToolCallAuditEvent event) {
                    events.add(event);
                    try {
                        sink.write(event);
                    } catch (IOException e) {
                        throw new IllegalStateException("audit file write failed", e);
                    }
                }
            }

            String call = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\","
                    + "\"params\":{\"name\":\"nls\",\"arguments\":{\"op\":\"list\"}}}\n";
            int handled = McpStdioServer.run(
                    new ByteArrayInputStream(call.getBytes(StandardCharsets.UTF_8)),
                    new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                    new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                    new SkeletonToolAdapter(), BrowserToolAdapter.unavailable(),
                    ApiToolAdapter.unavailable(), new RecordingHarness(),
                    GovernanceTestSupport.context(), 120L);
            assertEquals(1, handled);
            assertTrue("工作线程必须进入治理器", entered.await(2, TimeUnit.SECONDS));
            release.countDown();
            assertTrue("迟到完成必须写出 result 审计", lateResult.await(3, TimeUnit.SECONDS));

            String intentCallId = events.stream()
                    .filter(event -> "intent".equals(event.metadata().get("auditphase")))
                    .map(event -> event.metadata().get("callid"))
                    .findFirst().orElse(null);
            String lateCallId = events.stream()
                    .filter(event -> "true".equals(event.metadata().get("lateCompletion")))
                    .map(event -> event.metadata().get("callid"))
                    .findFirst().orElse(null);
            assertNotNull("超时后放行必须补 intent 审计", intentCallId);
            assertNotNull("迟到完成必须补 result 审计", lateCallId);
            assertEquals("intent 与迟到 result 必须共用同一 callId", intentCallId, lateCallId);

            AuditSummary summary = AuditSummary.read(auditFile);
            assertEquals("超时后迟到的完整结果不得误报 unknownOutcome", 0, summary.unknownOutcome());
            assertEquals("缺口口径应与 unknownOutcome 一致", 0, summary.auditGaps());
            AuditSummary.ToolCounts counts = summary.tools().get("nls");
            assertEquals("超时中断证据不得冒充第二次调用", 1L, counts.calls());
            assertEquals("超时仍单列计数", 1L, counts.timedOut());
        } finally {
            sink.close();
            Files.deleteIfExists(auditFile);
        }
    }

    /**
     * 复位把卡死的 worker 遗弃后，浏览器侧必须置毒：旧 worker 还可能握着同一个 page，
     * 让新 worker 也去驱动它就打破了"单线程串行"的前提。
     */
    @Test
    public void resetPoisonsBrowserToolsSoTwoWorkersNeverDriveTheSamePage() throws Exception {
        BlockingBrowserHost host = new BlockingBrowserHost();
        BrowserToolAdapter browser = new BrowserToolAdapter(host);
        GovernanceTestSupport.ListAuditSink audits = GovernanceTestSupport.auditSink();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        String input = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"open_page\",\"arguments\":{\"url\":\"file:///fixture.html\"}}}\n"
                + "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"pw/inflight/reset\"}\n"
                + "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"open_page\",\"arguments\":{\"url\":\"file:///fixture.html\"}}}\n";
        McpStdioServer.run(
                new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)),
                new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                new SkeletonToolAdapter(), browser,
                GovernanceTestSupport.allowAll(audits), GovernanceTestSupport.context(), 150L);

        List<JsonNode> frames = new ArrayList<>();
        for (String line : out.toString(StandardCharsets.UTF_8).split("\n")) {
            if (!line.isBlank()) {
                frames.add(MAPPER.readTree(line));
            }
        }
        assertEquals("复位响应、list_changed 通知、放弃回执、置毒拒绝共四帧",
                4, frames.size());
        JsonNode abandonedCall = frames.stream()
                .filter(frame -> frame.path("id").asInt() == 1).findFirst().orElseThrow();
        JsonNode resetFrame = frames.stream()
                .filter(frame -> frame.path("id").asInt() == 2).findFirst().orElseThrow();
        JsonNode poisonedCall = frames.stream()
                .filter(frame -> frame.path("id").asInt() == 3).findFirst().orElseThrow();
        assertEquals("工具面变化必须通知客户端重新拉 tools/list", 1, frames.stream()
                .filter(frame -> "notifications/tools/list_changed".equals(frame.path("method").asText()))
                .count());
        JsonNode abandonedPayload = MAPPER.readTree(
                abandonedCall.at("/result/content/0/text").asText());
        assertTrue("复位发生在调用期间：该调用必须被如实回报为放弃，而不是超时",
                abandonedPayload.path("cancelled").asBoolean());
        assertTrue("置毒后放弃回执必须如实说明浏览器不可用: " + abandonedPayload,
                abandonedPayload.path("message").asText().contains("browser tools are disabled"));
        assertTrue("复位要报告放弃了在途调用", resetFrame.at("/result/reset").asBoolean());
        assertTrue("复位后浏览器侧必须置毒", resetFrame.at("/result/browserPoisoned").asBoolean());
        assertTrue("置毒后浏览器工具一律拒绝",
                poisonedCall.at("/result/content/0/text").asText().contains("in-flight reset"));
        assertEquals("置毒后第二次 open_page 不得触达宿主（最多只有第一次真正打开）",
                true, host.snapshots.get() <= 1);
        assertTrue("遗弃的在途调用必须留痕",
                audits.events().stream().anyMatch(event -> "true".equals(event.metadata().get("abandoned"))));
        host.release.countDown();
    }

    /** 纯文本调用被复位时没有浏览器会话，审计不能声称浏览器已置毒。 */
    @Test
    public void resetAuditReportsRealUnpoisonedStateForTextTool() throws Exception {
        GovernanceTestSupport.ListAuditSink audits = GovernanceTestSupport.auditSink();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        final class BlockingTextGovernance
                implements AgentGovernanceHarness, McpProtocol.IntentAuditCapable {
            @Override
            public GovernanceDecision decide(ToolCallRequest request) {
                entered.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return GovernanceDecision.allow("late text completion");
            }

            @Override
            public void audit(ToolCallAuditEvent event) {
                audits.write(event);
            }

            @Override
            public void auditIntent(ToolCallRequest request, GovernanceDecision decision,
                                    ToolCallAuditEvent event) {
                audits.write(event);
            }
        }

        String input = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"nls\",\"arguments\":{\"op\":\"list\"}}}\n"
                + "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"pw/inflight/reset\"}\n";
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try {
            McpStdioServer.run(
                    new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)),
                    new PrintStream(out, true, StandardCharsets.UTF_8),
                    new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                    new SkeletonToolAdapter(), BrowserToolAdapter.unavailable(),
                    new BlockingTextGovernance(), GovernanceTestSupport.context(), 150L);
            assertTrue("治理器必须进入在途文本调用", entered.await(2, TimeUnit.SECONDS));
        } finally {
            release.countDown();
        }

        List<JsonNode> frames = new ArrayList<>();
        for (String line : out.toString(StandardCharsets.UTF_8).split("\n")) {
            if (!line.isBlank()) {
                frames.add(MAPPER.readTree(line));
            }
        }
        JsonNode abandoned = frames.stream()
                .filter(frame -> frame.path("id").asInt() == 1).findFirst().orElseThrow();
        JsonNode reset = frames.stream()
                .filter(frame -> frame.path("id").asInt() == 2).findFirst().orElseThrow();
        String abandonedText = abandoned.at("/result/content/0/text").asText();
        assertTrue("文本调用复位后不得声称浏览器已禁用: " + abandonedText,
                abandonedText.contains("browser tools remain available"));
        assertFalse(reset.at("/result/browserPoisoned").asBoolean());
        assertTrue("复位响应文案必须跟随真实置毒状态: " + reset,
                reset.at("/result/note").asText().contains("browser tools remain available"));

        ToolCallAuditEvent resetEvent = audits.events().stream()
                .filter(event -> event.decision() == GovernanceAction.RESET)
                .findFirst().orElseThrow();
        assertEquals("文本调用没有浏览器会话，复位不得虚报置毒",
                "false", resetEvent.metadata().get("browserPoisoned"));
        assertTrue("审计理由必须写出真实能力状态: " + resetEvent.decisionReason(),
                resetEvent.decisionReason().contains("remain available"));
    }

    @Test
    public void resetOfTextCallDoesNotCancelExistingBrowserSession() throws Exception {
        CountingHost host = new CountingHost();
        BrowserToolAdapter browser = new BrowserToolAdapter(host);
        CountDownLatch textEntered = new CountDownLatch(1);
        CountDownLatch releaseText = new CountDownLatch(1);
        AgentGovernanceHarness governance = new AgentGovernanceHarness() {
            @Override
            public GovernanceDecision decide(ToolCallRequest request) {
                if ("nls".equals(request.tool())) {
                    textEntered.countDown();
                    try {
                        releaseText.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                return GovernanceDecision.allow("test");
            }
        };
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        PipedInputStream stdin = new PipedInputStream(8192);
        PipedOutputStream feed = new PipedOutputStream(stdin);
        Thread writer = new Thread(() -> {
            try {
                feed.write(("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\","
                        + "\"params\":{\"name\":\"open_page\",\"arguments\":{\"url\":\"file:///fixture.html\"}}}\n")
                        .getBytes(StandardCharsets.UTF_8));
                feed.flush();
                //  等 open_page 的结果帧真的写出去，再发文本调用：否则文本调用会撞上
                //  "上一条还在在途" 的 busy 拒绝，根本进不了治理器。
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (!out.toString(StandardCharsets.UTF_8).contains("\"id\":1")
                        && System.nanoTime() < deadline) {
                    Thread.sleep(5L);
                }
                feed.write(("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\","
                        + "\"params\":{\"name\":\"nls\",\"arguments\":{\"op\":\"list\"}}}\n")
                        .getBytes(StandardCharsets.UTF_8));
                feed.flush();
                //  reset 只在文本调用真正进入在途后才补发：否则它可能抢在 open_page
                //  归还票据前认领那张宿主票据，测的就不是“复位文本调用”了。
                if (!textEntered.await(5, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("text call never entered governance");
                }
                feed.write(("{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"pw/inflight/reset\"}\n")
                        .getBytes(StandardCharsets.UTF_8));
                feed.flush();
                feed.close();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }, "test-text-reset-writer");
        writer.setDaemon(true);
        writer.start();
        try {
            McpStdioServer.run(
                    stdin,
                    new PrintStream(out, true, StandardCharsets.UTF_8),
                    new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                    new SkeletonToolAdapter(), browser, governance,
                    GovernanceTestSupport.context(), 2_000L);
            assertTrue(textEntered.await(2, TimeUnit.SECONDS));
        } finally {
            releaseText.countDown();
            feed.close();
        }
        assertEquals("文本调用复位不得关闭无关浏览器会话", 0, host.sessionClosed.get());
    }

    @Test
    public void prebuiltErrorFrameBudgetRejectionDoesNotEscape() throws Exception {
        McpMetrics metrics = new McpMetrics();
        ByteArrayOutputStream errBytes = new ByteArrayOutputStream();
        PrintStream plain = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8);
        ObjectNode oversized = MAPPER.createObjectNode();
        oversized.putNull("id");
        oversized.putObject("error").put("message", "x".repeat(McpBoundaries.MAX_STDOUT_FRAME_BYTES));
        JsonNode frame = oversized;

        assertFalse("无 id 错误帧的预算拒绝只能留诊断",
                McpStdioServer.emitPrebuiltGuarded(plain, frame, null, null, metrics,
                        new PrintStream(errBytes, true, StandardCharsets.UTF_8),
                        new ProtocolLimiters()));
        assertTrue(errBytes.toString(StandardCharsets.UTF_8).contains("not delivered"));
    }

    /**
     * M1：reset 是控制面，必须越过已排队的业务帧就地处理。
     *
     * <p>只要在 reset 之前先到过任意一条普通帧（这里是 tools/list），它就会被排进
     * queuedInbound；若 reset 也一起排队，就要等当前调用耗尽 deadline 才生效——逃生舱失效。
     * 本用例同时验证排队帧在 reset 之后仍按原顺序继续执行。</p>
     */
    @Test
    public void resetOvertakesQueuedBusinessFramesAndTheyStillRunAfterIt() throws Exception {
        BlockingBrowserHost host = new BlockingBrowserHost();
        BrowserToolAdapter browser = new BrowserToolAdapter(host);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        String input = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"open_page\",\"arguments\":{\"url\":\"file:///fixture.html\"}}}\n"
                + "{\"jsonrpc\":\"2.0\",\"id\":9,\"method\":\"tools/list\"}\n"
                + "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"pw/inflight/reset\"}\n";
        McpStdioServer.run(
                new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)),
                new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                new SkeletonToolAdapter(), browser,
                GovernanceTestSupport.allowAll(GovernanceTestSupport.auditSink()),
                GovernanceTestSupport.context(), 150L);

        List<JsonNode> frames = new ArrayList<>();
        for (String line : out.toString(StandardCharsets.UTF_8).split("\n")) {
            if (!line.isBlank()) {
                frames.add(MAPPER.readTree(line));
            }
        }
        JsonNode resetFrame = frames.stream()
                .filter(frame -> frame.path("id").asInt() == 2).findFirst().orElseThrow();
        assertTrue("reset 必须越过已排队的 tools/list 就地认领: " + resetFrame,
                resetFrame.at("/result/reset").asBoolean());
        assertTrue("越过排队帧的 reset 仍要置毒: " + resetFrame,
                resetFrame.at("/result/browserPoisoned").asBoolean());
        assertTrue("排队帧在 reset 之后仍要执行: ",
                frames.stream().anyMatch(frame -> frame.path("id").asInt() == 9
                        && frame.has("result")));
        host.release.countDown();
    }

    /**
     * 空闲复位必须是纯查询：不置毒、不计数、不换执行器，浏览器工具照常可用。
     *
     * <p>复位只对“确有在途调用”有意义。此前无论有没有在途调用都置毒，导致客户端探路式发一次
     * reset 就把整个浏览器侧报废，而且响应里 reset=false 与 browserPoisoned=true 互相矛盾。</p>
     */
    @Test
    public void idleResetChangesNothingAndDoesNotPoison() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        StringBuilder input = new StringBuilder();
        //  空闲复位的前提是“真的没有在途调用”：不放任何 tools/call，否则 reset 会按新契约
        //  放弃那条正在跑的调用（这是正确行为，但不是本用例要验证的空闲语义）。
        for (int i = 1; i <= 3; i++) {
            input.append("{\"jsonrpc\":\"2.0\",\"id\":").append(i)
                    .append(",\"method\":\"pw/inflight/reset\"}\n");
        }
        input.append("{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"tools/list\"}\n");

        McpStdioServer.run(
                new ByteArrayInputStream(input.toString().getBytes(StandardCharsets.UTF_8)),
                new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                new SkeletonToolAdapter(), new BrowserToolAdapter(new StaticBrowserHost()),
                GovernanceTestSupport.allowAll(GovernanceTestSupport.auditSink()),
                GovernanceTestSupport.context(),
                //  本用例断言的是“空闲复位不置毒、工具照常可用”，与调用耗时无关：
                //  500ms 只会在 CI 抖动时把正常调用判成超时，3500ms 仍远小于默认工具预算。
                3_500L);

        List<JsonNode> frames = new ArrayList<>();
        for (String line : out.toString(StandardCharsets.UTF_8).split("\n")) {
            if (!line.isBlank()) {
                frames.add(MAPPER.readTree(line));
            }
        }
        assertEquals(4, frames.size());
        for (int i = 0; i <= 2; i++) {
            JsonNode reset = frames.get(i);
            assertFalse("空闲复位不得报告放弃了调用: " + reset, reset.at("/result/reset").asBoolean());
            assertFalse("空闲复位不得置毒: " + reset, reset.at("/result/browserPoisoned").asBoolean());
            assertEquals("空闲复位不得消耗配额", 0, reset.at("/result/resets").asInt());
            assertTrue("必须说清楚什么都没做: " + reset,
                    reset.at("/result/note").asText().contains("nothing in flight"));
        }
        assertFalse("空闲复位之后浏览器工具必须照常可用: " + frames.get(3),
                frames.get(3).at("/result/isError").asBoolean(false));
        assertTrue("tools/list 必须仍列出 open_page: " + frames.get(3),
                frames.get(3).at("/result/tools").toString().contains("open_page"));
    }

    /**
     * 置毒之后，客户端必须当场看出来：tools/list 不再列浏览器工具，写工具也不再走审批。
     *
     * <p>置毒是不可恢复状态（要重启桥）。若仍把工具列出来、仍发起审批，客户端会一直重试，
     * 人也会为注定失败的请求签一次字。</p>
     */
    @Test
    public void poisonedBridgeHidesBrowserToolsAndSkipsApproval() throws Exception {
        BrowserToolAdapter browser = new BrowserToolAdapter(new StaticBrowserHost());
        browser.poison("reset abandoned a worker");
        GovernanceTestSupport.ListAuditSink audits = GovernanceTestSupport.auditSink();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        String input = String.join("\n", List.of(
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\","
                        + "\"params\":{\"protocolVersion\":\"2025-11-25\"}}",
                "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}",
                "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\",\"params\":{"
                        + "\"name\":\"perform_action\",\"arguments\":{\"action\":\"CLICK\","
                        + "\"target\":\"role=button;name=A\"}}}")) + "\n";
        McpStdioServer.run(
                new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)),
                new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                new SkeletonToolAdapter(), browser,
                GovernanceTestSupport.ask(audits), GovernanceTestSupport.context(), 500L);

        List<JsonNode> frames = new ArrayList<>();
        for (String line : out.toString(StandardCharsets.UTF_8).split("\n")) {
            if (!line.isBlank()) {
                frames.add(MAPPER.readTree(line));
            }
        }
        assertEquals(3, frames.size());
        assertTrue("握手必须告知浏览器工具已禁用",
                frames.get(0).at("/result/instructions").asText().contains("DISABLED"));
        assertEquals("置毒后只列文本类工具", 6, frames.get(1).at("/result/tools").size());
        for (JsonNode tool : frames.get(1).at("/result/tools")) {
            assertFalse("置毒后不得再列浏览器工具: " + tool.at("/name").asText(),
                    tool.at("/name").asText().equals("open_page"));
        }
        assertTrue("写工具必须直接说明浏览器侧已禁用",
                frames.get(2).at("/result/structuredContent/browserToolsDisabled").asBoolean());
        assertTrue("必须给出恢复方式",
                frames.get(2).at("/result/structuredContent/remediation").asText().contains("restart"));
        List<ToolCallAuditEvent> events = audits.events();
        assertEquals("置毒后的写调用也要留一条 DENY 审计", 1, events.size());
        assertEquals(GovernanceAction.DENY, events.get(0).decision());
        assertEquals("browser-poisoned", events.get(0).metadata().get("validationCategory"));
        assertFalse("置毒后不得生成待签核事项",
                events.stream().anyMatch(event -> event.decision() == GovernanceAction.ASK
                        || !event.approvalId().isEmpty()));
    }

    /** 轻量校验 anyOf + required + 标记类型，避免为协议测试引入新的 JSON Schema 依赖。 */
    private static void assertStructuredMatchesOutputSchema(String tool, JsonNode schema,
                                                            JsonNode structured) {
        for (JsonNode variant : schema.path("anyOf")) {
            boolean matched = true;
            for (JsonNode keyNode : variant.path("required")) {
                String key = keyNode.asText();
                String expectedType = variant.path("properties").path(key).path("type").asText();
                JsonNode value = structured.get(key);
                if (value == null || !matchesJsonType(value, expectedType)) {
                    matched = false;
                    break;
                }
            }
            if (matched) {
                return;
            }
        }
        fail(tool + " 的普通成功结果不满足声明的 outputSchema: " + structured);
    }

    private static boolean matchesJsonType(JsonNode value, String type) {
        return switch (type) {
            case "boolean" -> value.isBoolean();
            case "string" -> value.isTextual();
            case "integer" -> value.isIntegralNumber();
            default -> true;
        };
    }

    /** 立即返回的浏览器宿主：用于验证“正常路径不被复位/置毒逻辑误伤”。 */
    private static final class StaticBrowserHost implements BrowserToolHost {

        @Override
        public BrowserCommandChannel open(String url) {
            return new BrowserCommandChannel() {
                @Override
                public Snapshot snapshot() {
                    return new Snapshot(url, List.of(new Snapshot.ElementState(
                            "role=button;name=A", "button", "A", true, true, "A")));
                }

                @Override
                public List<String> ariaTextLines() {
                    return List.of();
                }

                @Override
                public CommandResult execute(Command command) {
                    return CommandResult.ok(snapshot());
                }
            };
        }

        @Override
        public void close(BrowserCommandChannel channel) {
        }

        @Override
        public PageObservationProvider observationProvider() {
            return url -> new PageObservation(url, url, List.of(), "test");
        }

        @Override
        public StepVerificationResult runPlan(StepPlan plan, String targetUrl) {
            throw new UnsupportedOperationException("not used by this test");
        }

        @Override
        public void closeAll() {
        }
    }

    /** 快照会一直阻塞的浏览器宿主：模拟真实页面调用永不返回。 */
    private static final class BlockingBrowserHost implements BrowserToolHost {
        private final AtomicInteger snapshots = new AtomicInteger();
        private final CountDownLatch release = new CountDownLatch(1);

        @Override
        public BrowserCommandChannel open(String url) {
            return new BrowserCommandChannel() {
                @Override
                public Snapshot snapshot() {
                    snapshots.incrementAndGet();
                    try {
                        release.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    return new Snapshot("page", List.of());
                }

                @Override
                public List<String> ariaTextLines() {
                    return List.of();
                }

                @Override
                public CommandResult execute(Command command) {
                    return CommandResult.ok(new Snapshot("page", List.of()));
                }
            };
        }

        @Override
        public void close(BrowserCommandChannel channel) {
        }

        @Override
        public PageObservationProvider observationProvider() {
            return url -> new PageObservation(url, url, List.of(), "test");
        }

        @Override
        public StepVerificationResult runPlan(StepPlan plan, String targetUrl) {
            throw new UnsupportedOperationException("not used by this test");
        }

        @Override
        public void closeAll() {
        }
    }

    /**
     * worker 永不返回时，{@code inFlight} 不能把桥永久卡死：显式 reset 后必须能换新 worker 继续服务。
     */
    @Test
    public void wedgedCallCanBeResetAndNewCallsRunOnAFreshWorker() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        AgentGovernanceHarness harness = new AgentGovernanceHarness() {
            @Override
            public GovernanceDecision decide(ToolCallRequest request) {
                if (calls.incrementAndGet() == 1) {
                    entered.countDown();
                    try {
                        release.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                return GovernanceDecision.deny("denied by test");
            }

            @Override
            public void audit(ToolCallAuditEvent event) {
            }
        };
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        String input = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"check\",\"arguments\":{\"skeletonJson\":\"{}\",\"suggestionText\":\"ok\"}}}\n"
                + "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"check\",\"arguments\":{\"skeletonJson\":\"{}\",\"suggestionText\":\"ok\"}}}\n"
                + "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"pw/inflight/reset\"}\n"
                + "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"check\",\"arguments\":{\"skeletonJson\":\"{}\",\"suggestionText\":\"ok\"}}}\n";
        int handled = McpStdioServer.run(
                new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)),
                new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                new SkeletonToolAdapter(), BrowserToolAdapter.unavailable(), harness,
                GovernanceTestSupport.context(), 150L);

        List<JsonNode> frames = new ArrayList<>();
        for (String line : out.toString(StandardCharsets.UTF_8).split("\n")) {
            if (!line.isBlank()) {
                frames.add(MAPPER.readTree(line));
            }
        }
        assertTrue("治理器必须真的进入阻塞", entered.await(2, TimeUnit.SECONDS));
        assertEquals(4, handled);
        assertEquals(4, frames.size());
        JsonNode call1 = frames.stream()
                .filter(frame -> frame.path("id").asInt() == 1).findFirst().orElseThrow();
        JsonNode call2 = frames.stream()
                .filter(frame -> frame.path("id").asInt() == 2).findFirst().orElseThrow();
        JsonNode reset = frames.stream()
                .filter(frame -> frame.path("id").asInt() == 3).findFirst().orElseThrow();
        JsonNode call4 = frames.stream()
                .filter(frame -> frame.path("id").asInt() == 4).findFirst().orElseThrow();
        //  M1 之后 reset 是控制面：它不再排在 call2 后面，而是在 call1 的 deadline 之前
        //  就地认领，因此 call1 得到的是“被放弃”而不是“超时”。
        assertTrue("reset 必须就地放弃第一次调用: " + call1,
                call1.at("/result/structuredContent/cancelled").asBoolean());
        assertTrue("复位要报告真的放弃了一个在途调用: " + reset,
                reset.at("/result/reset").asBoolean());
        assertTrue("排队中的第二次调用在 reset 之后必须在换新的执行器上继续执行: " + call2,
                call2.has("result"));
        assertTrue("reset 之后的新调用也必须能继续执行，而不是只能重启桥: " + call4,
                call4.has("result"));

        release.countDown();
    }

    @Test
    public void everyStdoutLineIsExactlyOneJsonFrame() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        String input = String.join("\n", List.of(
                "{\"jsonrpc\":\"2.0\",\"id\":\"a\",\"method\":\"tools/list\"}",
                "",
                "{\"jsonrpc\":\"2.0\",\"id\":\"b\",\"method\":\"ping\"}")) + "\n";
        int handled = McpStdioServer.run(
                new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)),
                new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8));

        String stdout = out.toString(StandardCharsets.UTF_8);
        assertEquals(2, handled);
        int lines = 0;
        for (String line : stdout.split("\n")) {
            if (line.isBlank()) {
                continue;
            }
            lines++;
            JsonNode frame = MAPPER.readTree(line);
            assertNotNull("stdout 出现非 JSON 行: " + line, frame);
            assertTrue(frame.isObject());
            assertEquals("2.0", frame.at("/jsonrpc").asText());
        }
        assertEquals(handled, lines);
    }

    /**
     * 启动失败的首行必须是"该做什么"，不是一坨栈。
     *
     * <p>IDE 只看得见 stderr 的前几行；首行如果还是异常类名和栈帧，操作者拿不到任何行动。</p>
     */
    @Test
    public void startupFailureHintTellsTheOperatorWhatToDo() {
        String hostHint = McpStdioServer.startupHint(new IllegalStateException(
                "failed to load browser tool host com.example.Host; check -D"
                        + McpStdioServer.BROWSER_HOST_PROPERTY + " and the classpath"));
        assertTrue("首行必须点名要改的配置项", hostHint.contains(McpStdioServer.BROWSER_HOST_PROPERTY));
        assertTrue("首行必须说明怎么做", hostHint.contains("set -D"));

        String keyHint = McpStdioServer.startupHint(new IllegalArgumentException(
                "approvalSigningKey is required when approvalFile is configured"));
        assertTrue("密钥缺失首行必须点名配置项", keyHint.contains("approvalSigningKey"));
        assertTrue("正解是指向 pw setup 生成密钥，而不是关掉门禁", keyHint.contains("pw setup"));
        assertFalse("不得把 ALLOW（等于取消写动作审批）当作出路", keyHint.contains("ALLOW"));

        String principalHint = McpStdioServer.startupHint(new IllegalArgumentException(
                "pw.mcp.governance.principal is required"));
        assertTrue("缺 principal 必须指向 pw setup", principalHint.contains("pw setup"));

        String generic = McpStdioServer.startupHint(new IllegalStateException("something else"));
        assertFalse("兜底提示也不能是空话", generic.isBlank());
        assertTrue(generic.contains("cannot start"));
    }

    /** run_plan 故意卡住，用来验证标准取消能在 deadline 前接管读循环。 */
    private static final class BlockingCancelHost implements BrowserToolHost {
        private final CountDownLatch release = new CountDownLatch(1);
        /** 进入卡点的事件：测试据此在工具已启动后再投递取消帧。 */
        private final CountDownLatch enteredLatch = new CountDownLatch(1);
        /** 收口事件：close/closeAll 任一发生即放行，供用例做事件驱动等待而不是轮询标志。 */
        private final CountDownLatch closedLatch = new CountDownLatch(1);
        private volatile boolean closed;
        private volatile long enteredAtMillis;
        private volatile long exitedAtMillis;
        private volatile long closedAtMillis;

        /** @return true 表示在预算内观察到收口；超时返回 false 由用例断言失败。 */
        boolean awaitClosed(long timeout, TimeUnit unit) throws InterruptedException {
            return closedLatch.await(timeout, unit);
        }

        boolean awaitEntered(long timeout, TimeUnit unit) throws InterruptedException {
            return enteredLatch.await(timeout, unit);
        }

        @Override
        public BrowserCommandChannel open(String url) {
            return new BrowserCommandChannel() {
                @Override
                public Snapshot snapshot() {
                    return new Snapshot(url, List.of());
                }

                @Override
                public CommandResult execute(Command command) {
                    throw new UnsupportedOperationException("cancel test does not execute commands");
                }
            };
        }

        @Override
        public void close(BrowserCommandChannel channel) {
            closed = true;
            closedAtMillis = System.currentTimeMillis();
            release.countDown();
            closedLatch.countDown();
        }

        @Override
        public PageObservationProvider observationProvider() {
            return url -> new PageObservation(url, url, List.of(), "stub");
        }

        @Override
        public StepVerificationResult runPlan(StepPlan plan, String targetUrl) {
            enteredAtMillis = System.currentTimeMillis();
            enteredLatch.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            exitedAtMillis = System.currentTimeMillis();
            return new StepVerificationResult(List.of());
        }

        @Override
        public void cancelPlanSession() {
            //  run_plan 走独立靶场：cancelPlanSession 同样要放行卡住的 runPlan 并标记收口。
            closed = true;
            closedAtMillis = System.currentTimeMillis();
            release.countDown();
            closedLatch.countDown();
        }

        @Override
        public void closeAll() {
            closed = true;
            release.countDown();
            closedLatch.countDown();
        }
    }

    /**
     * 迟到的取消通知不得命中“已经结束的调用”。
     *
     * <p>IDE 侧为超时请求补发 cancel 是常态：只按 requestId 字符串比对（不校验是否仍在执行），
     * 就会把用户刚重建的会话当成那一条调用的会话关掉——表现为“页面莫名其妙被关”。
     */
    @Test
    public void lateCancelForAFinishedCallLeavesTheNextSessionAlone() throws Exception {
        CountingHost host = new CountingHost();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        PipedInputStream stdin = new PipedInputStream(8192);
        PipedOutputStream feed = new PipedOutputStream(stdin);
        Thread writer = new Thread(() -> {
            try {
                feed.write(("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":"
                        + "{\"name\":\"open_page\",\"arguments\":{\"url\":\"file:///fixture.html\"}}}\n")
                        .getBytes(StandardCharsets.UTF_8));
                feed.flush();
                //  等第一帧真的写出去，再补发取消：这才是“迟到的取消”，而不是对在途调用的取消。
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (!out.toString(StandardCharsets.UTF_8).contains("\"id\":1")
                        && System.nanoTime() < deadline) {
                    Thread.sleep(5L);
                }
                Thread.sleep(100L);
                feed.write(("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\","
                        + "\"params\":{\"requestId\":1}}\n").getBytes(StandardCharsets.UTF_8));
                feed.write(("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\",\"params\":"
                        + "{\"name\":\"open_page\",\"arguments\":{\"url\":\"file:///fixture.html\"}}}\n")
                        .getBytes(StandardCharsets.UTF_8));
                feed.flush();
                feed.close();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }, "test-late-cancel-writer");
        writer.setDaemon(true);
        writer.start();

        int handled = McpStdioServer.run(
                stdin,
                new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                new SkeletonToolAdapter(), new BrowserToolAdapter(host),
                GovernanceTestSupport.allowAll(GovernanceTestSupport.auditSink()),
                GovernanceTestSupport.context(), 2_000L);
        writer.join(5_000L);

        assertEquals(2, handled);
        assertEquals("已经结束的调用不得被迟到的取消命中", 0, host.sessionClosed.get());
        List<JsonNode> frames = framesOf(out);
        assertTrue(frames.get(0).has("result"));
        assertTrue("第二次 open_page 必须照常可用: " + frames.get(1) + " / out=" + out,
                frames.get(1).has("result"));
    }

    /**
     * 客户端把一帧拆成两段写（先半行、停顿、再补完）时，工具调用的 deadline 不能被卡住。
     *
     * <p>{@code BufferedReader.ready()} 只保证“有字符”，不保证“有整行”：直接读流会在半行处阻塞，
     * deadline 检查随之中断——表现出来就是“调用了、不超时、也不回帧”。
     */
    @Test
    public void pumpHandoffRetainsFrameWhenInterrupted() throws Exception {
        Inbound frame = Inbound.request(MAPPER.readTree(
                "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"ping\"}"));
        McpStdioServer.InboundSource inbound = () -> {
            Thread.currentThread().interrupt();
            return frame;
        };
        BlockingQueue<Inbound> liveFrames = new ArrayBlockingQueue<>(1);
        AtomicReference<CompletableFuture<Inbound>> waiter =
                new AtomicReference<>(new CompletableFuture<>());
        AtomicBoolean inputClosed = new AtomicBoolean();

        try {
            assertFalse("中断中的 pump 不应继续搬运",
                    McpStdioServer.pumpOne(inbound, liveFrames, waiter, inputClosed));
            assertEquals("已取出的帧必须由收尾排空接手", frame, liveFrames.poll());
            assertFalse("中断退场时不能提前通知等待方", waiter.get().isDone());
            assertFalse("中断不是 EOF", inputClosed.get());
            assertTrue("退场时必须恢复中断状态", Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    public void finishPumpDrainsFrameRacedWithFullQueue() throws Exception {
        Inbound first = Inbound.request(MAPPER.readTree(
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}"));
        Inbound second = Inbound.request(MAPPER.readTree(
                "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"ping\"}"));
        CountDownLatch putEntered = new CountDownLatch(1);
        BlockingQueue<Inbound> liveFrames = new ArrayBlockingQueue<>(1) {
            @Override
            public void put(Inbound item) throws InterruptedException {
                putEntered.countDown();
                super.put(item);
            }
        };
        liveFrames.put(first);
        AtomicReference<CompletableFuture<Inbound>> waiter =
                new AtomicReference<>(new CompletableFuture<>());
        AtomicBoolean inputClosed = new AtomicBoolean();
        Thread pump = McpThreads.newDaemon("test-full-queue-pump",
                () -> McpStdioServer.pumpOne(() -> second, liveFrames, waiter, inputClosed),
                null, new McpMetrics());
        pump.start();
        assertTrue("pump 必须已进入满队列 put", putEntered.await(2, TimeUnit.SECONDS));

        Deque<JsonNode> queued = new ArrayDeque<>();
        McpStdioServer.finishPump(pump, liveFrames, queued,
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                new AtomicInteger(), null, null, new McpMetrics(), new ProtocolLimiters());

        assertFalse("收尾返回前 pump 必须已经退出", pump.isAlive());
        assertEquals("满队列竞争帧不得丢失", 2, queued.size());
        assertEquals(first.frame(), queued.pollFirst());
        assertEquals(second.frame(), queued.pollFirst());
    }

    @Test
    public void finishPumpNeverRejectsControlFrameWhenBusinessQueueIsFull() throws Exception {
        Deque<JsonNode> queued = new ArrayDeque<>();
        for (int i = 1; i <= InboundQueue.PendingBudget.MAX_PENDING_BUSINESS; i++) {
            queued.addLast(MAPPER.readTree(
                    "{\"jsonrpc\":\"2.0\",\"id\":" + i + ",\"method\":\"ping\"}"));
        }
        JsonNode cancel = MAPPER.readTree(
                "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\","
                        + "\"params\":{\"requestId\":\"r1\"}}");
        BlockingQueue<Inbound> liveFrames = new ArrayBlockingQueue<>(1);
        liveFrames.put(Inbound.request(cancel));
        ByteArrayOutputStream written = new ByteArrayOutputStream();
        AtomicInteger handled = new AtomicInteger();

        McpStdioServer.finishPump(new Thread(() -> { }), liveFrames, queued,
                new PrintStream(written, true, StandardCharsets.UTF_8), handled,
                null, null, new McpMetrics(), new ProtocolLimiters(),
                new McpResultCallIds(), new InboundQueue.PendingBudget());

        assertEquals("控制帧不占业务待处理预算，队列满时也必须交回管线",
                InboundQueue.PendingBudget.MAX_PENDING_BUSINESS + 1, queued.size());
        assertEquals("取消通知必须被保留", cancel, queued.peekLast());
        assertEquals("控制帧不得被当成超预算请求回错误帧", 0, written.size());
        assertEquals(0, handled.get());
    }

    @Test
    public void finishPumpDoesNotAnswerIdLessNotificationWhenBusinessQueueIsFull() throws Exception {
        Deque<JsonNode> queued = new ArrayDeque<>();
        for (int i = 1; i <= InboundQueue.PendingBudget.MAX_PENDING_BUSINESS; i++) {
            queued.addLast(MAPPER.readTree(
                    "{\"jsonrpc\":\"2.0\",\"id\":" + i + ",\"method\":\"ping\"}"));
        }
        BlockingQueue<Inbound> liveFrames = new ArrayBlockingQueue<>(1);
        liveFrames.put(Inbound.request(MAPPER.readTree(
                "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/progress\",\"params\":{}}")));
        ByteArrayOutputStream written = new ByteArrayOutputStream();
        AtomicInteger handled = new AtomicInteger();

        McpStdioServer.finishPump(new Thread(() -> { }), liveFrames, queued,
                new PrintStream(written, true, StandardCharsets.UTF_8), handled,
                null, null, new McpMetrics(), new ProtocolLimiters(),
                new McpResultCallIds(), new InboundQueue.PendingBudget());

        assertEquals("JSON-RPC 通知不得收到响应帧", 0, written.size());
        assertEquals(0, handled.get());
        assertEquals(InboundQueue.PendingBudget.MAX_PENDING_BUSINESS, queued.size());
    }

    @Test
    public void shutdownDrainRetriesDeferredControlUntilDelivered() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ByteArrayOutputStream delivered = new ByteArrayOutputStream();
        OutputStream blocking = new OutputStream() {
            @Override
            public void write(int b) throws IOException {
                write(new byte[] {(byte) b}, 0, 1);
            }

            @Override
            public void write(byte[] bytes, int offset, int length) throws IOException {
                entered.countDown();
                try {
                    if (!release.await(5, TimeUnit.SECONDS)) {
                        throw new IOException("test writer was not released");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("test writer interrupted", e);
                }
                delivered.write(bytes, offset, length);
            }
        };
        McpMetrics metrics = new McpMetrics();
        AsyncOutputStream async = new AsyncOutputStream(blocking, "shutdown-retry-writer", metrics);
        McpStdioServer.ProtocolOut out = new McpStdioServer.ProtocolOut(async);
        ByteArrayOutputStream errBytes = new ByteArrayOutputStream();
        PrintStream err = new PrintStream(errBytes, true, StandardCharsets.UTF_8);
        McpStdioServer.OutboundQueues queues = new McpStdioServer.OutboundQueues();
        AtomicInteger handled = new AtomicInteger();
        try {
            //  占满控制预留配额：写线程卡在 delegate 上，控制帧第一次投递会被 deferred。
            byte[] chunk = new byte[64 * 1024];
            async.writeControl(chunk);
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            for (int written = chunk.length;
                 written < McpBoundaries.RESERVED_STDOUT_CONTROL_BYTES;
                 written += chunk.length) {
                async.writeControl(chunk);
            }
            queues.enqueueControl(MAPPER.readTree(
                    "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/tools/list_changed\"}"));

            //  另一线程里做关闭排空：起初配额耗尽会 deferred，放行写线程后应重试送达。
            AtomicInteger drained = new AtomicInteger(-1);
            Thread drainer = new Thread(() -> {
                try {
                    queues.drainAtShutdown(out, handled, metrics, err, new ProtocolLimiters());
                    drained.set(0);
                } catch (IOException e) {
                    drained.set(1);
                }
            }, "test-shutdown-drainer");
            drainer.setDaemon(true);
            drainer.start();
            //  等第一次 deferred 发生（配额拒绝要等满 100ms 的入队预算），再放行。
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (metrics.outboundDeferredValue() == 0 && System.nanoTime() < deadline) {
                Thread.sleep(10L);
            }
            assertEquals("必须先发生一次 deferred，重试路径才有意义", 1L,
                    metrics.outboundDeferredValue());
            release.countDown();
            drainer.join(TimeUnit.SECONDS.toMillis(5));

            assertEquals("关闭排空不得异常退出", 0, drained.get());
            assertTrue("关闭阶段必须把 deferred 控制帧送达",
                    delivered.toString(StandardCharsets.UTF_8).contains("list_changed"));
            assertEquals(1, handled.get());
            assertEquals("送达后不得留下未送达诊断", 0,
                    errBytes.toString(StandardCharsets.UTF_8).split("not delivered", -1).length - 1);
        } finally {
            release.countDown();
            async.close();
        }
    }

    @Test
    public void deferredControlFrameIsCountedAndWarnedOnce() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        OutputStream blocked = new OutputStream() {
            @Override
            public void write(int b) throws IOException {
                write(new byte[] {(byte) b}, 0, 1);
            }

            @Override
            public void write(byte[] bytes, int offset, int length) throws IOException {
                entered.countDown();
                try {
                    if (!release.await(5, TimeUnit.SECONDS)) {
                        throw new IOException("test writer was not released");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("test writer interrupted", e);
                }
            }
        };
        McpMetrics metrics = new McpMetrics();
        AsyncOutputStream async = new AsyncOutputStream(blocked, "control-defer-writer", metrics);
        McpStdioServer.ProtocolOut out = new McpStdioServer.ProtocolOut(async);
        ByteArrayOutputStream errBytes = new ByteArrayOutputStream();
        PrintStream err = new PrintStream(errBytes, true, StandardCharsets.UTF_8);
        try {
            byte[] chunk = new byte[64 * 1024];
            async.writeControl(chunk);
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            for (int written = chunk.length;
                 written < McpBoundaries.RESERVED_STDOUT_CONTROL_BYTES;
                 written += chunk.length) {
                async.writeControl(chunk);
            }
            JsonNode frame = MAPPER.readTree(
                    "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/tools/list_changed\"}");
            Deque<JsonNode> control = new ArrayDeque<>();
            control.addLast(frame);
            Set<JsonNode> deferred = Collections.newSetFromMap(new IdentityHashMap<>());
            for (int attempt = 0; attempt < 3; attempt++) {
                McpStdioServer.OutboundQueues.drainOne(
                        control, out, new AtomicInteger(), metrics, err, true, deferred,
                        null, new ProtocolLimiters());
            }
            assertEquals("同一控制帧的多次重试只计一次 deferred", 1L,
                    metrics.outboundDeferredValue());
            String warnings = errBytes.toString(StandardCharsets.UTF_8);
            assertEquals("deferred 告警不得每轮放大", 1,
                    warnings.split("control notification deferred", -1).length - 1);
            assertEquals("控制帧仍留在队首等待下一次排空", frame, control.peekFirst());
        } finally {
            release.countDown();
            async.close();
        }
    }

    @Test
    public void halfWrittenFrameDoesNotFreezeTheToolDeadline() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        AgentGovernanceHarness slow = new AgentGovernanceHarness() {
            @Override
            public GovernanceDecision decide(ToolCallRequest request) {
                try {
                    release.await(3, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return GovernanceDecision.deny("late result");
            }

            @Override
            public void audit(ToolCallAuditEvent event) {
            }
        };
        FirstFrameTimestamp out = new FirstFrameTimestamp();
        PipedInputStream stdin = new PipedInputStream(8192);
        PipedOutputStream feed = new PipedOutputStream(stdin);
        Thread writer = new Thread(() -> {
            try {
                feed.write(("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":"
                        + "{\"name\":\"check\",\"arguments\":{\"skeletonJson\":\"{}\",\"suggestionText\":\"ok\"}}}\n").getBytes(StandardCharsets.UTF_8));
                feed.flush();
                Thread.sleep(20L);
                feed.write("{\"jsonrpc\":\"2.0\",\"id\":2,\"met".getBytes(StandardCharsets.UTF_8));
                feed.flush();
                Thread.sleep(1_200L);
                feed.write("hod\":\"ping\"}\n".getBytes(StandardCharsets.UTF_8));
                feed.flush();
                feed.close();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }, "test-half-frame-writer");
        writer.setDaemon(true);
        writer.start();

        long start = System.nanoTime();
        McpStdioServer.run(stdin, new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                new SkeletonToolAdapter(), BrowserToolAdapter.unavailable(), slow,
                GovernanceTestSupport.context(), 200L);
        long firstFrameMs = TimeUnit.NANOSECONDS.toMillis(out.firstFrameNanos - start);

        assertTrue("半行不得推迟 deadline 回帧（实测 " + firstFrameMs + "ms）", firstFrameMs < 700L);
        release.countDown();
        writer.join(1_000L);
    }

    /**
     * stdout 管道写满（对端不读）时，分发线程必须还能处理复位帧。
     *
     * <p>构造顺序：先让一个工具调用卡在 governance 里（in-flight 保持 busy），再发
     * {@code tools/list} 触发一次大响应把底层管道写阻塞，最后发 {@code pw/inflight/reset}。
     * 同步写 stdout 的实现会钉在 {@code tools/list} 的 println/flush 上，复位永远读不进来；
     * 异步写线程实现则能在写线程仍阻塞时完成复位。</p>
     */
    @Test
    public void resetIsProcessedWhileStdoutPipeIsBlocked() throws Exception {
        CountDownLatch governanceEntered = new CountDownLatch(1);
        CountDownLatch releaseGovernance = new CountDownLatch(1);
        AgentGovernanceHarness slow = new AgentGovernanceHarness() {
            @Override
            public GovernanceDecision decide(ToolCallRequest request) {
                governanceEntered.countDown();
                try {
                    releaseGovernance.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return GovernanceDecision.deny("denied by test");
            }

            @Override
            public void audit(ToolCallAuditEvent event) {
            }
        };
        CountDownLatch stdoutBlocked = new CountDownLatch(1);
        CountDownLatch releaseStdout = new CountDownLatch(1);
        OutputStream blockedPipe = new OutputStream() {
            private void await() throws IOException {
                stdoutBlocked.countDown();
                try {
                    if (!releaseStdout.await(10, TimeUnit.SECONDS)) {
                        throw new IOException("test did not release the blocked stdout pipe");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("interrupted while blocked on stdout", e);
                }
            }

            @Override
            public void write(int b) throws IOException {
                await();
            }

            @Override
            public void write(byte[] bytes, int offset, int length) throws IOException {
                await();
            }
        };
        PipedInputStream stdin = new PipedInputStream(8192);
        PipedOutputStream feed = new PipedOutputStream(stdin);
        McpMetrics metrics = new McpMetrics();
        Throwable[] serverFailure = new Throwable[1];
        Thread server = new Thread(() -> {
            try {
                McpStdioServer.runWithMetrics(stdin,
                        new PrintStream(blockedPipe, true, StandardCharsets.UTF_8),
                        new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                        new SkeletonToolAdapter(), BrowserToolAdapter.unavailable(),
                        ApiToolAdapter.unavailable(),
                        slow, GovernanceTestSupport.context(), 500L, metrics, false,
                        new ProtocolLimiters());
            } catch (Throwable t) {
                serverFailure[0] = t;
            }
        }, "test-stdout-backpressure-server");
        server.setDaemon(true);
        server.start();
        try {
            feed.write(("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\","
                    + "\"params\":{\"name\":\"check\",\"arguments\":{\"skeletonJson\":\"{}\",\"suggestionText\":\"ok\"}}}\n")
                    .getBytes(StandardCharsets.UTF_8));
            feed.flush();
            assertTrue("工具调用必须已经进入 in-flight（等 3s 未进入）",
                    governanceEntered.await(3, TimeUnit.SECONDS));

            //  超时响应会先写 stdout；客户端不读时，写线程在这一帧上阻塞。
            //  给它 800ms 越过 500ms 的调用预算，确保分发线程已从 callWithDeadline 返回。
            Thread.sleep(800L);
            assertTrue("超时响应的首个字节必须已经把底层 stdout 写阻塞（等 3s 未阻塞）",
                    stdoutBlocked.await(3, TimeUnit.SECONDS));

            feed.write("{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"pw/inflight/reset\"}\n"
                    .getBytes(StandardCharsets.UTF_8));
            feed.flush();

            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (metrics.resets() < 1 && System.nanoTime() < deadline) {
                Thread.sleep(20L);
            }
            assertEquals("stdout 写线程仍阻塞时，分发票必须已经处理复位帧", 1, metrics.resets());
            assertEquals("超时必须与 TIMEOUT 审计同口径计数", 1L, metrics.callTimeoutValue());
        } finally {
            releaseGovernance.countDown();
            releaseStdout.countDown();
            try {
                feed.close();
            } catch (IOException ignored) {
                //  feed 已随 server 关闭时正常退出。
            }
            server.join(6_000L);
            try {
                stdin.close();
                blockedPipe.close();
            } catch (IOException ignored) {
                //  测试夹具的管道流没有需要刷新的缓冲。
            }
        }
        assertTrue("stdio 服务线程异常退出: " + serverFailure[0], serverFailure[0] == null);
    }


    /** 记录会话被关闭的次数：用于验证“取消不再拆整个靶场”。 */
    private static final class CountingHost implements BrowserToolHost {
        private final AtomicInteger sessionClosed = new AtomicInteger();

        @Override
        public BrowserCommandChannel open(String url) {
            return new BrowserCommandChannel() {
                @Override
                public Snapshot snapshot() {
                    return new Snapshot(url, List.of());
                }

                @Override
                public CommandResult execute(Command command) {
                    return CommandResult.ok(new Snapshot(url, List.of()));
                }
            };
        }

        @Override
        public void close(BrowserCommandChannel channel) {
            sessionClosed.incrementAndGet();
        }

        @Override
        public PageObservationProvider observationProvider() {
            return url -> new PageObservation(url, url, List.of(), "counting");
        }

        @Override
        public StepVerificationResult runPlan(StepPlan plan, String targetUrl) {
            throw new UnsupportedOperationException("not used by this test");
        }

        @Override
        public void cancelCurrentSession() {
            sessionClosed.incrementAndGet();
        }

        @Override
        public void closeAll() {
            sessionClosed.incrementAndGet();
        }
    }

    /** 只关心“第一帧是在什么时候写出去的”：用来断言 deadline 没有被输入读取拖住。 */
    private static final class FirstFrameTimestamp extends ByteArrayOutputStream {
        private volatile long firstFrameNanos = -1L;

        @Override
        public synchronized void write(byte[] bytes, int offset, int length) {
            if (firstFrameNanos < 0L && length > 0) {
                firstFrameNanos = System.nanoTime();
            }
            super.write(bytes, offset, length);
        }
    }

    // ------------------------------------------------------------------
    // 夹具
    // ------------------------------------------------------------------

    private static void runValidationRejection(GovernanceTestSupport.ListAuditSink sink,
                                               String tool,
                                               ProtocolLimiters windows) throws Exception {
        JsonNode request = MAPPER.readTree("{\"jsonrpc\":\"2.0\",\"id\":17,\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"" + tool + "\",\"arguments\":{}}}");
        McpProtocol.handle(request, new SkeletonToolAdapter(), BrowserToolAdapter.unavailable(),
                ApiToolAdapter.unavailable(), GovernanceTestSupport.allowAll(sink),
                GovernanceTestSupport.context(), null, windows);
    }

    private static JsonNode one(String request) throws Exception {
        List<JsonNode> frames = exchange(request);
        assertEquals(1, frames.size());
        return frames.get(0);
    }

    private static List<JsonNode> exchange(String... requests) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        String input = String.join("\n", requests) + "\n";
        int handled = McpStdioServer.run(
                new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)),
                new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8));
        List<JsonNode> frames = framesOf(out);
        assertEquals("回帧数必须与 handled 一致", handled, frames.size());
        return frames;
    }

    private static List<JsonNode> framesOf(ByteArrayOutputStream out) throws Exception {
        List<JsonNode> frames = new ArrayList<>();
        for (String line : out.toString(StandardCharsets.UTF_8).split("\n")) {
            if (!line.isBlank()) {
                frames.add(MAPPER.readTree(line));
            }
        }
        return frames;
    }
}
