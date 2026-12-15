package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance;

import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * 配置矩阵：策略 × 审批文件 × 签名密钥。
 *
 * <p>每种组合都要满足两件事：桥能起得来（{@code fromEnvironment} 不抛），doctor 的判定与之一致
 * （{@code validateBridgeScript} 不抛）。此前 DENY/ALLOW + 审批文件会崩在"缺签名密钥"上，
 * 而 doctor 判绿——矩阵里缺一条用例，这个洞就能一直活着。</p>
 */
public class McpGovernanceConfigMatrixTest {

    private static final String PRINCIPAL = "pw.mcp.governance.principal";
    private static final String POLICY = "pw.mcp.governance.browserWrite";
    private static final String APPROVAL_FILE = "pw.mcp.governance.approvalFile";
    private static final String SIGNING_KEY = FileApprovalStore.SIGNING_SECRET_PROPERTY;
    private static final String SIGNING_KEY_FILE = FileApprovalStore.SIGNING_KEY_FILE_PROPERTY;

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    private Path approvalFile;
    private Path keyFile;
    private String previousHome;

    @Before
    public void isolateRuntime() throws IOException {
        //  默认密钥文件落在 ~/.pw/approval.key：把它指到临时目录，"没有密钥"才是确定的。
        previousHome = System.getProperty("pw.home");
        System.setProperty("pw.home", folder.newFolder("pw-home").toString());
        approvalFile = folder.newFolder("approvals").toPath().resolve("mcp-approvals.json");
        keyFile = folder.newFolder("keys").toPath().resolve("approval.key");
    }

    @After
    public void restoreRuntime() {
        if (previousHome == null) {
            System.clearProperty("pw.home");
        } else {
            System.setProperty("pw.home", previousHome);
        }
        //  这两个是每个用例自己 set 的；留在进程里会影响"没配置时"的用例。
        System.clearProperty(PRINCIPAL);
        System.clearProperty(POLICY);
        System.clearProperty(McpGovernanceConfig.AUDIT_CHAIN_KEY_FILE_PROPERTY);
    }

    @Test
    public void legacyAuditChainKeyInAuditDirGetsExplicitMigrationHint() throws Exception {
        Path auditDir = folder.newFolder("legacy-audit").toPath();
        Path auditFile = auditDir.resolve("mcp-audit.jsonl");
        Files.createFile(auditFile);
        Files.write(auditDir.resolve(McpGovernanceConfig.AUDIT_CHAIN_KEY_NAME), new byte[] {1, 2, 3});
        System.clearProperty(McpGovernanceConfig.AUDIT_CHAIN_KEY_FILE_PROPERTY);

        String hint = McpGovernanceConfig.auditChainKeyMigrationHint(auditFile);

        assertNotNull("旧版同目录密钥必须给出提示，而不是让链失败看起来像篡改", hint);
        assertTrue(hint.contains("-D" + McpGovernanceConfig.AUDIT_CHAIN_KEY_FILE_PROPERTY + "="));
        assertTrue(hint.contains(McpGovernanceConfig.AUDIT_CHAIN_KEY_NAME));
        assertNull("没有旧密钥时不应提示", McpGovernanceConfig.auditChainKeyMigrationHint(
                folder.newFolder("fresh-audit").toPath().resolve("mcp-audit.jsonl")));
    }

    @Test
    public void askWithFileAndKeyStarts() throws Exception {
        apply("ASK", approvalFile, "secret-key");

        McpGovernanceConfig config = McpGovernanceConfig.fromEnvironment();

        assertEquals(McpGovernanceConfig.BrowserWritePolicy.ASK, config.browserWritePolicy());
        assertEquals("secret-key", config.approvalSigningKey());
        assertTrue(config.approvalFile() != null);
    }

