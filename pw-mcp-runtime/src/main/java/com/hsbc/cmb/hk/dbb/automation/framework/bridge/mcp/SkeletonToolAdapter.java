package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.analysis.requirement.RequirementPlanService;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.analysis.requirement.RequirementTextAnalysis;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.analysis.requirement.RequirementTextSource;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.StepPlan;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.scope.ParamScopePolicy;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.intent.SuggestionIntake;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.intent.cli.SkeletonCli;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * MCP 工具 ↔ {@link SkeletonCli} 的适配层：<b>只调用可测入口 {@code run(...)}，绝不调用
 * {@code main(...)}</b>（后者含 {@code System.exit}，会直接终止 stdio server）。
 *
 * <p>为什么复用 CLI 而不是另写一套库调用：{@code check} 的「确定性基线翻译 → 统一门禁
 * （{@code IntentPlanValidator}）→ 结构化等价对账（{@code PlanEquivalence}）」是安全边界，
 * 桥接层不得绕过或复制；走 CLI 保证 IDE 与 CI 是同一条判定链。桥接层只补两件事：</p>
 * <ol>
 *   <li>把 tool 的字符串参数落成临时骨架文件 / stdin（CLI 只吃路径，且 prompt 不支持 stdin）；</li>
 *   <li><b>补齐 CLI 的结构化缺口</b>：{@code check} 原本只回 {@code accepted/equivalent} 文本、
 *       不回计划本体，IDE 还得手工复制。这里在门禁通过时把建议里的 StepPlan JSON 原样作为
 *       {@code plan} 对象回传，实现「一次会话拿到可采信 StepPlan、手工复制 0 次」。</li>
 * </ol>
 *
 * <p>所有 CLI 输出都被捕获进内存流，<b>不写协议 stdout</b>；临时骨架文件用完即删。
 * {@code --origin} 由 {@link McpConfig} 注入，{@code --keep-values/--out/--sources/--features}
 * 一律不暴露。</p>
 */
public final class SkeletonToolAdapter {

    /** 单个字符串参数上限，防 IDE client 用超大文本拖垮进程。 */
    public static final int MAX_INPUT_CHARS = McpBoundaries.MAX_INPUT_CHARS;

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 一次工具执行的结论：CLI 退出码 + 回给 client 的文本 + 仅供 stderr 的诊断。 */
    public record Outcome(int cliExit, String text, String diagnostics) {
    }

    private record CliResult(int exit, String stdout, String stderr) {
    }

    @FunctionalInterface
    private interface SkeletonTask {
        Outcome run(Path skeletonFile) throws IOException;
    }

    public SkeletonToolAdapter() {
    }

    /** prompt 工具：返回与 CLI 逐字一致的提示词（默认脱敏）。 */
    public Outcome prompt(String skeletonJson) throws IOException {
        requireInput("skeletonJson", skeletonJson);
        return withSkeleton(skeletonJson, file -> {
            CliResult result = invoke(new String[]{"prompt", file.toString()},
                    new ByteArrayInputStream(new byte[0]));
            return new Outcome(result.exit(), result.stdout().trim(), result.stderr());
        });
    }

    /**
     * check 工具：门禁 + 对账，成功时把 StepPlan JSON 一并返回。
     *
     * <p>{@code plan} 直接取自助手原文中<b>首个能被 {@link StepPlan#parse} 接受的 JSON 对象</b>，
     * 与 {@code SuggestionIntake.parseSuggestion} 同口径（花括号平衡切片，不是首尾一锅端）；
     * 不重新序列化（避免与 {@code StepPlan.parse} 的白名单字段产生第二套格式），可被路径 C 的
     * {@code StepPlanCodegenCli --plan} 直接消费。</p>
     */
    public Outcome check(String skeletonJson, String suggestionText) throws IOException {
        requireInput("skeletonJson", skeletonJson);
        requireInput("suggestionText", suggestionText);
        String origins = McpConfig.originsArgument();
        if (origins.isEmpty()) {
            //  服务端没配好校验基准，不是客户端参数非法；让协议层回 -32603 + remediation，
            //  否则模型会反复改参数，永远猜不到要改启动配置。
            throw new IllegalStateException("server is missing approved origins; set -D"
                    + McpConfig.ORIGINS_PROPERTY + " or " + McpConfig.ORIGINS_ENV);
        }
        return withSkeleton(skeletonJson, file -> {
            CliResult result = invoke(
                    new String[]{"check", file.toString(), "-", "--origin", origins},
                    new ByteArrayInputStream(suggestionText.getBytes(StandardCharsets.UTF_8)));

            ObjectNode payload = MAPPER.createObjectNode();
            payload.put("ok", result.exit() == SkeletonCli.EXIT_OK);
            payload.put("exitCode", result.exit());
            payload.put("summary", result.stdout().trim());
            if (result.exit() == SkeletonCli.EXIT_OK) {
                payload.set("plan", extractPlan(suggestionText));
            } else {
                payload.putNull("plan");
            }
            if (!result.stderr().isBlank()) {
                payload.put("diagnostics", result.stderr().trim());
            }
            return new Outcome(result.exit(), MAPPER.writeValueAsString(payload), result.stderr());
        });
    }

    /** 需求文本解析工具：返回结构化需求、菜单路径、页面引用与测试数据。 */
    public Outcome analyzeRequirement(String requirementText) {
        try {
            requireInput("requirementText", requirementText);
            RequirementTextAnalysis analysis = new RequirementTextSource().parseAnalysis(requirementText);
            return new Outcome(SkeletonCli.EXIT_OK, MAPPER.writeValueAsString(analysis), "");
        } catch (IllegalArgumentException e) {
            return new Outcome(SkeletonCli.EXIT_REJECTED, "", e.getMessage());
        } catch (Exception e) {
            return new Outcome(SkeletonCli.EXIT_REJECTED, "",
                    "requirement analysis failed: " + e.getClass().getSimpleName());
        }
    }

