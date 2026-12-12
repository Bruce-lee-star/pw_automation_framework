package com.hsbc.cmb.hk.dbb.automation.framework.cli;

import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.PageNls;
import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/**
 * {@code pw setup} 的契约：白名单拒绝、脚本内容完整、目标冲突退出 2、{@code --force} 才覆盖。
 *
 * <p>生成的 {@code .cmd} 会被拼进批处理命令行，因此这里的重点是"不合规的值必须被拒"，
 * 而不是"不合规的值被转义得还能用"：转义规则随 cmd.exe 的解析细节变化，白名单不变。</p>
 */
public class SetupCommandContractTest {

    private static final Path ROOT = Path.of("build", "pw").toAbsolutePath();

    /** 假的用户级运行时目录：脚本里应原样出现这个路径，与工程根无关。 */
    private static final Path LIB = ROOT.resolve("pw-home").resolve("lib");

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    private String previousHome;

    /**
     * 把 {@code ~/.pw} 指到临时目录：{@code pw setup} 会在这里生成审批密钥，
     * 测试不能把密钥写进开发机的真实用户目录。
     */
    @Before
    public void isolateRuntimeHome() throws IOException {
        previousHome = System.getProperty("pw.home");
        System.setProperty("pw.home", folder.newFolder("pw-home").toString());
    }

    @After
    public void restoreRuntimeHome() {
        if (previousHome == null) {
            System.clearProperty("pw.home");
        } else {
            System.setProperty("pw.home", previousHome);
        }
    }

    @Test
    public void parseOriginsTrimsAndDeduplicatesKeepingOrder() {
        assertEquals(List.of("codegen", "ui"), SetupCommand.parseOrigins(" codegen , ui ,codegen "));
    }

    @Test
    public void parseOriginsRejectsShellMetacharacters() {
        for (String bad : List.of("codegen&calc", "codegen|x", "a b", "codegen;rm", "*")) {
            assertThrows("应拒绝：" + bad,
                    IllegalArgumentException.class, () -> SetupCommand.parseOrigins(bad));
        }
    }

    @Test
    public void principalRejectsValuesThatBreakTheBatchCommandLine() {
        for (String bad : List.of("alice bob", "alice&calc", "alice|x", "\"alice\"", "张三",
                "a".repeat(65))) {
            assertThrows("应拒绝：" + bad,
                    IllegalArgumentException.class, () -> SetupCommand.resolvePrincipal(bad));
        }
    }

    @Test
    public void principalResolvesFromSystemPropertyWhenFlagIsMissing() {
        String previous = System.getProperty(SetupCommand.PRINCIPAL_PROPERTY);
        System.setProperty(SetupCommand.PRINCIPAL_PROPERTY, "bridge-user");
        try {
            assertEquals("bridge-user", SetupCommand.resolvePrincipal(null));
        } finally {
            if (previous == null) {
                System.clearProperty(SetupCommand.PRINCIPAL_PROPERTY);
            } else {
                System.setProperty(SetupCommand.PRINCIPAL_PROPERTY, previous);
            }
        }
    }

    @Test
    public void principalAlwaysResolvesToSomethingTheBridgeAccepts() {
        assertTrue("无显式配置时必须回退到可用主体，否则生成的脚本起不来",
                SetupCommand.resolvePrincipal(null).matches("[A-Za-z0-9._-]{1,64}"));
    }

    @Test
    public void parseOriginsRejectsEmptyList() {
        assertThrows(IllegalArgumentException.class, () -> SetupCommand.parseOrigins(" , , "));
    }

    @Test
    public void parseClassNameAcceptsOnlyJavaClassNames() {
        assertEquals("a.b.C", SetupCommand.parseClassName(" a.b.C "));
        assertEquals("a.b.C$Inner", SetupCommand.parseClassName("a.b.C$Inner"));
        for (String bad : List.of("", "a.b.C;calc", "..\\evil", "a-b.C", "a.b C")) {
            assertThrows("应拒绝：" + bad,
                    IllegalArgumentException.class, () -> SetupCommand.parseClassName(bad));
        }
    }

