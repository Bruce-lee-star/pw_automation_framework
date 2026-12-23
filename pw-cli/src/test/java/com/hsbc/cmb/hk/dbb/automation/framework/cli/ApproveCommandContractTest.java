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
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.GovernanceAction;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.GovernanceBudget;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolCallAuditEvent;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.observation.PageObservation;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.observation.PageObservationProvider;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.ApiToolAdapter;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.BrowserToolAdapter;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.McpConfig;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.McpProtocol;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.ProtocolLimiters;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.SkeletonToolAdapter;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpProjectHome;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.AuditSink;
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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** {@code pw approve} 契约：pending 签核、签名绑定、指纹校验与桥侧消费。 */
public class ApproveCommandContractTest {

    private static final String SECRET = "0123456789abcdef".repeat(4);
    private static final String FINGERPRINT = "a".repeat(64);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private String previousSecret;
    private String previousAllowLoopback;

    @Before
    public void configureSigningSecret() {
        previousSecret = System.getProperty(FileApprovalStore.SIGNING_SECRET_PROPERTY);
        System.setProperty(FileApprovalStore.SIGNING_SECRET_PROPERTY, SECRET);
        //  本类用 http://localhost/ 做桥侧 E2E；回环放行仅限测试进程。
        previousAllowLoopback = System.getProperty(McpConfig.OUTBOUND_TEST_ALLOW_LOOPBACK_PROPERTY);
        System.setProperty(McpConfig.OUTBOUND_TEST_ALLOW_LOOPBACK_PROPERTY, "true");
    }

    @After
    public void restoreSigningSecret() {
        if (previousSecret == null) {
            System.clearProperty(FileApprovalStore.SIGNING_SECRET_PROPERTY);
        } else {
            System.setProperty(FileApprovalStore.SIGNING_SECRET_PROPERTY, previousSecret);
        }
        if (previousAllowLoopback == null) {
            System.clearProperty(McpConfig.OUTBOUND_TEST_ALLOW_LOOPBACK_PROPERTY);
        } else {
            System.setProperty(McpConfig.OUTBOUND_TEST_ALLOW_LOOPBACK_PROPERTY, previousAllowLoopback);
        }
    }

    @Test
    public void signsGrantIntoApprovalFile() throws Exception {
        Path file = file();

        Result result = run("approve", "--file", file.toString(), "--allow-manual",
                "--id", "approval-1", "--tool", "perform_action", "--fingerprint", FINGERPRINT);

        assertEquals(result.err, PwCli.EXIT_OK, result.exit);
        assertTrue(result.out.contains("已签核"));
        assertTrue("工具名必须展示，签核人要看清批准了什么", result.out.contains("perform_action"));
        assertEquals(1, store(file).list(System.currentTimeMillis()).size());
    }

    @Test
    public void grantIsRecordedInTheAuditChain() throws Exception {
        Path approval = file();
        Path auditFile = tmp.newFolder("audit-chain").toPath().resolve("mcp-audit.jsonl");
        String previousAudit = System.getProperty("pw.mcp.governance.auditFile");
        String previousApproval = System.getProperty("pw.mcp.governance.approvalFile");
        String previousPrincipal = System.getProperty("pw.mcp.governance.principal");
        try {
            System.setProperty("pw.mcp.governance.auditFile", auditFile.toString());
            System.setProperty("pw.mcp.governance.approvalFile", approval.toString());
            System.setProperty("pw.mcp.governance.principal", "e2e-user");

            Result result = run("approve", "--file", approval.toString(), "--allow-manual",
                    "--id", "approval-audit", "--tool", "perform_action", "--fingerprint", FINGERPRINT,
                    "--signer", "e2e-user");

            assertEquals(result.err, PwCli.EXIT_OK, result.exit);
            List<String> lines = Files.readAllLines(auditFile, StandardCharsets.UTF_8);
            assertEquals(1, lines.size());
            JsonNode event = MAPPER.readTree(lines.get(0));
            assertEquals("APPROVAL_GRANTED", event.get("decision").asText());
            assertEquals("approval-audit", event.get("approvalId").asText());
            assertEquals("e2e-user", event.get("principal").asText());
            assertEquals(FINGERPRINT, event.get("requestFingerprint").asText());
            assertEquals("approval-grant", event.get("metadata").get("auditphase").asText());
        } finally {
            restoreProperty("pw.mcp.governance.auditFile", previousAudit);
            restoreProperty("pw.mcp.governance.approvalFile", previousApproval);
            restoreProperty("pw.mcp.governance.principal", previousPrincipal);
        }
    }

