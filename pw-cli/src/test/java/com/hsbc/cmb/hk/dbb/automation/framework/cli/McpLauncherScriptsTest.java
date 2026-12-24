package com.hsbc.cmb.hk.dbb.automation.framework.cli;

import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpManifestSignatures;
import com.hsbc.cmb.hk.dbb.automation.framework.cli.mcpdist.McpDistGenerator;
import org.junit.After;
import org.junit.Assume;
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
import java.util.List;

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
    public void mcpDistStagingRespectsInstallSizeLimits() throws Exception {
        Path staging = Path.of("target", "mcp-dist-staging");
        Assume.assumeTrue("干净工作区没有 staging 产物时跳过体积契约",
                Files.isDirectory(staging));
        List<Path> files;
        try (var walk = Files.walk(staging)) {
            files = walk.filter(Files::isRegularFile).toList();
        }
        long total = 0;
        long largest = 0;
        boolean browserHost = false;
        boolean driverBundle = false;
        for (Path file : files) {
            long size = Files.size(file);
            total += size;
            largest = Math.max(largest, size);
            Path fileName = file.getFileName();
            String name = fileName == null ? "" : fileName.toString();
            browserHost |= name.startsWith("pw-web-ui-") && name.endsWith(".jar");
            driverBundle |= name.startsWith("driver-bundle-") && name.endsWith(".jar");
        }
        assertTrue("浏览器档需要 Playwright driver-bundle，不能靠排除它来压小分发包",
                !browserHost || driverBundle);
        assertTrue("staging 总量必须能被自身安装器解压: " + total,
                total <= installLimit("MAX_UNZIPPED_BYTES"));
        assertTrue("单 jar 必须能被自身安装器解压: " + largest,
                largest <= installLimit("MAX_ENTRY_BYTES"));
    }

    private static long installLimit(String fieldName) throws Exception {
        Class<?> type = Class.forName(
                "com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpFiles");
        var field = type.getDeclaredField(fieldName);
        field.setAccessible(true);
        return field.getLong(null);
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
