package com.hsbc.cmb.hk.dbb.automation.framework.cli;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.w3c.dom.Document;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * {@link SafeXml} 的加固契约：<b>外部内容一律不取回</b>。
 *
 * <h2>为什么这些断言必须能判别加固是否生效</h2>
 * <p>写在<b>属性值</b>里的外部实体引用会被 XML 规范直接拒绝（属性值不允许引用外部实体），
 * 因此"解析报错"这件事无论解析器加没加固都会发生——那样的断言即使把加固全删掉也照样通过，
 * 是恒真的安慰。真正能判别的是<b>元素内容</b>里的实体引用：不加固时它会被展开成外部文件的
 * 内容，加固后展开为空。所以本文的用例一律把实体放在元素内容里。</p>
 *
 * <p>哨兵与泄漏判定见 {@link ExternalContentGuard}。</p>
 */
public class SafeXmlTest {

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    /**
     * 元素内容里的外部实体引用：<b>不得被展开成外部文件的内容</b>。
     *
     * <p>这一条才有判别力：不加固的解析器会把内容原样填进文本节点。</p>
     */
    @Test
    public void externalEntityInElementContentIsNotResolved() throws Exception {
        Path secret = ExternalContentGuard.writeSecret(folder.getRoot().toPath(), "secret.txt");
        Path xml = folder.newFile("element-entity.xml").toPath();
        Files.writeString(xml, "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<!DOCTYPE report [<!ENTITY xxe SYSTEM \"" + secret.toUri() + "\">]>\n"
                + "<report>&xxe;</report>\n", StandardCharsets.UTF_8);

        assertNoExternalContent(xml);
    }

    /**
     * 外部 DTD：<b>不得被取回</b>（它同样能带出任意文件内容）。
     */
    @Test
    public void externalDtdIsNotLoaded() throws Exception {
        Path dtd = folder.newFile("external.dtd").toPath();
        Files.writeString(dtd, "<!ENTITY inner \"" + ExternalContentGuard.canary() + "\">",
                StandardCharsets.UTF_8);
        Path xml = folder.newFile("external-dtd.xml").toPath();
        Files.writeString(xml, "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<!DOCTYPE report SYSTEM \"" + dtd.toUri() + "\">\n"
                + "<report>&inner;</report>\n", StandardCharsets.UTF_8);

        assertNoExternalContent(xml);
    }

    /**
     * 带 DOCTYPE 的正常报告必须仍能读：真实的 jacoco 报告自带 DOCTYPE，
     * 一律禁止 DOCTYPE 会让覆盖率阶段对<b>每一份</b>正常报告都报"不是合法 XML"。
     */
    @Test
    public void doctypeIsStillAccepted() throws Exception {
        Path xml = folder.newFile("jacoco-like.xml").toPath();
        Files.writeString(xml, "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n"
                + "<!DOCTYPE report PUBLIC \"-//JACOCO//DTD Report 1.1//EN\" \"report.dtd\">\n"
                + "<report name=\"pw-core\">\n"
                + "  <counter type=\"LINE\" missed=\"10\" covered=\"90\"/>\n"
                + "</report>\n", StandardCharsets.UTF_8);

        Document document = SafeXml.newBuilder().parse(xml.toFile());

        assertTrue("带 DOCTYPE 的报告必须能读出根节点",
                document.getDocumentElement() != null);
    }

    /**
     * 外部内容既不能出现在解析结果里，也不能出现在任何一条错误消息里（含 cause 链——
     * 泄漏更可能发生在被包装的那一层）。
     */
    private static void assertNoExternalContent(Path xml) throws Exception {
        String seen = null;
        boolean leaked = false;
        try {
            Document document = SafeXml.newBuilder().parse(xml.toFile());
            seen = document.getDocumentElement().getTextContent();
        } catch (Exception e) {
            seen = e.getMessage() == null ? "" : e.getMessage();
            leaked = ExternalContentGuard.mentions(e, ExternalContentGuard.canary());
        }
        assertFalse("外部内容被取回了（实体被展开，或被读进了错误消息）：" + seen,
                leaked || (seen != null && seen.contains(ExternalContentGuard.canary())));
    }
}
