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
}