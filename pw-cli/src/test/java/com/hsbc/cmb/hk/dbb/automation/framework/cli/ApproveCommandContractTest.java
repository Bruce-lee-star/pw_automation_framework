package com.hsbc.cmb.hk.dbb.automation.framework.cli;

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
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ApprovalGrant;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.GovernanceBudget;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.observation.PageObservation;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.observation.PageObservationProvider;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.BrowserToolAdapter;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.McpProtocol;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.SkeletonToolAdapter;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.DefaultAgentGovernanceHarness;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.DefaultGovernancePolicy;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.FileApprovalStore;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.GovernanceContext;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.McpGovernanceConfig;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** {@code pw approve} 契约：pending 签核、签名绑定、指纹校验与桥侧消费。 */
public class ApproveCommandContractTest {

    private static final String SECRET = "e2e-signing-key";
    private static final String FINGERPRINT = "a".repeat(64);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private String previousSecret;

    @Before
    public void configureSigningSecret() {
        previousSecret = System.getProperty(FileApprovalStore.SIGNING_SECRET_PROPERTY);
        System.setProperty(FileApprovalStore.SIGNING_SECRET_PROPERTY, SECRET);
    }

    @After
    public void restoreSigningSecret() {
        if (previousSecret == null) {
            System.clearProperty(FileApprovalStore.SIGNING_SECRET_PROPERTY);
        } else {
            System.setProperty(FileApprovalStore.SIGNING_SECRET_PROPERTY, previousSecret);
        }
    }

    @Test
    public void signsGrantIntoApprovalFile() throws Exception {
        Path file = file();

        Result result = run("approve", "--file", file.toString(),
                "--id", "approval-1", "--tool", "perform_action", "--fingerprint", FINGERPRINT);

        assertEquals(result.err, PwCli.EXIT_OK, result.exit);
        assertTrue(result.out.contains("已签核"));
        assertTrue("工具名必须展示，签核人要看清批准了什么", result.out.contains("perform_action"));
        assertEquals(1, store(file).list(System.currentTimeMillis()).size());
    }

    @Test
    public void missingBindingArgumentsIsUsageError() {
        Result result = run("approve", "--file", file().toString(), "--id", "approval-1");

        assertEquals(PwCli.EXIT_USAGE, result.exit);
        assertTrue(result.err.contains("--tool"));
    }

    @Test
    public void missingApprovalFileFailsClosed() {
        Result result = run("approve", "--id", "approval-1", "--tool", "perform_action",
                "--fingerprint", FINGERPRINT);

        assertEquals("未配置审批文件时拒绝签核，不写到桥不读的地方",
                PwCli.EXIT_INPUT, result.exit);
        assertTrue(result.err.contains("未指定审批文件"));
    }

    @Test
    public void listShowsActiveGrantsWithoutConsuming() throws Exception {
        Path file = file();
        FileApprovalStore store = store(file);
        store.grant(new ApprovalGrant("g1", "perform_action", FINGERPRINT,
                System.currentTimeMillis() + 60_000L, 1));

        Result result = run("approve", "--file", file.toString(), "--list");

        assertEquals(result.err, PwCli.EXIT_OK, result.exit);
        assertTrue(result.out.contains("g1"));
        assertTrue(result.out.contains("perform_action"));
        assertFalse("列示不得消费授权", store.list(System.currentTimeMillis()).isEmpty());
    }

    @Test
    public void invalidFingerprintIsRejected() {
        Result result = run("approve", "--file", file().toString(), "--id", "approval-1",
                "--tool", "perform_action", "--fingerprint", "abc123");

        assertEquals(PwCli.EXIT_USAGE, result.exit);
        assertTrue(result.err.contains("64 位十六进制"));
    }

    @Test
    public void pendingCanBeSignedWithoutManualFingerprint() throws Exception {
        Path file = file();
        store(file).putPending(new com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ApprovalPending(
                "pending-1", "perform_action", FINGERPRINT, System.currentTimeMillis() + 60_000L));

        Result result = run("approve", "--file", file.toString(), "--pending", "pending-1");

        assertEquals(result.err, PwCli.EXIT_OK, result.exit);
        assertTrue(result.out.contains(FINGERPRINT));
        assertTrue(store(file).findPending("pending-1", System.currentTimeMillis()).isEmpty());
    }

