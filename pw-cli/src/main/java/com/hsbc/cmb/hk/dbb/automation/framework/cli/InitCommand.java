package com.hsbc.cmb.hk.dbb.automation.framework.cli;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.SAXException;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * {@code pw init}：生成一个<b>能直接跑通</b>的最小用例工程骨架。
 *
 * <h2>为什么需要它</h2>
 * <p>文档里的目录约定（{@code features} / {@code glue} / {@code steps} / {@code pages}）和"业务侧必须自带
 * junit 与 cucumber-junit"这类约束，只写在文档里就没有人守得住：新工程照抄一份过期 pom，
 * 第一次 `pw run` 才在依赖解析上失败。把骨架交给命令生成，版本号从框架根 pom 里读，
 * 骨架与框架就不会各自漂移。</p>
 *
 * <h2>骨架里为什么是浏览器用例</h2>
 * <p>骨架要证明的是「Runner → Glue → Steps → Page → 报告」这条链路通，而不是"框架能编译"。
 * 但骨架<b>不访问任何外部站点</b>：页面内容由用例自己写进空白页，因此离线也能跑通——
 * 拿一个内网页面当第一个用例，等于让新人在第一步就卡在环境上。</p>
 *
 * <h2>不覆盖原则</h2>
 * <p>与 {@code pw setup} 一致：目标文件已存在且内容不同 → 默认拒绝（退出码 2），要覆盖必须 {@code --force}。
 * 骨架只写自己那几个文件，不删除目录里的其它内容。</p>
 */
final class InitCommand implements PwCommand {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 缺省目标目录：与 {@code pw run} 的缺省用例工程、文档里的目录约定一致。 */
    static final String DEFAULT_DIR = "test-automation";

    /** 缺省 Java 包：生成的 Runner / Glue / Steps / Page 都挂在其下。 */
    static final String DEFAULT_PACKAGE = "com.hsbc.cmb.hk.dbb.automation.tests";

    /** 包名只允许小写标识符（生成的是目录路径，大小写混写会踩文件系统大小写不敏感的坑）。 */
    private static final Pattern PACKAGE = Pattern.compile("[a-z][a-z0-9_]*(\\.[a-z][a-z0-9_]*)+");

    /** 版本属性：从框架根 pom 读取，避免骨架里写死一套会过期的版本号。 */
    private static final List<String> REQUIRED_PROPERTIES = List.of(
            "cucumber.version", "junit.version", "logback.version");

    /** 骨架用例：不访问任何外部站点，因此离线可跑。 */
    private static final String FEATURE = """
            @smoke @v1
            Feature: 骨架自检

              这条用例验证「Runner -> Glue -> Steps -> Page -> 报告」这条链路是通的。
              页面内容由用例自己写进空白页，因此它不访问任何外部站点，离线也能跑。

              Scenario: 标题写入后可读回
                Given 打开一个空白页面
                When 把标题写成 "pw smoke"
                Then 页面标题应该是 "pw smoke"
            """;

    /** 骨架自检用的功能名（同时是目录名、包段与标签）。 */
    private static final String SMOKE_FUNCTION = "smoke";

