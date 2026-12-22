package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution;

import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/** 随包 Skill 的结构与覆盖度校验：坏掉是零症状故障，只能靠断言发现。 */
public class SkillCatalogTest {

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    @Test
    public void shipsThreeSkillsWhoseFrontmatterMatchesTheirDirectory() throws IOException {
        List<SkillCatalog.Skill> skills = SkillCatalog.all();
        assertEquals(SkillCatalog.NAMES.size(), skills.size());
        for (SkillCatalog.Skill skill : skills) {
            assertEquals(skill.name(), SkillCatalog.frontmatter(skill.body()).get("name"));
            assertFalse(SkillCatalog.frontmatter(skill.body()).get("description").isBlank());
            SkillCatalog.Verdict verdict = SkillCatalog.verify(skill, List.of());
            assertTrue(verdict.error(), verdict.ok());
        }
    }

    @Test
    public void requirementSkillCarriesTheBddContract() throws IOException {
        String body = SkillCatalog.load("requirement-to-bdd").body();
        for (String required : List.of("Given", "When", "Then", "Scenario Outline", "DataTable",
                "rerunFailingCounts", "needs_clarification", "requirements/", "features/")) {
            assertTrue("missing '" + required + "' in requirement-to-bdd", body.contains(required));
        }
    }

    @Test
    public void requirementSkillOffersNoExamplesTable() throws IOException {
        String body = SkillCatalog.load("requirement-to-bdd").body();
        assertFalse("requirement-to-bdd must not hand out an Examples block: rerun counts fold the rows"
                + " into one outcome, so every data row has to stay a Scenario of its own", body.contains("Examples:"));
        assertTrue("missing 'Examples' mention: the prohibition has to name what is banned",
                body.contains("Examples"));
    }

    @Test
    public void toolSkillDocumentsEveryExposedTool() throws IOException {
        SkillCatalog.Skill skill = SkillCatalog.load(SkillCatalog.TOOL_SKILL);
        List<String> exposed = List.of("prompt", "check", "analyze_requirement", "plan_requirement",
                "verify_plan", "nls", "call_api", "open_page", "snapshot", "locate_element",
                "perform_action", "handle_dialog", "wait_for_download", "fill_configured_password",
                "close_page", "page_diagnostics", "run_plan", "list_webmcp_tools", "call_webmcp_tool");
        SkillCatalog.Verdict verdict = SkillCatalog.verify(skill, exposed);
        assertTrue(verdict.error(), verdict.ok());
    }

    @Test
    public void reportsToolsThatNoSkillDocuments() throws IOException {
        SkillCatalog.Skill skill = SkillCatalog.load(SkillCatalog.TOOL_SKILL);
        SkillCatalog.Verdict verdict = SkillCatalog.verify(skill, List.of("snapshot", "brand_new_tool"));
        assertFalse(verdict.ok());
        assertTrue(verdict.error().contains("brand_new_tool"));
    }

    @Test
    public void rejectsFrontmatterNameThatDoesNotMatchTheDirectory() {
        String body = "---\nname: something-else\ndescription: \"x\"\n---\n\n# body\n";
        SkillCatalog.Verdict verdict = SkillCatalog.verify(new SkillCatalog.Skill("route-dsl", "x", body), List.of());
        assertFalse(verdict.ok());
        assertTrue(verdict.error().contains("does not match the directory"));
    }

    @Test
    public void rejectsMissingFrontmatter() {
        SkillCatalog.Verdict verdict = SkillCatalog.verify(
                new SkillCatalog.Skill("route-dsl", "", "# body only\n"), List.of());
        assertFalse(verdict.ok());
        assertTrue(verdict.error().contains("frontmatter"));
    }

    @Test
    public void rejectsEmptyDescription() {
        String body = "---\nname: route-dsl\ndescription: \"\"\n---\n\n# body\n";
        SkillCatalog.Verdict verdict = SkillCatalog.verify(new SkillCatalog.Skill("route-dsl", "", body), List.of());
        assertFalse(verdict.ok());
        assertTrue(verdict.error().contains("description"));
    }