    @Test
    public void resolveAuditFileAnchorsRelativePathAtRoot() {
        Path resolved = SetupCommand.resolveAuditFile(ROOT, "logs/mcp-audit.jsonl");

        assertTrue(resolved.isAbsolute());
        assertEquals(ROOT.resolve("logs").resolve("mcp-audit.jsonl"), resolved);
    }

    @Test
    public void resolveAuditFileRejectsBatchMetacharacters() {
        for (String bad : List.of("", "logs/%TEMP%/a.jsonl", "logs/a&b.jsonl", "logs/a|b.jsonl",
                "\"quoted\".jsonl", "logs/a^b.jsonl")) {
            assertThrows("应拒绝：" + bad,
                    IllegalArgumentException.class, () -> SetupCommand.resolveAuditFile(ROOT, bad));
        }
    }

    @Test
    public void renderedScriptDeclaresEveryPropertyAndTheMainClass() {
        Path audit = ROOT.resolve("logs").resolve("mcp-audit.jsonl");
        Path approval = ROOT.resolve("logs").resolve("mcp-approvals.json");
        Path key = ROOT.resolve("pw-home").resolve("approval.key");
        Path pageNls = ROOT.resolve("requirements").resolve("nls");
        String script = SetupCommand.renderScript(
                SetupCommand.Shell.CMD, LIB, "alice", "a.b.Host", List.of("codegen", "ui"),
                audit, approval, key, List.of(pageNls), "zh-HK", true);

        assertTrue(script.startsWith("@echo off"));
        assertTrue("必须留标记，doctor 只解析自己生成的脚本", script.contains("generated by pw setup"));
        assertTrue("classpath 必须指向用户级运行时目录",
                script.contains("java -cp \"" + LIB + java.io.File.separator + "*\""));
        assertTrue("主体必须写进脚本，否则桥拒绝启动",
                script.contains("-Dpw.mcp.governance.principal=alice"));
        assertTrue(script.contains("-Dpw.mcp.approved.origins=codegen,ui"));
        assertTrue(script.contains("-Dpw.mcp.browser=a.b.Host"));
        assertTrue(script.contains("-Dpw.mcp.governance.auditFile=" + audit));
        assertTrue("ASK 档必须有可签核的审批文件，否则桥启动即失败",
                script.contains("-Dpw.mcp.governance.approvalFile=" + approval));
        assertTrue("密钥只写路径，不把内容写进命令行",
                script.contains("-Dpw.mcp.governance.approvalSigningKeyFile=" + key));
        assertTrue("页面文案目录必须默认写进脚本，否则每个业务仓都得手工补 -D",
                script.contains("-Dpw.mcp.pageNls.dir=" + pageNls));
        assertTrue(script.contains("-Dpw.mcp.pageNls.locale=zh-HK"));
        assertTrue(script.contains("-Dpw.agent.webmcp.enabled=true"));
        assertTrue(script.contains(SetupCommand.MCP_MAIN_CLASS));
        assertTrue("批处理对行尾敏感，必须统一 CRLF",
                script.replace("\r\n", "").indexOf('\n') < 0);
    }

    @Test
    public void renderedScriptOmitsWebMcpWhenDisabled() {
        String script = SetupCommand.renderScript(SetupCommand.Shell.CMD, LIB, "alice", "a.b.Host",
                List.of("codegen"), ROOT.resolve("logs").resolve("mcp-audit.jsonl"),
                ROOT.resolve("logs").resolve("mcp-approvals.json"),
                ROOT.resolve("pw-home").resolve("approval.key"), List.of(), null, false);

        assertFalse(script.contains("pw.agent.webmcp.enabled"));
        assertFalse("--no-page-nls 等价：一个目录都不写", script.contains("pw.mcp.pageNls.dir"));
    }

