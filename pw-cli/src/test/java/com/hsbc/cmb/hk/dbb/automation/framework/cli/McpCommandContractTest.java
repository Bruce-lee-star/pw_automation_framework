package com.hsbc.cmb.hk.dbb.automation.framework.cli;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpDistributionPaths;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpIdeConfigEditor;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpInstallReceipt;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpProjectConfig;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpProjectHome;
import com.hsbc.cmb.hk.dbb.automation.framework.cli.mcp.McpInitOperation;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.PrintStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

/** {@code pw mcp} 契约：参数校验、退出码、配置生成与 IDE 安全合并。 */
public class McpCommandContractTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private String originalHome;

    @Before
    public void isolateHome() throws IOException {
        originalHome = System.getProperty("pw.home");
        Path home = temp.newFolder("pw-home").toPath();
        System.setProperty("pw.home", home.toString());
        //  预置一份有效密钥，避免本机临时目录下原子 move 被沙箱拒绝时误伤 init 契约。
        Files.writeString(home.resolve("approval.key"), "0123456789abcdef".repeat(4) + "\n",
                StandardCharsets.UTF_8);
    }

    @After
    public void restoreHome() {
        if (originalHome == null) {
            System.clearProperty("pw.home");
        } else {
            System.setProperty("pw.home", originalHome);
        }
    }

    @Test
    public void helpListsMcpCommand() {
        RunResult result = run("help");
        assertEquals(PwCli.EXIT_OK, result.exitCode);
        assertTrue(result.out.contains("mcp"));
    }

    @Test
    public void usageErrorsReturnOne() {
        assertEquals(PwCli.EXIT_USAGE, run("mcp", "bogus").exitCode);
        assertEquals(PwCli.EXIT_USAGE, run("mcp", "install", "--from", "x.zip").exitCode);
        assertEquals(PwCli.EXIT_USAGE,
                run("mcp", "install", "1.2.3", "--from", "x.zip").exitCode);
        assertEquals(PwCli.EXIT_USAGE, run("mcp", "use").exitCode);
    }

    @Test
    public void setupFromDoesNotRequireAVersionPositional() throws IOException {
        Path repo = temp.newFolder("repo-setup-no-version").toPath();
        Path archive = temp.getRoot().toPath().resolve("missing-dist.zip");

        RunResult result = run("mcp", "setup", "--from", archive.toString(), "--repo", repo.toString());

        assertNotEquals(PwCli.EXIT_OK, result.exitCode);
        assertFalse("版本必须由 manifest 推导，不得提前当成 usage 错误: " + result.err,
                result.err.contains("install requires <version>"));
    }

    @Test
    public void doctorWithoutConfigReturnsEnvironmentError() throws IOException {
        Path repo = temp.newFolder("repo").toPath();
        RunResult result = run("mcp", "doctor", "--repo", repo.toString());
        assertEquals(PwCli.EXIT_ENVIRONMENT, result.exitCode);
        assertTrue(result.err.contains("missing"));
    }

    @Test
    public void doctorReportsTimeoutSourceFromCli() throws IOException {
        Path repo = temp.newFolder("repo-timeout-source").toPath();

        RunResult defaults = run("mcp", "doctor", "--repo", repo.toString());
        assertTrue(defaults.err, defaults.err.contains("effective 60000ms (source=default)"));

        RunResult explicit = run("mcp", "doctor", "--repo", repo.toString(),
                "--timeout", "15000");
        assertTrue(explicit.err, explicit.err.contains("effective 15000ms (source=--timeout)"));
    }

    @Test
    public void initGeneratesStableConfigAndIdeEntry() throws IOException {
        Path repo = temp.newFolder("repo").toPath();
        RunResult result = run("mcp", "init", "--ide", "vscode", "--repo", repo.toString(),
                "--version", "1.2.3");
        assertEquals(PwCli.EXIT_OK, result.exitCode);

        Path config = McpProjectHome.configFile(repo);
        Path ide = McpProjectHome.clientConfigFile(repo);
        assertTrue(Files.isRegularFile(config));
        assertTrue(Files.isRegularFile(ide));
        JsonNode configNode = MAPPER.readTree(Files.readString(config));
        assertEquals("1.2.3", configNode.path("version").asText());
        assertTrue(configNode.path("aliases").path("envProfiles").isArray());
        assertTrue(configNode.path("aliases").path("usersByEnv").isObject());
        assertTrue(configNode.path("redaction").path("internalHostSuffixes").isArray());
        JsonNode pw = MAPPER.readTree(Files.readString(ide)).path("servers").get("pw");
        assertTrue(McpIdeConfigEditor.isStable(pw, config.toAbsolutePath().normalize().toString()));
        assertTrue(pw.path("command").asText().endsWith("pw-mcp.cmd"));
        assertEquals(config.toAbsolutePath().normalize().toString(), pw.path("args").get(2).asText());
    }

    @Test
    public void initAdoptsANewChecksumWithoutForce() throws IOException {
        Path repo = temp.newFolder("repo-repackaged").toPath();
        Path config = McpProjectHome.configFile(repo);
        Files.createDirectories(Objects.requireNonNull(config.getParent()));
        String previous = "sha256:" + "a".repeat(64);
        McpProjectConfig.template("1.2.3", previous).write(config);

        RunResult result = run("mcp", "init", "--ide", "none", "--repo", repo.toString(), "--version", "1.2.3");

        assertEquals(result.err, PwCli.EXIT_OK, result.exitCode);
        assertNotEquals(previous, McpProjectConfig.parse(config).checksum());
    }

    @Test
    public void initStillRefusesASettingChangeWithoutForce() throws IOException {
        Path repo = temp.newFolder("repo-edited").toPath();
        Path config = McpProjectHome.configFile(repo);
        Files.createDirectories(Objects.requireNonNull(config.getParent()));
        McpProjectConfig.template("1.2.3", "sha256:" + "b".repeat(64)).write(config);
        ObjectNode node = (ObjectNode) MAPPER.readTree(Files.readString(config));
        ((ObjectNode) node.get("governance")).put("principal", "yongchang.huang");
        Files.writeString(config, MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(node),
                StandardCharsets.UTF_8);

        RunResult result = run("mcp", "init", "--ide", "none", "--repo", repo.toString(), "--version", "1.2.3");

        assertEquals(PwCli.EXIT_INPUT, result.exitCode);
        assertTrue(result.err.contains("--force"));
    }

    @Test
    public void initRejectsLegacyIdeEntryWithoutForce() throws IOException {
        Path repo = temp.newFolder("repo").toPath();
        Path ide = McpProjectHome.clientConfigFile(repo);
        Files.createDirectories(Objects.requireNonNull(ide.getParent()));
        Files.writeString(ide, """
                {"mcpServers":{"pw":{"command":"java","args":["-jar","target/old.jar"]}}}
                """, StandardCharsets.UTF_8);

        RunResult result = run("mcp", "init", "--ide", "vscode", "--repo", repo.toString(),
                "--version", "1.2.3");
        assertEquals(PwCli.EXIT_INPUT, result.exitCode);
        assertTrue(result.err.contains("--force"));
    }

    @Test
    public void printMergesIntoExistingClientConfigWithoutDroppingOtherServers() throws IOException {
        Path repo = temp.newFolder("repo-print").toPath();
        Path ide = McpProjectHome.clientConfigFile(repo);
        Files.createDirectories(Objects.requireNonNull(ide.getParent()));
        Files.writeString(ide, """
                {"servers":{"other":{"command":"echo","args":[]}}}
                """, StandardCharsets.UTF_8);

        RunResult result = run("mcp", "print", "--repo", repo.toString());
        assertEquals(result.err, PwCli.EXIT_OK, result.exitCode);

        JsonNode node = MAPPER.readTree(Files.readString(ide, StandardCharsets.UTF_8));
        assertTrue("print 不得抹掉已有 server", node.path("servers").has("other"));
        assertTrue("print 必须写入 pw 条目", node.path("servers").has("pw"));
    }

    @Test
    public void printFailsOnMalformedServerContainerAndLeavesFileUntouched() throws IOException {
        Path repo = temp.newFolder("repo-print-malformed").toPath();
        Path ide = McpProjectHome.clientConfigFile(repo);
        Files.createDirectories(Objects.requireNonNull(ide.getParent()));
        String original = "{\"servers\":[]}";
        Files.writeString(ide, original, StandardCharsets.UTF_8);

        RunResult result = run("mcp", "print", "--repo", repo.toString());

        assertEquals(PwCli.EXIT_INPUT, result.exitCode);
        assertEquals("畸形容器必须原样保留", original,
                Files.readString(ide, StandardCharsets.UTF_8));
    }

    @Test
    public void invalidFormatFailsWithUsageAndDoesNotWriteClientConfig() throws IOException {
        Path repo = temp.newFolder("repo-print-bad-format").toPath();
        Path ide = McpProjectHome.clientConfigFile(repo);

        RunResult result = run("mcp", "print", "--repo", repo.toString(), "--format", "bogus");

        assertEquals(PwCli.EXIT_USAGE, result.exitCode);
        assertTrue(result.err, result.err.contains("invalid arguments"));
        assertTrue(result.out, result.out.isEmpty());
        assertFalse("非法格式不得先写客户端定义", Files.exists(ide));
    }

    @Test
    public void supportedFormatsAreCaseInsensitive() throws Exception {
        prepareCurrentVersion("1.2.3");
        Path javaRepo = temp.newFolder("repo-format-java").toPath();
        RunResult java = run("mcp", "print", "--repo", javaRepo.toString(), "--format", " JaVa ");
        assertEquals(java.err, PwCli.EXIT_OK, java.exitCode);
        String javaCommand = MAPPER.readTree(java.out).path("mcpServers").path("pw").path("command").asText();
        assertTrue(javaCommand, javaCommand.endsWith(File.separatorChar == '\\' ? "java.exe" : "/java"));

        Path shimRepo = temp.newFolder("repo-format-shim").toPath();
        RunResult shim = run("mcp", "print", "--repo", shimRepo.toString(), "--format", " ShIm ");
        assertEquals(shim.err, PwCli.EXIT_OK, shim.exitCode);
        String shimCommand = MAPPER.readTree(shim.out).path("mcpServers").path("pw").path("command").asText();
        assertTrue(shimCommand, shimCommand.endsWith(
                File.separatorChar == '\\' ? "pw-mcp.cmd" : "pw-mcp"));
    }

    @Test
    public void initAllowsFirstPwEntryWhenOtherServersAlreadyExistWithoutForce() throws IOException {
        Path repo = temp.newFolder("repo-init-first-pw").toPath();
        Path ide = McpProjectHome.clientConfigFile(repo);
        Files.createDirectories(Objects.requireNonNull(ide.getParent()));
        Files.writeString(ide, """
                {"mcpServers":{"other":{"command":"echo","args":[]}}}
                """, StandardCharsets.UTF_8);

        RunResult result = run("mcp", "init", "--ide", "vscode", "--repo", repo.toString(),
                "--version", "1.2.3");

        assertEquals(result.err, PwCli.EXIT_OK, result.exitCode);
        JsonNode merged = MAPPER.readTree(Files.readString(ide, StandardCharsets.UTF_8));
        assertTrue("首次新增 pw 不应要求 --force", merged.path("mcpServers").has("pw"));
        assertEquals("echo", merged.path("mcpServers").path("other").path("command").asText());
    }

    @Test
    public void initStillRejectsUnstableExistingPwEntryWithoutForce() throws IOException {
        Path repo = temp.newFolder("repo-init-unstable-pw").toPath();
        Path ide = McpProjectHome.clientConfigFile(repo);
        Files.createDirectories(Objects.requireNonNull(ide.getParent()));
        Files.writeString(ide, """
                {"servers":{"pw":{"command":"java","args":["-jar","old.jar"]},"other":{"command":"echo"}}}
                """, StandardCharsets.UTF_8);

        RunResult result = run("mcp", "init", "--ide", "vscode", "--repo", repo.toString(),
                "--version", "1.2.3");

        assertEquals(PwCli.EXIT_INPUT, result.exitCode);
        assertTrue(result.err, result.err.contains("--force"));
    }

    @Test
    public void legacyStableIdeEntryIsMigratedWithoutForce() throws IOException {
        Path repo = temp.newFolder("repo-init-legacy-entry").toPath();
        Path ide = McpProjectHome.clientConfigFile(repo);
        Files.createDirectories(Objects.requireNonNull(ide.getParent()));
        Files.writeString(ide, """
                {"servers":{"pw":{"command":"pw-mcp","args":["serve","--config",".pw-mcp/config.json"]}}}
                """, StandardCharsets.UTF_8);

        RunResult result = run("mcp", "init", "--ide", "vscode", "--repo", repo.toString(),
                "--version", "1.2.3", "--checksum", "sha256:" + "a".repeat(64));

        assertEquals(result.err, PwCli.EXIT_OK, result.exitCode);
        JsonNode merged = MAPPER.readTree(Files.readString(ide, StandardCharsets.UTF_8));
        assertEquals("遗留稳定入口必须迁到当前状态目录配置",
                McpProjectHome.configFile(repo).toAbsolutePath().normalize().toString(),
                merged.path("servers").path("pw").path("args").get(2).asText());
    }

    @Test
    public void failedIdeMergeDoesNotCreateApprovalKey() throws IOException {
        Path home = Path.of(System.getProperty("pw.home"));
        Files.deleteIfExists(home.resolve("approval.key"));
        Path repo = temp.newFolder("repo-init-key-side-effect").toPath();
        Path ide = McpProjectHome.clientConfigFile(repo);
        Files.createDirectories(Objects.requireNonNull(ide.getParent()));
        Files.writeString(ide, """
                {"servers":{"pw":{"command":"java","args":["-jar","old.jar"]}}}
                """, StandardCharsets.UTF_8);

        RunResult result = run("mcp", "init", "--ide", "vscode", "--repo", repo.toString(),
                "--version", "1.2.3", "--checksum", "sha256:" + "a".repeat(64));

        assertEquals(PwCli.EXIT_INPUT, result.exitCode);
        assertFalse("IDE 合并失败不得提前生成审批密钥",
                Files.exists(home.resolve("approval.key")));
    }

    @Test
    public void usePreservesUnknownConfigExtensionFields() throws Exception {
        Path repo = temp.newFolder("repo-use-extensions").toPath();
        Path config = McpProjectHome.configFile(repo);
        Files.createDirectories(Objects.requireNonNull(config.getParent()));
        McpProjectConfig.template("1.2.2", "sha256:" + "a".repeat(64)).write(config);
        ObjectNode node = (ObjectNode) MAPPER.readTree(Files.readString(config, StandardCharsets.UTF_8));
        node.putObject("team-extension").put("owner", "platform");
        Files.writeString(config, MAPPER.writeValueAsString(node), StandardCharsets.UTF_8);
        String version = "1.2.4";
        prepareInstallReceipt(version);

        RunResult result = run("mcp", "use", version, "--repo", repo.toString());

        assertEquals(result.err, PwCli.EXIT_OK, result.exitCode);
        JsonNode after = MAPPER.readTree(Files.readString(config, StandardCharsets.UTF_8));
        assertEquals(version, after.path("version").asText());
        assertEquals("platform", after.path("team-extension").path("owner").asText());
    }

    @Test
    public void initDoesNotResetConfigWhenIdeMergeFails() throws IOException {
        Path repo = temp.newFolder("repo-init-ide-failure").toPath();
        Path config = McpProjectHome.configFile(repo);
        Files.createDirectories(Objects.requireNonNull(config.getParent()));
        McpProjectConfig template = McpProjectConfig.template("1.2.3", "sha256:" + "a".repeat(64));
        McpProjectConfig operator = new McpProjectConfig(template.schemaVersion(), template.version(),
                template.checksum(), template.browser(), template.origins(),
                new McpProjectConfig.Governance("operator"), template.audit(), template.approval(),
                template.aliases(), template.redaction());
        operator.write(config);
        String before = Files.readString(config, StandardCharsets.UTF_8);
        Path ide = McpProjectHome.clientConfigFile(repo);
        Files.createDirectories(Objects.requireNonNull(ide.getParent()));
        Files.writeString(ide, "{\"servers\":[]}", StandardCharsets.UTF_8);

        RunResult result = run("mcp", "init", "--ide", "vscode", "--repo", repo.toString(),
                "--version", "1.2.3", "--force");

        assertEquals(PwCli.EXIT_INPUT, result.exitCode);
        assertEquals("IDE 校验失败不得重置 config.json", before,
                Files.readString(config, StandardCharsets.UTF_8));
        assertFalse("IDE 校验失败不得提前留备份",
                Files.exists(config.resolveSibling("config.json.bak")));
    }

    @Test
    public void usageAccuratelyDescribesIdeNoneClientDefinition() {
        String usage = new McpCommand().usage();

        assertFalse(usage.contains("no client files"));
        assertFalse(usage.contains("--ide none writes the config only\n"));
        assertTrue(usage.contains("the client definition still lands in <state>/mcp.json"));
        assertTrue(usage.contains("the client definition is still written to <state>/mcp.json"));
        assertTrue(usage.contains("pw mcp print still emits both servers into <state>/mcp.json"));
    }

    @Test
    public void concurrentForceBackupsNeverOverwriteEachOther() throws Exception {
        Path config = temp.newFolder("backup-race").toPath().resolve("config.json");
        String original = "original-config\n";
        Files.writeString(config, original, StandardCharsets.UTF_8);
        Method backupOf = McpInitOperation.class.getDeclaredMethod("backupOf", Path.class);
        backupOf.setAccessible(true);
        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        List<Future<Path>> futures = new ArrayList<>();
        CountDownLatch start = new CountDownLatch(1);
        try {
            for (int index = 0; index < threads; index++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return (Path) backupOf.invoke(null, config);
                }));
            }
            start.countDown();
            Set<Path> backups = new LinkedHashSet<>();
            for (Future<Path> future : futures) {
                backups.add(future.get(30, TimeUnit.SECONDS));
            }
            assertEquals("并发 --force 必须各留一份备份", threads, backups.size());
            for (Path backup : backups) {
                assertEquals("备份内容不得被后一次覆盖", original,
                        Files.readString(backup, StandardCharsets.UTF_8));
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    public void initWithIdeNoneDoesNotOverwriteNonStablePwEntryWithoutForce() throws IOException {
        Path repo = temp.newFolder("repo-init-none-conflict").toPath();
        Path ide = McpProjectHome.clientConfigFile(repo);
        Files.createDirectories(Objects.requireNonNull(ide.getParent()));
        String original = """
                {"servers":{"pw":{"command":"java","args":["-jar","custom.jar"]},"other":{"command":"echo","args":[]}}}
                """;
        Files.writeString(ide, original, StandardCharsets.UTF_8);

        RunResult result = run("mcp", "init", "--ide", "none", "--repo", repo.toString(), "--version", "1.2.3");

        assertEquals(result.err, PwCli.EXIT_INPUT, result.exitCode);
        assertTrue(result.err.contains("--force"));
        assertEquals("非 --ide vscode 也不得静默覆盖非稳定 pw 入口", original,
                Files.readString(ide, StandardCharsets.UTF_8));
    }

    @Test
    public void initMigratesWorkspacePrefixedLegacyEntryWithoutForce() throws IOException {
        Path repo = temp.newFolder("repo-workspace-legacy").toPath();
        Path ide = McpProjectHome.clientConfigFile(repo);
        Files.createDirectories(Objects.requireNonNull(ide.getParent()));
        Files.writeString(ide, """
                {"servers":{"pw":{"command":"${userHome}/.pw/mcp/bin/pw-mcp.cmd",
                "args":["serve","--config","${workspaceFolder}/.pw-mcp/config.json"]}}}
                """, StandardCharsets.UTF_8);

        RunResult result = run("mcp", "init", "--ide", "vscode", "--repo", repo.toString(),
                "--version", "1.2.3");

        assertEquals(result.err, PwCli.EXIT_OK, result.exitCode);
        JsonNode pw = MAPPER.readTree(Files.readString(ide)).path("servers").get("pw");
        assertEquals(McpProjectHome.configFile(repo).toAbsolutePath().normalize().toString(),
                pw.path("args").get(2).asText());
    }

    @Test
    public void browserOnConflictDoesNotOverwriteExistingBrowserProfile() throws IOException {
        Path repo = temp.newFolder("repo-browser-conflict").toPath();
        Path config = McpProjectHome.configFile(repo);
        Files.createDirectories(Objects.requireNonNull(config.getParent()));
        McpProjectConfig.template("1.2.3", "sha256:" + "a".repeat(64)).write(config);
        Path browserConfig = McpProjectHome.browserConfigFile(repo);
        String originalBrowser = """
                {"origins":["https://custom.example.com"]}
                """;
        Files.writeString(browserConfig, originalBrowser, StandardCharsets.UTF_8);
        Path ide = McpProjectHome.clientConfigFile(repo);
        Files.writeString(ide, """
                {"servers":{"pw-browser":{"command":"java","args":["-jar","old.jar"]}}}
                """, StandardCharsets.UTF_8);

        RunResult result = run("mcp", "browser", "on", "--origin", "https://sit.example.com",
                "--repo", repo.toString());

        assertEquals(result.err, PwCli.EXIT_INPUT, result.exitCode);
        assertTrue(result.err.contains("--force"));
        assertEquals("IDE 合并冲突时不得先覆盖浏览器档配置", originalBrowser,
                Files.readString(browserConfig, StandardCharsets.UTF_8));
    }

    private static void prepareCurrentVersion(String version) throws IOException {
        McpDistributionPaths paths = McpDistributionPaths.defaultPaths();
        Path versionDir = paths.versionDir(version);
        Files.createDirectories(versionDir);
        Files.writeString(versionDir.resolve("launcher.args"),
                "--add-opens=framework/all=ALL-UNNAMED\n", StandardCharsets.UTF_8);
        Files.writeString(paths.currentVersionFile(), version + "\n", StandardCharsets.UTF_8);
    }

    private static void prepareInstallReceipt(String version) throws IOException {
        McpDistributionPaths paths = McpDistributionPaths.defaultPaths();
        Files.createDirectories(paths.versionDir(version));
        McpInstallReceipt.write(paths.receiptFile(version),
                McpInstallReceipt.create(version, "test", "sha256:" + "a".repeat(64),
                        "sha256:" + "b".repeat(64), 1));
    }

    private static RunResult run(String... args) {
        ByteArrayOutputStream outBytes = new ByteArrayOutputStream();
        ByteArrayOutputStream errBytes = new ByteArrayOutputStream();
        try (PrintStream out = new PrintStream(outBytes, true, StandardCharsets.UTF_8);
             PrintStream err = new PrintStream(errBytes, true, StandardCharsets.UTF_8)) {
            int exitCode = PwCli.run(args, out, err);
            return new RunResult(exitCode, outBytes.toString(StandardCharsets.UTF_8),
                    errBytes.toString(StandardCharsets.UTF_8));
        }
    }

    private record RunResult(int exitCode, String out, String err) {
    }
}