    @Test
    public void coverageCheckOnlyAppliesToTheToolSkill() {
        String body = "---\nname: route-dsl\ndescription: \"x\"\n---\n\n# body\n";
        SkillCatalog.Verdict verdict = SkillCatalog.verify(
                new SkillCatalog.Skill("route-dsl", "x", body), List.of("undocumented_tool"));
        assertTrue(verdict.error(), verdict.ok());
    }

    @Test
    public void materializeWritesEachSkillOnceAndIsIdempotent() throws IOException {
        Path dir = folder.newFolder("skills").toPath();
        assertEquals(SkillCatalog.NAMES.size(), SkillCatalog.materialize(dir));
        for (String name : SkillCatalog.NAMES) {
            Path file = dir.resolve(name).resolve(SkillCatalog.FILE_NAME);
            assertTrue(Files.isRegularFile(file));
            assertEquals(SkillCatalog.load(name).body(), Files.readString(file, StandardCharsets.UTF_8));
        }
        assertEquals(0, SkillCatalog.materialize(dir));
    }

    @Test
    public void materializeRewritesAStaleCopy() throws IOException {
        Path dir = folder.newFolder("stale").toPath();
        assertEquals(SkillCatalog.NAMES.size(), SkillCatalog.materialize(dir));
        Path file = dir.resolve(SkillCatalog.NAMES.get(0)).resolve(SkillCatalog.FILE_NAME);
        Files.writeString(file, "old body", StandardCharsets.UTF_8);
        assertEquals(1, SkillCatalog.materialize(dir));
        assertEquals(SkillCatalog.load(SkillCatalog.NAMES.get(0)).body(),
                Files.readString(file, StandardCharsets.UTF_8));
    }

    @Test
    public void parameterNamesDoNotCountAsDocumentingTheTool() {
        String body = "---\nname: mcp-tool-usage\ndescription: \"x\"\n---\n\n"
                + "翻页要带上一页的 `snapshotId`，不要猜 selector。\n";
        SkillCatalog.Verdict verdict = SkillCatalog.verify(
                new SkillCatalog.Skill(SkillCatalog.TOOL_SKILL, "x", body), List.of("snapshot"));
        assertFalse("`snapshotId` must not satisfy the `snapshot` coverage check", verdict.ok());
        assertTrue(verdict.error().contains("snapshot"));
    }

    @Test
    public void sectionHeadingOrBacktickedNameCountsAsDocumented() {
        String heading = "---\nname: mcp-tool-usage\ndescription: \"x\"\n---\n\n## snapshot\n\n段落\n";
        assertTrue(SkillCatalog.verify(new SkillCatalog.Skill(SkillCatalog.TOOL_SKILL, "x", heading),
                List.of("snapshot")).ok());

        String backticked = "---\nname: mcp-tool-usage\ndescription: \"x\"\n---\n\n用 `run_plan` 跑计划。\n";
        assertTrue(SkillCatalog.verify(new SkillCatalog.Skill(SkillCatalog.TOOL_SKILL, "x", backticked),
                List.of("run_plan")).ok());
    }

    @Test
    public void materializeRemovesRetiredSkillDirectories() throws IOException {
        Path dir = folder.newFolder("retired").toPath();
        assertEquals(SkillCatalog.NAMES.size(), SkillCatalog.materialize(dir));
        Path retired = dir.resolve("retired-skill");
        Files.createDirectories(retired);
        Files.writeString(retired.resolve(SkillCatalog.FILE_NAME),
                "---\nname: retired-skill\ndescription: \"gone\"\n---\n\n# 旧说明\n", StandardCharsets.UTF_8);

        assertEquals(0, SkillCatalog.materialize(dir));
        assertFalse("a skill no longer shipped must not linger in the state root",
                Files.exists(retired.resolve(SkillCatalog.FILE_NAME)));
    }