    @Test
    public void posixScriptUsesShSyntaxAndLfOnly() {
        Path audit = ROOT.resolve("logs").resolve("mcp-audit.jsonl");
        String script = SetupCommand.renderScript(SetupCommand.Shell.SH, LIB, "alice", "a.b.Host",
                List.of("codegen"), audit, ROOT.resolve("logs").resolve("mcp-approvals.json"),
                ROOT.resolve("pw-home").resolve("approval.key"),
                List.of(ROOT.resolve("requirements").resolve("nls")), null, true);

        assertTrue(script.startsWith("#!/usr/bin/env sh\n"));
        assertTrue("POSIX 脚本先声明 lib，再由 $LIB/* 组 classpath（路径必须是斜杠）",
                script.contains("LIB=" + SetupCommand.posixQuote(LIB.toString().replace('\\', '/'))));
        assertTrue(script.contains("exec java -cp \"$LIB/*\""));
        assertTrue(script.contains("-Dpw.mcp.governance.principal=alice"));
        assertTrue(script.contains("-Dpw.mcp.approved.origins=codegen"));
        assertTrue(script.contains("-Dpw.mcp.browser=a.b.Host"));
        assertTrue(script.contains(SetupCommand.posixQuote("-Dpw.mcp.pageNls.dir="
                + ROOT.resolve("requirements").resolve("nls"))));
        assertTrue(script.contains(SetupCommand.MCP_MAIN_CLASS));
        assertFalse("多一个 CR 会让 #! 行找不到解释器", script.contains("\r"));
    }

    @Test
    public void posixScriptQuotesExpansionCharactersLiterally() {
        String value = "audit$(touch nope)`id`'quoted";
        String quoted = SetupCommand.posixQuote(value);

        assertEquals("'audit$(touch nope)`id`'\"'\"'quoted'", quoted);
        Path lib = Path.of("lib$(touch nope)`id`'quoted");
        String script = SetupCommand.renderScript(SetupCommand.Shell.SH, lib, "alice", "a.b.Host",
                List.of("codegen"), Path.of(value), Path.of("approval$(touch nope).json"),
                Path.of("key`id`"), List.of(), null, false);
        assertTrue(script.contains("LIB=" + SetupCommand.posixQuote(lib.toString().replace('\\', '/'))));
        assertTrue(script.contains(SetupCommand.posixQuote("-Dpw.mcp.governance.auditFile="
                + Path.of(value))));
        assertTrue(script.contains(SetupCommand.posixQuote("-Dpw.mcp.governance.approvalFile="
                + Path.of("approval$(touch nope).json"))));
        assertTrue(script.contains(SetupCommand.posixQuote("-Dpw.mcp.governance.approvalSigningKeyFile="
                + Path.of("key`id`"))));
    }

    @Test
    public void setupWithoutModuleLeavesPageNlsResolutionToBridgeWorkingDirectory() throws IOException {
        Path root = folder.newFolder("root-nls").toPath();
        String override = System.getProperty("pw.root");
        System.setProperty("pw.root", root.toString());
        try {
            Result result = run("setup", "--principal", "tester");

            assertEquals(result.err, PwCli.EXIT_OK, result.exit);
            String script = Files.readString(root.resolve(SetupCommand.SCRIPT_NAME), StandardCharsets.UTF_8);
            assertFalse("没有用例工程时不能把框架仓当成业务仓", script.contains(PageNls.DIR_PROPERTY));
            assertTrue(result.out, result.out.contains("桥按启动工作目录寻找默认目录"));
        } finally {
            if (override == null) {
                System.clearProperty("pw.root");
            } else {
                System.setProperty("pw.root", override);
            }
        }
    }

    @Test
    public void setupResolvesDefaultPageNlsDirsFromExplicitModule() throws IOException {
        Path root = folder.newFolder("root-module-nls").toPath();
        Path module = Files.createDirectories(root.resolve("business"));
        String override = System.getProperty("pw.root");
        System.setProperty("pw.root", root.toString());
        try {
            Result result = run("setup", "--principal", "tester", "--module", "business",
                    "--page-nls-filter", "reset,footer");

            assertEquals(result.err, PwCli.EXIT_OK, result.exit);
            String script = Files.readString(root.resolve(SetupCommand.SCRIPT_NAME), StandardCharsets.UTF_8);
            String expected = module.resolve("requirements").resolve("nls").toAbsolutePath()
                    + ";" + module.resolve("src/test/resources").resolve("nls").toAbsolutePath();
            assertTrue("相对默认目录应以业务工程为根", script.contains(expected));
            assertTrue(script.contains("-D" + PageNls.FILTER_PROPERTY + "=reset,footer"));
            assertTrue(result.out, result.out.contains("requirements"));
            assertTrue(result.out, result.out.contains("筛选：reset,footer"));
        } finally {
            if (override == null) {
                System.clearProperty("pw.root");
            } else {
                System.setProperty("pw.root", override);
            }
        }
    }

