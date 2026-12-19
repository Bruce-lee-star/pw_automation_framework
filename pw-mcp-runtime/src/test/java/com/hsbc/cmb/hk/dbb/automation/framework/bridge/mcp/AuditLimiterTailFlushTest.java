package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.AuditJson;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.McpGovernanceConfig;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * 限流窗口尾部计数的结转契约。
 *
 * <p>被折叠的事件本身是异常路径，下一次同类事件不一定再来；若计数只随“下一条事件”写出，
 * 尾部的折叠量就永久消失。这里的用例分别锁住窗口到期结转和关闭前无条件结转。</p>
 */
public class AuditLimiterTailFlushTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    public void limiterDrainsOnlyExpiredWindowsAndNeverTwice() {
        AtomicLong clock = new AtomicLong(100L);
        McpProtocol.AuditLimiter limiter = new McpProtocol.AuditLimiter(clock::get);

        for (int i = 0; i < McpProtocol.AuditLimiter.MAX_PER_CATEGORY; i++) {
            assertTrue(limiter.acquire("category-a").audited());
        }
        assertEquals("首次抑制即写一条汇总", 1L,
                limiter.acquire("category-a").suppressed());
        limiter.acquire("category-a");
        limiter.acquire("category-a");

        assertTrue("窗口未到点不能提前结转",
                limiter.drainExpired().isEmpty());
        clock.set(100L + TimeUnit.MINUTES.toNanos(1L));
        List<McpProtocol.AuditLimiter.Suppression> drained = limiter.drainExpired();
        assertEquals(1, drained.size());
        assertEquals("category-a", drained.get(0).category());
        assertEquals("汇总口径是本窗累计抑制数，取最大值而非求和", 3L, drained.get(0).count());
        assertTrue("同一批计数不能结转两次", limiter.drainExpired().isEmpty());
        assertTrue("结转后新窗口恢复逐条审计", limiter.acquire("category-a").audited());

        for (int i = 0; i < McpProtocol.AuditLimiter.MAX_PER_CATEGORY; i++) {
            limiter.acquire("category-b");
        }
        limiter.acquire("category-b");
        limiter.acquire("category-b");
        List<McpProtocol.AuditLimiter.Suppression> forceDrained = limiter.drainAll();
        assertEquals("关闭前不等窗口到点也要结转", 1, forceDrained.size());
        assertEquals("category-b", forceDrained.get(0).category());
        assertEquals(2L, forceDrained.get(0).count());
        assertTrue(limiter.drainAll().isEmpty());
    }

    @Test
    public void runtimeCloseFlushesTailSuppressionIntoAudit() throws Exception {
        AtomicLong clock = new AtomicLong();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        McpServerRuntime runtime = McpServerRuntime.bootstrap(McpGovernanceConfig.testDefaults(),
                ApiToolAdapter.unavailable(), BrowserToolAdapter.unavailable(),
                new PrintStream(err, true, StandardCharsets.UTF_8));
        runtime.limiters().useClock(clock::get);
        try {
            JsonNode frame = MAPPER.readTree("{\"jsonrpc\":\"2.0\",\"id\":1,"
                    + "\"error\":{\"code\":-32602,\"message\":\"rejected\"}}");
            IOException cause = new IOException("protocol stdout byte budget exhausted");
            int attempts = McpProtocol.AuditLimiter.MAX_PER_CATEGORY + 2;
            for (int i = 0; i < attempts; i++) {
                McpOutputAudit.auditOutputRejected(runtime.governance(), runtime.context(),
                        frame, "call-" + i, cause, runtime.limiters());
            }
        } finally {
            runtime.close();
        }

        List<JsonNode> summaries = new ArrayList<>();
        int rejected = 0;
        for (String line : err.toString(StandardCharsets.UTF_8).split("\\R")) {
            if (!line.startsWith("[mcp-audit] ")) {
                continue;
            }
            JsonNode event = MAPPER.readTree(line.substring("[mcp-audit] ".length()));
            JsonNode metadata = event.path("metadata");
            if ("true".equals(metadata.path(AuditJson.OUTPUT_REJECTED_FLAG).asText())) {
                rejected++;
            }
            if ("true".equals(metadata.path(AuditJson.OUTPUT_REJECTION_SUMMARY).asText())) {
                summaries.add(event);
            }
        }

        assertEquals("64 条明细 + 首条汇总 + 关闭时结转的尾部汇总",
                McpProtocol.AuditLimiter.MAX_PER_CATEGORY + 2L, rejected);
        assertEquals(2, summaries.size());
        assertEquals("1", summaries.get(0).path("metadata").path(AuditJson.SUPPRESSED).asText());
        assertEquals("关闭前最后一批累计折叠计数不能丢", "2",
                summaries.get(1).path("metadata").path(AuditJson.SUPPRESSED).asText());
        assertFalse("结转汇总不能挂到某个具体调用上",
                summaries.get(1).path("metadata").has(AuditJson.CALL_ID));
    }

    @Test
    public void outputFailureLimitersArePerRuntimeInstance() throws Exception {
        ByteArrayOutputStream errA = new ByteArrayOutputStream();
        ByteArrayOutputStream errB = new ByteArrayOutputStream();
        McpServerRuntime a = McpServerRuntime.bootstrap(McpGovernanceConfig.testDefaults(),
                ApiToolAdapter.unavailable(), BrowserToolAdapter.unavailable(),
                new PrintStream(errA, true, StandardCharsets.UTF_8));
        McpServerRuntime b = McpServerRuntime.bootstrap(McpGovernanceConfig.testDefaults(),
                ApiToolAdapter.unavailable(), BrowserToolAdapter.unavailable(),
                new PrintStream(errB, true, StandardCharsets.UTF_8));
        try {
            JsonNode frame = MAPPER.readTree("{\"jsonrpc\":\"2.0\",\"id\":1,"
                    + "\"error\":{\"code\":-32602,\"message\":\"rejected\"}}");
            IOException cause = new IOException("protocol stdout byte budget exhausted");
            int attempts = McpProtocol.AuditLimiter.MAX_PER_CATEGORY + 2;
            for (int i = 0; i < attempts; i++) {
                McpOutputAudit.auditOutputRejected(a.governance(), a.context(),
                        frame, "call-a-" + i, cause, a.limiters());
            }
            McpOutputAudit.auditOutputRejected(b.governance(), b.context(),
                    frame, "call-b-1", cause, b.limiters());
        } finally {
            a.close();
            b.close();
        }
        String auditsA = errA.toString(StandardCharsets.UTF_8);
        String auditsB = errB.toString(StandardCharsets.UTF_8);
        assertTrue("A 关闭时应结转自己窗口里折叠的 2 条",
                auditsA.contains("\"suppressed\":\"2\""));
        assertTrue("B 的第一条明细必须照常落审计，不能被 A 的配额抑制",
                auditsB.contains("call-b-1"));
        assertFalse("B 的审计里不能出现 A 的调用票据", auditsB.contains("call-a-"));
        assertFalse("B 没有抑制，关闭时不该凭空冒出汇总行",
                auditsB.contains("\"" + AuditJson.OUTPUT_REJECTION_SUMMARY + "\":\"true\""));
    }
}