    @Test
    public void materializeKeepsForeignDirectories() throws IOException {
        Path dir = folder.newFolder("foreign").toPath();
        assertEquals(SkillCatalog.NAMES.size(), SkillCatalog.materialize(dir));
        Path foreign = dir.resolve("business-common-steps");
        Files.createDirectories(foreign);
        Path file = foreign.resolve(SkillCatalog.FILE_NAME);
        Files.writeString(file, "---\nname: something-else\ndescription: \"业务仓自己的\"\n---\n\n# 步骤\n",
                StandardCharsets.UTF_8);

        SkillCatalog.materialize(dir);
        assertTrue("frontmatter name mismatch means the directory is not ours",
                Files.isRegularFile(file));
    }

    @Test
    public void materializeRejectsSymlinkedSkillDirectory() throws IOException {
        Path dir = folder.newFolder("symlink-dir").toPath();
        Path outside = folder.newFolder("symlink-dir-outside").toPath();
        Path skillDir = dir.resolve(SkillCatalog.NAMES.get(0));
        symlink(skillDir, outside);

        assertThrows(McpDistributionException.class, () -> SkillCatalog.materialize(dir));

        assertFalse("不得穿过符号链接写 SKILL.md",
                Files.exists(outside.resolve(SkillCatalog.FILE_NAME)));
        assertTrue("符号链接本身不得被替换或删除", Files.isSymbolicLink(skillDir));
    }

    @Test
    public void materializeRejectsSymlinkedSkillFile() throws IOException {
        Path dir = folder.newFolder("symlink-file").toPath();
        Path skillDir = Files.createDirectories(dir.resolve(SkillCatalog.NAMES.get(0)));
        Path outside = folder.newFile("symlink-file-outside").toPath();
        Files.writeString(outside, "keep-me", StandardCharsets.UTF_8);
        symlink(skillDir.resolve(SkillCatalog.FILE_NAME), outside);

        assertThrows(McpDistributionException.class, () -> SkillCatalog.materialize(dir));

        assertEquals("不得穿过符号链接改写目标文件", "keep-me",
                Files.readString(outside, StandardCharsets.UTF_8));
    }

    @Test
    public void pruneRetiredDoesNotFollowSymlinkedDirectory() throws IOException {
        Path dir = folder.newFolder("symlink-prune").toPath();
        SkillCatalog.materialize(dir);
        Path outside = folder.newFolder("symlink-prune-outside").toPath();
        Path retired = outside.resolve(SkillCatalog.FILE_NAME);
        Files.writeString(retired, "---\nname: retired-link\ndescription: \"gone\"\n---\n\n# 旧说明\n",
                StandardCharsets.UTF_8);
        Path link = dir.resolve("retired-link");
        symlink(link, outside);

        SkillCatalog.materialize(dir);

        assertTrue("清理旧 Skill 不得跟随符号链接删除目标文件", Files.isRegularFile(retired));
        assertTrue("符号链接本身应被跳过，而不是被删除", Files.isSymbolicLink(link));
    }

    private static void symlink(Path link, Path target) throws IOException {
        try {
            Files.createSymbolicLink(link, target);
        } catch (IOException | UnsupportedOperationException e) {
            Assume.assumeTrue("当前环境不允许创建符号链接", false);
        }
    }

    @Test
    public void frontmatterStripsQuotesAndIgnoresUnknownKeys() {
        Map<String, String> front = SkillCatalog.frontmatter(
                "---\nname: api-capture\ndescription: \"quoted text\"\nargument-hint: \"hint\"\n---\n\n# body\n");
        assertEquals("api-capture", front.get("name"));
        assertEquals("quoted text", front.get("description"));
        assertEquals("hint", front.get("argument-hint"));
    }

    @Test
    public void frontmatterWithoutClosingDelimiterIsRejected() {
        Map<String, String> front = SkillCatalog.frontmatter("---\nname: api-capture\ndescription: x\n");
        assertTrue(front.isEmpty());
    }
}