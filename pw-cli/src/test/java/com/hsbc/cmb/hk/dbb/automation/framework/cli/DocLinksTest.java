package com.hsbc.cmb.hk.dbb.automation.framework.cli;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * {@link DocLinks} 的判定：相对链接必须可达，代码块与外部链接不参与。
 *
 * <p>这个检查唯一的失败方式是"文件不在了"，所以它必须只报真问题：把 http 链接或
 * 代码示例里的方括号当成死链，会让人直接关掉这条门禁——门禁一旦开始产生噪音就等于不存在。</p>
 */
public class DocLinksTest {

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    @Test
    public void reportsOnlyUnreachableRelativeLinks() throws Exception {
        Path root = folder.newFolder("root").toPath();
        Path docs = Files.createDirectories(root.resolve("docs"));
        Files.createDirectories(docs.resolve("sub"));

        Files.writeString(root.resolve("README.md"), """
                # 文档

                [可达](docs/a.md)
                [死链](docs/missing.md)
                [外部](https://example.test/x)
                [页内](#local)

                ```text
                [代码块里的不算](docs/nope.md)
                ```
                """, StandardCharsets.UTF_8);
        Files.writeString(docs.resolve("a.md"), """
                [同目录](b.md)
                [带锚点](sub/c.md#section)
                """, StandardCharsets.UTF_8);
        Files.writeString(docs.resolve("b.md"), "无链接\n", StandardCharsets.UTF_8);
        Files.writeString(docs.resolve("sub").resolve("c.md"), "无链接\n", StandardCharsets.UTF_8);

        DocLinks links = DocLinks.scan(root);

        assertEquals("README + docs 下 3 个 md", 4, links.files());
        assertEquals("只统计相对链接：README 2 条 + a.md 2 条", 4, links.links());
        assertEquals(1, links.dead().size());
        assertEquals("docs/missing.md", links.dead().get(0).target());
        assertEquals("README.md", links.dead().get(0).file());
    }

    @Test
    public void missingDocsDirectoryIsNotAnError() throws Exception {
        Path root = folder.newFolder("empty").toPath();

        DocLinks links = DocLinks.scan(root);

        assertEquals(0, links.files());
        assertTrue(links.dead().isEmpty());
    }

    @Test
    public void duplicateDeadLinksAreReportedOnce() throws Exception {
        Path root = folder.newFolder("root").toPath();
        Files.writeString(root.resolve("README.md"),
                "[a](gone.md)\n[a again](gone.md)\n", StandardCharsets.UTF_8);

        DocLinks links = DocLinks.scan(root);

        assertEquals(2, links.links());
        assertEquals("同一文件里重复的死链只报一次", 1, links.dead().size());
    }
}