    @Test
    public void askWithoutFileIsRejectedWithAnActionableMessage() throws Exception {
        assumeNoEnvironmentOverride();
        apply("ASK", null, "secret-key");

        try {
            McpGovernanceConfig.fromEnvironment();
            fail("ASK 缺审批文件必须拒绝启动");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("approvalFile"));
            assertTrue("提示要说下一步做什么", expected.getMessage().contains("pw setup"));
        }
    }

    @Test
    public void askWithFileButWithoutKeyIsRejected() throws Exception {
        assumeNoEnvironmentOverride();
        apply("ASK", approvalFile, null);

        try {
            McpGovernanceConfig.fromEnvironment();
            fail("ASK 有审批文件却没有签名密钥必须拒绝启动");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("approval signing key"));
        }
    }

    @Test
    public void denyWithApprovalFileStartsWithoutSigningKey() throws Exception {
        apply("DENY", approvalFile, null);

        McpGovernanceConfig config = McpGovernanceConfig.fromEnvironment();

        assertEquals(McpGovernanceConfig.BrowserWritePolicy.DENY, config.browserWritePolicy());
        assertTrue("审批文件只留档，仍应被记录", config.approvalFile() != null);
        assertNull("DENY 档不需要签名密钥，也不得因此起不来", config.approvalSigningKey());
    }

    @Test
    public void allowWithApprovalFileStartsWithoutSigningKey() throws Exception {
        apply("ALLOW", approvalFile, null);

        McpGovernanceConfig config = McpGovernanceConfig.fromEnvironment();

        assertEquals(McpGovernanceConfig.BrowserWritePolicy.ALLOW, config.browserWritePolicy());
        assertNull(config.approvalSigningKey());
    }

    @Test
    public void denyWithoutApprovalFileStarts() throws Exception {
        assumeNoEnvironmentOverride();
        apply("DENY", null, null);

        McpGovernanceConfig config = McpGovernanceConfig.fromEnvironment();

        assertNull(config.approvalFile());
        assertNull(config.approvalSigningKey());
    }

    /**
     * doctor 的判定必须与"桥能不能起"一致：同一组值，两边要么都通过、要么都拒绝。
     */
    @Test
    public void doctorVerdictMatchesWhetherTheBridgeCanStart() throws Exception {
        assumeNoEnvironmentOverride();
        for (String policy : new String[]{"ASK", "DENY", "ALLOW"}) {
            for (boolean withFile : new boolean[]{false, true}) {
                for (boolean withKey : new boolean[]{false, true}) {
                    apply(policy, withFile ? approvalFile : null, withKey ? "secret-key" : null);
                    Map<String, String> script = scriptProperties(policy, withFile, withKey);
                    boolean starts = starts();
                    boolean doctorOk = doctorOk(script);
                    assertEquals("策略 " + policy + " / file=" + withFile + " / key=" + withKey
                            + "：doctor 与桥的启动结论必须一致", starts, doctorOk);
                }
            }
        }
    }

    @Test
    public void doctorRejectsAskScriptWithoutApprovalFile() throws Exception {
        Map<String, String> script = new HashMap<>();
        script.put(PRINCIPAL, "probe");
        script.put(POLICY, "ASK");

        try {
            McpGovernanceConfig.validateBridgeScript(script);
            fail("ASK 脚本没有审批文件时 doctor 必须报问题");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("approvalFile"));
        }
    }

    @Test
    public void doctorRejectsAskScriptWithoutSigningKey() throws Exception {
        Map<String, String> script = new HashMap<>();
        script.put(PRINCIPAL, "probe");
        script.put(POLICY, "ASK");
        script.put(APPROVAL_FILE, approvalFile.toString());

        try {
            McpGovernanceConfig.validateBridgeScript(script);
            fail("ASK 脚本缺签名密钥时 doctor 必须报问题");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("approval signing key"));
        }
    }

    @Test
    public void doctorAcceptsAskScriptWithKeyFile() throws Exception {
        Files.writeString(keyFile, "secret-key", java.nio.charset.StandardCharsets.UTF_8);
        Map<String, String> script = new HashMap<>();
        script.put(PRINCIPAL, "probe");
        script.put(POLICY, "ASK");
        script.put(APPROVAL_FILE, approvalFile.toString());
        script.put(SIGNING_KEY_FILE, keyFile.toString());

        McpGovernanceConfig.validateBridgeScript(script);
    }

    @Test
    public void doctorAcceptsDenyScriptWithApprovalFileButNoKey() throws Exception {
        Map<String, String> script = new HashMap<>();
        script.put(PRINCIPAL, "probe");
        script.put(POLICY, "DENY");
        script.put(APPROVAL_FILE, approvalFile.toString());

        McpGovernanceConfig.validateBridgeScript(script);
    }

    private Map<String, String> scriptProperties(String policy, boolean withFile, boolean withKey) {
        Map<String, String> script = new HashMap<>();
        script.put(PRINCIPAL, "probe");
        script.put(POLICY, policy);
        if (withFile) {
            script.put(APPROVAL_FILE, approvalFile.toString());
        }
        if (withKey) {
            script.put(SIGNING_KEY, "secret-key");
        }
        return script;
    }

    private boolean starts() {
        try {
            McpGovernanceConfig.fromEnvironment();
            return true;
        } catch (IllegalArgumentException expected) {
            return false;
        }
    }

    private boolean doctorOk(Map<String, String> script) {
        try {
            McpGovernanceConfig.validateBridgeScript(script);
            return true;
        } catch (IllegalArgumentException expected) {
            return false;
        }
    }

    /**
     * 没配 principal 时落 OS 登录名：与 {@code pw setup} 写进桥脚本的默认值同源，
     * 不让桥因为"没填这一项"就起不来；审计里的主体也因此与 IDE 桥脚本对得上。
     */
    @Test
    public void principalFallsBackToTheOsUserWhenNothingIsConfigured() {
        Assume.assumeTrue(System.getenv("PW_MCP_GOVERNANCE_PRINCIPAL") == null);
        String user = System.getProperty("user.name");
        String expectedPrincipal = user == null || user.isBlank() ? null : user.trim();
        Assume.assumeTrue(expectedPrincipal != null);
        apply("DENY", null, null);
        System.clearProperty(PRINCIPAL);

        McpGovernanceConfig config = McpGovernanceConfig.fromEnvironment();

        assertEquals(expectedPrincipal, config.principal());
    }

    @Test
    public void reusedApprovalKeyIsTightenedAndMalformedKeyIsRegenerated() throws Exception {
        Path file = folder.newFolder("approval-keys").toPath().resolve("approval.key");
        Files.writeString(file, "a".repeat(64), StandardCharsets.UTF_8);

        assertEquals("reused", McpApprovalKeys.ensure(file));
        if (Files.getFileStore(file).supportsFileAttributeView("posix")) {
            assertEquals("rw-------", java.nio.file.attribute.PosixFilePermissions.toString(
                    Files.getPosixFilePermissions(file)));
        }

        Files.writeString(file, "short-key", StandardCharsets.UTF_8);
        assertEquals("created", McpApprovalKeys.ensure(file));
        String generated = Files.readString(file, StandardCharsets.UTF_8).trim();
        assertEquals(64, generated.length());
        assertTrue(generated, generated.matches("[0-9a-f]{64}"));
    }

    @Test
    public void governanceStateRoundTripsNullPolicyChange() throws Exception {
        Path audit = folder.newFolder("null-policy-state").toPath().resolve("mcp-audit.jsonl");
        GovernanceState.write(audit, "snapshot", null);

        GovernanceState.State state = GovernanceState.read(audit);
        assertNotNull(state);
        assertEquals("", state.policyChange());
    }

    private void apply(String policy, Path file, String signingKey) {
        System.setProperty(PRINCIPAL, "probe");
        System.setProperty(POLICY, policy);
        setOrClear(APPROVAL_FILE, file == null ? null : file.toString());
        setOrClear(SIGNING_KEY, signingKey);
        setOrClear(SIGNING_KEY_FILE, null);
    }

    private static void setOrClear(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }

    /** 环境里若已配置同名变量，"缺配置"的用例就不再确定，跳过而不是假装通过。 */
    private void assumeNoEnvironmentOverride() {
        Assume.assumeTrue(System.getenv("PW_MCP_GOVERNANCE_APPROVAL_FILE") == null);
        Assume.assumeTrue(System.getenv("PW_MCP_GOVERNANCE_APPROVAL_SIGNING_KEY") == null);
        Assume.assumeTrue(System.getenv("PW_MCP_GOVERNANCE_BROWSER_WRITE") == null);
    }
}
