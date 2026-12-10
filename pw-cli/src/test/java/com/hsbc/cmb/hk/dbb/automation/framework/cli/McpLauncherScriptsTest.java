package com.hsbc.cmb.hk.dbb.automation.framework.cli;

import com.hsbc.cmb.hk.dbb.automation.framework.cli.mcpdist.McpDistGenerator;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** 稳定启动器与构建期清单的契约：IDE 入口必须按当前版本读取显式 classpath。 */
public class McpLauncherScriptsTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    @Test
    public void stableShimsResolveVersionAndExplicitClasspath() throws IOException {
        String posix = Files.readString(Path.of("src/main/resources/mcp-dist/bin/pw-mcp"),
                StandardCharsets.UTF_8);
        assertTrue(posix.contains("current.version"));
        assertTrue(posix.contains("launcher.args"));
        assertFalse(posix.contains("$ROOT/lib/*"));
        assertTrue(posix.contains("java \"@$ARGS_FILE\""));

        String windows = Files.readString(Path.of("src/main/resources/mcp-dist/bin/pw-mcp.cmd"),
                StandardCharsets.UTF_8);
        assertTrue(windows.contains("\r\n"));
        assertTrue(windows.contains("current.version"));
        assertTrue(windows.contains("launcher.args"));
        assertFalse(windows.contains("\\lib\\*"));
        assertTrue(windows.contains("java @\"%ARGS_FILE%\""));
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
    }

    @Test
    public void generatorIncludesProjectJarEntry() throws Exception {
        Path staging = temp.newFolder("staging-project").toPath();
        Files.createDirectories(staging.resolve("lib"));
        Files.writeString(staging.resolve("lib/a.jar"), "stub", StandardCharsets.UTF_8);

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
