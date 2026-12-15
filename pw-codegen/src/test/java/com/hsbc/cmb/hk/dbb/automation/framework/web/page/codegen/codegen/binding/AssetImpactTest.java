package com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.codegen.binding;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class AssetImpactTest {

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    private static void write(Path file, String text) throws Exception {
        Path parent = file.getParent();
        if (parent == null) {
            throw new IllegalStateException("test path has no parent: " + file);
        }
        Files.createDirectories(parent);
        Files.writeString(file, text, StandardCharsets.UTF_8);
    }

    /** 需求带来新句子、代码里留下旧句子、页面字段没人引用：三种动作要在一个报告里说清。 */
    @Test
    public void newKeepAndDeleteAreAllReported() throws Exception {
        Path root = folder.newFolder("repo").toPath();
        Path features = root.resolve("src/test/resources/features");
        Path java = root.resolve("src/test/java/tests/function/login");
        write(features.resolve("login.v1.feature"), """
                Feature: login

                  Scenario: maker logs on
                    Given logon DBB "O63_SIT1" environment as user "WP7UAT2_2"
                    Then the home heading is shown
                    And the basket is empty
                """);
        write(java.resolve("steps/LoginSteps.java"), """
                class LoginSteps {
                    @Given("logon DBB {string} environment as user {string}")
                    void logon(String env, String user) {
                        page.usernameInput().fill(user);
                    }

                    @Then("the home heading is shown")
                    void home() {}
                }
                """);
        write(java.resolve("page/LoginPage.java"), """
                class LoginPage {
                    @RoleElement(name = "username")
                    RoleElement usernameInput;

                    @RoleElement(name = "forgotten")
                    RoleElement legacyBanner;
                }
                """);

        AssetImpact.Report report = AssetImpact.assess("UPDATE", features, features, root.resolve("src/test/java"),
                java.resolve("glue/LoginGlue.java"), java.resolve("steps/LoginSteps.java"),
                java.resolve("page/LoginPage.java"));

        List<AssetImpact.Item> created = report.by(AssetImpact.Action.NEW);
        assertEquals(1, created.size());
        assertEquals("the basket is empty", created.get(0).symbol());

        List<AssetImpact.Item> deleted = report.by(AssetImpact.Action.DELETE);
        assertEquals(1, deleted.size());
        assertEquals("legacyBanner", deleted.get(0).symbol());
        assertEquals("pageObject", deleted.get(0).role());

        assertEquals("UPDATE", report.featureRole());
        assertTrue(report.markdown(), report.markdown().contains("--prune-orphans"));
    }

    /** 判定范围是本功能目录，不是"这一个文件"：兄弟文件里的旧定义同样是孤儿。 */
    @Test
    public void siblingFilesInTheSameFunctionAreJudgedToo() throws Exception {
        Path root = folder.newFolder("repo-sibling").toPath();
        Path features = root.resolve("src/test/resources/features");
        Path modules = root.resolve("src/test/java/tests/function/logon");
        write(features.resolve("logon.v1.feature"), """
                Feature: logon

                  Scenario: maker logs on
                    Then the home heading is shown
                """);
        write(modules.resolve("steps/LogonSteps.java"), """
                class LogonSteps {
                    @Then("the home heading is shown")
                    void home() {}
                }
                """);
        write(modules.resolve("steps/LegacyLogonSteps.java"), """
                class LegacyLogonSteps {
                    @Then("the old dashboard is shown")
                    void oldDashboard() {}
                }
                """);

        AssetImpact.Report report = AssetImpact.assess("UPDATE", features, features, root.resolve("src/test/java"),
                null, modules.resolve("steps/LogonSteps.java"), null);

        List<AssetImpact.Item> deleted = report.by(AssetImpact.Action.DELETE);
        assertEquals(1, deleted.size());
        assertEquals("the old dashboard is shown", deleted.get(0).symbol());
        assertTrue("报告要指出孤儿在哪个文件", deleted.get(0).file().endsWith("LegacyLogonSteps.java"));
        assertEquals(1, report.count(AssetImpact.Action.KEEP));
    }

    /** 老仓把 steps 放在别处时，不猜、不动手：给 0 个删除候选 + 一句"先查布局"。 */
    @Test
    public void missingLayoutYieldsNoOrphanVerdict() throws Exception {
        Path root = folder.newFolder("repo-layout").toPath();
        Path features = root.resolve("src/test/resources/features");
        write(features.resolve("logon.v1.feature"), """
                Feature: logon

                  Scenario: maker logs on
                    Then the home heading is shown
                """);
        //  真实定义在 tests/steps，配置的落点 tests/function/logon/steps 并不存在
        write(root.resolve("src/test/java/tests/steps/LogonSteps.java"), """
                class LogonSteps {
                    @Then("the home heading is shown")
                    void home() {}
                }
                """);

        AssetImpact.Report report = AssetImpact.assess("UPDATE", features,
                features.resolve("logon.v1.feature"), root.resolve("src/test/java"),
                root.resolve("src/test/java/tests/function/logon/glue/LogonGlue.java"),
                root.resolve("src/test/java/tests/function/logon/steps/LogonSteps.java"),
                root.resolve("src/test/java/tests/function/logon/page/LogonPage.java"));

        assertEquals("布局对不上时不能乱判孤儿", 0, report.count(AssetImpact.Action.DELETE));
        assertTrue("要告诉人先去看盘点", report.markdown().contains("--inventory"));
    }

    /** 需求改掉一句话之后，旧定义没人引用：它是孤儿，要能删。 */
    @Test
    public void definitionWithoutAnyFeatureStepIsOrphan() throws Exception {
        Path root = folder.newFolder("repo-orphan").toPath();
        Path features = root.resolve("src/test/resources/features");
        Path modules = root.resolve("src/test/java/tests/function/logon");
        write(features.resolve("logon.v1.feature"), """
                Feature: logon

                  Scenario: maker logs on
                    Given logon DBB "O63_SIT1" environment as user "WP7UAT2_2"
                    Then the home heading is shown
                """);
        write(modules.resolve("steps/LogonSteps.java"), """
                class LogonSteps {
                    @Given("logon DBB {string} environment as user {string}")
                    void logon(String env, String user) {}

                    @Then("the old dashboard is shown")
                    void oldDashboard() {}
                }
                """);

        AssetImpact.Report report = AssetImpact.assess("UPDATE", features, features, root.resolve("src/test/java"),
                null, modules.resolve("steps/LogonSteps.java"), null);

        List<AssetImpact.Item> deleted = report.by(AssetImpact.Action.DELETE);
        assertEquals(1, deleted.size());
        assertEquals("the old dashboard is shown", deleted.get(0).symbol());
        assertFalse("还用着的那句不能被判成孤儿",
                deleted.stream().anyMatch(i -> i.symbol().contains("logon DBB")));
    }

    /** 同一句式出现两次只报一条 NEW，并给出该补到哪个 steps 文件。 */
    @Test
    public void newStepsAreDeduplicatedAndCarryLandingFile() throws Exception {
        Path root = folder.newFolder("repo-new-dedup").toPath();
        Path features = root.resolve("src/test/resources/features");
        Path modules = root.resolve("src/test/java/tests/function/logon");
        write(features.resolve("login.v1.feature"), """
                Feature: login

                  Scenario: maker logs on
                    Then a missing step
                    And a missing step
                """);

        AssetImpact.Report report = AssetImpact.assess("UPDATE", features.resolve("login.v1.feature"),
                features.resolve("login.v1.feature"), root.resolve("src/test/java"),
                null, modules.resolve("steps/LogonSteps.java"), null);

        assertEquals(1, report.count(AssetImpact.Action.NEW));
        AssetImpact.Item missing = report.by(AssetImpact.Action.NEW).get(0);
        assertEquals("a missing step", missing.symbol());
        assertTrue("NEW 要带落点", missing.file().endsWith("steps/LogonSteps.java"));
    }

    /** glue 与 steps 落在同一目录时，同一批定义只报一遍。 */
    @Test
    public void glueAndStepsInSameDirectoryAreJudgedOnce() throws Exception {
        Path root = folder.newFolder("repo-same-dir").toPath();
        Path features = root.resolve("src/test/resources/features");
        Path stepsDir = root.resolve("src/test/java/tests/function/logon/steps");
        write(features.resolve("login.v1.feature"), """
                Feature: login

                  Scenario: maker logs on
                    Then the home heading is shown
                """);
        write(stepsDir.resolve("LogonSteps.java"), """
                class LogonSteps {
                    @Then("the home heading is shown")
                    void home() {}
                }
                """);

        AssetImpact.Report report = AssetImpact.assess("UPDATE", features, features,
                root.resolve("src/test/java"), stepsDir.resolve("LogonGlue.java"),
                stepsDir.resolve("LogonSteps.java"), null);

        assertEquals("同目录只判一次", 1, report.count(AssetImpact.Action.KEEP));
        assertEquals(0, report.count(AssetImpact.Action.DELETE));
    }

    /** 本地化 Gherkin 关键字必须能读到步骤，否则中文 feature 会把所有定义误判成孤儿。 */
    @Test
    public void localizedKeywordsAreRecognized() throws Exception {
        Path root = folder.newFolder("repo-localized").toPath();
        Path features = root.resolve("src/test/resources/features");
        Path modules = root.resolve("src/test/java/tests/function/logon");
        write(features.resolve("logon.v1.feature"), """
                Feature: 登录

                  场景: 用户登录
                    假如 用户已打开首页
                    那么 首页标题可见
                """);
        write(modules.resolve("steps/LogonSteps.java"), """
                class LogonSteps {
                    @Given("用户已打开首页")
                    void open() {}

                    @Then("首页标题可见")
                    void home() {}
                }
                """);

        AssetImpact.Report report = AssetImpact.assess("UPDATE", features, features,
                root.resolve("src/test/java"), null, modules.resolve("steps/LogonSteps.java"), null);

        assertEquals("中文步骤应命中定义", 0, report.count(AssetImpact.Action.DELETE));
        assertEquals(2, report.count(AssetImpact.Action.KEEP));
    }

    /** 录制草稿不算资产，不能阻止正式 feature 已不再引用的定义被判孤儿。 */
    @Test
    public void agentCaseDraftsDoNotProtectOrphans() throws Exception {
        Path root = folder.newFolder("repo-draft").toPath();
        Path features = root.resolve("src/test/resources/features");
        Path modules = root.resolve("src/test/java/tests/function/logon");
        write(features.resolve("logon.v1.feature"), """
                Feature: logon

                  Scenario: maker logs on
                    Then the home heading is shown
                """);
        write(features.resolveSibling("agent-cases/draft.feature"), """
                Feature: draft
                  Scenario: old flow
                    Then the old dashboard is shown
                """);
        write(modules.resolve("steps/LogonSteps.java"), """
                class LogonSteps {
                    @Then("the old dashboard is shown")
                    void oldDashboard() {}
                }
                """);

        AssetImpact.Report report = AssetImpact.assess("UPDATE", features, features,
                root.resolve("src/test/java"), null, modules.resolve("steps/LogonSteps.java"), null);

        assertEquals("草稿引用不算数", 1, report.count(AssetImpact.Action.DELETE));
    }

    /** feature 存在但一行都读不到时，禁止产出删除候选并写 note。 */
    @Test
    public void unreadableFeatureStepsSuppressDeletion() throws Exception {
        Path root = folder.newFolder("repo-unreadable").toPath();
        Path features = root.resolve("src/test/resources/features");
        Path modules = root.resolve("src/test/java/tests/function/logon");
        write(features.resolve("logon.v1.feature"), "# some unsupported dialect\nFeature: logon\n");
        write(modules.resolve("steps/LogonSteps.java"), """
                class LogonSteps {
                    @Then("the old dashboard is shown")
                    void oldDashboard() {}
                }
                """);

        AssetImpact.Report report = AssetImpact.assess("UPDATE", features, features,
                root.resolve("src/test/java"), null, modules.resolve("steps/LogonSteps.java"), null);

        assertEquals("读不到步骤时不能删", 0, report.count(AssetImpact.Action.DELETE));
        assertTrue(report.markdown(), report.markdown().contains("deletion suppressed"));
    }

    /** 字段名是别的标识符前缀时不得误判成"被引用"（userInput ≠ userInputLabel）。 */
    @Test
    public void fieldPrefixIsNotAReference() throws Exception {
        Path root = folder.newFolder("repo-field-prefix").toPath();
        Path features = root.resolve("src/test/resources/features");
        Path modules = root.resolve("src/test/java/tests/function/logon");
        write(features.resolve("logon.v1.feature"), """
                Feature: logon

                  Scenario: maker logs on
                    Then the home heading is shown
                """);
        write(modules.resolve("page/LoginPage.java"), """
                class LoginPage {
                    @RoleElement(name = "input")
                    RoleElement userInput;
                }
                """);
        write(modules.resolve("steps/LoginSteps.java"), """
                class LoginSteps {
                    @Then("the home heading is shown")
                    void home() {
                        page.userInputLabel().click();
                    }
                }
                """);

        AssetImpact.Report report = AssetImpact.assess("UPDATE", features, features,
                root.resolve("src/test/java"), null, modules.resolve("steps/LoginSteps.java"),
                modules.resolve("page/LoginPage.java"));

        assertEquals("仅前缀相同不算引用", 1, report.count(AssetImpact.Action.DELETE));
        assertEquals("userInput", report.by(AssetImpact.Action.DELETE).get(0).symbol());
    }

    /** 步骤定义即使没有 feature 引用，只要被其它 Java 类调用就不能判孤儿。 */
    @Test
    public void definitionCalledByOtherClassIsKept() throws Exception {
        Path root = folder.newFolder("repo-cross-class").toPath();
        Path features = root.resolve("src/test/resources/features");
        Path modules = root.resolve("src/test/java/tests/function/logon");
        write(features.resolve("logon.v1.feature"), """
                Feature: logon

                  Scenario: maker logs on
                    Then the home heading is shown
                """);
        write(modules.resolve("steps/LogonSteps.java"), """
                class LogonSteps {
                    @Then("the old dashboard is shown")
                    void oldDashboard() {}
                }
                """);
        write(modules.resolve("hooks/HomeHooks.java"), """
                class HomeHooks {
                    void prepare() {
                        new LogonSteps().oldDashboard();
                    }
                }
                """);

        AssetImpact.Report report = AssetImpact.assess("UPDATE", features, features,
                root.resolve("src/test/java"), null, modules.resolve("steps/LogonSteps.java"), null);

        assertEquals("跨类调用必须降级为 KEEP", 0, report.count(AssetImpact.Action.DELETE));
        assertEquals(1, report.count(AssetImpact.Action.KEEP));
        AssetImpact.Item kept = report.by(AssetImpact.Action.KEEP).get(0);
        assertTrue(kept.reason(), kept.reason().contains("oldDashboard"));
    }

    /** 复制到步骤定义里的 Javadoc 示例不算定义：剥注释后再判。 */
    @Test
    public void phrasesInsideCommentsAreNotDefinitions() throws Exception {
        Path root = folder.newFolder("repo-comment").toPath();
        Path features = root.resolve("src/test/resources/features");
        Path modules = root.resolve("src/test/java/tests/function/logon");
        write(features.resolve("logon.v1.feature"), """
                Feature: logon

                  Scenario: maker logs on
                    Given logon DBB "O63_SIT1" environment as user "WP7UAT2_2"
                """);
        write(modules.resolve("steps/LogonSteps.java"), """
                class LogonSteps {
                    /**
                     * 用法示例：
                     * @Given("logon DBB {string} environment as user {string}")
                     */
                    void helper() {}
                }
                """);

        AssetImpact.Report report = AssetImpact.assess("UPDATE", features, features, root.resolve("src/test/java"),
                null, modules.resolve("steps/LogonSteps.java"), null);

        assertEquals(0, report.by(AssetImpact.Action.DELETE).size());
        assertEquals(1, report.by(AssetImpact.Action.NEW).size());
    }

    /** 别的分区只是"声明"了同名字段，不算引用；真孤儿必须照样判 DELETE。 */
    @Test
    public void sameNamedFieldDeclarationDoesNotProtectOrphan() throws Exception {
        Path root = folder.newFolder("repo-field-declaration").toPath();
        Path features = root.resolve("src/test/resources/features");
        Path modules = root.resolve("src/test/java/tests/function/logon");
        Path other = root.resolve("src/test/java/tests/function/homepage");
        write(features.resolve("login.v1.feature"), """
                Feature: login

                  Scenario: maker logs on
                    Given logon DBB "O63_SIT1" environment as user "WP7UAT2_2"
                """);
        write(modules.resolve("steps/LoginSteps.java"), """
                class LoginSteps {
                    @Given("logon DBB {string} environment as user {string}")
                    void logon(String env, String user) {}
                }
                """);
        write(modules.resolve("page/LoginPage.java"), """
                class LoginPage {
                    @RoleElement(name = "submit")
                    RoleElement submit;
                }
                """);
        write(other.resolve("page/HomePage.java"), """
                class HomePage {
                    @RoleElement(name = "submit")
                    RoleElement submit;
                }
                """);

        AssetImpact.Report report = AssetImpact.assess("UPDATE", features, features,
                root.resolve("src/test/java"), null, modules.resolve("steps/LoginSteps.java"),
                modules.resolve("page/LoginPage.java"));

        assertEquals("同名字段声明不得让孤儿假活下来", 1, report.count(AssetImpact.Action.DELETE));
        assertEquals("submit", report.by(AssetImpact.Action.DELETE).get(0).symbol());
        assertEquals("pageObject", report.by(AssetImpact.Action.DELETE).get(0).role());
    }

    /** inline 注解三端同源：判定端认它是定义，且不再报"缺定义"。 */
    @Test
    public void inlineAnnotationIsCountedAsDefinition() throws Exception {
        Path root = folder.newFolder("repo-inline").toPath();
        Path features = root.resolve("src/test/resources/features");
        Path modules = root.resolve("src/test/java/tests/function/logon");
        write(features.resolve("logon.v1.feature"), """
                Feature: logon

                  Scenario: maker logs on
                    Then inline step
                """);
        write(modules.resolve("steps/LogonSteps.java"), """
                class LogonSteps {
                    public @Then("inline step") void inline() {}
                }
                """);

        AssetImpact.Report report = AssetImpact.assess("UPDATE", features, features,
                root.resolve("src/test/java"), null, modules.resolve("steps/LogonSteps.java"), null);

        assertEquals(0, report.count(AssetImpact.Action.NEW));
        assertEquals(0, report.count(AssetImpact.Action.DELETE));
        assertEquals("inline 写法与其它定义同口径，判 KEEP", 1, report.count(AssetImpact.Action.KEEP));
    }

    /** Gherkin 的 * 是通配符步骤关键字：用它引用的定义不能被判成孤儿。 */
    @Test
    public void starStepKeepsItsDefinition() throws Exception {
        Path root = folder.newFolder("repo-star-step").toPath();
        Path features = root.resolve("src/test/resources/features");
        Path modules = root.resolve("src/test/java/tests/function/logon");
        write(features.resolve("logon.v1.feature"), """
                Feature: logon

                  Scenario: maker logs on
                    * the old dashboard is shown
                """);
        write(modules.resolve("steps/LogonSteps.java"), """
                class LogonSteps {
                    @Then("the old dashboard is shown")
                    void oldDashboard() {}
                }
                """);

        AssetImpact.Report report = AssetImpact.assess("UPDATE", features, features,
                root.resolve("src/test/java"), null, modules.resolve("steps/LogonSteps.java"), null);

        assertEquals(0, report.count(AssetImpact.Action.DELETE));
        assertEquals(1, report.count(AssetImpact.Action.KEEP));
    }

    /** 页面对象本类方法里的字段访问是真引用，删掉会编译不过。 */
    @Test
    public void fieldUsedInsideItsOwnClassIsKept() throws Exception {
        Path root = folder.newFolder("repo-self-use").toPath();
        Path features = root.resolve("src/test/resources/features");
        Path modules = root.resolve("src/test/java/tests/function/logon");
        write(features.resolve("logon.v1.feature"), """
                Feature: logon

                  Scenario: maker logs on
                    Then the home heading is shown
                """);
        write(modules.resolve("steps/LogonSteps.java"), """
                class LogonSteps {
                    @Then("the home heading is shown")
                    void home() {}
                }
                """);
        write(modules.resolve("page/LoginPage.java"), """
                class LoginPage {
                    @RoleElement(name = "submit")
                    RoleElement submit;

                    RoleElement submit() { return submit; }
                }
                """);

        AssetImpact.Report report = AssetImpact.assess("UPDATE", features, features,
                root.resolve("src/test/java"), null, modules.resolve("steps/LogonSteps.java"),
                modules.resolve("page/LoginPage.java"));

        assertEquals("本类自用必须保住字段", 0, report.count(AssetImpact.Action.DELETE));
        assertTrue("字段必须判 KEEP", report.by(AssetImpact.Action.KEEP).stream()
                .anyMatch(i -> "pageObject".equals(i.role())));
    }

    /** 文本块里的 /* 与 // 是内容，不能吞掉后面的真实注解。 */
    @Test
    public void textBlockDoesNotHideLaterAnnotation() throws Exception {
        Path root = folder.newFolder("repo-textblock-comment").toPath();
        Path features = root.resolve("src/test/resources/features");
        Path modules = root.resolve("src/test/java/tests/function/logon");
        write(features.resolve("logon.v1.feature"), """
                Feature: logon

                  Scenario: maker logs on
                    Then the home heading is shown
                """);
        write(modules.resolve("steps/LogonSteps.java"), """
                class LogonSteps {
                    void helper() {
                        String t = \"""
                            /* unclosed comment
                            \""";
                    }

                    @Then("the home heading is shown")
                    void home() {}
                }
                """);

        AssetImpact.Report report = AssetImpact.assess("UPDATE", features, features,
                root.resolve("src/test/java"), null, modules.resolve("steps/LogonSteps.java"), null);

        assertEquals(0, report.count(AssetImpact.Action.NEW));
        assertEquals("真实定义不能被文本块里的注释起始符吃掉", 1, report.count(AssetImpact.Action.KEEP));
    }

    /** 文本块里的 "oldDashboard(" 不是调用，孤儿不能被假保活。 */
    @Test
    public void textBlockContentDoesNotCreateFalseCall() throws Exception {
        Path root = folder.newFolder("repo-textblock-call").toPath();
        Path features = root.resolve("src/test/resources/features");
        Path modules = root.resolve("src/test/java/tests/function/logon");
        write(features.resolve("logon.v1.feature"), """
                Feature: logon

                  Scenario: maker logs on
                    Then unrelated step
                """);
        write(modules.resolve("steps/LogonSteps.java"), """
                class LogonSteps {
                    @Then("the old dashboard is shown")
                    void oldDashboard() {}
                }
                """);
        write(modules.resolve("notes/Notes.java"), """
                class Notes {
                    void note() {
                        String t = \"""
                            oldDashboard(
                            \""";
                    }
                }
                """);

        AssetImpact.Report report = AssetImpact.assess("UPDATE", features, features,
                root.resolve("src/test/java"), null, modules.resolve("steps/LogonSteps.java"), null);

        assertEquals(1, report.count(AssetImpact.Action.DELETE));
        assertEquals("the old dashboard is shown",
                report.by(AssetImpact.Action.DELETE).get(0).symbol());
    }

    /** 老布局的步骤类不在功能目录下，也必须进判定，否则报告 0/0/0 全盲。 */
    @Test
    public void legacyLayoutDefinitionsAreJudged() throws Exception {
        Path root = folder.newFolder("repo-legacy").toPath();
        Path features = root.resolve("src/test/resources/features");
        Path java = root.resolve("src/test/java");
        write(features.resolve("logon.v1.feature"), """
                Feature: logon

                  Scenario: maker logs on
                    Then the home heading is shown
                """);
        write(java.resolve("tests/function/logon/steps/LogonSteps.java"), """
                class LogonSteps {
                    @Then("the home heading is shown")
                    void home() {}
                }
                """);
        write(java.resolve("legacy/OldSteps.java"), """
                class OldSteps {
                    @Then("the old dashboard is shown")
                    void oldDashboard() {}
                }
                """);

        AssetImpact.Report report = AssetImpact.assess("UPDATE", features, features, java,
                null, java.resolve("tests/function/logon/steps/LogonSteps.java"), null);

        assertEquals(1, report.count(AssetImpact.Action.DELETE));
        assertEquals("legacy", report.by(AssetImpact.Action.DELETE).get(0).role());
    }

    /** Gherkin docstring 内的 "Then ..." 是文案不是步骤，不得把旧定义保成 KEEP。 */
    @Test
    public void stepLineInsideDocstringIsNotAReference() throws Exception {
        Path root = folder.newFolder("repo-docstring").toPath();
        Path features = root.resolve("src/test/resources/features");
        Path modules = root.resolve("src/test/java/tests/function/logon");
        write(features.resolve("logon.v1.feature"), """
                Feature: logon

                  Scenario: maker logs on
                    \"\"\"
                    Then the old dashboard is shown
                    \"\"\"
                    Then the home heading is shown
                """);
        write(modules.resolve("steps/LogonSteps.java"), """
                class LogonSteps {
                    @Then("the old dashboard is shown")
                    void oldDashboard() {}

                    @Then("the home heading is shown")
                    void home() {}
                }
                """);

        AssetImpact.Report report = AssetImpact.assess("UPDATE", features, features,
                root.resolve("src/test/java"), null, modules.resolve("steps/LogonSteps.java"), null);

        assertEquals(1, report.count(AssetImpact.Action.DELETE));
        assertEquals("the old dashboard is shown",
                report.by(AssetImpact.Action.DELETE).get(0).symbol());
        assertEquals(1, report.count(AssetImpact.Action.KEEP));
    }
}