    @Test
    public void askCanBeSignedByCliAndConsumedByBridge() throws Exception {
        Path file = file();
        String session = "e2e-session";
        String principal = "e2e-user";
        McpGovernanceConfig config = new McpGovernanceConfig(session, principal,
                GovernanceBudget.unlimited(), McpGovernanceConfig.BrowserWritePolicy.ASK,
                120_000, null, file, SECRET);
        FileApprovalStore approvals = store(file);
        AtomicInteger executions = new AtomicInteger();
        BrowserToolAdapter browser = new BrowserToolAdapter(new CountingHost(executions));
        DefaultAgentGovernanceHarness harness = new DefaultAgentGovernanceHarness(config,
                new DefaultGovernancePolicy(config, approvals), approvals,
                GovernanceTestAuditSink.INSTANCE);

        JsonNode opened = protocolCall("open_page", MAPPER.createObjectNode().put("url", "http://localhost/"),
                null, browser, harness, session, principal);
        assertFalse("open_page 是 MEDIUM 风险，应在策略内放行", opened.at("/result/isError").asBoolean());

        ObjectNode action = MAPPER.createObjectNode();
        action.put("action", "CLICK");
        action.put("target", "role=button;name=Submit");
        JsonNode asked = protocolCall("perform_action", action, null,
                browser, harness, session, principal);
        JsonNode askPayload = payload(asked);
        assertEquals("ASK", askPayload.path("decision").asText());
        String approvalId = askPayload.path("approvalId").asText();
        String fingerprint = askPayload.path("requestFingerprint").asText();
        assertEquals(64, fingerprint.length());
        assertTrue(askPayload.path("approvalCli").asText().contains(approvalId));
        assertEquals("没有人类签核不得执行动作", 0, executions.get());

        Result signed = run("approve", "--file", file.toString(), "--pending", approvalId);
        assertEquals(signed.err, PwCli.EXIT_OK, signed.exit);
        assertTrue(signed.out.contains(fingerprint));

        JsonNode approved = protocolCall("perform_action", action, approvalId,
                browser, harness, session, principal);
        assertFalse("人类签核后应放行", approved.at("/result/isError").asBoolean());
        assertEquals("动作只执行一次", 1, executions.get());

        JsonNode replay = protocolCall("perform_action", action, approvalId,
                browser, harness, session, principal);
        assertEquals("ASK", payload(replay).path("decision").asText());
        assertEquals("一次性授权不得重放", 1, executions.get());
    }

    private Path file() {
        return tmp.getRoot().toPath().resolve("approvals.json");
    }

    private static FileApprovalStore store(Path file) {
        return new FileApprovalStore(file, SECRET);
    }

    private static Result run(String... args) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int exit;
        try (PrintStream outStream = new PrintStream(out, true, StandardCharsets.UTF_8);
             PrintStream errStream = new PrintStream(err, true, StandardCharsets.UTF_8)) {
            exit = PwCli.run(args, outStream, errStream);
        }
        return new Result(exit, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }

    private static JsonNode protocolCall(String tool, JsonNode arguments, String approvalId,
                                         BrowserToolAdapter browser,
                                         DefaultAgentGovernanceHarness harness,
                                         String session, String principal) throws Exception {
        ObjectNode params = MAPPER.createObjectNode();
        params.put("name", tool);
        params.set("arguments", arguments);
        if (approvalId != null) {
            params.putObject("approval").put("id", approvalId);
        }
        ObjectNode request = MAPPER.createObjectNode();
        request.put("jsonrpc", "2.0");
        request.put("id", 1);
        request.put("method", "tools/call");
        request.set("params", params);
        JsonNode frame = McpProtocol.handle(request, new SkeletonToolAdapter(), browser,
                harness, new GovernanceContext(session, principal));
        assertTrue("tools/call 必须有响应帧", frame != null);
        return frame;
    }

    private static JsonNode payload(JsonNode frame) throws Exception {
        JsonNode text = frame.at("/result/content/0/text");
        assertTrue(text.isTextual());
        return MAPPER.readTree(text.asText());
    }

    private record Result(int exit, String out, String err) {
    }

    /** 测试专用审计 sink：不写磁盘，但保留 fail-closed 语义。 */
    private enum GovernanceTestAuditSink implements com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.AuditSink {
        INSTANCE;

        @Override
        public void write(com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolCallAuditEvent event) {
        }

        @Override
        public void close() {
        }
    }

    /** 只执行命令计数的浏览器宿主，避免 E2E 依赖真实浏览器。 */
    private static final class CountingHost implements BrowserToolHost {
        private final AtomicInteger executions;
        private final CountingChannel channel;

        private CountingHost(AtomicInteger executions) {
            this.executions = executions;
            this.channel = new CountingChannel(executions);
        }

        @Override
        public BrowserCommandChannel open(String url) {
            return channel;
        }

        @Override
        public void close(BrowserCommandChannel channel) {
        }

        @Override
        public PageObservationProvider observationProvider() {
            return pageRef -> new PageObservation(pageRef, pageRef, List.of(), "test");
        }

        @Override
        public StepVerificationResult runPlan(StepPlan plan, String targetUrl) {
            throw new UnsupportedOperationException("not used by this test");
        }

        @Override
        public void closeAll() {
        }
    }

    private static final class CountingChannel implements BrowserCommandChannel {
        private final AtomicInteger executions;

        private CountingChannel(AtomicInteger executions) {
            this.executions = executions;
        }

        @Override
        public Snapshot snapshot() {
            return new Snapshot("page", List.of());
        }

        @Override
        public CommandResult execute(Command command) {
            executions.incrementAndGet();
            return CommandResult.ok(new Snapshot("page", List.of()));
        }
    }
}