    /** 需求树说明：随骨架一起生成，省得"需求该放哪"只能靠问人。 */
    private static final String REQUIREMENTS_README = """
            # 需求

            按**功能**组织，同一功能的需求变化用**版本目录**表达：

            ```
            requirements/
              login/
                v1/requirement.md      该版本的需求正文（完整、自包含）
                v2/requirement.md
                api/
                  login-submit.md      该功能牵扯的接口需求（一接口一份）
            ```

            `pw gen --function login --version v2` 读的就是
            `requirements/login/v2/requirement.md`。

            ## 版本为什么要用目录

            每次生成都要能回答"这份脚本是从哪一版需求生成的"。目录天然能回答；
            靠 git 历史回答，则在"改了哪一版"上要靠人记。

            每版写**完整**需求（不是增量）：生成器只读一个文件，结果与读取顺序无关；
            版本之间的差异交给 `git diff` 看。

            ## 接口需求怎么写

            一个接口一份文件，字段值 → 期望结果用表格表达，一行一个案例：

            ```
            ## POST /api/login

            | username | password | status | code               |
            |----------|----------|--------|---------------------|
            | ""       | Secret#1 | 400    | USERNAME_REQUIRED   |
            | alice    | 123456   | 400    | PASSWORD_TOO_SHORT  |
            | alice    | Secret#1 | 200    | OK                  |
            ```

            表格的一行对应**一条独立 Scenario**（不合并成 Scenario Outline 的 Examples）。

            断言列（status / code）必须在表里 —— 否则"不同字段值有不同结果"就退回成代码里的
            if/else，也无法从需求文本确定性生成。

            表格必须**紧跟在 `## METHOD /path` 标题下面**。文档标题（`# 登录的接口案例`）、
            章节标题（`## 正常流程`）都会被跳过；章节标题下的表格没有接口归属，
            生成时会报错（不会静默算到上一个接口头上）。

            为什么不合成 Scenario Outline：实测过 `rerunFailingTestsCount` 两种运行器
            （Cucumber JUnit4 与 JUnit Platform）—— Outline 与独立 Scenario 的重跑粒度
            **相同**：都只重跑失败的那一行/那条，已成功的从不重跑。但报告口径不同：
            Outline 的多行会被折叠成**一个**父 outcome（"一个数据驱动场景"），
            独立 Scenario 则是各算各的 outcome。哪个案例失败、哪个通过了，
            在折叠视图里要下钻才看得到，独立 Scenario 一眼可见 —— 排查时这个差别更值钱。

            ## 生成的 feature 里有什么

            **只有 UI 行为**：需求正文的页面动作，加上案例表那一行的字段取值
            （表格列名与需求正文的输入字段同名时，这一行的取值顶替正文的取值）。

            **没有 api 校验步骤**。接口的 monitor / 断言 / mock / modify / delay
            取决于每条用例当下的业务诉求，由使用者在**运行时动态编排**
            （用 route DSL 监听接口拿响应，需要时再 mock / modify / delay）。

            表格里的期望（status / code）不会丢：它们落在生成的 Steps 类的
            `API_EXPECTATIONS` 清单里（场景名 → 期望规格），运行时要做断言或造夹具
            时从这张表取即可。

            ## 断言列的写法

            `status` 必须是整数（HTTP 状态码）。

            `code` 的类型由写法决定：**裸数字按 JSON 数字断言，带引号按 JSON 字符串断言**
            （框架比较 `$.code` 的口径是"两边都是 Number 才按数值比，否则按 equals"，
            类型猜错就是一次必然的假红）。例如业务码是 `0` 就写 `0`，
            是字符串 `"0"` 就写 `"0"`。
            """;

    @Override
    public String name() {
        return "init";
    }

    @Override
    public String summary() {
        return "生成最小可跑用例工程骨架";
    }

    @Override
    public String usage() {
        return """
                用法：pw init [options]

                生成一个最小用例工程（缺省 test-automation/）：
                  pom.xml                                   依赖框架产物，自带 junit / cucumber-junit
                  src/test/resources/features/function/      Gherkin 用例（含一个不访问外部站点的骨架用例）
                  src/test/java/<pkg>/<function>/{glue,steps,page}/   Glue / Steps / Page 四层
                  requirements/README.md                    需求树约定（功能 / 版本 / 接口案例表）
                  pw.conf                                   产物落点配置（pw gen 与 pw init 共用）
                  README.md、.gitignore

                  --dir <path>      目标目录，缺省 test-automation（相对框架根）
                  --package <pkg>   Java 包名，缺省 com.hsbc.cmb.hk.dbb.automation.tests
                  --force           目标文件已存在且内容不同时允许覆盖
                  --json            输出机器可读结果

                前置：先执行 install.cmd（框架构件要装进本地仓库，骨架才解析得到依赖）。

                退出码：0 生成或已是最新；1 参数非法；2 目标冲突 / 根 pom 不可读
                """;
    }

