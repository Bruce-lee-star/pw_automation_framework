package com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.codegen.binding;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class AssetInventoryTest {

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

    @Test
    public void fourRolesAreClassifiedByTheirConfiguredBases() throws Exception {
        Path root = folder.newFolder("repo").toPath();
        Path features = root.resolve("src/test/resources/features");
        Path java = root.resolve("src/test/java");
        Path glue = java.resolve("tests/function");
        Path steps = java.resolve("tests/function");
        Path page = java.resolve("tests/function");

        write(features.resolve("function/login.v1.feature"), """
                Feature: login

                  Scenario: maker logs on
                    Given logon DBB "O63_SIT1" environment as user "WP7UAT2_2"
                    Then the home heading is shown
                """);
        write(glue.resolve("login/glue/LoginGlue.java"), """
                class LoginGlue {
                    @Given("logon DBB {string} environment as user {string}")
                    void logon(String env, String user) {}
                }
                """);
        write(steps.resolve("login/steps/LoginSteps.java"), """
                class LoginSteps {
                    /**
                     * 用法示例：
                     * @Given("logon DBB {string} environment as user {string}")
                     */
                    @Then("the home heading is shown")
                    void home() {}
                }
                """);
        write(page.resolve("login/page/LoginPage.java"), """
                class LoginPage {
                    @RoleElement(name = "username") RoleElement usernameInput;
                }
                """);
        //  命名是资产、位置不是：能跑，但不在任何 base 里，索引与生成都看不见
        write(java.resolve("tests/legacy/OldSteps.java"), """
                class OldSteps {
                    @Then("the home heading is shown")
                    void home() {}
                }
                """);

        AssetInventory.Report report = AssetInventory.scan(features, java,
                glue, steps, page);

        assertEquals(1, report.count(AssetInventory.Kind.FEATURE));
        assertEquals(1, report.count(AssetInventory.Kind.GLUE));
        assertEquals(2, report.count(AssetInventory.Kind.STEPS));
        assertEquals(1, report.count(AssetInventory.Kind.PAGE));
        assertEquals(1, report.misplaced());
        assertTrue(report.entries().stream().anyMatch(e -> !e.inPlace()
                && e.relative().endsWith("tests/legacy/OldSteps.java")));
        assertEquals(1, report.duplicatePhrases().size());
        assertEquals("the home heading is shown", report.duplicatePhrases().get(0).phrase());
        assertTrue("在标准落点的要标 in place", report.markdown().contains("in place"));
        assertTrue(report.markdown(), report.markdown().contains("DuplicateStepDefinition"));
        assertFalse("有资产在 base 内时不该报布局不一致", report.layoutMismatch());
    }

    /** 一个资产都不在 base 里时，先讲布局不一致，而不是让人去逐行解释 48 条 legacy。 */
    @Test
    public void emptyBaseIsReportedAsLayoutMismatch() throws Exception {
        Path root = folder.newFolder("repo-mismatch").toPath();
        Path features = root.resolve("src/test/resources/features");
        Path java = root.resolve("src/test/java");
        write(java.resolve("tests/web/LogonSteps.java"), """
                class LogonSteps {
                    @Given("logon DBB {string} environment as user {string}")
                    void logon(String env, String user) {}
                }
                """);

        AssetInventory.Report report = AssetInventory.scan(features, java,
                java.resolve("tests/function"), java.resolve("tests/function"), java.resolve("tests/function"));

        assertTrue(report.layoutMismatch());
        assertTrue(report.markdown(), report.markdown().contains("配置的标准落点与仓里实际布局不一致"));
    }

    /** 四类资产对不上时要说明白：只有 feature 没有 steps，或反过来。 */
    @Test
    public void featureAndStepsMismatchIsReportedBothWays() throws Exception {
        Path root = folder.newFolder("repo-gap").toPath();
        Path features = root.resolve("src/test/resources/features");
        Path java = root.resolve("src/test/java");
        Path base = java.resolve("tests/function");

        write(features.resolve("function/logon.v1.feature"), """
                Feature: logon

                  Scenario: maker logs on
                    Given logon DBB "O63_SIT1" environment as user "WP7UAT2_2"
                    Then the home heading is shown
                """);
        write(base.resolve("homepage/steps/HomepageSteps.java"), """
                class HomepageSteps {
                    @Then("the home heading is shown")
                    void home() {}
                }
                """);

        AssetInventory.Report report = AssetInventory.scan(features, java, base, base, base);

        AssetInventory.Entry feature = report.entries().stream()
                .filter(e -> e.kind() == AssetInventory.Kind.FEATURE).findFirst().orElseThrow();
        String featureProblems = String.join("; ", feature.problems());
        assertTrue(featureProblems, featureProblems.contains("no steps class matches"));
        AssetInventory.Entry homepage = report.entries().stream()
                .filter(e -> e.owner().equals("Homepage")).findFirst().orElseThrow();
        String homepageProblems = String.join("; ", homepage.problems());
        assertFalse("对不上就要点名", homepageProblems.isEmpty());
        assertTrue(homepageProblems, homepageProblems.contains("no feature matches"));
    }
}