    @Test
    public void grantAuditUsesBridgeConfiguredAuditDirectory() throws Exception {
        Path root = tmp.newFolder("project-root").toPath();
        Path home = tmp.newFolder("pw-home").toPath();
        Path approval = root.resolve("approvals.json");
        String previousRoot = System.getProperty("pw.root");
        String previousHome = System.getProperty("pw.home");
        String previousAudit = System.getProperty("pw.mcp.governance.auditFile");
        try {
            //  先改运行时目录，再解析配置路径，避免测试写到真实 ~/.pw。
            System.setProperty("pw.root", root.toString());
            System.setProperty("pw.home", home.toString());
            System.clearProperty("pw.mcp.governance.auditFile");

            Path configPath = McpProjectHome.configFile(root);
            Path configDir = Objects.requireNonNull(configPath.getParent(), "config directory");
            Files.createDirectories(configDir);
            Files.writeString(configPath, """
                    {"schemaVersion":1,"version":"1.0.1","checksum":"",
                     "audit":{"dir":"custom-audit"},
                     "approval":{"dir":"approvals","requiredFor":["write"],"mode":"ide-runtime"}}
                    """, StandardCharsets.UTF_8);
            Path auditFile = configDir.resolve("custom-audit")
                    .resolve(McpGovernanceConfig.DEFAULT_AUDIT_FILE_NAME);

            Result result = run("approve", "--file", approval.toString(), "--allow-manual",
                    "--id", "approval-config-audit", "--tool", "perform_action",
                    "--fingerprint", FINGERPRINT, "--signer", "e2e-user");

            assertEquals(result.err, PwCli.EXIT_OK, result.exit);
            assertTrue("签发审计必须写进桥配置指定的目录: " + auditFile, Files.isRegularFile(auditFile));
            JsonNode event = MAPPER.readTree(Files.readString(auditFile, StandardCharsets.UTF_8)
                    .lines().filter(line -> !line.isBlank()).findFirst().orElseThrow());
            assertEquals("approval-config-audit", event.get("approvalId").asText());
        } finally {
            restoreProperty("pw.root", previousRoot);
            restoreProperty("pw.home", previousHome);
            restoreProperty("pw.mcp.governance.auditFile", previousAudit);
        }
    }

    @Test
    public void auditFailureRevokesTheGrant() throws Exception {
        Path approval = file();
        Path auditDirectory = tmp.newFolder("audit-is-a-directory").toPath();

        Result result = run("approve", "--file", approval.toString(), "--allow-manual",
                "--id", "approval-rollback", "--tool", "perform_action", "--fingerprint", FINGERPRINT,
                "--audit-file", auditDirectory.toString());

        assertEquals(PwCli.EXIT_FAILED, result.exit);
        assertTrue("必须说明授权已撤销: " + result.err, result.err.contains("revoked"));
        assertEquals("审计失败后不得留下可用授权",
                0, store(approval).list(System.currentTimeMillis()).size());
    }

    private static void restoreProperty(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }

    @Test
    public void manualApprovalRequiresExplicitOptIn() {
        Result result = run("approve", "--file", file().toString(),
                "--id", "approval-1", "--tool", "perform_action", "--fingerprint", FINGERPRINT);

        assertEquals(PwCli.EXIT_USAGE, result.exit);
        assertTrue(result.err.contains("manual approval is disabled by default"));
        assertTrue(result.err.contains("--allow-manual"));
    }

    @Test
    public void manualApprovalWarnsThatGrantMayBeRejected() {
        Result result = run("approve", "--file", file().toString(), "--allow-manual",
                "--id", "approval-1", "--tool", "perform_action", "--fingerprint", FINGERPRINT,
                "--signer", "someone-else");

        assertEquals(result.err, PwCli.EXIT_OK, result.exit);
        assertTrue("手工签核必须提示身份不绑定风险",
                result.err.contains("not bound to a server-side pending principal"));
        assertTrue(result.err.contains("the grant is rejected"));
        assertTrue("要给出安全替代路径", result.err.contains("--pending"));
    }

