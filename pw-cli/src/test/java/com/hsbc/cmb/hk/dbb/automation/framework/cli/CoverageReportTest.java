package com.hsbc.cmb.hk.dbb.automation.framework.cli;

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

/**
 * {@link CoverageReport} 的口径：只认 {@code <report>} 的直接子 {@code counter}。
 *
 * <p>jacoco 在 class / method / package 层也有 {@code counter} 节点，按标签名全量取会把同一批行
 * 重复计入，覆盖率虚高——这种错不会报错，只会让人看到一个好看的数字，所以必须钉死。</p>
 */
public class CoverageReportTest {

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    @Test
    public void sumsDirectCountersAcrossModules() throws Exception {
        Path root = folder.newFolder("root").toPath();
        writeReport(root, "pw-core", 90, 10, 45, 5);
        writeReport(root, "pw-cli", 40, 60, 10, 10);

        CoverageReport report = CoverageReport.read(root);

        assertEquals(2, report.modules().size());
        assertEquals(130, report.lineCovered());
        assertEquals(70, report.lineMissed());
        assertEquals(65.0, report.linePercent(), 0.01);
        assertEquals(55, report.branchCovered());
        assertEquals(15, report.branchMissed());
        assertEquals(78.6, report.branchPercent(), 0.1);
    }

    @Test
    public void ignoresCountersNestedUnderPackageOrClass() throws Exception {
        Path root = folder.newFolder("root").toPath();
        Path xml = jacocoXml(root.resolve("pw-core"));
        Files.writeString(xml, """
                <?xml version="1.0" encoding="UTF-8"?>
                <report name="pw-core">
                  <counter type="LINE" missed="10" covered="90"/>
                  <package name="a">
                    <class name="a/B">
                      <counter type="LINE" missed="999" covered="1"/>
                    </class>
                  </package>
                </report>
                """, StandardCharsets.UTF_8);

        CoverageReport report = CoverageReport.read(root);

        assertEquals("嵌套的 class 计数器不得计入模块总量", 90, report.lineCovered());
        assertEquals(10, report.lineMissed());
    }

    @Test
    public void modulesWithoutReportAreNotCountedAsZero() throws Exception {
        Path root = folder.newFolder("root").toPath();
        Files.createDirectories(root.resolve("pw-empty").resolve("target"));

        CoverageReport report = CoverageReport.read(root);

        assertTrue("没有报告 = 没有数字，不能折算成 0%", report.isEmpty());
        assertEquals(-1.0, report.linePercent(), 0.0);
    }

    @Test
    public void unknownPercentIsRenderedAsDash() {
        assertEquals("-", CoverageReport.formatPercent(-1));
        assertEquals("62.5%", CoverageReport.formatPercent(62.5));
    }

    @Test
    public void malformedReportFailsLoudly() throws Exception {
        Path root = folder.newFolder("root").toPath();
        Path xml = jacocoXml(root.resolve("pw-core"));
        Files.writeString(xml, "<report><counter", StandardCharsets.UTF_8);

        assertThrows(IOException.class, () -> CoverageReport.read(root));
    }

    /**
     * 真实 jacoco 报告自带 DOCTYPE（PUBLIC "-//JACOCO//DTD Report 1.1//EN" "report.dtd"）。
     *
     * <p>回归点：曾把 {@code disallow-doctype-decl} 设为 true，于是 {@code pw check} 对<b>每一份</b>
     * 正常报告都报"不是合法 XML"，覆盖率门禁恒红。禁止外部 DTD 不等于禁止 DOCTYPE。</p>
     */
    @Test
    public void jacocoDoctypeIsAccepted() throws Exception {
        Path root = folder.newFolder("root").toPath();
        Path xml = jacocoXml(root.resolve("pw-core"));
        Files.writeString(xml, """
                <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                <!DOCTYPE report PUBLIC "-//JACOCO//DTD Report 1.1//EN" "report.dtd">
                <report name="pw-core">
                  <counter type="LINE" missed="10" covered="90"/>
                </report>
                """, StandardCharsets.UTF_8);

        CoverageReport report = CoverageReport.read(root);

        assertEquals(90, report.lineCovered());
        assertEquals(10, report.lineMissed());
    }

