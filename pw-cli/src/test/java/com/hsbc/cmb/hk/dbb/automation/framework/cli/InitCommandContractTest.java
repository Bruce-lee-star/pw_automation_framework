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
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * {@code pw init} 的契约：生成什么、什么时候拒绝写、重复执行是否安全。
 *
 * <p>这里不跑 Maven，也不启动浏览器：骨架"能不能编译、能不能跑"由依赖与环境决定，
 * 单测能守的是<b>更容易腐烂的那部分</b>——文件清单、版本来源、不覆盖语义，
 * 以及生成物里不会出现"注释提前闭合"这类一眼看不出来的语法陷阱。</p>
 */
public class InitCommandContractTest {

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    @Test
    public void generatesSkeletonUnderDefaultDirectory() throws Exception {
        Path root = frameworkRoot();

        Result result = withRoot(root, "init");

        assertEquals(result.err, PwCli.EXIT_OK, result.exit);
        Path project = root.resolve(InitCommand.DEFAULT_DIR);
        assertTrue(Files.isRegularFile(project.resolve("pom.xml")));
        assertTrue(Files.isRegularFile(project.resolve("README.md")));
        assertTrue("产物落点必须写在配置里，否则每个读代码的人都要去猜默认路径",
                Files.isRegularFile(project.resolve("pw.conf")));
        assertTrue("需求树约定要随骨架一起给，否则「需求放哪」只能靠问人",
                Files.isRegularFile(project.resolve("requirements/README.md")));
        assertTrue(Files.isRegularFile(project.resolve("src/test/resources/features/function/smoke.v1.feature")));
        String pkgPath = InitCommand.DEFAULT_PACKAGE.replace('.', '/');
        assertTrue(Files.isRegularFile(project.resolve("src/test/java/" + pkgPath + "/CucumberTestRunnerTest.java")));
        assertTrue(Files.isRegularFile(
                project.resolve("src/test/java/" + pkgPath + "/function/smoke/glue/SmokeGlue.java")));
        assertTrue(Files.isRegularFile(
                project.resolve("src/test/java/" + pkgPath + "/function/smoke/steps/SmokeSteps.java")));
        assertTrue(Files.isRegularFile(
                project.resolve("src/test/java/" + pkgPath + "/function/smoke/page/SmokePage.java")));

        String glue = Files.readString(
                project.resolve("src/test/java/" + pkgPath + "/function/smoke/glue/SmokeGlue.java"),
                StandardCharsets.UTF_8);
        assertTrue("包名必须与目录同构，否则编译不过",
                glue.contains("package " + InitCommand.DEFAULT_PACKAGE + ".function.smoke.glue;"));
        String runner = Files.readString(
                project.resolve("src/test/java/" + pkgPath + "/CucumberTestRunnerTest.java"), StandardCharsets.UTF_8);
        assertTrue("glue 指到包根：按功能分子包后指窄了会漏掉其它功能的 Glue",
                runner.contains("glue = \"" + InitCommand.DEFAULT_PACKAGE + "\""));

        String pom = Files.readString(project.resolve("pom.xml"), StandardCharsets.UTF_8);
        assertTrue("骨架必须依赖框架入口模块", pom.contains("<artifactId>pw-web-ui</artifactId>"));
        assertTrue("业务侧必须自带 cucumber-junit", pom.contains("<artifactId>cucumber-junit</artifactId>"));
        assertTrue("版本要来自框架根 pom，而不是另一套写死的数字", pom.contains("<cucumber.version>7.34.9</cucumber.version>"));
    }

    /**
     * 接口案例表的映射约定：一行一个案例 → <b>一条独立 Scenario</b>，不合成 Scenario Outline。
     *
     * <p>这条约定是需求树与产物之间的接口：写错它，用例的粒度就与需求对不上
     * （Outline 的多行在报告里折叠成一个父 outcome，哪个案例失败要下钻才看得到）。
     * 它写在生成的 {@code requirements/README.md} 里，因此随骨架一起被断言。</p>
     */
    @Test
    public void requirementTreeSaysApiCasesBecomeIndependentScenarios() throws Exception {
        Path root = frameworkRoot();

        Result result = withRoot(root, "init", "--dir", "cases");

        assertEquals(result.err, PwCli.EXIT_OK, result.exit);
        String requirements = Files.readString(root.resolve("cases/requirements/README.md"),
                StandardCharsets.UTF_8);
        assertTrue("api 案例表的映射约定必须写清：一行一个案例",
                requirements.contains("一行一个案例"));
        assertTrue("api 案例表的一行对应一条独立 Scenario，不合成 Scenario Outline",
                requirements.contains("一条独立 Scenario"));
        assertFalse("不得再把 api 案例表映射成 Scenario Outline 的 Examples",
                requirements.contains("对应一条 `Scenario Outline` 的 Examples"));
    }

