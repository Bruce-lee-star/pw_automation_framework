package com.hsbc.cmb.hk.dbb.automation.framework.cli.mcp;

import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpDistributionException;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpDoctor;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/** 校验值来源的契约：显式参数、{@code @file}、zip 旁路，最终都要归一成 {@code sha256:<hex>}。 */
public class McpInstallChecksumTest {

    private static final String HEX = "c65c4afa3af9ac9c4510f42a3fc7aaacd0f54a9959d336b14edef7314e8116bb";

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    @Test
    public void setupFromInstallSubRequestRespectsForce() {
        Path from = Path.of("dist.zip");
        McpRequest notForced = new McpRequest("setup", Path.of("repo"), "1.2.3", from,
                null, null, false, false, false, false, null, null, null, 0,
                McpDoctor.TimeoutSource.DEFAULT, null);
        assertFalse("setup --from 未传 --force 时安装子请求不得强制覆盖",
                McpSetupOperation.installRequest(notForced).force());

        McpRequest forced = new McpRequest("setup", Path.of("repo"), "1.2.3", from,
                null, null, true, false, false, false, null, null, null, 0,
                McpDoctor.TimeoutSource.DEFAULT, null);
        assertTrue("显式 --force 必须透传到安装子请求",
                McpSetupOperation.installRequest(forced).force());
    }

    @Test
    public void setupDoctorRequestUsesTheSharedDefaultAndKeepsLargerExplicitTimeout() {
        Path repo = Path.of("repo");
        McpRequest defaults = new McpRequest("setup", repo, null, null, null, null,
                false, false, false, false, null, null, null, 0,
                McpDoctor.TimeoutSource.DEFAULT, null);
        McpRequest doctorDefaults = McpSetupOperation.doctorRequest(defaults);
        assertEquals("setup 与 doctor 必须共用同一默认超时",
                McpDoctor.DEFAULT_TIMEOUT_MS, doctorDefaults.timeoutMs());
        assertEquals(McpDoctor.TimeoutSource.SETUP_MINIMUM, doctorDefaults.timeoutSource());

        McpRequest explicit = new McpRequest("setup", repo, null, null, null, null,
                false, false, false, false, null, null, null, 90_000,
                McpDoctor.TimeoutSource.CLI_OPTION, null);
        McpRequest doctorExplicit = McpSetupOperation.doctorRequest(explicit);
        assertEquals("用户显式更大的超时不得被默认值覆盖", 90_000, doctorExplicit.timeoutMs());
        assertEquals(McpDoctor.TimeoutSource.CLI_OPTION, doctorExplicit.timeoutSource());
    }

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