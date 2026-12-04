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

    /**
     * 同一个步骤模式只能注册一次。
     *
     * <p>需求里有两个字段（username / amount）就会产生两次 fill，它们的模式完全相同
     * （{@code I fill {string} with {string}}）。若按出现次数各注册一个方法，Cucumber 会在注册阶段抛
     * {@code DuplicateStepDefinition}，<b>整个套件起不来</b> —— 一个功能的用例能拖垮其它功能，
     * 而且报错离病因很远。正确做法是：模式只注册一次，两行 feature 各自把实参带进来。</p>
     */
    @Test
    public void sameStepPatternIsRegisteredOnce() throws Exception {
        Path root = Files.createTempDirectory("pw-req-dup-");
        try {
            RequirementScriptService.Result result = RequirementScriptService.generate(
                    REQUIREMENT, root.resolve("features"), root.resolve("glue"));

            String feature = null;
            String glue = null;
            for (Path file : result.writtenFiles()) {
                String content = Files.readString(file, StandardCharsets.UTF_8);
                if (file.toString().endsWith(".feature")) {
                    feature = content;
                } else if (content.contains("@When")) {
                    glue = content;
                }
            }
            assertTrue("feature 应包含两行 fill（两个字段）",
                    count(feature, "I fill ") == 2);
            assertTrue("同一模式只能注册一次，否则 Cucumber 拒绝注册整个套件",
                    count(glue, "@When(\"I fill {string} with {string}\")") == 1);
        } finally {
            deleteRecursively(root);
        }
    }

    private static int count(String text, String needle) {
        int total = 0;
        for (int i = text.indexOf(needle); i >= 0; i = text.indexOf(needle, i + needle.length())) {
            total++;
        }
        return total;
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
