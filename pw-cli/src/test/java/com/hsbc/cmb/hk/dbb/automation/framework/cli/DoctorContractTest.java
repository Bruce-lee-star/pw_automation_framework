package com.hsbc.cmb.hk.dbb.automation.framework.cli;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.GovernanceAction;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolCallAuditEvent;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolRisk;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.McpConfig;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.JsonlAuditSink;
import com.hsbc.cmb.hk.dbb.automation.framework.web.agent.WebMcpLaunchOptions;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * {@code pw doctor} 的判定契约：什么算阻塞、什么只提醒、退出码怎么给。
 *
 * <p>判定层只读 {@link DoctorFacts}，所以这里用构造数据覆盖每种缺陷，不依赖真实环境：
 * 若某个分支只能在"刚好缺依赖的机器"上验证，它实际上永远不会被验证。</p>
 *
 * <p>两级语义是本命令唯一的对外承诺：<b>阻塞</b>→退出码 4，<b>提醒</b>→退出码 0。
 * 把提醒也算失败会让只想 {@code pw run} 的人天天面对红灯，把阻塞降级成提醒则会让 CI 假绿。</p>
 */
public class DoctorContractTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    public void healthyEnvironmentExitsZero() {
        Result result = report(readyFacts().build(), false);

        assertEquals(0, result.exit);
        assertTrue(result.out.contains("0 项阻塞，0 项提醒"));
        assertFalse("健康环境不应出现阻塞文案", result.out.contains("[BLOCKER]"));
    }

    @Test
    public void jsonExposesReadyFlagAndPerCheckLevels() throws Exception {
        Result result = report(readyFacts().build(), true);

        assertEquals(0, result.exit);
        JsonNode json = MAPPER.readTree(result.out);
        assertTrue(json.get("ready").asBoolean());
        assertEquals(0, json.get("blockers").asInt());
        assertEquals(0, json.get("warnings").asInt());
        assertEquals(14, json.get("checks").size());
        boolean chainKeyChecked = false;
        boolean chainAnchorChecked = false;
        boolean auditGapChecked = false;
        for (JsonNode check : json.get("checks")) {
            assertTrue("每项检查都必须带 name", check.hasNonNull("name"));
            assertTrue("每项检查都必须带 detail", check.hasNonNull("detail"));
            assertEquals("OK", check.get("level").asText());
            if ("审计链密钥".equals(check.get("name").asText())) {
                chainKeyChecked = true;
            }
            if ("审计链锚点".equals(check.get("name").asText())) {
                chainAnchorChecked = true;
            }
            if ("审计缺口".equals(check.get("name").asText())) {
                auditGapChecked = true;
            }
        }
        assertTrue("doctor 必须检查链密钥位置与权限", chainKeyChecked);
        assertTrue("doctor 必须检查链锚点位置", chainAnchorChecked);
        assertTrue("doctor 必须检查 intent/result 配对缺口", auditGapChecked);
    }

    @Test
    public void missingLibraryBlocksWithEnvironmentExit() throws Exception {
        Result result = report(readyFacts().lib(false, 0, List.of()).build(), true);

        assertEquals(PwCli.EXIT_ENVIRONMENT, result.exit);
        JsonNode json = MAPPER.readTree(result.out);
        assertFalse(json.get("ready").asBoolean());
        assertEquals(1, json.get("blockers").asInt());
        assertTrue("阻塞项必须指出缺什么",
                firstBlocker(json).contains("pw-cli"));
    }

    @Test
    public void missingModuleJarBlocks() {
        Result result = report(readyFacts().lib(true, 47, List.of("pw-codegen")).build(), false);

        assertEquals(PwCli.EXIT_ENVIRONMENT, result.exit);
        assertTrue(result.out.contains("pw-codegen"));
        assertTrue(result.out.contains("install.cmd"));
    }

    @Test
    public void jdkBelow21Blocks() {
        Result result = report(readyFacts().jdk(17, "17.0.9").build(), false);

        assertEquals(PwCli.EXIT_ENVIRONMENT, result.exit);
        assertTrue(result.out.contains("JDK 21+"));
    }

    @Test
    public void unconfiguredOriginsIsWarningOnly() {
        DoctorFacts facts = readyFacts().origins(List.of()).build();

        assertEquals(PwCli.EXIT_OK, report(facts, false).exit);
        assertEquals(DoctorCommand.Level.WARN, levelOf(facts, "MCP 来源白名单"));
        assertTrue("提醒要说明影响范围，否则用户会当成噪音",
                detailOf(facts, "MCP 来源白名单").contains("pw run"));
    }

    @Test
    public void testOnlyLoopbackSwitchIsWarningOnly() {
        DoctorFacts facts = readyFacts().outboundTestAllowLoopback(true).build();

        assertEquals(PwCli.EXIT_OK, report(facts, false).exit);
        assertEquals(DoctorCommand.Level.WARN, levelOf(facts, "出站回环开关"));
        assertTrue(detailOf(facts, "出站回环开关").contains("生产 MCP 配置严禁设置"));
    }

    @Test
    public void loopbackSwitchUsesSameProcessAndBridgeORAsMcpDoctor() {
        String property = McpConfig.OUTBOUND_TEST_ALLOW_LOOPBACK_PROPERTY;
        String previous = System.getProperty(property);
        try {
            System.clearProperty(property);
            assertFalse(DoctorFacts.outboundTestAllowLoopback(Map.of()));
            assertTrue("桥脚本里的开关不能被忽略",
                    DoctorFacts.outboundTestAllowLoopback(Map.of(property, "true")));

            System.setProperty(property, "true");
            assertTrue("进程里的开关不能被桥配置覆盖成关",
                    DoctorFacts.outboundTestAllowLoopback(Map.of(property, "false")));
        } finally {
            if (previous == null) {
                System.clearProperty(property);
            } else {
                System.setProperty(property, previous);
            }
        }
    }

    @Test
    public void unconfiguredChannelIsWarningOnly() {
        DoctorFacts facts = readyFacts()
                .channel("", null, "将使用 Playwright 自带 Chromium", null)
                .build();

        assertEquals(PwCli.EXIT_OK, report(facts, false).exit);
        assertEquals(DoctorCommand.Level.WARN, levelOf(facts, "浏览器渠道"));
        assertTrue(detailOf(facts, "浏览器渠道").startsWith("未指定"));
    }

    @Test
    public void missingConfiguredExecutableBlocks() {
        DoctorFacts facts = readyFacts()
                .channel("chrome", "配置文件", null, "可执行文件不存在：C:\\nope\\chrome.exe")
                .build();

        assertEquals(PwCli.EXIT_ENVIRONMENT, report(facts, false).exit);
        assertEquals(DoctorCommand.Level.BLOCKER, levelOf(facts, "浏览器渠道"));
    }

    @Test
    public void unconfiguredBrowserHostIsWarningOnly() {
        DoctorFacts facts = readyFacts().browserHost(false, "", null).build();

        assertEquals(PwCli.EXIT_OK, report(facts, false).exit);
        assertEquals(DoctorCommand.Level.WARN, levelOf(facts, "浏览器宿主"));
    }

    @Test
    public void unresolvableBrowserHostBlocks() {
        DoctorFacts facts = readyFacts()
                .browserHost(true, "com.example.Missing", "类无法加载：com.example.Missing")
                .build();

        assertEquals(PwCli.EXIT_ENVIRONMENT, report(facts, false).exit);
        assertEquals(DoctorCommand.Level.BLOCKER, levelOf(facts, "浏览器宿主"));
    }

    @Test
    public void unparsableGovernanceBlocks() {
        DoctorFacts facts = readyFacts()
                .governance("治理配置无法解析：IllegalArgumentException", "ASK", null, null, null)
                .build();

        assertEquals(PwCli.EXIT_ENVIRONMENT, report(facts, false).exit);
        assertEquals(DoctorCommand.Level.BLOCKER, levelOf(facts, "治理配置"));
    }

    @Test
    public void unwritableAuditDirectoryBlocks() {
        DoctorFacts facts = readyFacts()
                .governance(null, "ASK", Path.of("unwritable", "audit.jsonl").toAbsolutePath(),
                        "审计目录不可写：Z:\\", null)
                .build();

        assertEquals(PwCli.EXIT_ENVIRONMENT, report(facts, false).exit);
        assertEquals(DoctorCommand.Level.BLOCKER, levelOf(facts, "审计文件"));
    }

    @Test
    public void pendingAuditDirectoryIsWarningOnly() {
        DoctorFacts facts = readyFacts()
                .governance(null, "ASK", Path.of("target", "audit.jsonl").toAbsolutePath(),
                        null, "审计目录尚不存在，首次运行桥时创建")
                .build();

        assertEquals(PwCli.EXIT_OK, report(facts, false).exit);
        assertEquals(DoctorCommand.Level.WARN, levelOf(facts, "审计文件"));
        assertTrue(detailOf(facts, "审计文件").contains("首次运行"));
    }

    @Test
    public void absentAuditFileIsWarningOnly() {
        DoctorFacts facts = readyFacts().governance(null, "ASK", null, null, null).build();

        assertEquals(PwCli.EXIT_OK, report(facts, false).exit);
        assertEquals(DoctorCommand.Level.WARN, levelOf(facts, "审计文件"));
        assertTrue(detailOf(facts, "审计文件").contains("pw audit"));
    }

    @Test
    public void absentBridgeScriptIsWarningOnlyAndPointsToSetup() {
        DoctorFacts facts = readyFacts()
                .mcpScript(Path.of("mcp-server.cmd").toAbsolutePath(), false)
                .build();

        assertEquals(PwCli.EXIT_OK, report(facts, false).exit);
        assertEquals(DoctorCommand.Level.WARN, levelOf(facts, "IDE 桥脚本"));
        assertTrue(detailOf(facts, "IDE 桥脚本").contains("pw setup"));
    }

    @Test
    public void pageNlsReportsLanguageFilesAndKeyCount() {
        DoctorFacts facts = readyFacts().pageNls(new DoctorFacts.PageNlsFacts("mcp-server.cmd",
                List.of(Path.of("requirements").resolve("nls")), "zh-HK",
                List.of("en-US", "zh-CN", "zh-HK"),
                List.of("NLS_footer.json", "NLS_idv_logon.json", "reset.json"),
                355, 0, null, null)).build();

        assertEquals(DoctorCommand.Level.OK, levelOf(facts, "页面文案"));
        String detail = detailOf(facts, "页面文案");
        assertTrue(detail, detail.contains("zh-HK"));
        assertTrue("必须给出键数，否则无法判断表是不是空的", detail.contains("355 键"));
        assertTrue(detail, detail.contains("reset.json"));
        assertTrue(detail, detail.contains("en-US, zh-CN, zh-HK"));
    }

    @Test
    public void pageNlsWithMissingDirectoryIsWarningNotBlocker() {
        DoctorFacts facts = readyFacts().pageNls(new DoctorFacts.PageNlsFacts("mcp-server.cmd",
                List.of(Path.of("requirements").resolve("nls")), "", List.of(), List.of(), 0, 0,
                "directory not found: D:\\biz\\requirements\\nls", null)).build();

        Result result = report(facts, false);
        assertEquals("业务表缺失不影响 pw run，不能算阻塞", PwCli.EXIT_OK, result.exit);
        assertEquals(DoctorCommand.Level.WARN, levelOf(facts, "页面文案"));
        assertTrue(detailOf(facts, "页面文案").contains("directory not found"));
    }

    @Test
    public void pageNlsProblemPreservesAvailableCountsAndFilter() {
        DoctorFacts facts = readyFacts().pageNls(new DoctorFacts.PageNlsFacts("mcp-server.cmd",
                List.of(Path.of("requirements").resolve("nls"), Path.of("src/test/resources/nls")),
                "zh-HK", List.of("en-US", "zh-HK"),
                List.of("NLS_footer.json", "NLS_reset.json"), 355, 0,
                "directory not found: D:\\biz\\requirements\\nls", "reset")).build();

        assertEquals(DoctorCommand.Level.WARN, levelOf(facts, "页面文案"));
        String detail = detailOf(facts, "页面文案");
        assertTrue(detail, detail.contains("355 键"));
        assertTrue(detail, detail.contains("NLS_footer.json"));
        assertTrue(detail, detail.contains("zh-HK"));
        assertTrue(detail, detail.contains("directory not found"));
        assertTrue(detail, detail.contains("文件筛选=reset"));
        assertFalse("有可用键时不得误报桥降级为 available:false", detail.contains("available:false"));
    }

    @Test
    public void inspectUsesFilterFromGeneratedBridgeScript() throws IOException {
        Path root = Files.createTempDirectory("pw-doctor-nls-filter");
        Path nlsDir = Files.createDirectories(root.resolve("nls"));
        Files.writeString(nlsDir.resolve("NLS_reset.json"),
                "{\"en-US\":{\"reset_password\":\"Reset\"}}", StandardCharsets.UTF_8);
        Files.writeString(nlsDir.resolve("NLS_profile.json"),
                "{\"en-US\":{\"profile_name\":\"Profile\"}}", StandardCharsets.UTF_8);
        String script = SetupCommand.renderScript(SetupCommand.Shell.CMD,
                root.resolve("lib"), "doctor-test", SetupCommand.DEFAULT_BROWSER_HOST,
                List.of("codegen"), root.resolve("logs/mcp-audit.jsonl"),
                root.resolve("logs/mcp-approvals.json"), root.resolve("approval.key"),
                List.of(nlsDir), "reset", "en-US", false);
        Files.writeString(root.resolve(SetupCommand.SCRIPT_NAME), script, StandardCharsets.UTF_8);

        DoctorFacts facts = DoctorFacts.inspect(root);

        assertEquals(1, facts.pageNls().keys());
        assertEquals("reset", facts.pageNls().filter());
        assertTrue(detailOf(facts, "页面文案").contains("文件筛选=reset"));
    }

    @Test
    public void inspectReadsPosixBridgeScriptProperties() throws IOException {
        Path root = Files.createTempDirectory("pw-doctor-posix-script");
        Path key = root.resolve("approval.key");
        Files.writeString(key, "0123456789abcdef".repeat(4) + "\n", StandardCharsets.UTF_8);
        String principal = "o'hara";
        String script = SetupCommand.renderScript(SetupCommand.Shell.SH, root.resolve("lib"), principal,
                SetupCommand.DEFAULT_BROWSER_HOST, List.of("codegen"), root.resolve("logs/audit.jsonl"),
                root.resolve("logs/approvals.json"), key, List.of(), "en-US", true);
        Path scriptPath = root.resolve(SetupCommand.POSIX_SCRIPT_NAME);
        Files.writeString(scriptPath, script, StandardCharsets.UTF_8);

        DoctorFacts facts = DoctorFacts.inspect(root);

        assertEquals("POSIX 脚本必须被识别为配置来源", SetupCommand.POSIX_SCRIPT_NAME, facts.bridgeSource());
        assertTrue("POSIX 脚本里的 WebMCP 开关不能被当成未开启", facts.webMcpEnabled());
        assertNull(facts.governanceProblem());
        Map<String, String> properties = BridgeScript.read(scriptPath);
        assertNotNull(properties);
        assertEquals("POSIX 单引号转义必须还原", principal,
                properties.get(SetupCommand.PRINCIPAL_PROPERTY));
        assertTrue("true".equalsIgnoreCase(
                properties.get(WebMcpLaunchOptions.ENABLED_PROPERTY)));
    }

    @Test
    public void unconfiguredPageNlsStaysQuietInsteadOfWarning() {
        DoctorFacts facts = readyFacts().pageNls(new DoctorFacts.PageNlsFacts("当前进程",
                List.of(), "", List.of(), List.of(), 0, 0, null, null)).build();

        assertEquals(DoctorCommand.Level.OK, levelOf(facts, "页面文案"));
        assertTrue(detailOf(facts, "页面文案").contains("available:false"));
    }

    @Test
    public void pageNlsConflictsAreSurfacedAsWarnings() {
        DoctorFacts facts = readyFacts().pageNls(new DoctorFacts.PageNlsFacts("mcp-server.cmd",
                List.of(Path.of("requirements").resolve("nls")), "zh-CN",
                List.of("zh-CN"), List.of("a.json", "b.json"), 12, 2, null, null)).build();

        assertEquals(DoctorCommand.Level.WARN, levelOf(facts, "页面文案"));
        assertTrue(detailOf(facts, "页面文案").contains("2 处同键不同值"));
    }

    @Test
    public void doctorReportsIntentWithoutResultAsAuditGap() throws Exception {
        Path audit = Files.createTempFile("pw-doctor-audit-gap-", ".jsonl");
        JsonlAuditSink sink = new JsonlAuditSink(audit);
        try {
            sink.write(auditEvent("gap-intent", "intent", "gap-1", false));
            DoctorFacts facts = readyFacts().governance(null, "ASK", audit, null, null).build();

            assertEquals(DoctorCommand.Level.WARN, levelOf(facts, "审计缺口"));
            assertTrue(detailOf(facts, "审计缺口").contains("unknownOutcome"));
        } finally {
            sink.close();
            Files.deleteIfExists(audit);
        }
    }

    @Test
    public void doctorAcceptsPairedIntentAndResult() throws Exception {
        Path audit = Files.createTempFile("pw-doctor-audit-paired-", ".jsonl");
        JsonlAuditSink sink = new JsonlAuditSink(audit);
        try {
            sink.write(auditEvent("paired-intent", "intent", "paired-1", false));
            sink.write(auditEvent("paired-result", "result", "paired-1", true));
            DoctorFacts facts = readyFacts().governance(null, "ASK", audit, null, null).build();

            assertEquals(DoctorCommand.Level.OK, levelOf(facts, "审计缺口"));
            assertTrue(detailOf(facts, "审计缺口").contains("callId"));
        } finally {
            sink.close();
            Files.deleteIfExists(audit);
        }
    }

    private static ToolCallAuditEvent auditEvent(String eventId, String phase, String callId,
                                                 boolean succeeded) {
        return new ToolCallAuditEvent(eventId, System.currentTimeMillis(), "session", "user",
                "check", "local-cli", ToolRisk.MEDIUM, GovernanceAction.ALLOW, "allowed",
                null, succeeded, "", 0, 0, 0L, "fp", "rf",
                Map.of("auditphase", phase, "callid", callId));
    }

    @Test
    public void anyBlockerWinsOverWarnings() {
        Result result = report(readyFacts()
                .lib(false, 0, List.of())
                .origins(List.of())
                .mcpScript(Path.of("mcp-server.cmd"), false)
                .build(), true);

        assertEquals(PwCli.EXIT_ENVIRONMENT, result.exit);
    }

    private static DoctorFacts.Builder readyFacts() {
        return DoctorFacts.builder();
    }

    private static DoctorCommand.Level levelOf(DoctorFacts facts, String name) {
        return DoctorCommand.evaluate(facts).stream()
                .filter(check -> check.name().equals(name))
                .findFirst()
                .orElseThrow(() -> new AssertionError("没有名为 " + name + " 的检查项"))
                .level();
    }

    private static String detailOf(DoctorFacts facts, String name) {
        return DoctorCommand.evaluate(facts).stream()
                .filter(check -> check.name().equals(name))
                .findFirst()
                .orElseThrow(() -> new AssertionError("没有名为 " + name + " 的检查项"))
                .detail();
    }

    private static String firstBlocker(JsonNode json) {
        for (JsonNode check : json.get("checks")) {
            if ("BLOCKER".equals(check.get("level").asText())) {
                return check.get("detail").asText();
            }
        }
        throw new AssertionError("JSON 里没有 BLOCKER 项");
    }

    private static Result report(DoctorFacts facts, boolean json) {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        int exit;
        try (PrintStream out = new PrintStream(buffer, true, StandardCharsets.UTF_8)) {
            exit = DoctorCommand.report(facts, json, out);
        }
        return new Result(exit, buffer.toString(StandardCharsets.UTF_8));
    }

    private static final class Result {
        private final int exit;
        private final String out;

        Result(int exit, String out) {
            this.exit = exit;
            this.out = out;
        }
    }
}
