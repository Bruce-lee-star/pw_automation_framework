package com.hsbc.cmb.hk.dbb.automation.framework.cli.mcp;

import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpDistributionException;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/** 校验值来源的契约：显式参数、{@code @file}、zip 旁路，最终都要归一成 {@code sha256:<hex>}。 */
public class McpInstallChecksumTest {

    private static final String HEX = "c65c4afa3af9ac9c4510f42a3fc7aaacd0f54a9959d336b14edef7314e8116bb";

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    @Test
    public void sidecarBareHexIsNormalizedForDownstream() throws IOException {
        Path zip = temp.newFile("pw-mcp-1.0.1-dist.zip").toPath();
        Files.writeString(Path.of(zip + ".sha256"), HEX + "  pw-mcp-1.0.1-dist.zip\n", StandardCharsets.UTF_8);
        assertEquals("sha256:" + HEX, McpInstallOperation.resolveExpectedSha256(null, zip));
    }

    @Test
    public void explicitValueWithoutPrefixIsAccepted() throws IOException {
        Path zip = temp.newFile("plain.zip").toPath();
        assertEquals("sha256:" + HEX, McpInstallOperation.resolveExpectedSha256(HEX, zip));
        assertEquals("sha256:" + HEX, McpInstallOperation.resolveExpectedSha256("sha256:" + HEX, zip));
    }

    @Test
    public void atFileFormUnwrapsAndNormalizes() throws IOException {
        Path zip = temp.newFile("sidecar.zip").toPath();
        Path sum = temp.newFile("sums.txt").toPath();
        Files.writeString(sum, HEX + "  sidecar.zip\n", StandardCharsets.UTF_8);
        assertEquals("sha256:" + HEX, McpInstallOperation.resolveExpectedSha256("@" + sum, zip));
    }

    @Test
    public void missingOrAmbiguousSidecarFailsClosed() throws IOException {
        Path zip = temp.newFile("nosidecar.zip").toPath();
        assertThrows(McpDistributionException.class,
                () -> McpInstallOperation.resolveExpectedSha256(null, zip));

        Path ambiguous = temp.newFile("dup.zip").toPath();
        Files.writeString(Path.of(ambiguous + ".sha256"),
                HEX + "  a.zip\n" + "a".repeat(64) + "  b.zip\n", StandardCharsets.UTF_8);
        assertThrows(McpDistributionException.class,
                () -> McpInstallOperation.resolveExpectedSha256(null, ambiguous));

        Path noHash = temp.newFile("nohash.zip").toPath();
        Files.writeString(Path.of(noHash + ".sha256"), "not-a-checksum\n", StandardCharsets.UTF_8);
        McpDistributionException ex = assertThrows(McpDistributionException.class,
                () -> McpInstallOperation.resolveExpectedSha256(null, noHash));
        assertTrue(ex.getMessage().contains("SHA-256"));
    }
}