    @Override
    public int run(CliOptions options, PrintStream out, PrintStream err) {
        options.requireOnly("dir", "package", "force", "json");

        Path root = ProjectRoot.locate();
        Path dir = ProjectRoot.resolve(root, options.getOr("dir", DEFAULT_DIR));
        String packageName = parsePackage(options.getOr("package", DEFAULT_PACKAGE));
        boolean force = options.flag("force");

        String guard = guardTarget(root, dir);
        if (guard != null) {
            err.println(guard);
            return PwCli.EXIT_INPUT;
        }

        FrameworkInfo framework;
        try {
            framework = frameworkInfo(root);
        } catch (IOException | SAXException e) {
            err.println("无法读取框架根 pom（骨架依赖坐标与版本的唯一来源）：" + root.resolve("pom.xml"));
            err.println("  原因：" + e.getMessage());
            err.println("提示：在框架仓库根目录执行 pw init。");
            return PwCli.EXIT_INPUT;
        }

        Map<String, String> files = render(dir, packageName, framework);

        List<String> conflicts = conflicts(dir, files);
        if (!conflicts.isEmpty() && !force) {
            err.println("目标目录里已有同名但内容不同的文件：" + dir);
            for (String name : conflicts) {
                err.println("  " + name);
            }
            err.println("确认覆盖请加 --force（文件可能被本地改过，默认不覆盖）。");
            return PwCli.EXIT_INPUT;
        }

        List<String> written = new ArrayList<>();
        List<String> unchanged = new ArrayList<>();
        try {
            for (Map.Entry<String, String> entry : files.entrySet()) {
                Path target = dir.resolve(entry.getKey());
                if (entry.getValue().equals(readSilently(target))) {
                    unchanged.add(entry.getKey());
                    continue;
                }
                Path parent = target.getParent();
                if (parent != null) {
                    Files.createDirectories(parent);
                }
                Files.writeString(target, entry.getValue(), StandardCharsets.UTF_8);
                written.add(entry.getKey());
            }
        } catch (IOException e) {
            err.println("写入失败：" + e.getMessage());
            return PwCli.EXIT_INPUT;
        }

        boolean installed = Files.isDirectory(ProjectRoot.libDir(root));
        if (options.flag("json")) {
            out.println(toJson(root, dir, packageName, framework, written, unchanged, installed));
        } else {
            printText(root, dir, packageName, framework, written, unchanged, installed, out);
        }
        return PwCli.EXIT_OK;
    }

    // ------------------------------------------------------------------
    // 校验
    // ------------------------------------------------------------------

    static String parsePackage(String raw) {
        String value = raw == null ? "" : raw.trim();
        if (!PACKAGE.matcher(value).matches()) {
            throw new IllegalArgumentException("--package 必须是全小写的 Java 包名（至少两段），实际：" + raw);
        }
        return value;
    }

    /** @return 拒绝原因；{@code null} 表示可以写 */
    private static String guardTarget(Path root, Path dir) {
        if (Files.isRegularFile(dir)) {
            return "目标是一个文件，不是目录：" + dir;
        }
        if (dir.equals(root) || Files.isRegularFile(dir.resolve("pw-cli").resolve("pom.xml"))) {
            //  写进去会覆盖框架自己的 pom.xml，把仓库变成"用例工程"。
            return "拒绝在框架根目录生成骨架：" + dir + "（这是框架仓库本身，不是用例工程）";
        }
        return null;
    }

    private static List<String> conflicts(Path dir, Map<String, String> files) {
        List<String> conflicts = new ArrayList<>();
        for (Map.Entry<String, String> entry : files.entrySet()) {
            Path target = dir.resolve(entry.getKey());
            if (Files.isRegularFile(target) && !entry.getValue().equals(readSilently(target))) {
                conflicts.add(entry.getKey());
            }
        }
        return conflicts;
    }

    // ------------------------------------------------------------------
    // 坐标与版本：唯一来源是框架根 pom
    // ------------------------------------------------------------------

    /**
     * 框架坐标（{@code groupId} + 依赖版本）。
     *
     * <p><b>为什么 groupId 也要读 pom</b>：Maven 坐标是 {@code com.hsbc.cmb.dbb.hk.automation}，
     * 而 Java 包名是 {@code com.hsbc.cmb.hk.dbb.automation.*} —— 两者段序不同、极易写反。
     * 写反的后果不是编译错误，而是"依赖找不到"：本地仓库路径对不上，Maven 会去远端找一个根本不存在的坐标。</p>
     */
    record FrameworkInfo(String groupId, Map<String, String> versions) {
    }