    /**
     * 生成物的口径必须写进需求 README：feature 只描述 UI 行为，期望落在清单，
     * 路由能力（monitor / 断言 / mock / modify / delay）由业务在运行时动态编排。
     *
     * <p>这条约定决定的是"生成器替谁做决定"：把 api 校验写进 feature 就等于替业务
     * 决定了监控口径，而业务仓的既有做法是按 case 名在 Java 里 switch 出规则。</p>
     */
    @Test
    public void requirementTreeSaysApiRulesStayAtRuntime() throws Exception {
        Path root = frameworkRoot();

        Result result = withRoot(root, "init", "--dir", "cases");

        assertEquals(result.err, PwCli.EXIT_OK, result.exit);
        String requirements = Files.readString(root.resolve("cases/requirements/README.md"),
                StandardCharsets.UTF_8);
        assertTrue("feature 只描述 UI 行为，必须写清",
                requirements.contains("只有 UI 行为"));
        assertTrue("feature 里没有 api 校验步骤，必须写清",
                requirements.contains("没有 api 校验步骤"));
        assertTrue("路由能力由使用者在运行时动态编排，必须写清",
                requirements.contains("运行时动态编排"));
        assertTrue("期望落在 Steps 类的清单里，必须写清",
                requirements.contains("API_EXPECTATIONS"));
        assertTrue("业务码的数字/字符串之分必须写清（类型猜错就是必然的假红）",
                requirements.contains("裸数字按 JSON 数字断言"));
    }

    @Test
    public void customDirectoryAndPackageLandWhereAsked() throws Exception {
        Path root = frameworkRoot();

        Result result = withRoot(root, "init", "--dir", "cases", "--package", "com.example.cases");

        assertEquals(result.err, PwCli.EXIT_OK, result.exit);
        Path runner = root.resolve("cases/src/test/java/com/example/cases/CucumberTestRunnerTest.java");
        assertTrue(Files.isRegularFile(runner));
        assertTrue(Files.readString(runner, StandardCharsets.UTF_8).contains("package com.example.cases;"));
        assertTrue(result.out.contains("pw run --module cases"));
    }

    @Test
    public void modifiedFileIsNotOverwrittenWithoutForce() throws Exception {
        Path root = frameworkRoot();
        Path project = root.resolve("cases");
        assertEquals(PwCli.EXIT_OK, withRoot(root, "init", "--dir", "cases").exit);
        Files.writeString(project.resolve("pom.xml"), "<project/>", StandardCharsets.UTF_8);

        Result refused = withRoot(root, "init", "--dir", "cases");

        assertEquals(PwCli.EXIT_INPUT, refused.exit);
        assertTrue(refused.err.contains("pom.xml"));
        assertTrue("默认不覆盖：本地改动必须还在",
                Files.readString(project.resolve("pom.xml"), StandardCharsets.UTF_8).startsWith("<project/>"));

        Result forced = withRoot(root, "init", "--dir", "cases", "--force");

        assertEquals(forced.err, PwCli.EXIT_OK, forced.exit);
        assertTrue(Files.readString(project.resolve("pom.xml"), StandardCharsets.UTF_8).contains("pw-web-ui"));
    }

    @Test
    public void secondRunChangesNothing() throws Exception {
        Path root = frameworkRoot();
        assertEquals(PwCli.EXIT_OK, withRoot(root, "init", "--dir", "cases").exit);

        Result again = withRoot(root, "init", "--dir", "cases", "--json");

        assertEquals(again.err, PwCli.EXIT_OK, again.exit);
        JsonNode written = new ObjectMapper().readTree(again.out).get("written");
        assertEquals("内容一致时不得重写（会白白改 mtime）", 0, written.size());
    }

    @Test
    public void refusesToGenerateIntoTheFrameworkRoot() throws Exception {
        Path root = frameworkRoot();
        Files.createDirectories(root.resolve("pw-cli"));
        Files.writeString(root.resolve("pw-cli").resolve("pom.xml"), "<project/>", StandardCharsets.UTF_8);

        Result result = withRoot(root, "init", "--dir", ".");

        assertEquals(PwCli.EXIT_INPUT, result.exit);
        assertTrue(result.err.contains("框架根目录"));
        assertFalse("框架的 pom.xml 不得被改写", Files.readString(root.resolve("pom.xml"),
                StandardCharsets.UTF_8).contains("pw-web-ui"));
    }

