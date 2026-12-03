package com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.codegen.binding;

import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.Command;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.StepPlan;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class RequirementScriptServiceTest {

    private static final String REQUIREMENT = "Feature: 跨行转账\n"
            + "URL: https://example.test/app\n"
            + "菜单: Payments > Transfers\n"
            + "数据: username=alice, amount=100\n"
            + "Scenario: 提交转账\nWhen 填写表单\nThen 显示成功";

    @Test
    public void generatesScriptsAndVerificationPasses() throws Exception {
        Path root = Files.createTempDirectory("pw-req-script-");
        try {
            RequirementScriptService.Result result = RequirementScriptService.generate(
                    REQUIREMENT, root.resolve("features"), root.resolve("glue"));

            assertEquals(result.message(), RequirementScriptService.EXIT_OK, result.exitCode());
            assertEquals(3, result.writtenFiles().size());
            result.writtenFiles().forEach(path -> assertTrue(Files.exists(path)));
            assertEquals(List.of(Command.ActionType.NAVIGATE, Command.ActionType.CLICK,
                            Command.ActionType.CLICK, Command.ActionType.FILL,
                            Command.ActionType.FILL, Command.ActionType.ASSERT_VISIBLE),
                    StepPlan.parse(result.planJson()).steps().stream()
                            .map(Command::action)
                            .toList());
            assertTrue(result.verification().issues().toString(),
                    result.verification().issues().isEmpty());
        } finally {
            deleteRecursively(root);
        }
    }

    @Test
    public void cliReturnsStructuredJsonWithoutCallingSystemExit() throws Exception {
        Path root = Files.createTempDirectory("pw-req-cli-");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        try {
            int exit = RequirementToScriptCli.run(new String[]{
                    "--text", REQUIREMENT,
                    "--feature-dir", root.resolve("features").toString(),
                    "--glue-dir", root.resolve("glue").toString()
            }, new PrintStream(out, true, StandardCharsets.UTF_8),
                    new PrintStream(err, true, StandardCharsets.UTF_8));

            assertEquals(RequirementScriptService.EXIT_OK, exit);
            assertTrue(out.toString(StandardCharsets.UTF_8).contains("\"exitCode\":0"));
            assertTrue(out.toString(StandardCharsets.UTF_8).contains("\"planJson\""));
        } finally {
            deleteRecursively(root);
        }
    }

    private static void deleteRecursively(Path root) throws Exception {
        try (Stream<Path> paths = Files.walk(root)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (Exception ignored) {
                    // 临时目录清理失败不影响断言
                }
            });
        }
    }
}
