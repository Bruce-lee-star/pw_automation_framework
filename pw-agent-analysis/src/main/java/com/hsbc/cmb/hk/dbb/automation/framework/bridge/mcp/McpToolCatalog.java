package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * MCP 工具目录：暴露提示词 / 校验 / 需求规划 / 浏览器交互四组受控工具。
 *
 * <p>文本类工具（{@code prompt}、{@code check}、{@code analyze_requirement}、
 * {@code plan_requirement}、{@code verify_plan}）入参只有文本，不访问文件系统、不启动浏览器、
 * 不调用 LLM。浏览器类工具（{@code open_page}、{@code snapshot}、{@code locate_element}、
 * {@code perform_action}、{@code close_page}、{@code run_plan}）只在服务端装配了
 * {@code BrowserToolHost} 时才会出现在 {@code tools/list}；目标 URL 一律由隔离靶场做
 * fail-closed 校验，动作面不包含 eval / 任意 JS。</p>
 *
 * <p><b>T13 的前置决策（impact 是否对外暴露）：不暴露，且不提供开关。</b>依据是本仓现有
 * {@code SkeletonCli impact} 的能力面：{@code --sources} 只校验目录存在、可用
 * {@code Files.walk} 读任意绝对路径下的 {@code *.java/json/properties}，
 * {@code ImpactReport} 会把 feature 路径/行号、业务场景名、定位符原文及源码命中行
 * （{@code CodeTarget.snippet}，折叠空白后 160 字符，无脱敏）写进 Markdown；
 * {@code --out} 还可写任意路径。IDE 的 MCP client 通常由第三方模型驱动，tool result 会进入
 * 远端上下文——暴露即把内部资产清单与源码片段出域。且 {@code impact} 与 T13 验收
 * 「一次会话拿到可采信 StepPlan」无关。保留在<b>本地 CLI</b>（由人显式执行）即可满足原用途；
 * 若将来必须暴露，须另立专项：路径白名单、禁 {@code --sources/--out}、snippet 脱敏、只回计数。</p>
 *
 * <p>inputSchema 只声明业务数据字符串，<b>不暴露任何文件路径类参数</b>
 * （{@code --features/--sources/--out/--skeleton}）与 {@code --keep-values}，
 * 也不接受 {@code origins}（由 {@link McpConfig} 服务端注入）。
 * {@code additionalProperties=false} 由 {@link McpProtocol} 在服务端二次强制。</p>
 */
public final class McpToolCatalog {

    public static final String PROMPT = "prompt";
    public static final String CHECK = "check";
    public static final String ANALYZE_REQUIREMENT = "analyze_requirement";
    public static final String PLAN_REQUIREMENT = "plan_requirement";
    public static final String VERIFY_PLAN = "verify_plan";
    public static final String OPEN_PAGE = "open_page";
    public static final String SNAPSHOT = "snapshot";
    public static final String LOCATE_ELEMENT = "locate_element";
    public static final String PERFORM_ACTION = "perform_action";
    public static final String CLOSE_PAGE = "close_page";
    public static final String RUN_PLAN = "run_plan";
    /** 仅用于识别并明确拒绝，绝不注册进 tools/list。 */
    public static final String IMPACT = "impact";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final Map<String, String> PROPERTY_DESCRIPTIONS = Map.ofEntries(
            Map.entry("skeletonJson", "RecordedSkeleton JSON（录制骨架本体，UTF-8 文本）"),
            Map.entry("suggestionText", "IDE 助手返回的原文，可含 Markdown 代码围栏与说明文字"),
            Map.entry("requirementText", "测试需求文本（自然语言 / Markdown / Cucumber 风格）"),
            Map.entry("planJson", "StepPlan DSL JSON（可由 plan_requirement 或 check 产出）"),
            Map.entry("url", "目标页面 URL；仅允许 file://、loopback 或显式允许的主机"),
            Map.entry("text", "业务文案或可见文本，用于语义定位"),
            Map.entry("roles", "可选：逗号分隔的偏好角色，如 button,link,textbox"),
            Map.entry("action", "受控动作：CLICK / FILL / SELECT / CHECK / UNCHECK / ASSERT_VISIBLE"),
            Map.entry("target", "canonical 定位符（如 role=button;name=Submit）或业务文案"),
            Map.entry("value", "FILL / SELECT 的写入值"),
            Map.entry("targetUrl", "可选：批量执行的起始 URL；缺省取计划中的 NAVIGATE"));

