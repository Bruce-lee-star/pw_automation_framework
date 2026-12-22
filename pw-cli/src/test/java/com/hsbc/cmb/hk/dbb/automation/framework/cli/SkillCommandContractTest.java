package com.hsbc.cmb.hk.dbb.automation.framework.cli;

import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.SkillCatalog;
import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** {@code pw skill install} 的收管路径契约：符号链接不得成为越界写入口。 */
public class SkillCommandContractTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    @Test
    public void installDoesNotWriteThroughSymlink() throws IOException {
        Path target = temp.newFolder("skills").toPath();
        Path outside = temp.newFolder("outside").toPath();
        Path sentinel = outside.resolve("keep.txt");
        Files.writeString(sentinel, "keep", StandardCharsets.UTF_8);
        Path skillDir = target.resolve(SkillCatalog.NAMES.get(0));
        try {
            Files.createSymbolicLink(skillDir, outside);
        } catch (IOException | UnsupportedOperationException e) {
            Assume.assumeTrue("当前环境不允许创建符号链接", false);
        }

        ByteArrayOutputStream outBytes = new ByteArrayOutputStream();
        ByteArrayOutputStream errBytes = new ByteArrayOutputStream();
        int exit;
        try (PrintStream out = new PrintStream(outBytes, true, StandardCharsets.UTF_8);
             PrintStream err = new PrintStream(errBytes, true, StandardCharsets.UTF_8)) {
            exit = PwCli.run(new String[]{"skill", "install", "--dir", target.toString(), "--force"},
                    out, err);
        }

        assertEquals(PwCli.EXIT_INPUT, exit);
        assertTrue(errBytes.toString(StandardCharsets.UTF_8).contains("symbolic link"));
        assertEquals("keep", Files.readString(sentinel, StandardCharsets.UTF_8));
        assertFalse("不得穿过符号链接写 SKILL.md",
                Files.exists(outside.resolve(SkillCatalog.FILE_NAME)));
        assertTrue("符号链接本身不得被替换或删除", Files.isSymbolicLink(skillDir));
    }
}