    /**
     * DOCTYPE 允许存在，但外部实体<b>绝不能被取回 / 展开</b>（否则本地报告文件就成了任意文件读取通道）。
     *
     * <p>契约是「失败即关闭」：引用外部实体的报告直接判非法输入（XML 规范本就不允许在属性值中引用
     * 外部实体，加固后解析器拒绝加载 → 抛错），而不是"忽略实体、继续用剩下的数字"——
     * 后者会让人看不出输入已被篡改。</p>
     *
     * <p>哨兵取<b>含字母</b>的串而非纯数字：错误消息里带着报告文件的路径，路径里有 JUnit 随机生成的
     * 临时目录名（{@code junit<随机数字>}）。纯数字哨兵会与随机数字碰撞，把"没取回"误判成"取回了"
     * ——实测约 1/60 概率假红，且与被测行为无关。</p>
     */
    @Test
    public void externalEntityReferenceFailsClosed() throws Exception {
        Path root = folder.newFolder("root").toPath();
        Path xml = jacocoXml(root.resolve("pw-core"));
        Path secret = ExternalContentGuard.writeSecret(folder.getRoot().toPath(), "secret.txt");
        Files.writeString(xml, "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<!DOCTYPE report [<!ENTITY xxe SYSTEM \"" + secret.toUri() + "\">]>\n"
                + "<report name=\"pw-core\">\n"
                + "  <counter type=\"LINE\" missed=\"&xxe;\" covered=\"90\"/>\n"
                + "</report>\n", StandardCharsets.UTF_8);

        IOException error = assertThrows(IOException.class, () -> CoverageReport.read(root));

        assertFalse("错误信息不得带出被引用文件的内容（说明实体被取回了）",
                ExternalContentGuard.mentions(error, ExternalContentGuard.canary()));
    }

    @Test
    public void missingRootDirectoryFailsLoudly() throws Exception {
        Path absent = folder.getRoot().toPath().resolve("nope");

        assertThrows(IOException.class, () -> CoverageReport.read(absent));
    }

    @Test
    public void moduleWithZeroLinesReportsUnknownPercent() throws Exception {
        Path root = folder.newFolder("root").toPath();
        writeReport(root, "pw-cli", 0, 0, 0, 0);

        CoverageReport report = CoverageReport.read(root);

        assertFalse(report.isEmpty());
        assertEquals(-1.0, report.modules().get(0).linePercent(), 0.0);
    }

    /** 建出某模块的 jacoco 目录并返回报告文件路径（调用方只关心"写哪个文件"）。 */
    private static Path jacocoXml(Path moduleDir) throws IOException {
        Path dir = moduleDir.resolve("target").resolve("site").resolve("jacoco");
        Files.createDirectories(dir);
        return dir.resolve("jacoco.xml");
    }

    private static void writeReport(Path root, String module, int lineCovered, int lineMissed,
                                    int branchCovered, int branchMissed) throws IOException {
        Path xml = jacocoXml(root.resolve(module));
        Files.writeString(xml, "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<report name=\"" + module + "\">\n"
                + "  <counter type=\"INSTRUCTION\" missed=\"999\" covered=\"1\"/>\n"
                + "  <counter type=\"LINE\" missed=\"" + lineMissed + "\" covered=\"" + lineCovered + "\"/>\n"
                + "  <counter type=\"BRANCH\" missed=\"" + branchMissed + "\" covered=\"" + branchCovered + "\"/>\n"
                + "  <counter type=\"METHOD\" missed=\"2\" covered=\"8\"/>\n"
                + "</report>\n", StandardCharsets.UTF_8);
    }
}