    @Test
    public void relativePageNlsDirRequiresAnExplicitModule() throws IOException {
        Path root = folder.newFolder("root-relative-nls-without-module").toPath();
        String override = System.getProperty("pw.root");
        System.setProperty("pw.root", root.toString());
        try {
            Result result = run("setup", "--principal", "tester",
                    "--page-nls-dir", "requirements/nls");

            assertEquals(PwCli.EXIT_USAGE, result.exit);
            assertTrue(result.err, result.err.contains("必须同时指定 --module"));
        } finally {
            if (override == null) {
                System.clearProperty("pw.root");
            } else {
                System.setProperty("pw.root", override);
            }
        }
    }

    @Test
    public void pageNlsFilterRejectsCommandLineMetacharacters() {
        assertEquals("reset,footer", SetupCommand.parsePageNlsFilter(" reset,footer "));
        for (String invalid : List.of("reset & calc", "reset\"x", "reset\nfooter", ";")) {
            assertThrows(IllegalArgumentException.class,
                    () -> SetupCommand.parsePageNlsFilter(invalid));
        }
    }

    @Test
    public void noPageNlsLeavesThePropertyOutEntirely() throws IOException {
        Path root = folder.newFolder("root-no-nls").toPath();
        String override = System.getProperty("pw.root");
        System.setProperty("pw.root", root.toString());
        try {
            Result result = run("setup", "--principal", "tester", "--no-page-nls");

            assertEquals(result.err, PwCli.EXIT_OK, result.exit);
            String script = Files.readString(root.resolve(SetupCommand.SCRIPT_NAME), StandardCharsets.UTF_8);
            assertFalse(script.contains(PageNls.DIR_PROPERTY));
            assertTrue(result.out.contains("--no-page-nls"));
        } finally {
            if (override == null) {
                System.clearProperty("pw.root");
            } else {
                System.setProperty("pw.root", override);
            }
        }
    }

    @Test
    public void pageNlsLocaleIsWhitelistedBecauseItLandsInTheCommandLine() {
        assertEquals("zh-HK", SetupCommand.parseLocale("zh-HK"));
        assertEquals("en_US", SetupCommand.parseLocale("en_US"));
        assertEquals(null, SetupCommand.parseLocale("  "));
        for (String bad : List.of("zh-HK\" & calc", "zh HK", "a", "zh-HK;rm")) {
            assertThrows("应拒绝：" + bad,
                    IllegalArgumentException.class, () -> SetupCommand.parseLocale(bad));
        }
    }

    @Test
    public void shellOptionControlsScriptName() {
        assertEquals(SetupCommand.Shell.SH, SetupCommand.parseShell("sh"));
        assertEquals(SetupCommand.Shell.CMD, SetupCommand.parseShell("cmd"));
        assertEquals("mcp-server.sh", SetupCommand.scriptName(SetupCommand.Shell.SH));
        assertEquals("mcp-server.cmd", SetupCommand.scriptName(SetupCommand.Shell.CMD));
        assertThrows(IllegalArgumentException.class, () -> SetupCommand.parseShell("zsh"));
    }