    static FrameworkInfo frameworkInfo(Path root) throws IOException, SAXException {
        Path pom = root.resolve("pom.xml");
        if (!Files.isRegularFile(pom)) {
            throw new IOException("缺少 " + pom);
        }
        Document document = SafeXml.newBuilder().parse(pom.toFile());
        String groupId = directChildText(document.getDocumentElement(), "groupId");
        if (groupId.isBlank()) {
            throw new IOException("框架根 pom 缺少 groupId");
        }
        Map<String, String> versions = new LinkedHashMap<>();
        NodeList properties = document.getElementsByTagName("properties");
        if (properties.getLength() > 0) {
            NodeList children = ((Element) properties.item(0)).getChildNodes();
            for (int i = 0; i < children.getLength(); i++) {
                Node node = children.item(i);
                if (node.getNodeType() == Node.ELEMENT_NODE) {
                    versions.put(node.getNodeName(), node.getTextContent().trim());
                }
            }
        }
        List<String> missing = new ArrayList<>();
        for (String key : REQUIRED_PROPERTIES) {
            String value = versions.get(key);
            if (value == null || value.isBlank()) {
                missing.add(key);
            }
        }
        if (!missing.isEmpty()) {
            throw new IOException("框架根 pom 缺少版本属性：" + String.join(", ", missing));
        }
        return new FrameworkInfo(groupId, Map.copyOf(versions));
    }

