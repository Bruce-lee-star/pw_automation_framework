package com.hsbc.cmb.hk.dbb.automation.framework.cli;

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
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/**
 * {@code pw run} 的契约：命令拼装、工程解析、surefire 汇总口径。
 *
 * <p>真正执行 Maven 的路径不在这里跑：那会把单测变成"跑全套用例"，既慢又依赖网络。
 * 这里验证的是<b>能决定成败的部分</b>——拼出来的命令、找不到工程时的退出码、报告汇总是否漏数。</p>
 */
public class RunCommandContractTest {

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    @Test
    public void dryRunPrintsCommandAndExecutesNothing() throws Exception {
        Path module = folder.newFolder("cases").toPath();
        Files.writeString(module.resolve("pom.xml"), minimalPom(), StandardCharsets.UTF_8);
        Path runDir = folder.getRoot().toPath().resolve("run");

        Result result = run("run", "--module", module.toString(), "--run-dir", runDir.toString(),
                "--dry-run", "--tags", "@smoke");

        assertEquals(result.err, PwCli.EXIT_OK, result.exit);
        assertTrue(result.out.contains("-f " + module.resolve("pom.xml")));
        assertTrue(result.out.contains("-Dtags=@smoke"));
        assertTrue(result.out.contains(" test"));
        assertFalse("--dry-run 不得创建 run 目录", Files.exists(runDir));
    }

    @Test
    public void missingPomIsInputError() throws Exception {
        Path module = folder.newFolder("empty").toPath();

        Result result = run("run", "--module", module.toString());

        assertEquals(PwCli.EXIT_INPUT, result.exit);
        assertTrue(result.err.contains("pom.xml"));
    }

    @Test
    public void unknownOptionIsUsageError() {
        Result result = run("run", "--nope");

        assertEquals(PwCli.EXIT_USAGE, result.exit);
        assertTrue(result.err.contains("--nope"));
    }

    @Test
    public void surefireSummaryAggregatesAcrossReportFiles() throws Exception {
        Path reports = folder.newFolder("surefire-reports").toPath();
        writeReport(reports, "TEST-a.FirstTest.xml", 4, 0, 0, 1);
        writeReport(reports, "TEST-a.SecondTest.xml", 3, 1, 1, 0);

        SurefireSummary summary = SurefireSummary.read(reports);

        assertEquals(2, summary.suites());
        assertEquals(7, summary.tests());
        assertEquals(1, summary.failures());
        assertEquals(1, summary.errors());
        assertEquals(1, summary.skipped());
        assertEquals("errors 也是失败，不能只算 failures", 2, summary.failed());
    }

    @Test
    public void noReportsMeansNotRunRatherThanZeroFailures() throws Exception {
        assertNull(SurefireSummary.read(folder.getRoot().toPath().resolve("absent")));
        assertNull(SurefireSummary.read(folder.newFolder("empty").toPath()));
    }

    @Test
    public void malformedReportFailsLoudlyInsteadOfCountingZero() throws Exception {
        Path reports = folder.newFolder("bad").toPath();
        Files.writeString(reports.resolve("TEST-broken.xml"), "<testsuite tests=\"1\">", StandardCharsets.UTF_8);

        assertThrows("读不懂的报告不能当成 0 失败", IOException.class, () -> SurefireSummary.read(reports));
    }

    @Test
    public void doctypeInReportIsRejected() throws Exception {
        Path reports = folder.newFolder("xxe").toPath();
        Files.writeString(reports.resolve("TEST-xxe.xml"),
                "<!DOCTYPE testsuite [<!ENTITY xxe SYSTEM \"file:///etc/passwd\">]>"
                        + "<testsuite tests=\"1\"/>", StandardCharsets.UTF_8);

        assertThrows(IOException.class, () -> SurefireSummary.read(reports));
    }

    private static void writeReport(Path dir, String name, int tests, int failures, int errors, int skipped)
            throws IOException {
        String xml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<testsuite name=\"" + name + "\" tests=\"" + tests + "\" failures=\"" + failures
                + "\" errors=\"" + errors + "\" skipped=\"" + skipped + "\" time=\"0.1\">\n"
                + "  <testcase name=\"case\"/>\n"
                + "</testsuite>\n";
        Files.writeString(dir.resolve(name), xml, StandardCharsets.UTF_8);
    }

    private static String minimalPom() {
        return "<project><modelVersion>4.0.0</modelVersion>"
                + "<groupId>t</groupId><artifactId>t</artifactId><version>1</version></project>";
    }

    private static Result run(String... args) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int exit;
        try (PrintStream outStream = new PrintStream(out, true, StandardCharsets.UTF_8);
             PrintStream errStream = new PrintStream(err, true, StandardCharsets.UTF_8)) {
            exit = PwCli.run(args, outStream, errStream);
        }
        return new Result(exit, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }

    private static final class Result {
        private final int exit;
        private final String out;
        private final String err;

        Result(int exit, String out, String err) {
            this.exit = exit;
            this.out = out;
            this.err = err;
        }
    }
}