    @Test
    public void accountNameFallbackIsWarnedInsteadOfSilent() throws IOException {
        Assume.assumeTrue("环境已显式配置主体时不存在回退",
                System.getenv(SetupCommand.PRINCIPAL_ENV) == null
                        || System.getenv(SetupCommand.PRINCIPAL_ENV).isBlank());
        Path root = folder.newFolder("root-warn").toPath();
        String rootOverride = System.getProperty("pw.root");
        String principalOverride = System.getProperty(SetupCommand.PRINCIPAL_PROPERTY);
        System.setProperty("pw.root", root.toString());
        System.clearProperty(SetupCommand.PRINCIPAL_PROPERTY);
        try {
            Result result = run("setup");

            assertEquals(result.err, PwCli.EXIT_OK, result.exit);
            assertTrue("回退到本机账户名必须显式告警，不能让人误以为完成了身份认证",
                    result.err.contains("[warn]"));
            assertTrue(result.err.contains("local account name"));
        } finally {
            if (rootOverride == null) {
                System.clearProperty("pw.root");
            } else {
                System.setProperty("pw.root", rootOverride);
            }
            if (principalOverride == null) {
                System.clearProperty(SetupCommand.PRINCIPAL_PROPERTY);
            } else {
                System.setProperty(SetupCommand.PRINCIPAL_PROPERTY, principalOverride);
            }
        }
    }

    @Test
    public void createsScriptThenRefusesToOverwriteLocalEditsWithoutForce() throws IOException {
        Path root = folder.newFolder("root").toPath();
        Path script = root.resolve(SetupCommand.SCRIPT_NAME);
        String override = System.getProperty("pw.root");
        System.setProperty("pw.root", root.toString());
        try {
            Result created = run("setup", "--principal", "tester");
            assertEquals("首次生成应成功", PwCli.EXIT_OK, created.exit);
            assertTrue(created.out.contains("已写入"));
            assertTrue(Files.isRegularFile(script));
            assertTrue(Files.readString(script, StandardCharsets.UTF_8)
                    .contains("-Dpw.mcp.governance.principal=tester"));

            Result again = run("setup", "--principal", "tester");
            assertEquals(PwCli.EXIT_OK, again.exit);
            assertTrue("内容未变不应重写", again.out.contains("内容未变"));

            Files.writeString(script, "rem local edit\r\n", StandardCharsets.UTF_8);
            Result conflicted = run("setup", "--principal", "tester");
            assertEquals("目标已存在且内容不同 → 退出码 2", PwCli.EXIT_INPUT, conflicted.exit);
            assertEquals("默认不得覆盖", "rem local edit\r\n",
                    Files.readString(script, StandardCharsets.UTF_8));

            Result forced = run("setup", "--principal", "tester", "--force");
            assertEquals(PwCli.EXIT_OK, forced.exit);
            assertTrue(Files.readString(script, StandardCharsets.UTF_8)
                    .contains("generated by pw setup"));
        } finally {
            if (override == null) {
                System.clearProperty("pw.root");
            } else {
                System.setProperty("pw.root", override);
            }
        }
    }

    @Test
    public void jsonReportsWrittenFlagAndIdeFragment() throws IOException {
        Path root = folder.newFolder("root").toPath();
        String override = System.getProperty("pw.root");
        System.setProperty("pw.root", root.toString());
        try {
            Result result = run("setup", "--json", "--webmcp", "--origin", "codegen,ui",
                    "--principal", "tester");

            assertEquals(PwCli.EXIT_OK, result.exit);
            assertTrue(result.out.contains("\"written\" : true"));
            assertTrue(result.out.contains("\"webMcp\" : true"));
            assertTrue(result.out.contains("\"principal\" : \"tester\""));
            assertTrue(result.out.contains("\"mcpServers\""));
            assertTrue(result.out.contains("\"command\""));
        } finally {
            if (override == null) {
                System.clearProperty("pw.root");
            } else {
                System.setProperty("pw.root", override);
            }
        }
    }

    @Test
    public void unknownOptionIsUsageError() {
        Result result = run("setup", "--nope");

        assertEquals(PwCli.EXIT_USAGE, result.exit);
        assertTrue(result.err.contains("--nope"));
    }

    @Test
    public void invalidOriginIsUsageErrorNotSilentDefault() {
        Result result = run("setup", "--origin", "codegen&calc");

        assertEquals(PwCli.EXIT_USAGE, result.exit);
        assertTrue(result.err.contains("--origin"));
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

    private static final class Result {
        private final int exit;
        private final String out;
        private final String err;

        Result(int exit, String out, String err) {
            this.exit = exit;
            this.out = out;
            this.err = err;
        }
    }
}
