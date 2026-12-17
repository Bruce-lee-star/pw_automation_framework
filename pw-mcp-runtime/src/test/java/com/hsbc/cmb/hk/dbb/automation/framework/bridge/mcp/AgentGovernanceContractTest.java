package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.browser.BrowserToolHost;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.BrowserCommandChannel;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.StepPlan;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.StepVerificationResult;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.AgentGovernanceHarness;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ApprovalGrant;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ApprovalPending;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ApprovalStore;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.GovernanceAction;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.GovernanceBudget;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.GovernanceDecision;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolCallAuditEvent;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolCallRequest;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolRisk;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.observation.PageObservationProvider;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.AuditSink;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.AuditSummary;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.DefaultAgentGovernanceHarness;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.DefaultGovernancePolicy;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.GovernanceContext;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.GovernanceState;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.InMemoryApprovalStore;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.JsonlAuditSink;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.McpGovernanceConfig;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/** 企业级治理边界契约测试：决策、审批、预算、审计均不依赖真实浏览器。 */
public class AgentGovernanceContractTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private String previousChainKey;
    private String previousAnchorDir;
    private Path chainKeyDir;

    @Before
    public void isolateChainKey() throws IOException {
        chainKeyDir = Files.createTempDirectory("pw-chain-key-");
        previousChainKey = System.getProperty(McpGovernanceConfig.AUDIT_CHAIN_KEY_FILE_PROPERTY);
        System.setProperty(McpGovernanceConfig.AUDIT_CHAIN_KEY_FILE_PROPERTY,
                chainKeyDir.resolve("audit.chain.key").toString());
        previousAnchorDir = System.getProperty(McpGovernanceConfig.AUDIT_CHAIN_ANCHOR_DIR_PROPERTY);
        System.setProperty(McpGovernanceConfig.AUDIT_CHAIN_ANCHOR_DIR_PROPERTY,
                chainKeyDir.resolve("anchors").toString());
    }

    @After
    public void restoreChainKey() throws IOException {
        if (previousChainKey == null) {
            System.clearProperty(McpGovernanceConfig.AUDIT_CHAIN_KEY_FILE_PROPERTY);
        } else {
            System.setProperty(McpGovernanceConfig.AUDIT_CHAIN_KEY_FILE_PROPERTY, previousChainKey);
        }
        if (previousAnchorDir == null) {
            System.clearProperty(McpGovernanceConfig.AUDIT_CHAIN_ANCHOR_DIR_PROPERTY);
        } else {
            System.setProperty(McpGovernanceConfig.AUDIT_CHAIN_ANCHOR_DIR_PROPERTY, previousAnchorDir);
        }
        try (var paths = Files.walk(chainKeyDir)) {
            paths.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                    // 临时目录清理失败不应掩盖测试结论。
                }
            });
        }
    }

    @Test
    public void unconfiguredGovernanceDeniesToolCall() throws Exception {
        JsonNode frame = call(analyzeRequest(), new SkeletonToolAdapter(),
                AgentGovernanceHarness.denyAll(), GovernanceContext.unknown());

        assertTrue("DENY 是终态失败：不改变策略就不会成功，必须让只看 isError 的客户端看到失败",
                frame.at("/result/isError").asBoolean());
        JsonNode payload = payload(frame);
        assertEquals("DENY", payload.path("decision").asText());
        assertTrue(payload.path("reason").asText().contains("fail-closed"));
        assertEquals("DENY", frame.at("/result/structuredContent/decision").asText());
    }

    @Test
    public void invalidJsonRpcVersionKeepsTheRequestId() throws Exception {
        ObjectNode request = (ObjectNode) browserCall("analyze_requirement",
                MAPPER.createObjectNode().put("requirementText", "登录成功后展示欢迎文案"));
        request.put("jsonrpc", "1.0");
        request.put("id", 77);

        JsonNode frame = call(request, new SkeletonToolAdapter(),
                GovernanceTestSupport.allowAll(GovernanceTestSupport.auditSink()),
                GovernanceTestSupport.context());

        assertEquals(77, frame.path("id").asInt());
        assertEquals(McpProtocol.INVALID_REQUEST, frame.at("/error/code").asInt());
    }

    @Test
    public void missingPrincipalFallsBackToTheOsUser() {
        String property = "pw.mcp.governance.principal";
        String original = System.getProperty(property);
        String user = System.getProperty("user.name");
        String policyProperty = "pw.mcp.governance.browserWrite";
        String originalPolicy = System.getProperty(policyProperty);
        org.junit.Assume.assumeTrue(System.getenv("PW_MCP_GOVERNANCE_PRINCIPAL") == null);
        org.junit.Assume.assumeTrue(System.getenv("PW_MCP_GOVERNANCE_BROWSER_WRITE") == null);
        String expectedPrincipal = user == null || user.isBlank() ? null : user.trim();
        org.junit.Assume.assumeTrue(expectedPrincipal != null);
        try {
            System.clearProperty(property);
            //  ASK 还要求审批文件，与本用例无关：先钉成 DENY，只看 principal 的落点。
            System.setProperty(policyProperty, "DENY");
            //  四级回退的末级：落 OS 登录名，而不是拒绝启动、也不是降级成 unknown。
            var config = com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance
                    .McpGovernanceConfig.fromEnvironment();
            assertEquals(expectedPrincipal, config.principal());
        } finally {
            if (original == null) {
                System.clearProperty(property);
            } else {
                System.setProperty(property, original);
            }
            if (originalPolicy == null) {
                System.clearProperty(policyProperty);
            } else {
                System.setProperty(policyProperty, originalPolicy);
            }
        }
    }

    @Test
    public void principalOverrideWinsOverProcessConfiguration() {
        String property = "pw.mcp.governance.principal";
        String original = System.getProperty(property);
        String policy = "pw.mcp.governance.browserWrite";
        String originalPolicy = System.getProperty(policy);
        try {
            System.setProperty(property, "process-user");
            //  ASK 档现在要求审批文件与签名密钥齐全，这个用例只验证 principal 取值，走 ALLOW 更直接。
            System.setProperty(policy, "ALLOW");
            McpGovernanceConfig config = McpGovernanceConfig.fromEnvironment("bridge-user");
            assertEquals("bridge-user", config.principal());
        } finally {
            if (original == null) {
                System.clearProperty(property);
            } else {
                System.setProperty(property, original);
            }
            if (originalPolicy == null) {
                System.clearProperty(policy);
            } else {
                System.setProperty(policy, originalPolicy);
            }
        }
    }

    @Test
    public void askWithoutApprovalFileFailsFastInsteadOfFallingBackToMemory() {
        String principal = "pw.mcp.governance.principal";
        String originalPrincipal = System.getProperty(principal);
        String approval = "pw.mcp.governance.approvalFile";
        String originalApproval = System.getProperty(approval);
        try {
            System.setProperty(principal, "alice");
            System.clearProperty(approval);
            try {
                McpGovernanceConfig.fromEnvironment();
                fail("ASK 档没有审批文件时桥不得静默退回进程内存储");
            } catch (IllegalArgumentException expected) {
                assertTrue("错误信息必须指出要配哪个键：" + expected.getMessage(),
                        expected.getMessage().contains("approvalFile"));
            }
        } finally {
            if (originalPrincipal == null) {
                System.clearProperty(principal);
            } else {
                System.setProperty(principal, originalPrincipal);
            }
            if (originalApproval == null) {
                System.clearProperty(approval);
            } else {
                System.setProperty(approval, originalApproval);
            }
        }
    }

    @Test
    public void relativeGovernancePathsAreRejected() {
        String original = System.getProperty("pw.root");
        Path base = Path.of("build", "pw-root").toAbsolutePath().normalize();
        try {
            System.setProperty("pw.root", base.toString());
            IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                    () -> McpGovernanceConfig.resolveGovernancePath("logs/approvals.json"));
            assertTrue("错误必须指出相对路径不可用", error.getMessage().contains("must be absolute"));
            assertEquals("绝对路径仍按原样归一化", base.resolve("logs").resolve("approvals.json"),
                    McpGovernanceConfig.resolveGovernancePath(
                            base.resolve("logs").resolve("approvals.json").toString()));
        } finally {
            if (original == null) {
                System.clearProperty("pw.root");
            } else {
                System.setProperty("pw.root", original);
            }
        }
    }

    @Test
    public void configToStringNeverLeaksTheSigningKey() {
        McpGovernanceConfig config = new McpGovernanceConfig("s", "alice",
                GovernanceBudget.unlimited(), McpGovernanceConfig.BrowserWritePolicy.ASK, 120_000,
                Path.of("logs/audit.jsonl"), Path.of("logs/approvals.json"), "super-secret-key-value");

        String rendered = config.toString();

        assertFalse("record 默认 toString 会把密钥带进日志与异常上下文", rendered.contains("super-secret"));
        assertTrue(rendered.contains("***"));
    }

    @Test
    public void allowAllPolicyExecutesTextTool() throws Exception {
        JsonNode frame = call(analyzeRequest(), new SkeletonToolAdapter(),
                GovernanceTestSupport.allowAll(GovernanceTestSupport.auditSink()),
                GovernanceTestSupport.context());

        assertFalse(frame.at("/result/isError").asBoolean());
    }

    /** 一次真实 tools/call 写两条审计事件，但报告只能承认一次执行、一次结果、零失败原因。 */
    @Test
    public void oneToolCallProducesOneResultOutcome() throws Exception {
        Path audit = Files.createTempFile("pw-pair-audit-", ".jsonl");
        try {
            JsonlAuditSink sink = new JsonlAuditSink(audit);
            McpGovernanceConfig config = new McpGovernanceConfig("s-pair", "alice",
                    GovernanceBudget.unlimited(), McpGovernanceConfig.BrowserWritePolicy.ALLOW,
                    120_000, audit);
            InMemoryApprovalStore approvals = new InMemoryApprovalStore();
            AgentGovernanceHarness harness = new DefaultAgentGovernanceHarness(
                    config, new DefaultGovernancePolicy(config, approvals), approvals, sink);
            try {
                JsonNode frame = call(analyzeRequest(), new SkeletonToolAdapter(), harness,
                        GovernanceTestSupport.context());
                assertFalse(frame.at("/result/isError").asBoolean());
            } finally {
                harness.close();
            }

            AuditSummary summary = AuditSummary.read(audit);
            assertEquals("真实配对调用只结算一次 ALLOW 决策", Long.valueOf(1L), summary.decisions().get("ALLOW"));
            assertEquals(1L, summary.executed());
            assertEquals(1L, summary.succeeded());
            assertEquals(0L, summary.failed());
            assertTrue("intent 的 pending 提示不能被当成执行失败: " + summary.failureReasons(),
                    summary.failureReasons().isEmpty());
            assertEquals(0L, summary.unknownOutcome());
            assertTrue(summary.clean());
        } finally {
            Files.deleteIfExists(audit);
        }
    }

    @Test
    public void askDecisionDoesNotExecuteBrowserWrite() throws Exception {
        BrowserToolAdapter browser = new BrowserToolAdapter(new NoopHost());
        JsonNode frame = call(browserCall("perform_action", MAPPER.createObjectNode()
                        .put("action", "CLICK").put("target", "role=button;name=Submit")),
                new SkeletonToolAdapter(), browser,
                GovernanceTestSupport.ask(GovernanceTestSupport.auditSink()),
                GovernanceTestSupport.context());

        assertFalse("等待签核不是工具故障", frame.at("/result/isError").asBoolean());
        JsonNode payload = payload(frame);
        assertEquals("ASK", payload.path("decision").asText());
        assertTrue(payload.path("approvalRequired").asBoolean());
        assertTrue(payload.path("approvalId").asText().length() > 0);
    }

    @Test
    public void executionExceptionIsAudited() throws Exception {
        com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.GovernanceTestSupport.ListAuditSink sink =
                GovernanceTestSupport.auditSink();
        BrowserToolAdapter browser = new BrowserToolAdapter(new ThrowingHost());
        JsonNode frame = call(browserCall("open_page", MAPPER.createObjectNode()
                        .put("url", "http://localhost/")),
                new SkeletonToolAdapter(), browser, GovernanceTestSupport.allowAll(sink),
                GovernanceTestSupport.context());

        assertTrue("宿主异常应作为工具失败返回，而不是静默成功",
                frame.at("/result/isError").asBoolean());
        List<com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolCallAuditEvent> results =
                sink.events().stream()
                        .filter(event -> "result".equals(event.metadata().get("auditphase")))
                        .toList();
        assertEquals("抛异常也必须留下结果审计", 1, results.size());
        assertFalse(results.get(0).succeeded());
        assertTrue("异常原因必须留痕: " + results.get(0).failureReason(),
                !results.get(0).failureReason().isBlank());
    }

    @Test
    public void approvalGrantIsBoundToRequestAndConsumedOnce() {
        McpGovernanceConfig config = config(McpGovernanceConfig.BrowserWritePolicy.ASK);
        InMemoryApprovalStore store = new InMemoryApprovalStore();
        DefaultGovernancePolicy policy = new DefaultGovernancePolicy(config, store);
        ToolCallRequest first = writeRequest("first");
        ToolCallRequest second = writeRequest("second");

        GovernanceDecision asked = policy.decide(first, System.currentTimeMillis());
        assertTrue(asked.requiresApproval());
        long now = System.currentTimeMillis() + 1L;
        assertFalse("ASK 只写 pending，模型回填 ID 不得自行放行",
                store.consume(asked.approvalId(), first, now));

        // 人类签核后才有可消费 grant。
        store.grant(new ApprovalGrant(asked.approvalId(), first.tool(), first.fingerprint(),
                asked.expiresAtMillis(), 1));
        assertFalse("授权不得用于不同请求", store.consume(asked.approvalId(), second, now));
        assertTrue(store.consume(asked.approvalId(), first, now));
        assertFalse("一次性授权不得重放", store.consume(asked.approvalId(), first, now + 1L));
    }

    @Test
    public void approvedRetryCarriesConsumedApprovalIdOnDecision() {
        McpGovernanceConfig config = config(McpGovernanceConfig.BrowserWritePolicy.ASK, "alice");
        InMemoryApprovalStore store = new InMemoryApprovalStore();
        AgentGovernanceHarness harness = new DefaultAgentGovernanceHarness(
                config, new DefaultGovernancePolicy(config, store), store,
                GovernanceTestSupport.auditSink());
        ToolCallRequest first = writeRequest("approval-audit");

        GovernanceDecision asked = harness.decide(first);
        assertEquals("ASK", asked.action().name());
        assertFalse("没有人类签核时重发仍应被拒", harness.decide(first).permitsExecution());
        store.grant(new ApprovalGrant(asked.approvalId(), first.tool(), first.fingerprint(),
                asked.expiresAtMillis(), 1, "alice"));

        // 重发时必须保持业务参数不变（指纹绑定），只追加传输层审批字段。
        Map<String, String> retryAttributes = new java.util.LinkedHashMap<>(first.attributes());
        retryAttributes.put("_approvalId", asked.approvalId());
        ToolCallRequest retry = new ToolCallRequest(first.tool(), first.source(), first.risk(),
                first.sessionId(), first.principal(), retryAttributes, first.argumentDigests());
        GovernanceDecision approved = harness.decide(retry);

        assertTrue(approved.permitsExecution());
        assertEquals("审计靠 decision.approvalId 统计“审批使用”，审批后放行必须带上被消费的 ID",
                asked.approvalId(), approved.approvalId());
        assertEquals("签核人要随放行决策带出，审计才能记录谁批的",
                "alice", approved.approver());
        assertTrue(approved.reason().contains("signer=alice"));
    }

    @Test
    public void approvalIsConsumedOnlyAfterIntentAuditSucceeds() {
        McpGovernanceConfig config = config(McpGovernanceConfig.BrowserWritePolicy.ASK, "alice");
        InMemoryApprovalStore store = new InMemoryApprovalStore();
        AgentGovernanceHarness harness = new DefaultAgentGovernanceHarness(
                config, new DefaultGovernancePolicy(config, store), store,
                GovernanceTestSupport.auditSink());
        ToolCallRequest first = writeRequest("consume-timing");
        GovernanceDecision asked = harness.decide(first);
        store.grant(new ApprovalGrant(asked.approvalId(), first.tool(), first.fingerprint(),
                asked.expiresAtMillis(), 1, "alice"));
        Map<String, String> retryAttributes = new java.util.LinkedHashMap<>(first.attributes());
        retryAttributes.put("_approvalId", asked.approvalId());
        ToolCallRequest retry = new ToolCallRequest(first.tool(), first.source(), first.risk(),
                first.sessionId(), first.principal(), retryAttributes, first.argumentDigests());
        GovernanceDecision approved = harness.decide(retry);
        assertTrue(approved.permitsExecution());
        assertTrue("意图审计还没落盘，一次性授权不得先被烧掉",
                store.find(asked.approvalId(), System.currentTimeMillis()).isPresent());

        ToolCallAuditEvent intent = new ToolCallAuditEvent("intent-consume", System.currentTimeMillis(),
                "test-session", "test-user", retry.tool(), retry.source(), retry.risk(),
                approved.action(), approved.reason(), approved.approvalId(), false, "",
                0, 0, 0L, retry.fingerprint(), "",
                Map.of("auditphase", "intent", "callid", "consume-timing"));
        ((McpProtocol.IntentAuditCapable) harness).auditIntent(retry, approved, intent);

        assertFalse("审计成功后授权才被消费",
                store.find(asked.approvalId(), System.currentTimeMillis()).isPresent());
    }

    @Test
    public void approvalReplayAfterConsumeWritesPairedDenyResult() {
        McpGovernanceConfig config = config(McpGovernanceConfig.BrowserWritePolicy.ASK, "alice");
        InMemoryApprovalStore store = new InMemoryApprovalStore();
        GovernanceTestSupport.ListAuditSink sink = GovernanceTestSupport.auditSink();
        AgentGovernanceHarness harness = new DefaultAgentGovernanceHarness(
                config, new DefaultGovernancePolicy(config, store), store, sink);
        ToolCallRequest first = writeRequest("approval-replay");
        GovernanceDecision asked = harness.decide(first);
        store.grant(new ApprovalGrant(asked.approvalId(), first.tool(), first.fingerprint(),
                asked.expiresAtMillis(), 1, "alice"));
        Map<String, String> retryAttributes = new java.util.LinkedHashMap<>(first.attributes());
        retryAttributes.put("_approvalId", asked.approvalId());
        ToolCallRequest retry = new ToolCallRequest(first.tool(), first.source(), first.risk(),
                first.sessionId(), first.principal(), retryAttributes, first.argumentDigests());
        GovernanceDecision approved = harness.decide(retry);
        ToolCallAuditEvent intent = new ToolCallAuditEvent("intent-replay", System.currentTimeMillis(),
                "test-session", "test-user", retry.tool(), retry.source(), retry.risk(),
                approved.action(), approved.reason(), approved.approvalId(), false, "",
                0, 0, 0L, retry.fingerprint(), "",
                Map.of("auditphase", "intent", "callid", "approval-replay"));
        ((McpProtocol.IntentAuditCapable) harness).auditIntent(retry, approved, intent);

        ToolCallAuditEvent replayIntent = new ToolCallAuditEvent("intent-replay-2",
                System.currentTimeMillis(), "test-session", "test-user", retry.tool(),
                retry.source(), retry.risk(), approved.action(), approved.reason(),
                approved.approvalId(), false, "", 0, 0, 0L, retry.fingerprint(), "",
                Map.of("auditphase", "intent", "callid", "approval-replay"));
        try {
            ((McpProtocol.IntentAuditCapable) harness).auditIntent(retry, approved, replayIntent);
            fail("一次性授权重放必须被拒绝");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("no longer valid"));
        }

        List<ToolCallAuditEvent> events = sink.events();
        assertEquals("首次意图、重放意图、配对拒绝共三条", 3, events.size());
        ToolCallAuditEvent paired = events.get(2);
        assertEquals("授权失效必须落 DENY result，而不是留下无结论 intent",
                GovernanceAction.DENY, paired.decision());
        assertEquals("result", paired.metadata().get("auditphase"));
        assertEquals(intent.metadata().get("callid"), paired.metadata().get("callid"));
        assertTrue(paired.failureReason().contains("no longer valid"));
    }

    @Test
    public void approvalStorageFailureIsNotReportedAsInvalidGrant() {
        McpGovernanceConfig config = config(McpGovernanceConfig.BrowserWritePolicy.ASK, "alice");
        InMemoryApprovalStore backing = new InMemoryApprovalStore();
        AtomicReference<String> observedSigner = new AtomicReference<>();
        ApprovalStore unavailable = new ApprovalStore() {
            @Override
            public void put(ApprovalGrant grant) {
                backing.put(grant);
            }

            @Override
            public void putPending(ApprovalPending pending) {
                backing.putPending(pending);
            }

            @Override
            public Optional<ApprovalPending> findPending(String approvalId, long nowMillis) {
                return backing.findPending(approvalId, nowMillis);
            }

            @Override
            public void removePending(String approvalId) {
                backing.removePending(approvalId);
            }

            @Override
            public Optional<ApprovalGrant> find(String approvalId, long nowMillis) {
                return backing.find(approvalId, nowMillis);
            }

            @Override
            public boolean consume(String approvalId, ToolCallRequest request,
                                   String expectedSigner, long nowMillis) {
                observedSigner.set(expectedSigner);
                throw new ApprovalStore.UnavailableException("approval file is locked",
                        new IOException("disk full"));
            }
        };
        GovernanceTestSupport.ListAuditSink sink = GovernanceTestSupport.auditSink();
        AgentGovernanceHarness harness = new DefaultAgentGovernanceHarness(
                config, new DefaultGovernancePolicy(config, unavailable), unavailable, sink);
        ToolCallRequest first = writeRequest("approval-storage");
        GovernanceDecision asked = harness.decide(first);
        backing.grant(new ApprovalGrant(asked.approvalId(), first.tool(), first.fingerprint(),
                asked.expiresAtMillis(), 1, "alice"));
        Map<String, String> retryAttributes = new java.util.LinkedHashMap<>(first.attributes());
        retryAttributes.put("_approvalId", asked.approvalId());
        ToolCallRequest retry = new ToolCallRequest(first.tool(), first.source(), first.risk(),
                first.sessionId(), first.principal(), retryAttributes, first.argumentDigests());
        GovernanceDecision approved = harness.decide(retry);
        ToolCallAuditEvent intent = new ToolCallAuditEvent("intent-storage",
                System.currentTimeMillis(), "test-session", "test-user", retry.tool(),
                retry.source(), retry.risk(), approved.action(), approved.reason(),
                approved.approvalId(), false, "", 0, 0, 0L, retry.fingerprint(), "",
                Map.of("auditphase", "intent", "callid", "approval-storage"));

        try {
            ((McpProtocol.IntentAuditCapable) harness).auditIntent(retry, approved, intent);
            fail("审批存储不可用必须 fail-closed");
        } catch (IllegalStateException expected) {
            assertTrue("故障归因必须是存储不可用: " + expected.getMessage(),
                    expected.getMessage().contains("approvalStorageUnavailable"));
            assertFalse("不能把磁盘/锁故障说成授权失效: " + expected.getMessage(),
                    expected.getMessage().contains("no longer valid"));
        }
        assertEquals("alice", observedSigner.get());

        List<ToolCallAuditEvent> events = sink.events();
        assertEquals("意图与配对拒绝各一条", 2, events.size());
        ToolCallAuditEvent paired = events.get(1);
        assertEquals(GovernanceAction.DENY, paired.decision());
        assertEquals("true", paired.metadata().get("approvalStorageUnavailable"));
        assertTrue(paired.failureReason().contains("approvalStorageUnavailable"));
        assertTrue("存储故障时授权未被消费，保留可重试语义",
                backing.find(asked.approvalId(), System.currentTimeMillis()).isPresent());
    }

    @Test
    public void approvalPendingStorageFailureIsAuditedAsDeny() throws Exception {
        McpGovernanceConfig config = config(McpGovernanceConfig.BrowserWritePolicy.ASK, "alice");
        InMemoryApprovalStore backing = new InMemoryApprovalStore();
        ApprovalStore unavailable = new ApprovalStore() {
            @Override
            public void put(ApprovalGrant grant) {
                backing.put(grant);
            }

            @Override
            public void putPending(ApprovalPending pending) {
                throw new ApprovalStore.UnavailableException("approval file is locked",
                        new IOException("disk full"));
            }

            @Override
            public Optional<ApprovalPending> findPending(String approvalId, long nowMillis) {
                return backing.findPending(approvalId, nowMillis);
            }

            @Override
            public void removePending(String approvalId) {
                backing.removePending(approvalId);
            }

            @Override
            public Optional<ApprovalGrant> find(String approvalId, long nowMillis) {
                return backing.find(approvalId, nowMillis);
            }

            @Override
            public boolean consume(String approvalId, ToolCallRequest request,
                                   String expectedSigner, long nowMillis) {
                return backing.consume(approvalId, request, expectedSigner, nowMillis);
            }
        };
        GovernanceTestSupport.ListAuditSink sink = GovernanceTestSupport.auditSink();
        AgentGovernanceHarness harness = new DefaultAgentGovernanceHarness(config,
                new DefaultGovernancePolicy(config, unavailable), unavailable, sink);
        BrowserToolAdapter browser = new BrowserToolAdapter(new NoopHost());

        JsonNode frame = call(browserCall("perform_action", MAPPER.createObjectNode()
                        .put("action", "CLICK").put("target", "role=button;name=Submit")),
                new SkeletonToolAdapter(), browser, harness, GovernanceTestSupport.context());

        JsonNode payload = payload(frame);
        assertEquals("DENY", payload.path("decision").asText());
        assertTrue(payload.path("reason").asText().contains("approvalStorageUnavailable"));
        List<ToolCallAuditEvent> events = sink.events();
        assertEquals("存储故障也必须留下可复核的拒绝证据", 1, events.size());
        assertEquals(GovernanceAction.DENY, events.get(0).decision());
        assertTrue(events.get(0).failureReason().contains("approvalStorageUnavailable"));
    }

    @Test
    public void failedApprovalCompensationFailsClosedAndCountsRejectedWrite() {
        McpGovernanceConfig config = config(McpGovernanceConfig.BrowserWritePolicy.ASK, "alice");
        InMemoryApprovalStore store = new InMemoryApprovalStore();
        int[] writes = {0};
        int[] rejected = {0};
        AuditSink sink = new AuditSink() {
            @Override
            public void write(ToolCallAuditEvent event) {
                writes[0]++;
            }

            @Override
            public void writeSync(ToolCallAuditEvent event) throws IOException {
                writes[0]++;
                if (writes[0] == 3) {
                    rejected[0]++;
                    throw new IOException("disk full");
                }
            }

            @Override
            public long rejectedWrites() {
                return rejected[0];
            }
        };
        AgentGovernanceHarness harness = new DefaultAgentGovernanceHarness(
                config, new DefaultGovernancePolicy(config, store), store, sink);
        ToolCallRequest first = writeRequest("approval-compensation");
        GovernanceDecision asked = harness.decide(first);
        store.grant(new ApprovalGrant(asked.approvalId(), first.tool(), first.fingerprint(),
                asked.expiresAtMillis(), 1, "alice"));
        Map<String, String> retryAttributes = new java.util.LinkedHashMap<>(first.attributes());
        retryAttributes.put("_approvalId", asked.approvalId());
        ToolCallRequest retry = new ToolCallRequest(first.tool(), first.source(), first.risk(),
                first.sessionId(), first.principal(), retryAttributes, first.argumentDigests());
        GovernanceDecision approved = harness.decide(retry);
        ((McpProtocol.IntentAuditCapable) harness).auditIntent(retry, approved,
                intent("intent-first", approved, "approval-compensation"));

        try {
            ((McpProtocol.IntentAuditCapable) harness).auditIntent(retry, approved,
                    intent("intent-replay", approved, "approval-compensation"));
            fail("一次性授权重放必须被拒绝");
        } catch (IllegalStateException expected) {
            assertTrue("补偿写失败必须显式可诊断: " + expected.getMessage(),
                    expected.getMessage().contains("auditCompensationFailed"));
            assertEquals("补偿写失败计入 rejectedWrites，下一次调用即 fail-closed", 1, rejected[0]);
        }

        try {
            ((McpProtocol.IntentAuditCapable) harness).auditIntent(retry, approved,
                    intent("intent-after-gate", approved, "approval-compensation"));
            fail("补偿写失败后必须 sticky fail-closed");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("rejected"));
        }
        assertEquals("门禁后的调用不能再写审计", 3, writes[0]);
    }

    @Test
    public void grantSignerMustMatchTheConfiguredPrincipal() {
        McpGovernanceConfig config = config(McpGovernanceConfig.BrowserWritePolicy.ASK, "alice");
        InMemoryApprovalStore store = new InMemoryApprovalStore();
        AgentGovernanceHarness harness = new DefaultAgentGovernanceHarness(
                config, new DefaultGovernancePolicy(config, store), store,
                GovernanceTestSupport.auditSink());
        ToolCallRequest first = writeRequest("wrong-signer");
        GovernanceDecision asked = harness.decide(first);
        store.grant(new ApprovalGrant(asked.approvalId(), first.tool(), first.fingerprint(),
                asked.expiresAtMillis(), 1, "mallory"));
        Map<String, String> retryAttributes = new java.util.LinkedHashMap<>(first.attributes());
        retryAttributes.put("_approvalId", asked.approvalId());
        ToolCallRequest retry = new ToolCallRequest(first.tool(), first.source(), first.risk(),
                first.sessionId(), first.principal(), retryAttributes, first.argumentDigests());

        GovernanceDecision decision = harness.decide(retry);

        assertFalse("签名有效但签核人不是服务端 principal，不得放行", decision.permitsExecution());
        assertTrue(decision.reason().contains("configured principal"));
        assertTrue("签核人错误不能消费掉授权",
                store.find(asked.approvalId(), System.currentTimeMillis()).isPresent());
    }

    @Test
    public void nullPrincipalCannotBypassHighRiskPolicy() {
        McpGovernanceConfig config = config(McpGovernanceConfig.BrowserWritePolicy.ASK, "alice");
        InMemoryApprovalStore store = new InMemoryApprovalStore();
        DefaultGovernancePolicy policy = new DefaultGovernancePolicy(config, store);
        ToolCallRequest anonymous = new ToolCallRequest("perform_action", "browser-host",
                ToolRisk.HIGH, "test-session", null, Map.of("suffix", "anonymous"),
                Map.of("target", "digest-anonymous"));

        GovernanceDecision decision = policy.decide(anonymous, System.currentTimeMillis());

        assertEquals(GovernanceAction.DENY, decision.action());
        assertTrue(decision.reason().contains("identified principal"));
    }

    @Test
    public void inMemoryApprovalStoreSharesTheFileStorePendingInvariants() {
        InMemoryApprovalStore store = new InMemoryApprovalStore();
        ToolCallRequest first = writeRequest("in-memory-first");
        ToolCallRequest second = writeRequest("in-memory-second");
        long expiry = System.currentTimeMillis() + 60_000L;
        String id = "pending-in-memory";
        store.putPending(new ApprovalPending(id, first.tool(), first.fingerprint(), expiry));

        assertThrows(IllegalStateException.class, () -> store.putPending(
                new ApprovalPending(id, second.tool(), second.fingerprint(), expiry)));
        assertThrows(IllegalStateException.class, () -> store.grant(
                new ApprovalGrant(id, second.tool(), second.fingerprint(), expiry, 1, "alice")));
        store.grant(new ApprovalGrant(id, first.tool(), first.fingerprint(), expiry, 1, "alice"));

        assertFalse("三参兼容 consume 不得静默跳过签核人校验",
                store.consume(id, first, System.currentTimeMillis()));
        assertTrue(store.consume(id, first, "alice", System.currentTimeMillis()));
        assertTrue("消费后 pending 必须随 grant 一起失效",
                store.findPending(id, System.currentTimeMillis()).isEmpty());
    }

    @Test
    public void threeArgumentConsumeOnlySupportsUnsignedLegacyGrants() {
        InMemoryApprovalStore store = new InMemoryApprovalStore();
        ToolCallRequest request = writeRequest("legacy-unsigned");
        long now = System.currentTimeMillis();
        long expiry = now + 60_000L;

        store.grant(new ApprovalGrant("legacy", request.tool(), request.fingerprint(), expiry, 1));
        assertTrue("未签核的兼容授权仍可用三参消费", store.consume("legacy", request, now));

        store.grant(new ApprovalGrant("signed", request.tool(), request.fingerprint(), expiry, 1,
                "alice"));
        assertFalse("三参 consume 不得消费带签核人的授权", store.consume("signed", request, now));
        assertTrue("被错误入口拒绝不得烧掉授权", store.find("signed", now).isPresent());
        assertTrue("显式签核人的四参入口才可消费",
                store.consume("signed", request, "alice", now));
    }

    @Test
    public void concurrentIntentAuditsCannotExceedBudget() throws Exception {
        GovernanceTestSupport.ListAuditSink sink = GovernanceTestSupport.auditSink();
        AgentGovernanceHarness harness = GovernanceTestSupport.withBudget(sink,
                new GovernanceBudget(1, 1_000_000, 60_000L));
        ToolCallAuditEvent event = new ToolCallAuditEvent("budget-race", System.currentTimeMillis(),
                "test-session", "test-user", "verify_plan", "local-cli", ToolRisk.LOW,
                GovernanceAction.ALLOW, "allowed", null, false, "", 0, 0, 0L, "fp", "rf", Map.of());
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<Boolean>> futures = List.of(
                    pool.submit(() -> {
                        start.await();
                        try {
                            ((McpProtocol.IntentAuditCapable) harness).auditIntent(null, null, event);
                            return true;
                        } catch (IllegalStateException denied) {
                            return false;
                        }
                    }),
                    pool.submit(() -> {
                        start.await();
                        try {
                            ((McpProtocol.IntentAuditCapable) harness).auditIntent(null, null, event);
                            return true;
                        } catch (IllegalStateException denied) {
                            return false;
                        }
                    }));
            start.countDown();
            int admitted = 0;
            for (Future<Boolean> future : futures) {
                if (future.get(10, TimeUnit.SECONDS)) {
                    admitted++;
                }
            }
            assertEquals("并发审计认领只能放行一个执行额度", 1, admitted);
            assertEquals("被预算拒绝的线程不得写入意图审计", 1, sink.events().size());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    public void expiredApprovalGrantIsRejected() {
        InMemoryApprovalStore store = new InMemoryApprovalStore();
        ToolCallRequest request = writeRequest("expired");
        long now = System.currentTimeMillis();
        store.grant(new ApprovalGrant("expired-id", request.tool(), request.fingerprint(), now - 1L, 1));

        assertFalse(store.consume("expired-id", request, now));
    }

    @Test(expected = UnsupportedOperationException.class)
    public void bridgeCannotIssueConsumableGrantThroughInMemoryPut() {
        InMemoryApprovalStore store = new InMemoryApprovalStore();
        ToolCallRequest request = writeRequest("self-signed");
        store.put(new ApprovalGrant("self-signed", request.tool(), request.fingerprint(),
                System.currentTimeMillis() + 60_000L, 1));
    }

    @Test
    public void callBudgetExhaustionDenies() {
        AgentGovernanceHarness harness = GovernanceTestSupport.withBudget(
                GovernanceTestSupport.auditSink(), new GovernanceBudget(1, 1_000_000, 60_000L));
        ToolCallRequest request = new ToolCallRequest("verify_plan", "local-cli", ToolRisk.LOW,
                "test-session", "test-user", Map.of(), Map.of());

        //  只做决策/被拒/ASK 重试不占执行额度；真正进入执行时才认领预算。
        assertTrue(harness.decide(request).permitsExecution());
        assertTrue(harness.decide(request).permitsExecution());
        ((McpProtocol.IntentAuditCapable) harness).auditIntent(null, null,
                new ToolCallAuditEvent("budget-1", System.currentTimeMillis(),
                        "test-session", "test-user", "verify_plan", "local-cli", ToolRisk.LOW,
                        com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.GovernanceAction.ALLOW,
                        "allowed", null, false, "", 0, 0, 0L, "fp", "rf", Map.of()));
        assertFalse(harness.decide(request).permitsExecution());
    }

    @Test
    public void allowPolicyChangeIsAuditedOnceAtBootstrap() throws Exception {
        Path audit = Files.createTempFile("pw-policy-audit-", ".jsonl");
        try {
            McpGovernanceConfig config = new McpGovernanceConfig("s1", "alice",
                    GovernanceBudget.unlimited(), McpGovernanceConfig.BrowserWritePolicy.ALLOW,
                    120_000, audit);
            ByteArrayOutputStream err = new ByteArrayOutputStream();
            try (PrintStream errStream = new PrintStream(err, true, StandardCharsets.UTF_8)) {
                McpServerRuntime runtime = McpServerRuntime.bootstrap(config,
                        ApiToolAdapter.unavailable(), BrowserToolAdapter.unavailable(), errStream);
                runtime.close();
            }

            String content = Files.readString(audit, StandardCharsets.UTF_8);
            assertTrue("ALLOW 把审批关掉了，必须留下可复核的策略变更",
                    content.contains("browserWrite policy changed from <unset> to ALLOW"));
            assertTrue(err.toString(StandardCharsets.UTF_8).contains("policy audit recorded"));

            AuditSummary summary = AuditSummary.read(audit);
            assertEquals(1L, summary.controlEvents());
            assertEquals(Long.valueOf(1L), summary.decisions().get("POLICY_CHANGE"));
            assertEquals("控制面事件不能伪装成工具执行", 0L, summary.executed());
            assertEquals("控制面只进决策/主体，不进来源面",
                    Long.valueOf(0L), summary.sources().get("server-config"));

            try (PrintStream errStream = new PrintStream(new ByteArrayOutputStream(), true,
                    StandardCharsets.UTF_8)) {
                McpServerRuntime again = McpServerRuntime.bootstrap(config,
                        ApiToolAdapter.unavailable(), BrowserToolAdapter.unavailable(), errStream);
                again.close();
            }
            assertEquals("策略没变不得每次启动都记一条", 1L,
                    AuditSummary.read(audit).controlEvents());
        } finally {
            Files.deleteIfExists(audit);
            Files.deleteIfExists(GovernanceState.stateFile(audit));
            Files.deleteIfExists(audit.resolveSibling("audit.chain.key"));
        }
    }

    @Test
    public void loopbackSwitchIsWarnedAndRecordedInConfigSnapshot() throws Exception {
        Path audit = Files.createTempFile("pw-loopback-audit-", ".jsonl");
        String property = McpConfig.OUTBOUND_TEST_ALLOW_LOOPBACK_PROPERTY;
        String previous = System.getProperty(property);
        System.setProperty(property, "true");
        try {
            McpGovernanceConfig config = new McpGovernanceConfig("s-loop", "alice",
                    GovernanceBudget.unlimited(), McpGovernanceConfig.BrowserWritePolicy.ASK,
                    120_000, audit);
            ByteArrayOutputStream err = new ByteArrayOutputStream();
            try (PrintStream errStream = new PrintStream(err, true, StandardCharsets.UTF_8)) {
                McpServerRuntime runtime = McpServerRuntime.bootstrap(config,
                        ApiToolAdapter.unavailable(), BrowserToolAdapter.unavailable(), errStream);
                runtime.close();
            }

            String content = Files.readString(audit, StandardCharsets.UTF_8);
            assertTrue("快照必须包含测试用回环开关: " + content,
                    content.contains("outboundTestAllowLoopback=true"));
            assertTrue("metadata 也要显式留痕: " + content,
                    content.contains("\"outboundtestallowloopback\":\"true\""));
            String diagnostics = err.toString(StandardCharsets.UTF_8);
            assertTrue("启用降级必须在 stderr 告警: " + diagnostics,
                    diagnostics.contains("[mcp][warn]"));
            assertFalse("诊断前缀只能出现一次: " + diagnostics,
                    diagnostics.contains("[mcp][warn] [mcp][warn]"));
            assertTrue(diagnostics.contains(McpConfig.OUTBOUND_TEST_ALLOW_LOOPBACK_PROPERTY));
        } finally {
            if (previous == null) {
                System.clearProperty(property);
            } else {
                System.setProperty(property, previous);
            }
            Files.deleteIfExists(audit);
            Files.deleteIfExists(GovernanceState.stateFile(audit));
        }
    }

    @Test
    public void nonBrowserWriteGovernanceConfigChangesAreAuditedOnce() throws Exception {
        Path audit = Files.createTempFile("pw-config-audit-", ".jsonl");
        try {
            McpGovernanceConfig first = new McpGovernanceConfig("s3", "alice",
                    new GovernanceBudget(10, 1_000, 1_000),
                    McpGovernanceConfig.BrowserWritePolicy.ALLOW, 120_000, audit);
            try (PrintStream errStream = new PrintStream(new ByteArrayOutputStream(), true,
                    StandardCharsets.UTF_8)) {
                McpServerRuntime runtime = McpServerRuntime.bootstrap(first,
                        ApiToolAdapter.unavailable(), BrowserToolAdapter.unavailable(), errStream);
                runtime.close();
            }

            McpGovernanceConfig changed = new McpGovernanceConfig("s3", "bob",
                    new GovernanceBudget(20, 1_000, 1_000),
                    McpGovernanceConfig.BrowserWritePolicy.ALLOW, 120_000, audit);
            try (PrintStream errStream = new PrintStream(new ByteArrayOutputStream(), true,
                    StandardCharsets.UTF_8)) {
                McpServerRuntime runtime = McpServerRuntime.bootstrap(changed,
                        ApiToolAdapter.unavailable(), BrowserToolAdapter.unavailable(), errStream);
                runtime.close();
            }

            String content = Files.readString(audit, StandardCharsets.UTF_8);
            assertTrue("principal 变化必须留痕: " + content, content.contains("principal: alice -> bob"));
            assertTrue("预算变化必须留痕: " + content, content.contains("maxCallsPerSession: 10 -> 20"));
            assertTrue("WebMCP 工具面要进入快照: " + content, content.contains("webMcp="));
            assertEquals(2L, AuditSummary.read(audit).controlEvents());

            try (PrintStream errStream = new PrintStream(new ByteArrayOutputStream(), true,
                    StandardCharsets.UTF_8)) {
                McpServerRuntime again = McpServerRuntime.bootstrap(changed,
                        ApiToolAdapter.unavailable(), BrowserToolAdapter.unavailable(), errStream);
                again.close();
            }
            assertEquals("配置未变不得重复记审计", 2L, AuditSummary.read(audit).controlEvents());
        } finally {
            Files.deleteIfExists(audit);
            Files.deleteIfExists(GovernanceState.stateFile(audit));
        }
    }

    @Test
    public void forgedLegacyPolicyChangeCannotSuppressBootstrapAudit() throws Exception {
        Path audit = Files.createTempFile("pw-forged-policy-audit-", ".jsonl");
        try {
            Files.writeString(audit, "{\"eventId\":\"forged\",\"tool\":\"governance_policy_change\","
                    + "\"decision\":\"POLICY_CHANGE\",\"risk\":\"MEDIUM\",\"succeeded\":true,"
                    + "\"metadata\":{\"browserwritepolicy\":\"ALLOW\"}}\n", StandardCharsets.UTF_8);
            McpGovernanceConfig config = new McpGovernanceConfig("s2", "alice",
                    GovernanceBudget.unlimited(), McpGovernanceConfig.BrowserWritePolicy.ALLOW,
                    120_000, audit);

            try (PrintStream errStream = new PrintStream(new ByteArrayOutputStream(), true,
                    StandardCharsets.UTF_8)) {
                McpServerRuntime runtime = McpServerRuntime.bootstrap(config,
                        ApiToolAdapter.unavailable(), BrowserToolAdapter.unavailable(), errStream);
                runtime.close();
            }

            String content = Files.readString(audit, StandardCharsets.UTF_8);
            assertTrue("无链伪造行不能冒充既有策略状态",
                    content.contains("browserWrite policy changed from <unset> to ALLOW"));

            try (PrintStream errStream = new PrintStream(new ByteArrayOutputStream(), true,
                    StandardCharsets.UTF_8)) {
                McpServerRuntime again = McpServerRuntime.bootstrap(config,
                        ApiToolAdapter.unavailable(), BrowserToolAdapter.unavailable(), errStream);
                again.close();
            }
            assertEquals("真正的链记录仍应作为下一次启动的去重依据", 2L,
                    AuditSummary.read(audit).controlEvents());
        } finally {
            Files.deleteIfExists(audit);
            Files.deleteIfExists(GovernanceState.stateFile(audit));
        }
    }

    @Test
    public void startupReadsGovernanceStateWithoutReplayingAudit() throws Exception {
        Path audit = Files.createTempFile("pw-cold-start-audit-", ".jsonl");
        try {
            McpGovernanceConfig config = new McpGovernanceConfig("cold", "alice",
                    GovernanceBudget.unlimited(), McpGovernanceConfig.BrowserWritePolicy.ALLOW,
                    120_000, audit);
            try (PrintStream errStream = new PrintStream(new ByteArrayOutputStream(), true,
                    StandardCharsets.UTF_8)) {
                McpServerRuntime runtime = McpServerRuntime.bootstrap(config,
                        ApiToolAdapter.unavailable(), BrowserToolAdapter.unavailable(), errStream);
                runtime.close();
            }
            String firstBoot = Files.readString(audit, StandardCharsets.UTF_8);
            assertTrue("首次启动应写一条策略变更", firstBoot.contains("POLICY_CHANGE"));
            assertTrue("首次启动应落一份治理快照",
                    Files.isRegularFile(GovernanceState.stateFile(audit)));

            //  让审计链无法全量重放；冷启动若仍读审计，这里会重复写策略事件或直接失败。
            String corrupted = firstBoot
                    + "{\"eventId\":\"forged\",\"decision\":\"POLICY_CHANGE\"}\n";
            Files.writeString(audit, corrupted, StandardCharsets.UTF_8);
            try (PrintStream errStream = new PrintStream(new ByteArrayOutputStream(), true,
                    StandardCharsets.UTF_8)) {
                McpServerRuntime runtime = McpServerRuntime.bootstrap(config,
                        ApiToolAdapter.unavailable(), BrowserToolAdapter.unavailable(), errStream);
                runtime.close();
            }
            assertEquals("启动只读治理快照，不得重放审计或修改其链",
                    corrupted, Files.readString(audit, StandardCharsets.UTF_8));
        } finally {
            Files.deleteIfExists(audit);
            Files.deleteIfExists(GovernanceState.stateFile(audit));
        }
    }

    @Test
    public void auditRedactsSecrets() throws Exception {
        Path file = Files.createTempFile("pw-governance-audit-", ".jsonl");
        try {
            JsonlAuditSink sink = new JsonlAuditSink(file);
            sink.write(new ToolCallAuditEvent("evt", System.currentTimeMillis(),
                    "test-session", "test-user", "check", "local-cli", ToolRisk.MEDIUM,
                    com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.GovernanceAction.DENY,
                    "denied", null, false, "api_key=abc123", 0, 0, 0L, "fp", "rf",
                    Map.of("token", "secret-value")));

            String content = Files.readString(file);
            assertFalse(content.contains("abc123"));
            assertFalse(content.contains("secret-value"));
            assertTrue(content.contains("<redacted>"));
        } finally {
            Files.deleteIfExists(file);
        }
    }

    @Test
    public void auditRedactorKeepsDiagnosticMetadataValues() {
        assertEquals("alice", com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance
                .AuditRedactor.value("value", "alice"));
        assertEquals("bob", com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance
                .AuditRedactor.value("author", "bob"));
        assertEquals("<redacted>", com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance
                .AuditRedactor.value("authorization", "Bearer abc123"));
        assertEquals("<redacted>", com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance
                .AuditRedactor.value("apiKey", "abc123"));
    }

    @Test
    public void auditWriteFailureFailsClosed() {
        McpGovernanceConfig config = config(McpGovernanceConfig.BrowserWritePolicy.ALLOW);
        InMemoryApprovalStore approvals = new InMemoryApprovalStore();
        AgentGovernanceHarness harness = new DefaultAgentGovernanceHarness(config,
                new DefaultGovernancePolicy(config, approvals), approvals, new AuditSink() {
                    @Override
                    public void write(ToolCallAuditEvent event) throws IOException {
                        throw new IOException("disk full");
                    }
                });
        ToolCallAuditEvent event = new ToolCallAuditEvent("evt", System.currentTimeMillis(),
                "test-session", "test-user", "verify_plan", "local-cli", ToolRisk.LOW,
                com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.GovernanceAction.ALLOW,
                "allowed", null, true, "", 0, 0, 0L, "fp", "rf", Map.of());

        try {
            harness.audit(event);
            fail("audit failure must fail closed");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("fail-closed"));
        }
    }

    /** 生产装配经 AsyncAuditSink 时，意图审计也必须同步等待落盘并把失败传回调用方。 */
    @Test
    public void intentAuditThroughAsyncSinkFailsClosed() throws Exception {
        AtomicBoolean delegateReached = new AtomicBoolean();
        AuditSink failing = event -> {
            delegateReached.set(true);
            throw new IOException("disk full");
        };
        PrintStream err = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8);
        AsyncAuditSink async = new AsyncAuditSink(failing, 8, err, new McpMetrics());
        try {
            McpGovernanceConfig config = config(McpGovernanceConfig.BrowserWritePolicy.ALLOW);
            InMemoryApprovalStore approvals = new InMemoryApprovalStore();
            AgentGovernanceHarness harness = new DefaultAgentGovernanceHarness(config,
                    new DefaultGovernancePolicy(config, approvals), approvals, async);
            ToolCallAuditEvent event = new ToolCallAuditEvent("evt-intent", System.currentTimeMillis(),
                    "test-session", "test-user", "verify_plan", "local-cli", ToolRisk.LOW,
                    com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.GovernanceAction.ALLOW,
                    "allowed", null, false, "execution intent", 0, 0, 0L, "fp", "rf", Map.of());

            try {
                ((McpProtocol.IntentAuditCapable) harness).auditIntent(null, null, event);
                fail("intent audit through async sink must fail closed");
            } catch (IllegalStateException expected) {
                assertTrue(expected.getMessage().contains("intent audit"));
            }
            assertTrue("must reach the real sink before execution", delegateReached.get());
        } finally {
            async.close();
        }
    }

    /** 丢过事件之后不得继续放行；写失败的那次也不能占掉执行额度。 */
    @Test
    public void lostAuditEventBlocksFutureIntentAndRollsBackBudget() throws Exception {
        AuditSink failing = event -> {
            throw new IOException("disk full");
        };
        PrintStream err = new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8);
        AsyncAuditSink async = new AsyncAuditSink(failing, 8, err, new McpMetrics());
        try {
            McpGovernanceConfig config = new McpGovernanceConfig("s-loss", "alice",
                    new GovernanceBudget(1, 1_000_000, 60_000L),
                    McpGovernanceConfig.BrowserWritePolicy.ALLOW, 120_000, null);
            InMemoryApprovalStore approvals = new InMemoryApprovalStore();
            AgentGovernanceHarness harness = new DefaultAgentGovernanceHarness(config,
                    new DefaultGovernancePolicy(config, approvals), approvals, async);
            ToolCallAuditEvent event = new ToolCallAuditEvent("loss-1", System.currentTimeMillis(),
                    "test-session", "alice", "verify_plan", "local-cli", ToolRisk.LOW,
                    com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.GovernanceAction.ALLOW,
                    "allowed", null, false, "", 0, 0, 0L, "fp", "rf",
                    Map.of("auditphase", "intent", "callid", "loss-1"));
            try {
                ((McpProtocol.IntentAuditCapable) harness).auditIntent(null, null, event);
                fail("intent audit write failure must fail closed");
            } catch (IllegalStateException expected) {
                assertTrue(expected.getMessage().contains("intent audit"));
            }
            assertEquals("同步写失败是拒绝写入，不是事件从队列里丢失", 0L, async.lostEvents());
            assertEquals(1L, async.rejectedWrites());
            assertTrue("写审计失败的那次调用没有执行，必须退还预算",
                    harness.decide(writeRequest("budget-rollback")).permitsExecution());
            try {
                ((McpProtocol.IntentAuditCapable) harness).auditIntent(null, null, event);
                fail("已有审计缺口后不得继续放行");
            } catch (IllegalStateException expected) {
                assertTrue("错误必须点明缺口来源: " + expected.getMessage(),
                        expected.getMessage().contains("lost or rejected"));
            }
        } finally {
            async.close();
        }
    }

    /**
     * 指纹必须绑定原始字节：只有 token 不同、或差异落在脱敏截断长度之后的两次请求，
     * 不能算出同一个指纹——否则一次批准就覆盖了另一条请求。
     */
    @Test
    public void fingerprintBindsRawArgumentBytesNotTheRedactedText() throws Exception {
        McpGovernanceConfig config = config(McpGovernanceConfig.BrowserWritePolicy.ASK);
        InMemoryApprovalStore store = new InMemoryApprovalStore();
        AgentGovernanceHarness harness = new DefaultAgentGovernanceHarness(config,
                new DefaultGovernancePolicy(config, store), store, GovernanceTestSupport.auditSink());
        BrowserToolAdapter browser = new BrowserToolAdapter(new NoopHost());

        String first = fingerprintOf(harness, browser, "https://h/cb?token=AAA111");
        String second = fingerprintOf(harness, browser, "https://h/cb?token=BBB222");
        assertNotEquals("只有 token 不同的两次请求不得共用一个指纹", first, second);

        String prefix = "x".repeat(1200);
        String third = fingerprintOf(harness, browser, prefix + "A");
        String fourth = fingerprintOf(harness, browser, prefix + "B");
        assertNotEquals("差异落在脱敏截断长度之后时也必须参与绑定", third, fourth);
    }

    private static String fingerprintOf(AgentGovernanceHarness harness, BrowserToolAdapter browser,
                                        String target) throws Exception {
        JsonNode frame = call(browserCall("perform_action", MAPPER.createObjectNode()
                .put("action", "CLICK").put("target", target)),
                new SkeletonToolAdapter(), browser, harness, GovernanceTestSupport.context());
        String fingerprint = payload(frame).path("requestFingerprint").asText();
        assertEquals(64, fingerprint.length());
        return fingerprint;
    }

    private static McpGovernanceConfig config(McpGovernanceConfig.BrowserWritePolicy policy) {
        return config(policy, "test-user");
    }

    private static McpGovernanceConfig config(McpGovernanceConfig.BrowserWritePolicy policy,
                                              String principal) {
        return new McpGovernanceConfig("test-session", principal,
                GovernanceBudget.unlimited(), policy, 120_000, null);
    }

    private static ToolCallAuditEvent intent(String eventId, GovernanceDecision decision,
                                             String callId) {
        return new ToolCallAuditEvent(eventId, System.currentTimeMillis(),
                "test-session", "test-user", "perform_action", "browser-host", ToolRisk.HIGH,
                decision.action(), decision.reason(), decision.approvalId(), false, "",
                0, 0, 0L, "fp", "",
                Map.of("auditphase", "intent", "callid", callId));
    }

    private static ToolCallRequest writeRequest(String suffix) {
        return new ToolCallRequest("perform_action", "browser-host", ToolRisk.HIGH,
                "test-session", "test-user", Map.of("suffix", suffix),
                Map.of("target", "digest-" + suffix));
    }

    private static JsonNode analyzeRequest() {
        return browserCall("analyze_requirement", MAPPER.createObjectNode()
                .put("requirementText", "登录成功后展示欢迎文案"));
    }

    private static JsonNode browserCall(String name, JsonNode arguments) {
        ObjectNode params = MAPPER.createObjectNode();
        params.put("name", name);
        params.set("arguments", arguments);
        ObjectNode request = MAPPER.createObjectNode();
        request.put("jsonrpc", "2.0");
        request.put("id", 1);
        request.put("method", "tools/call");
        request.set("params", params);
        return request;
    }

    private static JsonNode call(JsonNode request, SkeletonToolAdapter adapter,
                                 AgentGovernanceHarness governance, GovernanceContext context) {
        return call(request, adapter, BrowserToolAdapter.unavailable(), governance, context);
    }

    private static JsonNode call(JsonNode request, SkeletonToolAdapter adapter,
                                 BrowserToolAdapter browser,
                                 AgentGovernanceHarness governance, GovernanceContext context) {
        JsonNode frame = McpProtocol.handle(request, adapter, browser, ApiToolAdapter.unavailable(),
                governance, context, null, new ProtocolLimiters());
        assertNotNull(frame);
        return frame;
    }

    private static JsonNode payload(JsonNode frame) throws Exception {
        JsonNode text = frame.at("/result/content/0/text");
        assertTrue(text.isTextual());
        return MAPPER.readTree(text.asText());
    }

    /** 在真正执行时抛异常，用于验证异常分支仍写审计。 */
    private static final class ThrowingHost implements BrowserToolHost {
        @Override
        public BrowserCommandChannel open(String url) {
            throw new IllegalStateException("boom");
        }

        @Override
        public void close(BrowserCommandChannel channel) {
        }

        @Override
        public PageObservationProvider observationProvider() {
            throw new IllegalStateException("boom");
        }

        @Override
        public StepVerificationResult runPlan(StepPlan plan, String targetUrl) {
            throw new IllegalStateException("boom");
        }

        @Override
        public void closeAll() {
        }
    }

    /** 不实现任何执行能力；若治理层漏拦截，测试会立即失败。 */
    private static final class NoopHost implements BrowserToolHost {
        @Override
        public BrowserCommandChannel open(String url) {
            throw new AssertionError("governance must reject before browser open");
        }

        @Override
        public void close(BrowserCommandChannel channel) {
        }

        @Override
        public PageObservationProvider observationProvider() {
            throw new AssertionError("governance must reject before observation");
        }

        @Override
        public StepVerificationResult runPlan(StepPlan plan, String targetUrl) {
            throw new AssertionError("governance must reject before runPlan");
        }

        @Override
        public void closeAll() {
        }
    }
}
