package com.hsbc.cmb.hk.dbb.automation.framework.agent.analysis.requirement;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.Command;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.LocatorSpec;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.StepPlan;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.scope.ParamConstraint;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.scope.ParamScope;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/**
 * 需求文本 → 草稿 StepPlan 的确定性转换。
 *
 * <p>这是<b>草稿计划</b>而非可信计划：角色按保守假设生成（菜单=menuitem、字段=textbox），
 * 后续仍可经既有 {@code prompt/check} 门禁或人工评审修正。计划内自带参数治理域
 * （URL 声明于 plan scope，写入值声明于 step scope），因此可直接通过 {@code verify_plan}。</p>
 */
public final class RequirementPlanService {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private RequirementPlanService() {
    }

    /** 从需求解析结果生成草稿 StepPlan。 */
    public static StepPlan toStepPlan(RequirementTextAnalysis analysis) {
        return toStepPlan(analysis, null);
    }

    /**
     * 生成草稿 StepPlan，并允许覆盖计划 id。
     *
     * <p>id 会变成产物的 Feature 标题与类名基（{@code <id>Glue} / {@code <id>Steps}）。默认值是内容摘要
     * （{@code req-<hash>}），适合一次性草稿；业务工程里产物按功能组织，必须由调用方给出稳定 id，
     * 否则同一功能每改一个字就换一套类名。</p>
     *
     * @param planIdOverride 非空时作为计划 id；为 {@code null} 时沿用内容摘要
     */
    public static StepPlan toStepPlan(RequirementTextAnalysis analysis, String planIdOverride) {
        if (analysis == null) {
            throw new IllegalArgumentException("analysis must not be null");
        }
        List<Command> steps = new ArrayList<>();
        List<ParamScope> stepScopes = new ArrayList<>();
        if (!analysis.pageRef().isBlank()) {
            steps.add(Command.navigate(analysis.pageRef()));
            stepScopes.add(ParamScope.EMPTY);
        }
        for (String label : analysis.menuLabels()) {
            steps.add(Command.click(LocatorSpec.role("menuitem", label)));
            stepScopes.add(ParamScope.EMPTY);
        }
        for (Map.Entry<String, String> data : analysis.testData().entrySet()) {
            steps.add(Command.fill(LocatorSpec.role("textbox", data.getKey()), data.getValue()));
            stepScopes.add(ParamScope.forAssetWriteValue(Command.ActionType.FILL, data.getValue()));
        }
        if (!analysis.menuLabels().isEmpty()) {
            String last = analysis.menuLabels().get(analysis.menuLabels().size() - 1);
            steps.add(Command.assertVisible(LocatorSpec.role("menuitem", last)));
            stepScopes.add(ParamScope.EMPTY);
        }
        if (steps.isEmpty()) {
            throw new IllegalArgumentException("requirement text contains no executable step; "
                    + "provide URL/page, menu path or test data");
        }
        ParamScope planScope = analysis.pageRef().isBlank()
                ? ParamScope.EMPTY
                : new ParamScope(Map.of("url", ParamConstraint.allowedValues(analysis.pageRef())));
        String id = (planIdOverride == null || planIdOverride.isBlank())
                ? planId(analysis)
                : planIdOverride.trim();
        return new StepPlan(1, id, steps, planScope, stepScopes);
    }

    /**
     * 序列化为 StepPlan.parse 可消费的 JSON DSL。
     *
     * @param plan     计划本体
     * @param analysis 原始解析结果；用于还原 scope 的 allow 列表（ParamScope 不暴露只读访问器）
     */
    public static String toJson(StepPlan plan, RequirementTextAnalysis analysis) {
        if (plan == null) {
            throw new IllegalArgumentException("plan must not be null");
        }
        try {
            ObjectNode root = MAPPER.createObjectNode();
            root.put("schemaVersion", plan.schemaVersion());
            root.put("planId", plan.planId());
            ObjectNode planScope = MAPPER.createObjectNode();
            if (analysis != null && !analysis.pageRef().isBlank()) {
                addAllowed(planScope, "url", analysis.pageRef());
            }
            root.set("scope", planScope);

            ArrayNode steps = MAPPER.createArrayNode();
            for (int i = 0; i < plan.steps().size(); i++) {
                Command command = plan.steps().get(i);
                ObjectNode step = MAPPER.createObjectNode();
                step.put("action", command.action().name());
                if (command.target() != null) {
                    step.put("target", command.targetRef());
                }
                ObjectNode params = MAPPER.createObjectNode();
                command.params().forEach(params::put);
                step.set("params", params);
                ObjectNode stepScope = MAPPER.createObjectNode();
                if (analysis != null && command.action() == Command.ActionType.FILL
                        && command.target() != null) {
                    String value = analysis.testData().get(command.target().name());
                    if (value != null) {
                        addAllowed(stepScope, "value", value);
                    }
                }
                step.set("scope", stepScope);
                steps.add(step);
            }
            root.set("steps", steps);
            return MAPPER.writeValueAsString(root);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to serialize StepPlan", e);
        }
    }

    private static void addAllowed(ObjectNode scope, String key, String value) {
        ObjectNode constraint = MAPPER.createObjectNode();
        ArrayNode allow = MAPPER.createArrayNode();
        allow.add(value);
        constraint.set("allow", allow);
        scope.set(key, constraint);
    }

    private static String planId(RequirementTextAnalysis analysis) {
        String seed = analysis.context().sourceName() + "|"
                + analysis.menuLabels() + "|" + analysis.pageRef() + "|" + analysis.testData();
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(seed.getBytes(StandardCharsets.UTF_8));
            return "req-" + HexFormat.of().formatHex(digest).substring(0, 12);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