    @Test
    public void missingBindingArgumentsIsUsageError() {
        Result result = run("approve", "--file", file().toString(), "--allow-manual", "--id", "approval-1");

        assertEquals(PwCli.EXIT_USAGE, result.exit);
        assertTrue(result.err.contains("--tool"));
    }

    @Test
    public void missingApprovalFileFailsClosed() {
        Result result = run("approve", "--allow-manual", "--id", "approval-1",
                "--tool", "perform_action", "--fingerprint", FINGERPRINT);

        assertEquals("未配置审批文件时拒绝签核，不写到桥不读的地方",
                PwCli.EXIT_INPUT, result.exit);
        assertTrue(result.err.contains("no approval file configured"));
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
    public void listShowsPendingWithSummaryAndSignoffHint() throws Exception {
        Path file = file();
        long expiresAt = System.currentTimeMillis() + 60_000L;
        store(file).putPending(new com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ApprovalPending(
                "pending-1", "perform_action", FINGERPRINT, expiresAt,
                "action=CLICK; target=role=button;name=Submit", "e2e-user"));

        Result result = run("approve", "--file", file.toString(), "--list");

        assertEquals(result.err, PwCli.EXIT_OK, result.exit);
        assertTrue("待签核项必须能被列出，人才不必盲签", result.out.contains("pending-1"));
        assertTrue("参数摘要要展示出来", result.out.contains("action=CLICK"));
        assertTrue("要直接给出签核命令",
                result.out.contains("pw approve --pending pending-1"));
        assertTrue("要展示 pending 绑定的服务端 principal", result.out.contains("绑定主体：e2e-user"));
        assertTrue("要提示签核人默认取绑定主体", result.out.contains("签核人默认取绑定主体"));
        assertTrue("列示不得消费 pending",
                store(file).findPending("pending-1", System.currentTimeMillis()).isPresent());
    }

    @Test
    public void invalidFingerprintIsRejected() {
        Result result = run("approve", "--file", file().toString(), "--allow-manual",
                "--id", "approval-1", "--tool", "perform_action", "--fingerprint", "abc123");

        assertEquals(PwCli.EXIT_USAGE, result.exit);
        assertTrue(result.err.contains("64 位十六进制"));
    }

    @Test
    public void pendingCanBeSignedWithoutManualFingerprint() throws Exception {
        Path file = file();
        store(file).putPending(new com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ApprovalPending(
                "pending-1", "perform_action", FINGERPRINT,
                System.currentTimeMillis() + 1_800_000L, "", "e2e-user"));

        Result result = run("approve", "--file", file.toString(), "--pending", "pending-1");

        assertEquals(result.err, PwCli.EXIT_OK, result.exit);
        assertTrue(result.out.contains(FINGERPRINT));
        assertTrue(result.out.contains("e2e-user"));
        assertTrue(store(file).findPending("pending-1", System.currentTimeMillis()).isEmpty());
    }

    @Test
    public void pendingWithoutBoundPrincipalIsRejectedByCli() throws Exception {
        Path file = file();
        store(file).putPending(new com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ApprovalPending(
                "pending-legacy", "perform_action", FINGERPRINT,
                System.currentTimeMillis() + 1_800_000L, "", ""));

        Result result = run("approve", "--file", file.toString(), "--pending", "pending-legacy",
                "--signer", "mallory");

        assertEquals(PwCli.EXIT_FAILED, result.exit);
        assertTrue("无 principal 绑定的 pending 必须显式拒绝", result.err.contains("no bound governance"));
        assertTrue("拒绝后不得留下授权",
                store(file).list(System.currentTimeMillis()).isEmpty());
        assertTrue("pending 仍保留",
                store(file).findPending("pending-legacy", System.currentTimeMillis()).isPresent());
    }

    /**
     * 待签核窗口快到期时，默认授权有效期装不下 → 必须报错，不得悄悄截短。
     *
     * <p>静默截短会让人以为"批了 5 分钟"，实际只剩几秒：模型重试必然失败，
     * 而审批记录看不出任何异常。</p>
     */
    @Test
    public void ttlBeyondRemainingPendingWindowIsRejectedWithAnActionableMessage() throws Exception {
        Path file = file();
        long remaining = 30_000L;
        store(file).putPending(new com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ApprovalPending(
                "pending-1", "perform_action", FINGERPRINT, System.currentTimeMillis() + remaining));

        Result result = run("approve", "--file", file.toString(), "--pending", "pending-1");

        assertEquals(result.err, PwCli.EXIT_FAILED, result.exit);
        assertTrue("要说明超了多少", result.err.contains("300000"));
        assertTrue("要说明还剩多少", result.err.contains("remaining"));
        assertTrue("要给出下一步", result.err.contains("--ttl"));
        assertTrue("不得留下可消费授权", store(file).list(System.currentTimeMillis()).isEmpty());
        assertTrue("失败后 pending 仍在，人可以改小 --ttl 再签",
                store(file).findPending("pending-1", System.currentTimeMillis()).isPresent());
    }

    /** 签核后授权必须活满请求的 TTL：到期时刻 = 签核时刻 + 请求 TTL。 */
    @Test
    public void signedGrantLivesForTheFullRequestedTtl() throws Exception {
        Path file = file();
        store(file).putPending(new com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ApprovalPending(
                "pending-1", "perform_action", FINGERPRINT,
                System.currentTimeMillis() + 1_800_000L, "", "e2e-user"));

        Result result = run("approve", "--file", file.toString(), "--pending", "pending-1",
                "--ttl", "600000");

        assertEquals(result.err, PwCli.EXIT_OK, result.exit);
        ApprovalGrant grant = store(file).find("pending-1", System.currentTimeMillis()).orElseThrow();
        long life = grant.expiresAtMillis() - System.currentTimeMillis();
        assertTrue("授权必须活满 10 分钟（600000 ms），实际只剩 " + life + " ms",
                life > 600_000L - 5_000L && life <= 600_000L);
    }

    @Test
    public void askCanBeSignedByCliAndConsumedByBridge() throws Exception {
        Path file = file();
        String session = "e2e-session";
        String principal = "alice@corp.example";
        McpGovernanceConfig config = new McpGovernanceConfig(session, principal,
                GovernanceBudget.unlimited(), McpGovernanceConfig.BrowserWritePolicy.ASK,
                McpGovernanceConfig.DEFAULT_PENDING_TTL_MILLIS, null, file, SECRET);
        FileApprovalStore approvals = store(file);
        AtomicInteger executions = new AtomicInteger();
        RecordingAuditSink audit = new RecordingAuditSink();
        BrowserToolAdapter browser = new BrowserToolAdapter(new CountingHost(executions));
        DefaultAgentGovernanceHarness harness = new DefaultAgentGovernanceHarness(config,
                new DefaultGovernancePolicy(config, approvals), approvals, audit);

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

        assertEquals("pending 必须携带服务端 principal，CLI 才能按绑定身份签核", principal,
                store(file).findPendingAnyState(approvalId).orElseThrow().principal());
        Result signed = run("approve", "--file", file.toString(), "--pending", approvalId);
        assertEquals(signed.err, PwCli.EXIT_OK, signed.exit);
        assertTrue(signed.out.contains(fingerprint));
        assertTrue("签核人要展示出来", signed.out.contains(principal));
        assertEquals("未传 --signer 时签核人取 pending 绑定的 principal", principal,
                store(file).find(approvalId, System.currentTimeMillis()).orElseThrow().signer());

        JsonNode approved = protocolCall("perform_action", action, approvalId,
                browser, harness, session, principal);
        assertFalse("人类签核后应放行", approved.at("/result/isError").asBoolean());
        assertEquals("动作只执行一次", 1, executions.get());

        ToolCallAuditEvent approvedEvent = audit.events().stream()
                .filter(event -> approvalId.equals(event.approvalId()))
                .filter(event -> event.decision() == GovernanceAction.ALLOW)
                .findFirst().orElseThrow();
        assertEquals("审计要能回答“谁批的”，而不是只有一句 approved",
                principal, approvedEvent.metadata().get("approver"));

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
                ApiToolAdapter.unavailable(), harness, new GovernanceContext(session, principal),
                null, new ProtocolLimiters());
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

    /** 测试专用审计 sink：不写磁盘，但保留事件以便断言签核人。 */
    private static final class RecordingAuditSink implements AuditSink {
        private final List<ToolCallAuditEvent> events = new ArrayList<>();

        @Override
        public void write(ToolCallAuditEvent event) {
            events.add(event);
        }

        @Override
        public void close() {
        }

        List<ToolCallAuditEvent> events() {
            return List.copyOf(events);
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
