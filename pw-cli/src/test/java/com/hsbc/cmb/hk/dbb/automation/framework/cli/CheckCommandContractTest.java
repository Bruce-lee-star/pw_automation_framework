package com.hsbc.cmb.hk.dbb.automation.framework.cli;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * {@code pw check} 的契约：三阶段串联、跳过必须说明、失败给退出码 3。
 *
 * <p>不在这里真正跑 Maven：那等于在单测里再跑一遍全量构建。构建阶段用 {@code --skip-build} 绕开，
 * 验证的是"读报告 / 查文档 / 汇总结论"这条链路本身。</p>
 */
public class CheckCommandContractTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    @Test
    public void skippingEverythingIsAUsageError() {
        Result result = run("check", "--skip-build", "--skip-coverage", "--skip-docs");

        assertEquals(PwCli.EXIT_USAGE, result.exit);
        assertTrue(result.err.contains("全被跳过"));
    }

    @Test
    public void cleanFixturePasses() throws Exception {
        Path root = cleanRoot();

        Result result = withRoot(root, "check", "--skip-build");

        assertEquals(result.err, PwCli.EXIT_OK, result.exit);
        assertTrue(result.out.contains("[OK] 覆盖率"));
        assertTrue(result.out.contains("[OK] 文档"));
        try (Stream<Path> stream = Files.list(root.resolve("tmp").resolve("pw-check"))) {
            Path dir = stream.findFirst().orElseThrow(() -> new AssertionError("未创建 pw-check 目录"));
            assertTrue("每次检查都要留一份可复核的报告",
                    Files.isRegularFile(dir.resolve("check.json")));
        }
    }

    @Test
    public void coverageFloorFailureIsReportedAndDetailed() throws Exception {
        Path root = cleanRoot();

        Result result = withRoot(root, "check", "--skip-build", "--skip-docs", "--min-line", "90");

        assertEquals(result.err, PwCli.EXIT_FAILED, result.exit);
        assertTrue(result.out.contains("低于下限 90%"));
        Path runDir;
        try (Stream<Path> stream = Files.list(root.resolve("tmp").resolve("pw-check"))) {
            runDir = stream.findFirst().orElseThrow(() -> new AssertionError("未创建 pw-check 目录"));
        }
        JsonNode detail = MAPPER.readTree(runDir.resolve("coverage.json").toFile());
        assertEquals(90, detail.get("minLinePercent").asInt());
        assertEquals(1, detail.get("violations").size());
        assertEquals("pw-core", detail.get("modules").get(0).get("name").asText());
        assertEquals(80, detail.get("modules").get(0).get("lineCovered").asInt());
    }

    @Test
    public void customFloorIsShownInTheStageDetail() throws Exception {
        Path root = cleanRoot();

        Result result = withRoot(root, "check", "--skip-build", "--skip-docs", "--min-line", "70");

        assertEquals(result.err, PwCli.EXIT_OK, result.exit);
        assertTrue(result.out.contains("行>=70%，分支>=50%"));
    }

    @Test
    public void invalidCoverageFloorIsAUsageError() {
        Result result = run("check", "--min-branch", "101");

        assertEquals(PwCli.EXIT_USAGE, result.exit);
        assertTrue(result.err.contains("0–100"));
    }

    @Test
    public void missingCoverageReportsFailWithFailureExit() throws Exception {
        Path root = folder.newFolder("bare").toPath();
        Files.writeString(root.resolve("README.md"), "# 空仓库\n", StandardCharsets.UTF_8);

        Result result = withRoot(root, "check", "--skip-build", "--skip-docs");

        assertEquals(PwCli.EXIT_FAILED, result.exit);
        assertTrue("缺报告必须说清楚缺什么", result.out.contains("jacoco.xml")
                || result.err.contains("jacoco.xml"));
    }

    @Test
    public void deadLinkFailsTheCheck() throws Exception {
        Path root = cleanRoot();
        Files.writeString(root.resolve("README.md"),
                "[死链](docs/gone.md)\n", StandardCharsets.UTF_8);

        Result result = withRoot(root, "check", "--skip-build", "--skip-coverage");

        assertEquals(PwCli.EXIT_FAILED, result.exit);
        assertTrue(result.err.contains("docs/gone.md"));
    }

    @Test
    public void jsonReportsEveryStageWithSkippedReasons() throws Exception {
        Path root = cleanRoot();

        Result result = withRoot(root, "check", "--skip-build", "--json");

        assertEquals(result.err, PwCli.EXIT_OK, result.exit);
        JsonNode json = MAPPER.readTree(result.out);
        assertEquals(0, json.get("exitCode").asInt());
        assertEquals(3, json.get("stages").size());
        assertEquals("skipped", json.get("stages").get(0).get("status").asText());
        assertTrue(json.get("stages").get(0).get("detail").asText().contains("--skip-build"));
        assertEquals("ok", json.get("stages").get(1).get("status").asText());
        assertEquals("ok", json.get("stages").get(2).get("status").asText());
    }

    @Test
    public void unknownOptionIsUsageError() {
        Result result = run("check", "--nope");

        assertEquals(PwCli.EXIT_USAGE, result.exit);
        assertTrue(result.err.contains("--nope"));
    }

    /** 一个"报告齐全、文档无死链"的假仓库根。 */
    private Path cleanRoot() throws IOException {
        Path root = folder.newFolder("clean").toPath();
        Path jacoco = Files.createDirectories(root.resolve("pw-core").resolve("target").resolve("site")
                .resolve("jacoco"));
        Files.writeString(jacoco.resolve("jacoco.xml"), """
                <?xml version="1.0" encoding="UTF-8"?>
                <report name="pw-core">
                  <counter type="LINE" missed="20" covered="80"/>
                  <counter type="BRANCH" missed="5" covered="15"/>
                </report>
                """, StandardCharsets.UTF_8);
        Path docs = Files.createDirectories(root.resolve("docs"));
        Files.writeString(docs.resolve("index.md"), "# 索引\n", StandardCharsets.UTF_8);
        Files.writeString(root.resolve("README.md"), "[文档](docs/index.md)\n", StandardCharsets.UTF_8);
        return root;
    }

    private static Result withRoot(Path root, String... args) {
        String previous = System.getProperty("pw.root");
        System.setProperty("pw.root", root.toString());
        try {
            return run(args);
        } finally {
            if (previous == null) {
                System.clearProperty("pw.root");
            } else {
                System.setProperty("pw.root", previous);
            }
        }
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
