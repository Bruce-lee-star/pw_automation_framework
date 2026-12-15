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

public class OrphanPrunerTest {

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    /** 删方法要整块删：留下半个方法比不删更糟；原文件必须先归档。 */
    @Test
    public void methodIsRemovedAsAWholeAndOriginalIsArchived() throws Exception {
        Path root = folder.newFolder("repo").toPath();
        Path steps = root.resolve("LoginSteps.java");
        Files.writeString(steps, """
                class LoginSteps {
                    /**
                     * 老场景在用，现在没了。
                     */
                    @Then("the old dashboard is shown")
                    void oldDashboard() {
                        if (true) {
                            page.dashboard().assertVisible();
                        }
                    }

                    @Then("the home heading is shown")
                    void home() {
                        page.heading().assertVisible();
                    }
                }
                """, StandardCharsets.UTF_8);

        List<OrphanPruner.Pruned> pruned = OrphanPruner.prune(List.of(
                new AssetImpact.Item("steps", steps.toString(), "the old dashboard is shown",
                        AssetImpact.Action.DELETE, "no feature step uses this definition")),
                root.resolve("previous"));

        assertEquals(1, pruned.size());
        String text = Files.readString(steps, StandardCharsets.UTF_8);
        assertFalse(text.contains("old dashboard"));
        assertFalse("注释也要跟着走", text.contains("老场景在用"));
        assertTrue("还在用的方法一个字不能改", text.contains("@Then(\"the home heading is shown\")"));
        assertEquals("花括号必须配平", count(text, '{'), count(text, '}'));
        assertTrue(Files.isRegularFile(root.resolve("previous/LoginSteps.java")));
        assertTrue(Files.readString(root.resolve("previous/LoginSteps.java"), StandardCharsets.UTF_8)
                .contains("old dashboard"));
    }

    /** 删页面字段要连注解一起删：留下悬空的 @RoleElement 编译不过。 */
    @Test
    public void fieldIsRemovedTogetherWithItsAnnotation() throws Exception {
        Path root = folder.newFolder("repo-page").toPath();
        Path page = root.resolve("LoginPage.java");
        Files.writeString(page, """
                class LoginPage {
                    @RoleElement(name = "username")
                    RoleElement usernameInput;

                    @RoleElement(name = "forgotten")
                    RoleElement legacyBanner;
                }
                """, StandardCharsets.UTF_8);

        OrphanPruner.prune(List.of(
                new AssetImpact.Item("pageObject", page.toString(), "legacyBanner",
                        AssetImpact.Action.DELETE, "no code references this field")),
                root.resolve("previous"));

        String text = Files.readString(page, StandardCharsets.UTF_8);
        assertFalse(text.contains("legacyBanner"));
        assertFalse("注解不能悬空", count(text, '@') > 1);
        assertTrue(text.contains("usernameInput"));
        assertEquals(count(text, '{'), count(text, '}'));
    }

    private static int count(String text, char c) {
        int total = 0;
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) == c) {
                total++;
            }
        }
        return total;
    }
}