    private static final Set<String> PROMPT_ARGUMENTS = Set.of("skeletonJson");
    private static final Set<String> CHECK_ARGUMENTS = Set.of("skeletonJson", "suggestionText");
    private static final Set<String> REQUIREMENT_ARGUMENTS = Set.of("requirementText");
    private static final Set<String> VERIFY_PLAN_ARGUMENTS = Set.of("planJson");

    private static final Set<String> OPEN_PAGE_REQUIRED = Set.of("url");
    private static final Set<String> OPEN_PAGE_OPTIONAL = Set.of();
    private static final Set<String> SNAPSHOT_REQUIRED = Set.of();
    private static final Set<String> SNAPSHOT_OPTIONAL = Set.of();
    private static final Set<String> LOCATE_REQUIRED = Set.of("text");
    private static final Set<String> LOCATE_OPTIONAL = Set.of("roles");
    private static final Set<String> PERFORM_REQUIRED = Set.of("action", "target");
    private static final Set<String> PERFORM_OPTIONAL = Set.of("value");
    private static final Set<String> RUN_PLAN_REQUIRED = Set.of("planJson");
    private static final Set<String> RUN_PLAN_OPTIONAL = Set.of("targetUrl");

    private McpToolCatalog() {
    }

    /** 只含文本类工具的目录（浏览器宿主未装配时的兼容入口）。 */
    public static ArrayNode tools() {
        return tools(false);
    }

    /**
     * tools/list 的工具定义。
     *
     * @param includeBrowserTools 是否包含浏览器类工具；未装配 {@code BrowserToolHost} 时传 false
     */
    public static ArrayNode tools(boolean includeBrowserTools) {
        ArrayNode tools = MAPPER.createArrayNode();
        tools.add(tool(PROMPT,
                "把录制骨架 JSON 转成可交给 IDE 助手的提示词（值默认占位化）。",
                PROMPT_ARGUMENTS));
        tools.add(tool(CHECK,
                "校验助手回文：统一门禁 + 与确定性基线的结构化等价对账；通过时直接返回可采信的 StepPlan JSON。",
                CHECK_ARGUMENTS));
        tools.add(tool(ANALYZE_REQUIREMENT,
                "把需求文本解析为结构化需求、菜单路径、页面引用与测试数据（零 LLM、零网络）。",
                REQUIREMENT_ARGUMENTS));
        tools.add(tool(PLAN_REQUIREMENT,
                "把需求文本确定性转换为草稿 StepPlan JSON，可直接交给 codegen 生成脚本。",
                REQUIREMENT_ARGUMENTS));
        tools.add(tool(VERIFY_PLAN,
                "校验 StepPlan DSL 的字段、动作、参数治理域并返回计划指纹。",
                VERIFY_PLAN_ARGUMENTS));
        if (includeBrowserTools) {
            tools.add(tool(OPEN_PAGE,
                    "打开隔离页面并建立会话；目标必须通过沙箱校验。",
                    OPEN_PAGE_REQUIRED, OPEN_PAGE_OPTIONAL));
            tools.add(tool(SNAPSHOT,
                    "返回当前页面的有界 ARIA 快照与稳定定位符（最多 200 个节点）。",
                    SNAPSHOT_REQUIRED, SNAPSHOT_OPTIONAL));
            tools.add(tool(LOCATE_ELEMENT,
                    "按业务文案在真实页面做语义定位，返回 role/name/score/定位符与候选。",
                    LOCATE_REQUIRED, LOCATE_OPTIONAL));
            tools.add(tool(PERFORM_ACTION,
                    "对定位元素执行受控动作（无 eval / 任意 JS）。",
                    PERFORM_REQUIRED, PERFORM_OPTIONAL));
            tools.add(tool(CLOSE_PAGE,
                    "关闭当前页面会话并释放浏览器资源。",
                    Set.of(), Set.of()));
            tools.add(tool(RUN_PLAN,
                    "用 AgentDriver 执行一份 StepPlan（授权执行 + 联动断言）。",
                    RUN_PLAN_REQUIRED, RUN_PLAN_OPTIONAL));
        }
        return tools;
    }

