package com.hsbc.cmb.hk.dbb.automation.framework.mcp.maven;

import org.apache.maven.plugin.MojoExecutionException;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/** 插件参数解析的最小契约；真正解析/安装由业务仓 E2E 与领域测试覆盖。 */
public class PwMcpMojoTest {

    @Test
    public void versionFallsBackToPluginVersion() {
        SetupMojo mojo = new SetupMojo();
        mojo.pluginVersion = "1.0.1";
        mojo.mcpVersion = " ";
        assertEquals("1.0.1", mojo.resolvedVersion());
    }

    @Test
    public void explicitVersionWins() {
        SetupMojo mojo = new SetupMojo();
        mojo.pluginVersion = "1.0.1";
        mojo.mcpVersion = "1.2.3";
        assertEquals("1.2.3", mojo.resolvedVersion());
    }

    @Test
    public void missingExpectedChecksumIsRejected() {
        SetupMojo mojo = new SetupMojo();
        assertThrows(MojoExecutionException.class, mojo::resolvedChecksum);
    }

    @Test
    public void expectedChecksumIsNormalized() throws MojoExecutionException {
        SetupMojo mojo = new SetupMojo();
        mojo.expectedSha256 = "A".repeat(64);
        assertEquals("sha256:" + "a".repeat(64), mojo.resolvedChecksum());
    }

    @Test
    public void pluginDescriptorExposesPortableParameter() throws Exception {
        String descriptor = Files.readString(
                Path.of("src/main/resources/META-INF/maven/plugin.xml"), StandardCharsets.UTF_8);
        assertTrue(descriptor.contains("<name>portable</name>"));
        assertTrue(descriptor.contains("default-value=\"${pw.mcp.portable}\""));
    }
}
