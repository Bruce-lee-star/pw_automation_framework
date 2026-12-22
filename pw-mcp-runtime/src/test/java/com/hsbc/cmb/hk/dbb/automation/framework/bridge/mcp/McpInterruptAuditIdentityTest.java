package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp;

import com.hsbc.cmb.hk.dbb.automation.framework.agent.browser.BrowserToolHost;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.BrowserCommandChannel;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.Command;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.StepPlan;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.StepVerificationResult;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.observation.PageObservation;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.observation.PageObservationProvider;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.AuditJson;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

/**
 * 中断类审计的身份口径：只写 rpcid，绝不把客户端 rpcId 冒充 intent 的 UUID callid。
 *
 * <p>callid 是 intent 阶段的 UUID 票据，rpcid 是客户端可见的请求 id；两者混用会让
 * 同一 rpcId 的后续调用被错配到上一条 intent 上。超时/取消/复位/拒绝都只有 rpcId 可用，
 * 因此 callid 必须留空，由 rpcid 完成对账。</p>
 */
public class McpInterruptAuditIdentityTest {

    private static final String PLAN_JSON = """
            {"schemaVersion":1,"planId":"audit-identity-plan",
             "scope":{"url":{"allow":["file:///fixture.html"]}},
             "steps":[{"action":"NAVIGATE","params":{"url":"file:///fixture.html"},"scope":{}}]}
            """;

    private String previousSchemes;
    private String previousFileRoots;

    @Before
    public void allowFileFixtures() {
        previousSchemes = System.getProperty(McpConfig.OUTBOUND_SCHEMES_PROPERTY);
        previousFileRoots = System.getProperty(McpConfig.OUTBOUND_FILE_ROOTS_PROPERTY);
        System.setProperty(McpConfig.OUTBOUND_SCHEMES_PROPERTY, "http,https,file");
        System.setProperty(McpConfig.OUTBOUND_FILE_ROOTS_PROPERTY, "/fixture.html");
    }

    @After
    public void restoreProperties() {
        if (previousSchemes == null) {
            System.clearProperty(McpConfig.OUTBOUND_SCHEMES_PROPERTY);
        } else {
            System.setProperty(McpConfig.OUTBOUND_SCHEMES_PROPERTY, previousSchemes);
        }
        if (previousFileRoots == null) {
            System.clearProperty(McpConfig.OUTBOUND_FILE_ROOTS_PROPERTY);
        } else {
            System.setProperty(McpConfig.OUTBOUND_FILE_ROOTS_PROPERTY, previousFileRoots);
        }
    }

    @Test
    public void interruptAuditsUseRpcIdOnlyAndDoNotForgeCallId() throws Exception {
        Map<String, String> identity = McpStdioServer.withCallIdentity(
                Map.of("auditphase", "interrupt", "resultUnknown", "true"), "rpc-77");
        assertEquals("rpcid 必须保留客户端请求 id", "rpc-77", identity.get(AuditJson.RPC_ID));
        assertFalse("中断审计不得伪造 callid", identity.containsKey(AuditJson.CALL_ID));

        GovernanceTestSupport.ListAuditSink audits = GovernanceTestSupport.auditSink();
        BlockingHost host = new BlockingHost();
        String call = "{\"jsonrpc\":\"2.0\",\"id\":77,\"method\":\"tools/call\",\"params\":{"
                + "\"name\":\"run_plan\",\"arguments\":{\"planJson\":"
                + new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(PLAN_JSON)
                + ",\"targetUrl\":\"file:///fixture.html\"}}}";
        String cancel = "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\","
                + "\"params\":{\"requestId\":77}}";
        String input = String.join("\n", call, cancel) + "\n";
        try {
            McpStdioServer.run(new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)),
                    new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                    new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                    new SkeletonToolAdapter(), new BrowserToolAdapter(host),
                    GovernanceTestSupport.allowAll(audits), GovernanceTestSupport.context(), 5_000L);
        } finally {
            host.release.countDown();
        }

        List<com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolCallAuditEvent> events =
                audits.events();
        com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolCallAuditEvent intent =
                events.stream().filter(e -> "intent".equals(e.metadata().get(AuditJson.AUDIT_PHASE)))
                        .findFirst().orElseThrow();
        assertNotNull("intent 仍必须持有真实 UUID callid", intent.metadata().get(AuditJson.CALL_ID));
        assertEquals("77", intent.metadata().get(AuditJson.RPC_ID));

        com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolCallAuditEvent cancelled =
                events.stream()
                        .filter(e -> e.decision() == com.hsbc.cmb.hk.dbb.automation.framework.agent.governance
                                .GovernanceAction.CANCELLED)
                        .findFirst().orElseThrow();
        assertEquals("取消审计必须用 rpcid 对账", "77", cancelled.metadata().get(AuditJson.RPC_ID));
        assertNull("取消审计不得把 rpcId 写进 callid", cancelled.metadata().get(AuditJson.CALL_ID));
    }

    /** 只用来把调用留在在途状态，以便投递标准取消。 */
    private static final class BlockingHost implements BrowserToolHost {
        private final CountDownLatch release = new CountDownLatch(1);

        @Override
        public BrowserCommandChannel open(String url) {
            throw new UnsupportedOperationException("not used");
        }

        @Override
        public void close(BrowserCommandChannel channel) {
        }

        @Override
        public PageObservationProvider observationProvider() {
            return url -> new PageObservation(url, url, List.of(), "stub");
        }

        @Override
        public StepVerificationResult runPlan(StepPlan plan, String targetUrl) {
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return new StepVerificationResult(List.of());
        }

        @Override
        public void closeAll() {
        }
    }
}
