package com.hsbc.cmb.hk.dbb.automation.framework.cli;

import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpManifestSignatures;
import com.hsbc.cmb.hk.dbb.automation.framework.cli.mcpdist.McpDistGenerator;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.Base64;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** 稳定启动器与构建期清单的契约：IDE 入口必须按当前版本读取显式 classpath。 */
public class McpLauncherScriptsTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private String previousSigningKey;

    @Before
    public void configureSigningKey() throws Exception {
        previousSigningKey = System.getProperty(McpManifestSignatures.PRIVATE_KEY_PROPERTY);
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair pair = generator.generateKeyPair();
        Path key = temp.newFile("dist-signing.key").toPath();
        Files.writeString(key, Base64.getEncoder().encodeToString(pair.getPrivate().getEncoded()),
                StandardCharsets.UTF_8);
        System.setProperty(McpManifestSignatures.PRIVATE_KEY_PROPERTY, key.toString());
    }

    @After
    public void restoreSigningKey() {
        if (previousSigningKey == null) {
            System.clearProperty(McpManifestSignatures.PRIVATE_KEY_PROPERTY);
        } else {
            System.setProperty(McpManifestSignatures.PRIVATE_KEY_PROPERTY, previousSigningKey);
        }
    }

    @Test
    public void stableShimsResolveVersionAndExplicitClasspath() throws IOException {
        String posix = Files.readString(Path.of("src/main/resources/mcp-dist/bin/pw-mcp"),
                StandardCharsets.UTF_8);
        assertTrue(posix.contains("current.version"));
        assertTrue(posix.contains("launcher.args"));
        assertFalse(posix.contains("$ROOT/lib/*"));
        assertTrue(posix.contains("java \"@$ARGS_FILE\""));
        assertTrue("shim 必须拒绝客户端注入的 JVM 选项",
                posix.contains("-D*|-X*|-XX:*|-*|@*"));
        assertTrue("只放行 serve 调用需要的参数",
                posix.contains("serve|--config) continue ;;"));
        assertTrue("拒绝时必须给出可审计的报错",
                posix.contains("JVM options are not allowed in client args"));

        String windows = Files.readString(Path.of("src/main/resources/mcp-dist/bin/pw-mcp.cmd"),
                StandardCharsets.UTF_8);
        assertTrue(windows.contains("\r\n"));
        assertTrue(windows.contains("current.version"));
        assertTrue(windows.contains("launcher.args"));
        assertFalse(windows.contains("\\lib\\*"));
        assertTrue(windows.contains("java @\"%ARGS_FILE%\""));
        assertTrue("Windows shim 必须拒绝所有开关和参数文件注入",
                windows.contains("\"!ARG:~0,1!\"==\"-\"")
                        && windows.contains("\"!ARG:~0,1!\"==\"@\""));
        assertTrue("Windows shim 只放行 serve 调用需要的参数",
                windows.contains("\"!ARG!\"==\"serve\"")
                        && windows.contains("\"!ARG!\"==\"--config\""));
        assertTrue("拒绝时必须给出可审计的报错",
                windows.contains("JVM options are not allowed in client args"));
    }

    @Test
    public void generatorWritesClasspathAndCoversItWithChecksums() throws Exception {
        Path staging = temp.newFolder("staging").toPath();
        Files.createDirectories(staging.resolve("lib"));
        Files.writeString(staging.resolve("lib/a.jar"), "stub", StandardCharsets.UTF_8);

        McpDistGenerator.main(new String[]{staging.toString(), "1.2.3", "LauncherMain", "BridgeMain"});

        assertEquals("lib/a.jar\n",
                Files.readString(staging.resolve("classpath.txt"), StandardCharsets.UTF_8));
        String sums = Files.readString(staging.resolve("SHA256SUMS"), StandardCharsets.UTF_8);
        assertTrue(sums.contains("  classpath.txt\n"));
        assertTrue(sums.contains("  manifest.json\n"));
        assertTrue("签名必须进入 SHA256SUMS，捆包时不能被重算绕过",
                sums.contains("  manifest.json.sig\n"));
        String manifest = Files.readString(staging.resolve("manifest.json"), StandardCharsets.UTF_8);
        assertTrue(manifest.contains("\"artifactSha256\""));
        assertTrue(manifest.contains("lib/a.jar"));
    }

    @Test
    public void generatorIncludesProjectJarEntry() throws Exception {
        Path staging = temp.newFolder("staging-project").toPath();
        Files.createDirectories(staging.resolve("lib"));
        Files.writeString(staging.resolve("lib/a.jar"), "stub", StandardCharsets.UTF_8);
        Files.writeString(staging.resolve("lib/pw-cli-1.2.3.jar"), "project-jar", StandardCharsets.UTF_8);

        McpDistGenerator.main(new String[]{staging.toString(), "1.2.3", "LauncherMain",
                "BridgeMain", "lib/pw-cli-1.2.3.jar"});

        String classpath = Files.readString(staging.resolve("classpath.txt"), StandardCharsets.UTF_8);
        assertTrue(classpath.contains("lib/a.jar\n"));
        assertTrue(classpath.contains("lib/pw-cli-1.2.3.jar\n"));
    }

    @Test
    public void generatorCopiesProjectJarIntoChecksummedTree() throws Exception {
        Path staging = temp.newFolder("staging-with-project").toPath();
        Files.createDirectories(staging.resolve("lib"));
        Files.writeString(staging.resolve("lib/a.jar"), "stub", StandardCharsets.UTF_8);
        Path projectJar = temp.newFile("pw-cli-1.2.3.jar").toPath();
        Files.writeString(projectJar, "project-jar", StandardCharsets.UTF_8);

        McpDistGenerator.main(new String[]{staging.toString(), "1.2.3", "LauncherMain",
                "BridgeMain", "lib/pw-cli-1.2.3.jar", projectJar.toString()});

        assertEquals("project-jar",
                Files.readString(staging.resolve("lib/pw-cli-1.2.3.jar"), StandardCharsets.UTF_8));
        assertTrue(Files.readString(staging.resolve("SHA256SUMS"), StandardCharsets.UTF_8)
                .contains("  lib/pw-cli-1.2.3.jar\n"));
    }
}
