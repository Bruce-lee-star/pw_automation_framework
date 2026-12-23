package com.hsbc.cmb.hk.dbb.automation.framework.cli;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class PromptCommandContractTest {

    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

    @Test
    public void initGeneratesPromptsAndSkillsAndIsIdempotent() throws Exception {
        Path repo = temporaryFolder.newFolder().toPath();

        Result first = run("prompt", "init", "--repo", repo.toString());
        assertEquals(first.stderr, PwCli.EXIT_OK, first.exitCode);
        assertTrue(first.stdout.contains("written="));
        assertTrue(Files.isRegularFile(repo.resolve(".github/prompts/00-common-contract.md")));
        assertTrue(Files.isRegularFile(repo.resolve(".github/prompts/P7-end-to-end-orchestration.md")));
        assertTrue(Files.isRegularFile(repo.resolve(".github/prompts/workflow-input.example.json")));
        assertTrue(Files.isRegularFile(repo.resolve(".github/skills/requirement-snapshot/SKILL.md")));
        assertTrue(Files.isRegularFile(repo.resolve(".github/skills/baseline-promotion/SKILL.md")));
        assertTrue(Files.isRegularFile(repo.resolve(".github/skills/test-design/references/asset-contract.md")));
        assertTrue(Files.isRegularFile(repo.resolve(".github/skills/test-design/references/rule-data-decomposition.md")));

        Result second = run("prompt", "init", "--repo", repo.toString());
        assertEquals(second.stderr, PwCli.EXIT_OK, second.exitCode);
        assertTrue(second.stdout.contains("unchanged="));
        assertTrue(second.stdout.contains("files=20"));
    }

    @Test
    public void initForceRestoresFrameworkTemplatesOverBusinessDrift() throws Exception {
        Path repo = temporaryFolder.newFolder().toPath();
        assertEquals(PwCli.EXIT_OK,
                run("prompt", "init", "--repo", repo.toString()).exitCode);
        Path target = repo.resolve(".github/prompts/P1-test-design.md");
        Files.writeString(target, "local drift", StandardCharsets.UTF_8);

        Result conflict = run("prompt", "init", "--repo", repo.toString());
        assertEquals(PwCli.EXIT_INPUT, conflict.exitCode);
        assertTrue(conflict.stderr.contains(".github/prompts/P1-test-design.md"));

        Result forced = run("prompt", "init", "--repo", repo.toString(), "--force");
        assertEquals(forced.stderr, PwCli.EXIT_OK, forced.exitCode);
        assertTrue(forced.stdout.contains("written=1"));
        assertTrue(forced.stdout.contains("unchanged=19"));
        String restored = Files.readString(target, StandardCharsets.UTF_8);
        assertTrue(restored.startsWith("# P1 用例设计"));
        assertTrue(restored.contains("analysis.yaml.elementRelationships"));
    }

    @Test
    public void bundleRendersOnePromptFromConfiguration() throws Exception {
        Path repo = temporaryFolder.newFolder().toPath();
        assertEquals(PwCli.EXIT_OK,
                run("prompt", "init", "--repo", repo.toString()).exitCode);
        Path config = repo.resolve(".github/prompts/workflow-input.example.json");
        Path output = repo.resolve("workflow-prompt.md");

        Result result = run("prompt", "bundle", "--repo", repo.toString(),
                "--config", config.toString(), "--output", output.toString());
        assertEquals(result.stderr, PwCli.EXIT_OK, result.exitCode);
        assertTrue(result.stdout.contains("prompt_sha256="));

        String prompt = Files.readString(output, StandardCharsets.UTF_8);
        assertTrue(prompt.contains("# P0–P7 自动编排 prompt"));
        assertTrue(prompt.contains("## Workflow input"));
        assertTrue(prompt.contains("portal_logon_user"));
        assertTrue(prompt.contains("## 00-common-contract.md"));
        assertTrue(prompt.contains("## P7-end-to-end-orchestration.md"));
        assertTrue(prompt.contains("## P0-requirement-snapshot.md"));
        assertTrue(prompt.contains("Skill 映射"));
        assertTrue(prompt.contains("rule-data-decomposition.md"));
        assertTrue(prompt.contains("[RULE-ID]"));
        assertTrue(prompt.contains("analysis.yaml.rules"));
        assertTrue(prompt.contains("analysis.yaml.dataContracts"));
        assertTrue(prompt.contains("journeys"));
        assertTrue(prompt.contains("analysis.yaml.elementRelationships"));
        assertTrue(prompt.contains("analysis.yaml.responseEffects"));
        assertTrue(prompt.contains("analysis.yaml.dataContracts[].oneTime"));
        assertTrue(prompt.contains("AskUserQuestion"));
        assertTrue(prompt.contains("prompt 文本本身不是安全边界"));
        assertTrue(prompt.contains("【MCP 与视觉敏感面契约】"));
        assertTrue(prompt.contains("canonical error code"));
        assertTrue(prompt.contains("artifactRef"));
    }

    @Test
    public void bundleRejectsInvalidConfigurationWithoutWritingOutput() throws Exception {
        Path repo = temporaryFolder.newFolder().toPath();
        assertEquals(PwCli.EXIT_OK,
                run("prompt", "init", "--repo", repo.toString()).exitCode);
        Path config = repo.resolve("bad.json");
        Files.writeString(config, """
                {
                  "setId": "portal_logon_user",
                  "version": "v1",
                  "requirement": "r.md",
                  "jiraNumber": "暂无",
                  "sensitivePolicy": "policy.yaml",
                  "approvalStatus": "PENDING",
                  "jiraPublishMode": "CONFIGURED_CLI",
                  "resultWritebackMode": "NONE",
                  "baselinePromotionMode": "BLOCKED",
                  "runScope": "--module .",
                  "baselineId": "B0001",
                  "operator": "qa.lead"
                }
                """);
        Path output = repo.resolve("should-not-exist.md");

        Result result = run("prompt", "bundle", "--repo", repo.toString(),
                "--config", config.toString(), "--output", output.toString());
        assertEquals(PwCli.EXIT_USAGE, result.exitCode);
        assertTrue(result.stderr.contains("configuredCommand"));
        assertTrue(Files.notExists(output));
    }

    @Test
    public void bundleRejectsEmptyConfigurationWithUsageErrorInsteadOfNullPointer() throws Exception {
        Path repo = temporaryFolder.newFolder().toPath();
        assertEquals(PwCli.EXIT_OK,
                run("prompt", "init", "--repo", repo.toString()).exitCode);
        Path config = repo.resolve("empty.json");
        Files.writeString(config, "", StandardCharsets.UTF_8);
        Path output = repo.resolve("should-not-exist.md");

        Result result = run("prompt", "bundle", "--repo", repo.toString(),
                "--config", config.toString(), "--output", output.toString());

        assertEquals(PwCli.EXIT_USAGE, result.exitCode);
        assertTrue(result.stderr, result.stderr.contains("必须是 JSON 对象"));
        assertTrue(Files.notExists(output));
    }

    @Test
    public void helpCoversBothOperationsAndUnknownOperationFails() {
        Result help = run("help", "prompt");
        assertEquals(PwCli.EXIT_OK, help.exitCode);
        assertTrue(help.stdout.contains("pw prompt init"));
        assertTrue(help.stdout.contains("pw prompt bundle"));
        assertTrue(help.stdout.contains("内置模板是唯一来源"));

        Result unknown = run("prompt", "nope");
        assertEquals(PwCli.EXIT_USAGE, unknown.exitCode);
    }

    private static Result run(String... args) {
        ByteArrayOutputStream stdout = new ByteArrayOutputStream();
        ByteArrayOutputStream stderr = new ByteArrayOutputStream();
        int exitCode;
        try (PrintStream out = new PrintStream(stdout, true, StandardCharsets.UTF_8);
             PrintStream err = new PrintStream(stderr, true, StandardCharsets.UTF_8)) {
            exitCode = PwCli.run(args, out, err);
        }
        return new Result(exitCode, stdout.toString(StandardCharsets.UTF_8),
                stderr.toString(StandardCharsets.UTF_8));
    }

    private record Result(int exitCode, String stdout, String stderr) {
    }
}
