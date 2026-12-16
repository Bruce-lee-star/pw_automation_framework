package com.hsbc.cmb.hk.dbb.automation.framework.cli.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpDistributionException;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpDoctor;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpIdeConfigEditor;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpProjectConfig;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpProjectHome;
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

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/** {@code pw mcp browser on} 的契约：origin 归一化、独立配置生成、第二条 IDE 入口。 */
public class McpBrowserContractTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String CHECKSUM = "sha256:" + "a".repeat(64);

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    @Test
    public void normalizeOriginKeepsSchemeHostPortOnly() {
        assertEquals("https://sit.example.com:8443",
                McpBrowserOperation.normalizeOrigin(" HTTPS://SIT.Example.com:8443 "));
        assertEquals("http://127.0.0.1:8080", McpBrowserOperation.normalizeOrigin("http://127.0.0.1:8080"));
        assertEquals("https://sit.example.com",
                McpBrowserOperation.normalizeOrigin("https://sit.example.com/"));
    }

    @Test
    public void normalizeOriginRejectsPathsWildcardsAndMissingScheme() {
        assertThrows(McpDistributionException.class,
                () -> McpBrowserOperation.normalizeOrigin("https://sit.example.com/login"));
        assertThrows(McpDistributionException.class,
                () -> McpBrowserOperation.normalizeOrigin("https://*.example.com"));
        assertThrows(McpDistributionException.class,
                () -> McpBrowserOperation.normalizeOrigin("sit.example.com:8443"));
        assertThrows(McpDistributionException.class,
                () -> McpBrowserOperation.normalizeOrigin("https://user:pw@sit.example.com"));
        assertThrows(McpDistributionException.class,
                () -> McpBrowserOperation.normalizeOrigin("https://sit.example.com?a=1"));
        assertThrows(McpDistributionException.class, () -> McpBrowserOperation.normalizeOrigin(""));
    }

    @Test
    public void enableWritesSeparateBrowserConfigAndSecondIdeEntry() throws IOException {
        Path repo = temp.newFolder("repo").toPath();
        Path basePath = McpProjectHome.configFile(repo);
        Files.createDirectories(Objects.requireNonNull(basePath.getParent()));
        McpProjectConfig.template("1.0.1", CHECKSUM).write(basePath);
        byte[] baseBefore = Files.readAllBytes(basePath);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int code = McpBrowserOperation.enable(request(repo, "https://sit.example.com:8443"),
                new PrintStream(out, true, StandardCharsets.UTF_8));
        assertEquals(0, code);

        Path browserPath = McpProjectHome.browserConfigFile(repo);
        McpProjectConfig browser = McpProjectConfig.parse(browserPath);
        assertTrue(browser.browser().enabled());
        assertEquals(java.util.List.of("https://sit.example.com:8443"), browser.origins());
        assertEquals("audit-browser", browser.audit().dir());
        assertEquals("approvals-browser", browser.approval().dir());

        JsonNode ide = MAPPER.readTree(Files.readString(
                McpProjectHome.clientConfigFile(repo), StandardCharsets.UTF_8));
        JsonNode pwBrowser = McpIdeConfigEditor.serverOf(ide, "pw-browser");
        assertTrue(McpIdeConfigEditor.isStable(pwBrowser, browserPath.toAbsolutePath().normalize().toString()));

        McpProjectConfig base = McpProjectConfig.parse(basePath);
        assertEquals(java.util.List.of("codegen"), base.origins());
        assertArrayEquals(baseBefore, Files.readAllBytes(basePath));
    }

    @Test
    public void enableRefusesWithoutBaseConfig() throws IOException {
        Path repo = temp.newFolder("empty").toPath();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertThrows(McpDistributionException.class,
                () -> McpBrowserOperation.enable(request(repo, "https://sit.example.com"),
                        new PrintStream(out, true, StandardCharsets.UTF_8)));
        assertFalse(Files.exists(McpProjectHome.browserConfigFile(repo)));
    }

    private static McpRequest request(Path repo, String origin) {
        return new McpRequest("browser", repo, null, null, null, null, false, false, false, false,
                "vscode", null, origin, 10_000, McpDoctor.TimeoutSource.CLI_OPTION, "shim");
    }
}