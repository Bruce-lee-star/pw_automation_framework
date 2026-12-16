package com.hsbc.cmb.hk.dbb.automation.framework.cli;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpIdeConfigEditor;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpProjectConfig;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpProjectHome;
import org.junit.After;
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
import java.util.Objects;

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
        System.setProperty("pw.home", temp.newFolder("pw-home").getAbsolutePath());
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