    /** 只取直接子元素：{@code <parent>} 里也有 {@code groupId}，按标签名全量取会拿到父工程的值。 */
    private static String directChildText(Element parent, String name) {
        NodeList children = parent.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node node = children.item(i);
            if (node.getNodeType() == Node.ELEMENT_NODE && name.equals(node.getNodeName())) {
                return node.getTextContent().trim();
            }
        }
        return "";
    }

    // ------------------------------------------------------------------
    // 骨架内容
    // ------------------------------------------------------------------

    /** 相对路径 → 文件内容（顺序即写入顺序，也决定输出里的文件清单顺序）。 */
    static Map<String, String> render(Path dir, String packageName, FrameworkInfo framework) {
        String artifactId = artifactId(dir);
        ArtifactLayout layout = ArtifactLayout.forPackage(dir, packageName);
        ArtifactLayout.Targets targets = layout.targets(SMOKE_FUNCTION, ArtifactLayout.DEFAULT_VERSION);
        String packagePath = "src/test/java/" + packageName.replace('.', '/');
        Map<String, String> files = new LinkedHashMap<>();
        files.put("pom.xml", renderPom(artifactId, framework));
        files.put(rel(dir, targets.featureFile()), FEATURE);
        files.put(packagePath + "/CucumberTestRunnerTest.java", renderRunner(packageName));
        files.put(rel(dir, targets.glueFile()), renderGlue(targets.gluePackage(), targets.stepsPackage()));
        files.put(rel(dir, targets.stepsFile()), renderSteps(targets.stepsPackage(), targets.pagePackage()));
        files.put(rel(dir, targets.pageFile()), renderPage(targets.pagePackage()));
        files.put("pw.conf", renderPwConf(packageName));
        files.put("requirements/README.md", REQUIREMENTS_README);
        files.put(".gitignore", "/target/\n");
        files.put("README.md", renderReadme(artifactId, packageName));
        return files;
    }

    /** 目标文件相对工程根的路径（统一用 {@code /}，Windows 下也能直接写进文档）。 */
    private static String rel(Path dir, Path file) {
        Path base = dir.toAbsolutePath().normalize();
        Path target = file.toAbsolutePath().normalize();
        Path relative = base.relativize(target);
        return relative.toString().replace('\\', '/');
    }

    /** 目录名转 Maven {@code artifactId}：只保留字母数字与 {@code . _ -}，小写。 */
    static String artifactId(Path dir) {
        Path fileName = dir.getFileName();
        String raw = fileName == null ? "" : fileName.toString();
        StringBuilder sb = new StringBuilder();
        for (char ch : raw.toLowerCase(Locale.ROOT).toCharArray()) {
            boolean allowed = (ch >= 'a' && ch <= 'z') || (ch >= '0' && ch <= '9') || ch == '.' || ch == '_' || ch == '-';
            sb.append(allowed ? ch : '-');
        }
        String value = sb.toString().replaceAll("-{2,}", "-").replaceAll("^-|-$", "");
        return value.isEmpty() ? "test-automation" : value;
    }

    /**
     * 模板占位符替换（{@code ${name}}）。
     *
     * <p>不用 {@code String.formatted}：模板是"要写进盘的文件内容"，里面的 {@code \n} 是故意的，
     * 而 {@code %s} 语义会让 SpotBugs 报「格式串该用 %n」，也会让模板里出现的 {@code %} 变成语法错误。
     * 占位符替换对两边都无害：POM 里 Maven 自己的 <code>${framework.version}</code> 原样保留。</p>
     */
    private static String fill(String template, String... pairs) {
        String out = template;
        for (int i = 0; i + 1 < pairs.length; i += 2) {
            out = out.replace("${" + pairs[i] + "}", pairs[i + 1]);
        }
        return out;
    }

    private static String renderPom(String artifactId, FrameworkInfo framework) {
        Map<String, String> versions = framework.versions();
        return fill("""
                <?xml version="1.0" encoding="UTF-8"?>
                <project xmlns="http://maven.apache.org/POM/4.0.0"
                         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
                         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 http://maven.apache.org/xsd/maven-4.0.0.xsd">
                    <modelVersion>4.0.0</modelVersion>

                    <groupId>${groupId}</groupId>
                    <artifactId>${artifactId}</artifactId>
                    <version>1.0.0-SNAPSHOT</version>
                    <name>${artifactId} (test cases)</name>

                    <properties>
                        <maven.compiler.release>21</maven.compiler.release>
                        <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
                        <framework.version>${frameworkVersion}</framework.version>
                        <cucumber.version>${cucumberVersion}</cucumber.version>
                        <junit.version>${junitVersion}</junit.version>
                        <logback.version>${logbackVersion}</logback.version>
                    </properties>

                    <dependencies>
                        <!-- 框架入口模块：pw-core / pw-reports / cucumber-java / Playwright 随它传递进来。
                             坐标 groupId 与 Java 包名段序不同（dbb.hk vs hk.dbb），这里用的是 Maven 坐标。 -->
                        <dependency>
                            <groupId>${groupId}</groupId>
                            <artifactId>pw-web-ui</artifactId>
                            <version>${framework.version}</version>
                        </dependency>

                        <!-- 业务侧必须自带 junit 与 cucumber-junit：框架把它们置为 provided，不向业务传递版本，
                             所以这里显式声明，版本与上面读到的 cucumber.version 对齐。 -->
                        <dependency>
                            <groupId>junit</groupId>
                            <artifactId>junit</artifactId>
                            <version>${junit.version}</version>
                            <scope>test</scope>
                        </dependency>
                        <dependency>
                            <groupId>io.cucumber</groupId>
                            <artifactId>cucumber-junit</artifactId>
                            <version>${cucumber.version}</version>
                            <scope>test</scope>
                        </dependency>

                        <!-- 框架只依赖 slf4j-api；没有日志实现时控制台会刷满 NOP 告警，盖住真正的失败信息。 -->
                        <dependency>
                            <groupId>ch.qos.logback</groupId>
                            <artifactId>logback-classic</artifactId>
                            <version>${logback.version}</version>
                            <scope>test</scope>
                        </dependency>
                    </dependencies>

                    <build>
                        <plugins>
                            <plugin>
                                <groupId>org.apache.maven.plugins</groupId>
                                <artifactId>maven-surefire-plugin</artifactId>
                                <version>3.2.5</version>
                                <configuration>
                                    <!-- 与框架一致：只认 *Test.java，避免把外部依赖里的测试类扫进来。 -->
                                    <includes>
                                        <include>**/*Test.java</include>
                                    </includes>
                                    <!-- 框架的反射与 Playwright 客户端需要这些开关；缺了会在真机上一路告警。 -->
                                    <argLine>-Dfile.encoding=UTF-8 --add-opens java.base/java.lang=ALL-UNNAMED --add-opens java.base/java.lang.reflect=ALL-UNNAMED --add-opens java.base/java.util=ALL-UNNAMED</argLine>
                                </configuration>
                            </plugin>
                        </plugins>
                    </build>
                </project>
                """, "groupId", framework.groupId(), "artifactId", artifactId,
                "frameworkVersion", PwCli.version(),
                "cucumberVersion", versions.get("cucumber.version"),
                "junitVersion", versions.get("junit.version"),
                "logbackVersion", versions.get("logback.version"));
    }

    private static String renderRunner(String packageName) {
        return fill("""
                package ${package};

                import com.hsbc.cmb.hk.dbb.automation.framework.web.junit.CucumberWithPw;
                import io.cucumber.junit.CucumberOptions;
                import org.junit.runner.RunWith;

                /**
                 * 用例入口：{@code @RunWith(CucumberWithPw)} 让框架补齐报告插件与 ObjectFactory，
                 * 业务无需再声明 {@code plugin} / {@code object-factory}。
                 *
                 * <p>类名以 Test 结尾是刻意的：surefire 缺省只扫 Test 结尾的类，
                 * 叫 IT 只有在另外配置 failsafe 时才会被执行 —— "写了用例却从没跑过"是最难发现的假绿。</p>
                 *
                 * <p>{@code features} / {@code glue} 要写在这里：注解是本工程自己的事实来源，
                 * 换工作目录、从 IDE 单跑都不会漂。框架的 {@code framework.features.root}
                 * 只在注解没声明 {@code features} 时才补位。</p>
                 *
                 * <p>{@code glue} 指到<b>包根</b>而不是某个子包：功能按
                 * {@code <pkg>/<function>/glue} 组织，指窄了会漏掉其它功能的 Glue，
                 * 表现为"用例跑了但步骤全未定义"。</p>
                 */
                @RunWith(CucumberWithPw.class)
                @CucumberOptions(
                        features = "classpath:features",
                        glue = "${package}")
                public class CucumberTestRunnerTest {
                }
                """, "package", packageName);
    }

    private static String renderGlue(String gluePackage, String stepsPackage) {
        return fill("""
                package ${gluePackage};

                import com.hsbc.cmb.hk.dbb.automation.framework.report.annotation.Steps;
                import com.hsbc.cmb.hk.dbb.automation.framework.web.annotations.AutoBrowser;
                import ${stepsPackage}.SmokeSteps;
                import io.cucumber.java.en.Given;
                import io.cucumber.java.en.Then;
                import io.cucumber.java.en.When;

                /**
                 * Glue：只把步骤文本绑到 Steps，不写业务、不碰选择器。
                 *
                 * <p>步骤文本里出现的选择器或断言细节，一旦写进 Glue，业务变更时就要改两处。</p>
                 */
                @AutoBrowser
                public class SmokeGlue {

                    @Steps
                    private SmokeSteps smokeSteps;

                    @Given("打开一个空白页面")
                    public void openBlankPage() {
                        smokeSteps.openBlankPage();
                    }

                    @When("把标题写成 {string}")
                    public void writeTitle(String title) {
                        smokeSteps.writeTitle(title);
                    }

                    @Then("页面标题应该是 {string}")
                    public void titleShouldBe(String expected) {
                        smokeSteps.titleShouldBe(expected);
                    }
                }
                """, "gluePackage", gluePackage, "stepsPackage", stepsPackage);
    }

    private static String renderSteps(String stepsPackage, String pagePackage) {
        return fill("""
                package ${stepsPackage};

                import com.hsbc.cmb.hk.dbb.automation.framework.report.annotation.Step;
                import com.hsbc.cmb.hk.dbb.automation.framework.web.page.factory.PageObjectFactory;
                import ${pagePackage}.SmokePage;

                import static org.junit.Assert.assertEquals;

                /**
                 * Steps：业务编排。这里只做"操作 + 断言"，页面怎么定位由 Page 层负责。
                 *
                 * <p>{@code PageObjectFactory.getPage(...)} 拿到的是当前线程已绑定的页面对象，
                 * 构造期不会启动浏览器 —— 浏览器由框架按用例生命周期托管。</p>
                 */
                public class SmokeSteps {

                    private final SmokePage smokePage = PageObjectFactory.getPage(SmokePage.class);

                    @Step
                    public void openBlankPage() {
                        smokePage.render("blank");
                    }

                    @Step
                    public void writeTitle(String title) {
                        smokePage.render(title);
                    }

                    @Step
                    public void titleShouldBe(String expected) {
                        assertEquals("页面标题与期望不一致", expected, smokePage.title());
                    }
                }
                """, "stepsPackage", stepsPackage, "pagePackage", pagePackage);
    }

    private static String renderPage(String pagePackage) {
        return fill("""
                package ${pagePackage};

                import com.hsbc.cmb.hk.dbb.automation.framework.web.page.base.AbstractManagedPage;

                /**
                 * Page：只描述页面。元素写成字段或方法，Steps 不接触 Playwright 原生 API。
                 *
                 * <p>骨架用 {@code setContent} 造一个不含外链的页面，因此这条用例可以在离线环境跑通；
                 * 换成真实站点时，把 {@link #render(String)} 换成 {@code navigateTo(url)} 即可。</p>
                 */
                public class SmokePage extends AbstractManagedPage {

                    /** 把给定标题渲染进当前页（不发起任何网络请求）。 */
                    public void render(String title) {
                        String escaped = title.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
                        getPage().setContent("<html><head><title>" + escaped + "</title></head>"
                                + "<body><h1>" + escaped + "</h1></body></html>");
                    }

                    /** 当前页面标题。 */
                    public String title() {
                        return getTitle();
                    }
                }
                """, "pagePackage", pagePackage);
    }

    /**
     * 工程内的配置：把「产物落在哪」显式写下来，而不是让每个读代码的人去猜默认值。
     * 覆盖顺序：{@code -D} 系统属性 &gt; 本文件 &gt; 环境变量 &gt; 默认值。
     */
    private static String renderPwConf(String packageName) {
        String packagePath = packageName.replace('.', '/');
        return fill("""
                # 生成产物的落点：pw gen 与 pw init 共用这一套规则。
                # 覆盖顺序：-D 系统属性 > 本文件 > 环境变量 > 框架默认值。

                # 需求树：<root>/<function>/<version>/requirement.md
                pw.requirements.root = requirements

                # Java 源码根：包名由此推导（目录与包名必须同构）
                pw.artifacts.java.root = src/test/java

                # feature：<base>/<function>.<version>.feature
                pw.artifacts.feature.base = src/test/resources/features/function

                # Glue / Steps / Page：<base>/<function>/<role>/<Function><Role>.java
                pw.artifacts.glue.base = src/test/java/${packagePath}/function
                pw.artifacts.steps.base = src/test/java/${packagePath}/function
                pw.artifacts.pages.base = src/test/java/${packagePath}/function
                """, "packagePath", packagePath);
    }

    private static String renderReadme(String artifactId, String packageName) {
        return fill("""
                # ${artifactId}

                由 `pw init` 生成的最小用例工程骨架。

                ## 目录

                ```
                pom.xml
                pw.conf                                     产物落点配置（pw gen 与 pw init 共用）
                requirements/README.md                      需求树约定（功能 / 版本 / 接口案例表）
                src/test/resources/features/function/
                  smoke.v1.feature                           Gherkin 用例（离线可跑）
                src/test/java/${package}/
                  CucumberTestRunnerTest.java                运行入口（@RunWith(CucumberWithPw)）
                  smoke/
                    glue/                                   步骤绑定（@Given/@When/@Then）
                    steps/                                  业务编排（@Step）
                    page/                                   页面对象（extends AbstractManagedPage）
                ```

                ## 功能怎么组织

                一个功能一个目录，需求按版本分目录，产物按角色分目录：

                ```
                requirements/login/v1/requirement.md        需求正文（一版一份，完整自包含）
                requirements/login/api/login-submit.md      该功能的接口需求（字段值 → 结果用表格）
                src/test/resources/features/function/login.v1.feature
                src/test/java/<pkg>/login/glue/LoginGlue.java
                src/test/java/<pkg>/login/steps/LoginSteps.java
                src/test/java/<pkg>/login/page/LoginPage.java
                ```

                生成：把需求写好后 `pw gen --function login --version v1`；
                执行：`pw run --tags "@login and @v1"`。

                ## 跑起来

                前置：框架构件必须已在本地仓库（在框架根目录执行一次 `install.cmd`）。
                之后运行 `pw.cmd run`（缺省就跑 `test-automation/`；本工程不在缺省目录时加 `--module <本目录>`），
                先 `pw.cmd doctor` 确认 JDK 与浏览器就绪。

                日志与 surefire 汇总写在框架根目录的 `target/pw-run/&lt;runId&gt;/run/`。

                ## 三条约定

                1. **Runner 类名以 `Test` 结尾**：surefire 缺省只扫 `*Test.java`，叫 `*IT` 需要另外配 failsafe，
                   否则用例一辈子不会被执行。
                2. **junit / cucumber-junit 必须业务自带**：框架把它们置为 provided，不向业务传递版本。
                3. **骨架用例不访问外部站点**：页面内容由用例自己写入，先证明链路通，再接真实环境。
                """, "artifactId", artifactId, "package", packageName);
    }

    // ------------------------------------------------------------------
    // 输出
    // ------------------------------------------------------------------

    private static void printText(Path root, Path dir, String packageName, FrameworkInfo framework,
                                  List<String> written, List<String> unchanged, boolean installed,
                                  PrintStream out) {
        out.println("pw init —— 生成用例工程骨架");
        out.println("  目录    ：" + dir);
        out.println("  包名    ：" + packageName);
        out.println("  版本    ：框架 " + PwCli.version() + "（cucumber " + framework.versions().get("cucumber.version")
                + " / junit " + framework.versions().get("junit.version") + "）");
        out.println("  写入    ：" + (written.isEmpty() ? "（无，内容已是最新）" : String.join(", ", written)));
        if (!unchanged.isEmpty()) {
            out.println("  未变    ：" + String.join(", ", unchanged));
        }
        if (!installed) {
            out.println();
            out.println("  注意    ：没有 " + ProjectRoot.libDir(root) + " —— 先执行 install.cmd，");
            out.println("            否则骨架解析不到 com.hsbc.cmb.hk.dbb.automation:pw-web-ui。");
        }
        out.println();
        out.println("  下一步：");
        out.println("    1) pw doctor");
        out.println("    2) pw run" + moduleArg(root, dir));
        out.println("    3) 把 src/test/resources/features/function/smoke.v1.feature 换成业务用例");
        out.println("       （需求写进 requirements/<功能>/<版本>/requirement.md，再 pw gen --function <功能>）");
    }

    /**
     * {@code pw run} 的 {@code --module} 参数：缺省目录（{@code test-automation}）是它的默认值，
     * 不必显式传；其它位置必须写出来——在框架根之外的工程只能给绝对路径，否则会被当成"相对根目录"。
     */
    private static String moduleArg(Path root, Path dir) {
        if (dir.equals(root.resolve(DEFAULT_DIR))) {
            return "";
        }
        Path relative = dir.startsWith(root) ? root.relativize(dir) : dir;
        return " --module " + relative;
    }

    private static String toJson(Path root, Path dir, String packageName, FrameworkInfo framework,
                                 List<String> written, List<String> unchanged, boolean installed) {
        ObjectNode rootNode = MAPPER.createObjectNode();
        rootNode.put("dir", dir.toString());
        rootNode.put("package", packageName);
        rootNode.put("frameworkGroupId", framework.groupId());
        rootNode.put("frameworkVersion", PwCli.version());
        rootNode.put("cucumberVersion", framework.versions().get("cucumber.version"));
        rootNode.put("junitVersion", framework.versions().get("junit.version"));
        ArrayNode writtenNode = rootNode.putArray("written");
        written.forEach(writtenNode::add);
        ArrayNode unchangedNode = rootNode.putArray("unchanged");
        unchanged.forEach(unchangedNode::add);
        ObjectNode prerequisites = rootNode.putObject("prerequisites");
        prerequisites.put("frameworkInstalled", installed);
        prerequisites.put("libDir", ProjectRoot.libDir(root).toString());
        return GenCommand.pretty(rootNode);
    }

    private static String readSilently(Path file) {
        try {
            return Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "";
        }
    }
}
