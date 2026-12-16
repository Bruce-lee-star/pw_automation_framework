package com.hsbc.cmb.hk.dbb.automation.framework.mcp.maven;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpProjectConfig;
import org.apache.maven.plugin.MojoExecutionException;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.xpath.XPathConstants;
import javax.xml.xpath.XPathFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/** 插件参数解析的最小契约；真正解析/安装由业务仓 E2E 与领域测试覆盖。 */
public class PwMcpMojoTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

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
    public void configWritePreservesUnknownExtensionFields() throws Exception {
        Path config = temp.newFile("config.json").toPath();
        String oldChecksum = "sha256:" + "a".repeat(64);
        String newChecksum = "sha256:" + "b".repeat(64);
        Files.writeString(config, """
                {
                  "schemaVersion": 1,
                  "version": "1.0.0",
                  "checksum": "CHECKSUM_PLACEHOLDER",
                  "browser": {"enabled": false, "vendorProbe": true},
                  "governance": {"principal": "alice", "vendorNote": "keep"},
                  "vendor": {"note": "keep"}
                }
                """.replace("CHECKSUM_PLACEHOLDER", oldChecksum), StandardCharsets.UTF_8);
        McpProjectConfig desired = McpProjectConfig.parse(config).withVersion("1.2.3", newChecksum);

        McpProjectConfig.writeVersionAndChecksum(config, desired);

        JsonNode node = new ObjectMapper().readTree(Files.readString(config, StandardCharsets.UTF_8));
        assertEquals("1.2.3", node.path("version").asText());
        assertEquals(newChecksum, node.path("checksum").asText());
        assertTrue("顶层扩展字段不得被重建配置时丢弃",
                "keep".equals(node.path("vendor").path("note").asText()));
        assertTrue("已知对象内的扩展字段也要保留",
                node.path("browser").path("vendorProbe").asBoolean());
        assertTrue("governance 内的扩展字段也要保留",
                "keep".equals(node.path("governance").path("vendorNote").asText()));
    }

    @Test
    public void pluginDescriptorBindsPortableParameter() throws Exception {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setXIncludeAware(false);
        factory.setExpandEntityReferences(false);
        Document descriptor = factory.newDocumentBuilder().parse(
                Path.of("src/main/resources/META-INF/maven/plugin.xml").toFile());
        descriptor.getDocumentElement().normalize();
        var xpath = XPathFactory.newInstance().newXPath();

        Node parameter = (Node) xpath.evaluate(
                "/plugin/mojos/mojo[goal='setup']/parameters/parameter[name='portable']",
                descriptor, XPathConstants.NODE);
        Node configuration = (Node) xpath.evaluate(
                "/plugin/mojos/mojo[goal='setup']/configuration/portable"
                        + "[@default-value='${pw.mcp.portable}']",
                descriptor, XPathConstants.NODE);

        assertNotNull("setup goal 必须声明 portable 参数", parameter);
        assertNotNull("portable 参数必须绑定到默认值", configuration);
        assertEquals("boolean", ((Element) parameter)
                .getElementsByTagName("type").item(0).getTextContent());
        assertEquals(boolean.class, SetupMojo.class.getDeclaredField("portable").getType());
    }
}