    @Test
    public void missingVersionPropertyIsInputError() throws Exception {
        Path root = folder.newFolder("no-versions").toPath();
        Files.writeString(root.resolve("pom.xml"), """
                <project>
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>com.hsbc.cmb.dbb.hk.automation</groupId>
                    <properties>
                        <junit.version>4.13.2</junit.version>
                    </properties>
                </project>
                """, StandardCharsets.UTF_8);

        Result result = withRoot(root, "init");

        assertEquals(PwCli.EXIT_INPUT, result.exit);
        assertTrue(result.err.contains("cucumber.version"));
    }

    @Test
    public void unknownOptionIsUsageError() {
        Result result = PwCliRunner.run("init", "--nope");

        assertEquals(PwCli.EXIT_USAGE, result.exit);
        assertTrue(result.err.contains("--nope"));
    }

    @Test
    public void generatedJavaKeepsJavadocBalanced() {
        Map<String, String> files = InitCommand.render(Path.of("test-automation"), InitCommand.DEFAULT_PACKAGE,
                frameworkInfo());

        for (Map.Entry<String, String> entry : files.entrySet()) {
            if (!entry.getKey().endsWith(".java")) {
                continue;
            }
            int opened = count(entry.getValue(), "/**");
            int closed = count(entry.getValue(), "*/");
            assertEquals("Javadoc 提前闭合会让整个文件编译失败：" + entry.getKey(), opened, closed);
        }
    }

    @Test
    public void renderingIsDeterministic() {
        Map<String, String> first = InitCommand.render(Path.of("cases"), InitCommand.DEFAULT_PACKAGE, frameworkInfo());
        Map<String, String> second = InitCommand.render(Path.of("cases"), InitCommand.DEFAULT_PACKAGE, frameworkInfo());

        assertEquals("同一份输入必须生成同一份内容（否则每次 init 都是假冲突）", first, second);
    }

    @Test
    public void dependencyCoordinatesComeFromTheFrameworkPom() {
        Map<String, String> files = InitCommand.render(Path.of("cases"), InitCommand.DEFAULT_PACKAGE,
                frameworkInfo());

        String pom = files.get("pom.xml");
        assertTrue("Maven 坐标是 dbb.hk 段序，不是 Java 包的 hk.dbb 段序",
                pom.contains("<groupId>com.hsbc.cmb.dbb.hk.automation</groupId>"));
        assertFalse("写反段序会让依赖解析去远端找一个不存在的坐标",
                pom.contains("com.hsbc.cmb.hk.dbb.automation</groupId>"));
    }

    private static InitCommand.FrameworkInfo frameworkInfo() {
        return new InitCommand.FrameworkInfo("com.hsbc.cmb.dbb.hk.automation",
                Map.of("cucumber.version", "7.34.9", "junit.version", "4.13.2", "logback.version", "1.5.34"));
    }

    private static int count(String text, String needle) {
        int total = 0;
        for (int i = text.indexOf(needle); i >= 0; i = text.indexOf(needle, i + needle.length())) {
            total++;
        }
        return total;
    }

    /** 一个"有坐标、有版本属性"的框架根：足以让 init 读到它需要的一切。 */
    private Path frameworkRoot() throws IOException {
        Path root = folder.newFolder("framework").toPath();
        Files.writeString(root.resolve("pom.xml"), """
                <project>
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>com.hsbc.cmb.dbb.hk.automation</groupId>
                    <properties>
                        <cucumber.version>7.34.9</cucumber.version>
                        <junit.version>4.13.2</junit.version>
                        <logback.version>1.5.34</logback.version>
                    </properties>
                </project>
                """, StandardCharsets.UTF_8);
        return root;
    }

    private static Result withRoot(Path root, String... args) {
        String previous = System.getProperty("pw.root");
        System.setProperty("pw.root", root.toString());
        try {
            return PwCliRunner.run(args);
        } finally {
            if (previous == null) {
                System.clearProperty("pw.root");
            } else {
                System.setProperty("pw.root", previous);
            }
        }
    }

    /** 调用单入口并捕获输出（只在本测试内部用，避免与其它契约测试的助手类重名）。 */
    private static final class PwCliRunner {

        private PwCliRunner() {
        }

        static Result run(String... args) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ByteArrayOutputStream err = new ByteArrayOutputStream();
            int exit;
            try (PrintStream outStream = new PrintStream(out, true, StandardCharsets.UTF_8);
                 PrintStream errStream = new PrintStream(err, true, StandardCharsets.UTF_8)) {
                exit = PwCli.run(args, outStream, errStream);
            }
            return new Result(exit, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
        }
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