    /** 是否属于浏览器类工具（不论当前服务端是否装配宿主）。 */
    public static boolean isBrowserTool(String name) {
        return OPEN_PAGE.equals(name) || SNAPSHOT.equals(name) || LOCATE_ELEMENT.equals(name)
                || PERFORM_ACTION.equals(name) || CLOSE_PAGE.equals(name) || RUN_PLAN.equals(name);
    }

    /** 是否对外暴露该工具（协议白名单全集）。 */
    public static boolean isExposed(String name) {
        return PROMPT.equals(name) || CHECK.equals(name)
                || ANALYZE_REQUIREMENT.equals(name) || PLAN_REQUIREMENT.equals(name)
                || VERIFY_PLAN.equals(name) || isBrowserTool(name);
    }

    /** 该工具允许的参数名（用于服务端 fail-closed 拒绝额外字段）。 */
    public static Set<String> allowedArguments(String name) {
        return switch (name) {
            case PROMPT -> PROMPT_ARGUMENTS;
            case CHECK -> CHECK_ARGUMENTS;
            case ANALYZE_REQUIREMENT, PLAN_REQUIREMENT -> REQUIREMENT_ARGUMENTS;
            case VERIFY_PLAN -> VERIFY_PLAN_ARGUMENTS;
            case OPEN_PAGE -> union(OPEN_PAGE_REQUIRED, OPEN_PAGE_OPTIONAL);
            case SNAPSHOT -> union(SNAPSHOT_REQUIRED, SNAPSHOT_OPTIONAL);
            case LOCATE_ELEMENT -> union(LOCATE_REQUIRED, LOCATE_OPTIONAL);
            case PERFORM_ACTION -> union(PERFORM_REQUIRED, PERFORM_OPTIONAL);
            case CLOSE_PAGE -> Set.of();
            case RUN_PLAN -> union(RUN_PLAN_REQUIRED, RUN_PLAN_OPTIONAL);
            default -> Set.of();
        };
    }

    private static Set<String> union(Set<String> required, Set<String> optional) {
        Set<String> all = new LinkedHashSet<>(required);
        all.addAll(optional);
        return Set.copyOf(all);
    }

    private static ObjectNode tool(String name, String description, Set<String> arguments) {
        return tool(name, description, arguments, Set.of());
    }

    private static ObjectNode tool(String name, String description,
                                   Set<String> required, Set<String> optional) {
        ObjectNode tool = MAPPER.createObjectNode();
        tool.put("name", name);
        tool.put("description", description);

        ObjectNode schema = MAPPER.createObjectNode();
        schema.put("type", "object");
        ObjectNode properties = MAPPER.createObjectNode();
        for (String argument : required) {
            properties.set(argument, property(argument));
        }
        for (String argument : optional) {
            properties.set(argument, property(argument));
        }
        ArrayNode requiredNode = MAPPER.createArrayNode();
        for (String argument : required) {
            requiredNode.add(argument);
        }
        schema.set("properties", properties);
        schema.set("required", requiredNode);
        schema.put("additionalProperties", false);
        tool.set("inputSchema", schema);
        return tool;
    }

    private static ObjectNode property(String argument) {
        ObjectNode property = MAPPER.createObjectNode();
        property.put("type", "string");
        property.put("description", PROPERTY_DESCRIPTIONS.get(argument));
        return property;
    }
}
