package com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.codegen.binding;

import org.junit.Assume;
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
                root.resolve("previous"), root);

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

    /** 占位符句式含花括号：必须整块删方法，不能只摘注解行。 */
    @Test
    public void placeholderPhraseRemovesWholeMethodNotJustAnnotation() {
        String source = """
                class S {
                    @Then("the user {string} logs on")
                    public void user(String name) {
                        page.fill(name);
                    }

                    @Then("the home heading is shown")
                    void home() {
                        page.heading().assertVisible();
                    }
                }
                """;
        String result = OrphanPruner.removeMethod(source, "the user {string} logs on");
        assertFalse(result.contains("the user {string} logs on"));
        assertFalse("方法体必须一起消失", result.contains("page.fill(name)"));
        assertTrue(result.contains("@Then(\"the home heading is shown\")"));
        assertEquals("结构仍配平", count(result, '{'), count(result, '}'));
    }

    /** 方法体字符串里的花括号不得扩大删除范围，否则会把后续方法和类收尾一起吃掉。 */
    @Test
    public void literalBracesDoNotExtendRemovalPastMethod() {
        String source = """
                class S {
                    @Then("legacy step")
                    void legacy() {
                        String open = "{";
                        String json = "}";
                    }

                    @Then("the home heading is shown")
                    void home() {
                        page.heading().assertVisible();
                    }
                }
                """;
        String result = OrphanPruner.removeMethod(source, "legacy step");
        assertFalse(result.contains("legacy step"));
        assertFalse(result.contains("String open"));
        assertTrue("下一个方法不能被顺带删掉", result.contains("@Then(\"the home heading is shown\")"));
        assertTrue("类收尾大括号必须保留", result.trim().endsWith("}"));
        assertEquals("删除后仍是配平的两个代码块", 2, count(result, '{'));
        assertEquals(count(result, '{'), count(result, '}'));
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
                root.resolve("previous"), root);

        String text = Files.readString(page, StandardCharsets.UTF_8);
        assertFalse(text.contains("legacyBanner"));
        assertFalse("注解不能悬空", count(text, '@') > 1);
        assertTrue(text.contains("usernameInput"));
        assertEquals(count(text, '{'), count(text, '}'));
    }

    /** 跨行注解 + 多修饰符字段必须能整块删除，不能出现"判定删了、pruner 没动"。 */
    @Test
    public void multilineAnnotationAndMultipleModifiersAreRemoved() throws Exception {
        String source = """
                class LoginPage {
                    @RoleElement(
                        name = "forgotten",
                        timeout = 5000)
                    private static final RoleElement legacyBanner = null;

                    @RoleElement(name = "username")
                    RoleElement usernameInput;
                }
                """;
        String result = OrphanPruner.removeField(source, "legacyBanner");
        assertFalse(result.contains("legacyBanner"));
        assertFalse("跨行注解必须一起消失", result.contains("timeout = 5000"));
        assertTrue(result.contains("usernameInput"));
        assertEquals(count(result, '{'), count(result, '}'));
    }

    /** 同名文件在不同目录时归档必须保留层级，否则后一个覆盖前一个就再也翻不回来。 */
    @Test
    public void sameNamedFilesArchiveWithoutOverwriting() throws Exception {
        Path root = folder.newFolder("repo-same-name").toPath();
        Path old = root.resolve("legacy/steps/LoginSteps.java");
        Path current = root.resolve("function/login/steps/LoginSteps.java");
        Files.createDirectories(java.util.Objects.requireNonNull(old.getParent()));
        Files.createDirectories(java.util.Objects.requireNonNull(current.getParent()));
        Files.writeString(old, """
                class LoginSteps {
                    @Then("old dir")
                    void a() {
                        helper();
                    }
                }
                """, StandardCharsets.UTF_8);
        Files.writeString(current, """
                class LoginSteps {
                    @Then("new dir")
                    void b() {
                        helper();
                    }
                }
                """, StandardCharsets.UTF_8);

        OrphanPruner.prune(List.of(
                new AssetImpact.Item("steps", old.toString(), "old dir",
                        AssetImpact.Action.DELETE, "orphan"),
                new AssetImpact.Item("steps", current.toString(), "new dir",
                        AssetImpact.Action.DELETE, "orphan")),
                root.resolve("previous"), root);

        assertTrue("旧目录原件仍可找回",
                Files.readString(root.resolve("previous/legacy/steps/LoginSteps.java"), StandardCharsets.UTF_8)
                        .contains("old dir"));
        assertTrue("新目录原件仍可找回",
                Files.readString(root.resolve("previous/function/login/steps/LoginSteps.java"),
                        StandardCharsets.UTF_8).contains("new dir"));
    }

    /** CRLF 文件删一个方法：其余行的行尾必须原样保留，diff 不能变成整文件重写。 */
    @Test
    public void crlfLineEndingsSurviveRemoval() throws Exception {
        Path root = folder.newFolder("repo-crlf").toPath();
        Path steps = root.resolve("LoginSteps.java");
        String source = "class LoginSteps {\r\n"
                + "    @Then(\"legacy step\")\r\n"
                + "    void legacy() {\r\n"
                + "        helper();\r\n"
                + "    }\r\n"
                + "\r\n"
                + "    @Then(\"the home heading is shown\")\r\n"
                + "    void home() {\r\n"
                + "        page.heading().assertVisible();\r\n"
                + "    }\r\n"
                + "}\r\n";
        Files.writeString(steps, source, StandardCharsets.UTF_8);
        int before = count(source, '\r');

        OrphanPruner.prune(List.of(
                new AssetImpact.Item("steps", steps.toString(), "legacy step",
                        AssetImpact.Action.DELETE, "orphan")),
                root.resolve("previous"), root);

        String text = Files.readString(steps, StandardCharsets.UTF_8);
        assertFalse(text.contains("legacy step"));
        assertTrue(text.contains("the home heading is shown"));
        assertEquals("删掉的四行带走四个 CRLF，其余不动", before - 4, count(text, '\r'));
        assertEquals("不得混入裸 LF", count(text, '\r'), count(text, '\n'));
        assertTrue("归档里要是原始 CRLF 文本",
                count(Files.readString(root.resolve("previous/LoginSteps.java"), StandardCharsets.UTF_8),
                        '\r') == before);
    }

    /** 重复句式匹配不唯一时必须报 skipped，不能原文一行不动还假装删成功。 */
    @Test
    public void ambiguousAnnotationIsReportedAsSkipped() throws Exception {
        Path root = folder.newFolder("repo-ambiguous").toPath();
        Path steps = root.resolve("LegacySteps.java");
        Files.writeString(steps, """
                class LegacySteps {
                    @Then("dup")
                    void one() { helper(); }

                    @Then("dup")
                    void two() { helper(); }
                }
                """, StandardCharsets.UTF_8);

        OrphanPruner.PruneOutcome outcome = OrphanPruner.pruneWithOutcome(List.of(
                new AssetImpact.Item("steps", steps.toString(), "dup",
                        AssetImpact.Action.DELETE, "orphan")),
                root.resolve("previous"), root);

        assertEquals(0, outcome.removed());
        assertEquals(1, outcome.requested() - outcome.removed());
        assertEquals(1, outcome.skipped().size());
        assertEquals("ambiguous", outcome.skipped().get(0).reason());
        assertEquals("原文必须一行未动", 2,
                count(Files.readString(steps, StandardCharsets.UTF_8), '@'));
    }

    /** 文本块里的引号与 } 只是内容：删除必须按词法结构定位，不能把方法从中间截断。 */
    @Test
    public void textBlockContentDoesNotBreakMethodRemoval() {
        String source = "class TbSteps {\n"
                + "    @Then(\"legacy json step\")\n"
                + "    void legacy() {\n"
                + "        String s = \"\"\"\n"
                + "        {\"a\": \"oops } here\"}\n"
                + "        \"\"\";\n"
                + "        page.x(s);\n"
                + "    }\n"
                + "\n"
                + "    @Then(\"b\")\n"
                + "    public void b() { }\n"
                + "}\n";

        String result = OrphanPruner.removeMethod(source, "legacy json step");

        assertFalse(result.contains("legacy json step"));
        assertFalse("被删方法体不能掉到类体里", result.contains("page.x(s)"));
        assertTrue(result.contains("@Then(\"b\")"));
        assertTrue(result.trim().endsWith("}"));
        assertEquals(count(result, '{'), count(result, '}'));
    }

    /** inline 注解三端同源：删除端必须能按行内位置整方法摘掉，而不是永久 skipped。 */
    @Test
    public void inlineAnnotationMethodIsRemoved() {
        String source = "class S {\n"
                + "    public @Then(\"inline step\") void inline() { helper(); }\n"
                + "\n"
                + "    @Then(\"home\")\n"
                + "    void home() {}\n"
                + "}\n";

        String result = OrphanPruner.removeMethod(source, "inline step");

        assertFalse(result.contains("inline step"));
        assertFalse(result.contains("helper()"));
        assertTrue(result.contains("@Then(\"home\")"));
        assertTrue(result.trim().endsWith("}"));
        assertEquals(count(result, '{'), count(result, '}'));
    }

    /** 同文件两条同名字段：只删一条等于没删，必须整项报 ambiguous。 */
    @Test
    public void duplicateFieldDeclarationIsReportedAmbiguous() throws Exception {
        Path root = folder.newFolder("repo-duplicate-field").toPath();
        Path page = root.resolve("LoginPage.java");
        Files.writeString(page, """
                class LoginPage {
                    @RoleElement(name = "submit")
                    private Locator submit;

                    @RoleElement(name = "submit")
                    private Locator submit;
                }
                """, StandardCharsets.UTF_8);

        OrphanPruner.PruneOutcome outcome = OrphanPruner.pruneWithOutcome(List.of(
                new AssetImpact.Item("pageObject", page.toString(), "submit",
                        AssetImpact.Action.DELETE, "no code references this field")),
                root.resolve("previous"), root);

        assertEquals(0, outcome.removed());
        assertEquals(1, outcome.skipped().size());
        assertEquals("ambiguous", outcome.skipped().get(0).reason());
        assertEquals("一行都不能动", 2,
                count(Files.readString(page, StandardCharsets.UTF_8), "private Locator submit;"));
    }

    /** 受管源码树里的符号链接指向仓库外：必须跳过，绝不读取/改写链接目标或替换链接。 */
    @Test
    public void symlinkSourceIsSkippedWithoutFollowing() throws Exception {
        String outsideText = """
                class ExternalSteps {
                    @Then("legacy step")
                    void legacy() {}
                }
                """;
        Path outside = folder.newFolder("outside").toPath().resolve("ExternalSteps.java");
        Files.writeString(outside, outsideText, StandardCharsets.UTF_8);
        Path root = folder.newFolder("repo-symlink").toPath();
        Path link = root.resolve("LinkedSteps.java");
        try {
            Files.createSymbolicLink(link, outside);
        } catch (Exception e) {
            Assume.assumeNoException("当前环境不允许创建符号链接，跳过", e);
        }

        OrphanPruner.PruneOutcome outcome = OrphanPruner.pruneWithOutcome(List.of(
                new AssetImpact.Item("steps", link.toString(), "legacy step",
                        AssetImpact.Action.DELETE, "orphan")),
                root.resolve("previous"), root);

        assertEquals(0, outcome.removed());
        assertEquals(1, outcome.skipped().size());
        assertEquals("symbolic-link", outcome.skipped().get(0).reason());
        assertEquals("符号链接目标不得被改动", outsideText, Files.readString(outside, StandardCharsets.UTF_8));
        assertTrue("符号链接本身不得被原子替换", Files.isSymbolicLink(link));
        assertFalse("不得按相对路径归档到受管目录之外",
                Files.exists(root.resolve("previous/ExternalSteps.java")));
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

    private static int count(String text, String needle) {
        int total = 0;
        for (int i = text.indexOf(needle); i >= 0; i = text.indexOf(needle, i + needle.length())) {
            total++;
        }
        return total;
    }
}