    /** 需求文本 → 草稿 StepPlan JSON（确定性、零 LLM）。 */
    public Outcome planRequirement(String requirementText) {
        try {
            requireInput("requirementText", requirementText);
            RequirementTextAnalysis analysis = new RequirementTextSource().parseAnalysis(requirementText);
            StepPlan plan = RequirementPlanService.toStepPlan(analysis);
            return new Outcome(SkeletonCli.EXIT_OK, RequirementPlanService.toJson(plan, analysis), "");
        } catch (IllegalArgumentException e) {
            return new Outcome(SkeletonCli.EXIT_REJECTED, "", e.getMessage());
        } catch (Exception e) {
            return new Outcome(SkeletonCli.EXIT_REJECTED, "",
                    "requirement planning failed: " + e.getClass().getSimpleName());
        }
    }

    /** StepPlan 校验工具：复用 parse + 参数治理域门禁，返回计划指纹。 */
    public Outcome verifyPlan(String planJson) {
        try {
            requireInput("planJson", planJson);
            StepPlan plan = StepPlan.parse(planJson);
            ParamScopePolicy.validatePlan(plan);
            ObjectNode payload = MAPPER.createObjectNode();
            payload.put("ok", true);
            payload.put("planId", plan.planId());
            payload.put("steps", plan.steps().size());
            payload.put("digest", plan.planDigest());
            return new Outcome(SkeletonCli.EXIT_OK, MAPPER.writeValueAsString(payload), "");
        } catch (IllegalArgumentException e) {
            return new Outcome(SkeletonCli.EXIT_REJECTED, "", e.getMessage());
        } catch (Exception e) {
            return new Outcome(SkeletonCli.EXIT_REJECTED, "",
                    "plan verification failed: " + e.getClass().getSimpleName());
        }
    }

    private static void requireInput(String name, String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " is required and must not be blank");
        }
        if (value.length() > MAX_INPUT_CHARS) {
            throw new IllegalArgumentException(name + " exceeds " + MAX_INPUT_CHARS + " characters");
        }
    }

    private static Outcome withSkeleton(String json, SkeletonTask task) throws IOException {
        Path file = Files.createTempFile("pw-mcp-skeleton-", ".json");
        //  不登记 deleteOnExit：长驻服务里每帧都在 finally 删掉，而 deleteOnExit 的钩子集合只增不减。
        try {
            //  默认 umask 下临时文件常是 644，共享机上其他用户能读到提示词正文（含业务数据）。
            //  尽力收紧到仅属主可读写；Windows 不支持 POSIX 时忽略（其 ACL 由系统默认策略控制）。
            try {
                Files.setPosixFilePermissions(file,
                        java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
            } catch (UnsupportedOperationException e) {
                McpProtocol.diagWarn("cannot tighten temp file permissions: " + e.getMessage());
            }
            Files.writeString(file, json, StandardCharsets.UTF_8);
            return task.run(file);
        } finally {
            //  Windows 上 CLI 若还持有句柄，删除会抛 IOException；那会把真正的结果/异常顶掉，
            //  让一次成功的调用变成"删除失败"。删不掉就留一条告警，临时目录由系统回收。
            try {
                Files.deleteIfExists(file);
            } catch (IOException e) {
                McpProtocol.diagWarn("cannot delete temp skeleton file " + file
                        + " (still held by the CLI?): " + e.getMessage());
            }
        }
    }

    private static CliResult invoke(String[] args, InputStream in) {
        ByteArrayOutputStream stdout = new ByteArrayOutputStream();
        ByteArrayOutputStream stderr = new ByteArrayOutputStream();
        int exit = SkeletonCli.run(args, in,
                new PrintStream(stdout, true, StandardCharsets.UTF_8),
                new PrintStream(stderr, true, StandardCharsets.UTF_8));
        return new CliResult(exit,
                stdout.toString(StandardCharsets.UTF_8), stderr.toString(StandardCharsets.UTF_8));
    }

    /**
     * 取助手原文里首个能通过 {@link StepPlan#parse} 的 JSON 对象；与
     * {@link com.hsbc.cmb.hk.dbb.automation.framework.agent.intent.SuggestionIntake#parseSuggestion}
     * 同口径，保证"check 认的计划"与"回传的计划"是同一段。
     *
     * <p><b>不做 best-effort 回退</b>：只有真正通过 {@link StepPlan#parse} 的对象才算计划。
     * 否则独立调用方拿到的是"长得像计划"的 JSON，会把 fail-closed 悄悄降成放行。</p>
     */
    static JsonNode extractPlan(String suggestionText) {
        String firstFailure = null;
        for (String candidate : SuggestionIntake.jsonObjectCandidates(suggestionText)) {
            JsonNode node;
            try {
                node = MAPPER.readTree(candidate);
            } catch (IOException e) {
                continue;
            }
            if (node == null || !node.isObject()) {
                continue;
            }
            try {
                StepPlan.parse(candidate);
                return node;
            } catch (RuntimeException e) {
                if (firstFailure == null) {
                    firstFailure = e.getMessage();
                }
            }
        }
        throw new IllegalArgumentException(firstFailure == null
                ? "suggestion contains no JSON object"
                : "suggestion contains no valid StepPlan: " + firstFailure);
    }
}
