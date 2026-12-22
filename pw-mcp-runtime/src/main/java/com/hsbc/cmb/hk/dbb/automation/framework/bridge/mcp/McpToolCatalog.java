package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.ActionTypePolicy;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.Command;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * MCP 工具目录：暴露文本设计、浏览器交互，以及显式装配后的业务 API 操作。
 *
 * <p>文本类工具（{@code prompt}、{@code check}、{@code analyze_requirement}、
 * {@code plan_requirement}、{@code verify_plan}）入参只有文本，不访问文件系统、不启动浏览器、
 * 不调用 LLM。浏览器类工具（{@code open_page}、{@code snapshot}、{@code locate_element}、
 * {@code perform_action}、{@code close_page}、{@code run_plan}）只在服务端装配了
 * {@code BrowserToolHost} 时才会出现在 {@code tools/list}；目标 URL 一律由隔离靶场做
 * fail-closed 校验，动作面不包含 eval / 任意 JS。</p>
 *
 * <p><b>WebMCP 的暴露方式（固定两个工具）：</b>页面通过浏览器实验特性注册的工具，其名称、描述、
 * inputSchema 与执行结果全部由页面控制，属于不可信输入。因此服务端<b>绝不</b>把页面工具注册进
 * {@code tools/list}，只暴露 {@code list_webmcp_tools} / {@code call_webmcp_tool} 两个固定身份：
 * 风险分级、审批与审计作用在稳定身份上；{@code call_webmcp_tool} 只接受最近一次列出过的工具名，
 * 未列出即拒绝（fail-closed），避免"先调用再发现"的越权路径。</p>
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
    /** 业务页面文案查询：页面元素 ↔ NLS key（只读、不碰浏览器）。 */
    public static final String NLS = "nls";
    /** 调用业务仓预注册的 API 操作；绝不接受调用方提供任意 URL 或 HTTP method。 */
    public static final String CALL_API = "call_api";
    public static final String OPEN_PAGE = "open_page";
    public static final String SNAPSHOT = "snapshot";
    public static final String LOCATE_ELEMENT = "locate_element";
    public static final String PERFORM_ACTION = "perform_action";
    /** 下一次 JavaScript 对话框的处置策略；对话框阻塞页面线程，必须先设策略再触发。 */
    public static final String HANDLE_DIALOG = "handle_dialog";
    /** 等待并落盘本次会话触发的下一个下载。 */
    public static final String WAIT_FOR_DOWNLOAD = "wait_for_download";
    public static final String FILL_CONFIGURED_PASSWORD = "fill_configured_password";
    public static final String CLOSE_PAGE = "close_page";
    /** 排障快照：可视区截图 + console error + 失败请求，避免"点了没反应只能猜"。 */
    public static final String PAGE_DIAGNOSTICS = "page_diagnostics";
    public static final String RUN_PLAN = "run_plan";
    /** 列出页面通过 WebMCP 注册的工具（页面自述，不可信）。 */
    public static final String LIST_WEBMCP_TOOLS = "list_webmcp_tools";
    /** 调用页面注册的 WebMCP 工具（仅限最近一次列出过的名字）。 */
    public static final String CALL_WEBMCP_TOOL = "call_webmcp_tool";
    /** 仅用于识别并明确拒绝，绝不注册进 tools/list。 */
    public static final String IMPACT = "impact";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 文案占位符取值：上限与默认值只从常量来，文案里不再各写一份数字。 */
    private static final Map<String, String> NLS_VARS = Map.of(
            "max", String.valueOf(McpBoundaries.MAX_SNAPSHOT_PAGE_ELEMENTS),
            "default", String.valueOf(McpBoundaries.DEFAULT_SNAPSHOT_PAGE_ELEMENTS));

    /**
     * 运行期回执文案（不是 schema 描述）：同样要随语言切换，因此一并纳入启动期校验。
     *
     * <p>漏一个键的后果比漏描述更糟——描述在 {@code tools/list} 时就会炸，而回执文案只在
     * "刚好发生歧义"的那一刻才被读取，缺键会变成一次莫名其妙的异常。</p>
     */
    private static final Set<String> MESSAGE_KEYS = Set.of(
            "mcp.err.targetAmbiguous", "mcp.err.locateNoMatch",
            "mcp.err.locateAmbiguous", "mcp.err.countUnsupported",
            "mcp.nls.assertWith", "mcp.nls.searchNoMatch");

    /** 出现过的参数名：启动期据此逐个校验 NLS 键，缺一个就失败而不是把 {@code !key!} 发给模型。 */
    private static final Set<String> NLS_ARGUMENTS = Set.of(
            "skeletonJson", "suggestionText", "requirementText", "planJson", "url", "text", "roles",
            "by", "selector",
            "action", "target", "value", "targetUrl", "tool", "frame", "inputJson", "maxElements",
            "offset", "snapshotId", "refFormat", "nlsKeys", "includeOcclusion", "op", "key",
            "prefix", "limit", "secretRef", "operation", "reference", "timeout", "settleMs",
            "includeSnapshot", "includeScreenshot", "fullPage", "maxConsoleErrors", "maxFailedRequests",
            "accept", "timeoutMs");

    private static final Set<String> PROMPT_ARGUMENTS = Set.of("skeletonJson");
    private static final Set<String> CHECK_ARGUMENTS = Set.of("skeletonJson", "suggestionText");
    private static final Set<String> REQUIREMENT_ARGUMENTS = Set.of("requirementText");
    private static final Set<String> VERIFY_PLAN_ARGUMENTS = Set.of("planJson");

    private static final Set<String> OPEN_PAGE_REQUIRED = Set.of("url");
    private static final Set<String> OPEN_PAGE_OPTIONAL = Set.of();
    private static final Set<String> SNAPSHOT_REQUIRED = Set.of();
    /** 快照分页：大页面一次拿不完时按 offset/maxElements 翻页；offset>0 必须回传 snapshotId。 */
    private static final Set<String> SNAPSHOT_OPTIONAL = Set.of("maxElements", "offset", "snapshotId",
            "refFormat", "nlsKeys", "includeOcclusion");
    private static final Set<String> LOCATE_REQUIRED = Set.of();
    /**
     * locate_element 的参数：{@code by} 决定必填项——{@code text}（默认，业务文案）与
     * {@code selector}（{@code by=css|xpath} 时的结构选择器）。schema 只声明"可选"，具体必填在
     * 适配器里按模式判定：写死成 required 会让另一种模式收到一条与自己无关的"缺参数"。
     */
    private static final Set<String> LOCATE_OPTIONAL = Set.of("text", "roles", "by", "selector");
    private static final Set<String> PERFORM_REQUIRED = Set.of("action");
    private static final Set<String> PERFORM_OPTIONAL = Set.of("target", "value", "url", "timeout",
            "settleMs", "includeSnapshot", "maxElements");
    private static final Set<String> HANDLE_DIALOG_REQUIRED = Set.of("accept");
    private static final Set<String> WAIT_FOR_DOWNLOAD_REQUIRED = Set.of("target");
    private static final Set<String> WAIT_FOR_DOWNLOAD_OPTIONAL = Set.of("timeoutMs");
    private static final Set<String> DIAGNOSTICS_REQUIRED = Set.of();
    private static final Set<String> DIAGNOSTICS_OPTIONAL = Set.of("includeScreenshot", "fullPage",
            "maxConsoleErrors", "maxFailedRequests");
    private static final Set<String> FILL_PASSWORD_REQUIRED = Set.of("secretRef", "target");
    private static final Set<String> CALL_API_REQUIRED = Set.of("operation", "reference");
    private static final Set<String> RUN_PLAN_REQUIRED = Set.of("planJson");
    private static final Set<String> RUN_PLAN_OPTIONAL = Set.of("targetUrl");
    private static final Set<String> LIST_WEBMCP_ARGUMENTS = Set.of();
    private static final Set<String> CALL_WEBMCP_REQUIRED = Set.of("tool");
    private static final Set<String> CALL_WEBMCP_OPTIONAL = Set.of("inputJson", "frame");
    /** 文案查询：op 必填（lookup/search/list），其余按 op 取用。 */
    private static final Set<String> NLS_QUERY_REQUIRED = Set.of("op");
    private static final Set<String> NLS_QUERY_OPTIONAL = Set.of("key", "text", "prefix", "limit");

    /**
     * 受控动作枚举直接从执行层 {@link Command.ActionType} 派生；schema 与执行永远同源。
     *
     * <p>枚举声明顺序即 tools/list 输出顺序，不依赖 {@code values()} 之外的第二份清单。</p>
     */
    private static final java.util.List<String> ACTION_ENUM = java.util.Arrays.stream(
            Command.ActionType.values()).map(Command.ActionType::name).toList();

    /**
     * 只读工具：客户端可据此自动放行，不必逐个审批。
     *
     * <p><b>只描述"会不会改环境"</b>，不描述"输出可不可信"。{@code list_webmcp_tools} 就属于
     * 只读但不可自动放行的一类：它不写任何东西，却把页面自述的元数据带进模型上下文
     * （提示注入面）。因此 {@link ToolRiskCatalog} 给它 MEDIUM，审批与审计以风险分级为准，
     * 这里的 readOnlyHint 只是给客户端的语义提示，不是放行凭据。</p>
     */
    private static final Set<String> READ_ONLY_TOOLS = Set.of(
            PROMPT, ANALYZE_REQUIREMENT, PLAN_REQUIREMENT, VERIFY_PLAN,
            SNAPSHOT, LOCATE_ELEMENT, PAGE_DIAGNOSTICS, LIST_WEBMCP_TOOLS);

    /** 可重复执行且语义稳定的工具；页面工具可能有任意副作用，不得标为幂等。 */
    private static final Set<String> IDEMPOTENT_TOOLS = Set.of(CHECK, CLOSE_PAGE);

    /** 有实际副作用的写工具：MCP 规范下 destructiveHint 默认为 true。 */
    private static final Set<String> DESTRUCTIVE_TOOLS = Set.of(
            PERFORM_ACTION, HANDLE_DIALOG, FILL_CONFIGURED_PASSWORD, RUN_PLAN, CALL_WEBMCP_TOOL, CALL_API);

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
        return tools(includeBrowserTools, false);
    }

    /** 工具目录；凭据输入工具仅在浏览器宿主与业务 SecretProvider 同时装配时暴露。 */
    public static ArrayNode tools(boolean includeBrowserTools, boolean includeSecretTools) {
        return tools(includeBrowserTools, includeSecretTools, false);
    }

    /** 工具目录；业务 API 工具仅在显式装配 ApiOperationProvider 时暴露。 */
    public static ArrayNode tools(boolean includeBrowserTools, boolean includeSecretTools,
                                  boolean includeApiTools) {
        ArrayNode tools = MAPPER.createArrayNode();
        tools.add(tool(PROMPT,
                PROMPT_ARGUMENTS));
        tools.add(tool(CHECK,
                CHECK_ARGUMENTS));
        tools.add(tool(ANALYZE_REQUIREMENT,
                REQUIREMENT_ARGUMENTS));
        tools.add(tool(PLAN_REQUIREMENT,
                REQUIREMENT_ARGUMENTS));
        tools.add(tool(VERIFY_PLAN,
                VERIFY_PLAN_ARGUMENTS));
        //  文案查询不依赖浏览器：只要有业务仓的文案表就该可用
        tools.add(tool(NLS, NLS_QUERY_REQUIRED, NLS_QUERY_OPTIONAL));
        if (includeApiTools) {
            tools.add(tool(CALL_API, CALL_API_REQUIRED));
        }
        if (includeBrowserTools) {
            tools.add(tool(OPEN_PAGE,
                    OPEN_PAGE_REQUIRED, OPEN_PAGE_OPTIONAL));
            tools.add(tool(SNAPSHOT,
                    SNAPSHOT_REQUIRED, SNAPSHOT_OPTIONAL));
            tools.add(tool(LOCATE_ELEMENT,
                    LOCATE_REQUIRED, LOCATE_OPTIONAL));
            tools.add(tool(PERFORM_ACTION,
                    PERFORM_REQUIRED, PERFORM_OPTIONAL));
            tools.add(tool(HANDLE_DIALOG, HANDLE_DIALOG_REQUIRED));
            tools.add(tool(WAIT_FOR_DOWNLOAD, WAIT_FOR_DOWNLOAD_REQUIRED, WAIT_FOR_DOWNLOAD_OPTIONAL));
            if (includeSecretTools) {
                tools.add(tool(FILL_CONFIGURED_PASSWORD, FILL_PASSWORD_REQUIRED));
            }
            tools.add(tool(CLOSE_PAGE,
                    Set.of(), Set.of()));
            tools.add(tool(PAGE_DIAGNOSTICS,
                    DIAGNOSTICS_REQUIRED, DIAGNOSTICS_OPTIONAL));
            tools.add(tool(RUN_PLAN,
                    RUN_PLAN_REQUIRED, RUN_PLAN_OPTIONAL));
            tools.add(tool(LIST_WEBMCP_TOOLS,
                    LIST_WEBMCP_ARGUMENTS));
            tools.add(tool(CALL_WEBMCP_TOOL,
                    CALL_WEBMCP_REQUIRED, CALL_WEBMCP_OPTIONAL));
        }
        return tools;
    }

    /** 是否属于浏览器类工具（不论当前服务端是否装配宿主）。 */
    public static boolean isBrowserTool(String name) {
        return OPEN_PAGE.equals(name) || SNAPSHOT.equals(name) || LOCATE_ELEMENT.equals(name)
                || PERFORM_ACTION.equals(name) || HANDLE_DIALOG.equals(name)
                || WAIT_FOR_DOWNLOAD.equals(name) || FILL_CONFIGURED_PASSWORD.equals(name)
                || CLOSE_PAGE.equals(name) || PAGE_DIAGNOSTICS.equals(name) || RUN_PLAN.equals(name);
    }

    /**
     * 是否属于 WebMCP 工具面（固定两个工具，页面工具<b>永不</b>单独注册）。
     *
     * <p>页面自述的工具名不进入 {@code tools/list}：模型只能通过这两个固定入口访问，
     * 从而使风险分级、审批与审计只作用在稳定的工具身份上。</p>
     */
    public static boolean isWebMcpTool(String name) {
        return LIST_WEBMCP_TOOLS.equals(name) || CALL_WEBMCP_TOOL.equals(name);
    }

    /** WebMCP 治理面快照：固定入口的风险分级变化也要在配置审计里留痕。 */
    public static String webMcpSurface() {
        return LIST_WEBMCP_TOOLS + ":" + (READ_ONLY_TOOLS.contains(LIST_WEBMCP_TOOLS)
                ? "read-only" : "write") + ";" + CALL_WEBMCP_TOOL + ":"
                + (DESTRUCTIVE_TOOLS.contains(CALL_WEBMCP_TOOL) ? "write" : "read-only");
    }

    /**
     * 是否需要浏览器宿主（页面会话）才能执行：浏览器工具与 WebMCP 工具都算。
     *
     * <p>未装配宿主时它们同样不出现在 {@code tools/list}，调用返回 -32601。</p>
     */
    public static boolean isHostTool(String name) {
        return isBrowserTool(name) || isWebMcpTool(name);
    }

    /**
     * 是否驱动"交互 harness"的页面会话：宿主工具里除 {@link #RUN_PLAN} 之外的全部。
     *
     * <p>{@code run_plan} 虽是宿主工具，但跑在独立 plan 靶场上。取消/复位它时若按
     * {@link #isHostTool(String)} 一刀切地置毒或关会话，会误伤交互页面。把这条判据单独
     * 抽象出来，让"要不要动交互面"只问这一处，新增宿主工具时也不会漏判。</p>
     */
    public static boolean isInteractiveBrowserTool(String name) {
        return isHostTool(name) && !RUN_PLAN.equals(name);
    }

    /** 是否对外暴露该工具（协议白名单全集）。 */
    public static boolean isExposed(String name) {
        return PROMPT.equals(name) || CHECK.equals(name)
                || ANALYZE_REQUIREMENT.equals(name) || PLAN_REQUIREMENT.equals(name)
                || VERIFY_PLAN.equals(name) || NLS.equals(name) || CALL_API.equals(name)
                || isHostTool(name);
    }

    /** 该工具允许的参数名（用于服务端 fail-closed 拒绝额外字段）。 */
    public static Set<String> allowedArguments(String name) {
        ToolSpec spec = SPECS.get(name);
        return spec == null ? Set.of() : spec.allowed();
    }

    /**
     * 该工具 schema 中 required 的唯一来源，与 {@link #tools(boolean, boolean, boolean)} 同源。
     *
     * <p>服务端校验与 tools/list 共用它，避免“schema 写了必填、运行时却放过”的分叉。</p>
     */
    public static Set<String> requiredArguments(String name) {
        ToolSpec spec = SPECS.get(name);
        return spec == null ? Set.of() : spec.required();
    }

    /**
     * 参数面的唯一事实表：必填 + 可选。
     *
     * <p>此前必填与允许各有一张 {@code switch}，新增工具时只改一张的后果是"参数被拒"或
     * "必填不生效"，两者都是运行期才暴露。合成一张表后，漏登记就是 {@link #isExposed} 与
     * {@link #toolSchema} 对不上，由契约用例当场发现。</p>
     */
    private record ToolSpec(Set<String> required, Set<String> optional) {

        Set<String> allowed() {
            if (optional.isEmpty()) {
                return required;
            }
            Set<String> union = new java.util.LinkedHashSet<>(required);
            union.addAll(optional);
            return java.util.Collections.unmodifiableSet(union);
        }
    }

    private static final Map<String, ToolSpec> SPECS = buildSpecs();

    private static Map<String, ToolSpec> buildSpecs() {
        Map<String, ToolSpec> specs = new java.util.LinkedHashMap<>();
        specs.put(PROMPT, new ToolSpec(PROMPT_ARGUMENTS, Set.of()));
        specs.put(CHECK, new ToolSpec(CHECK_ARGUMENTS, Set.of()));
        specs.put(ANALYZE_REQUIREMENT, new ToolSpec(REQUIREMENT_ARGUMENTS, Set.of()));
        specs.put(PLAN_REQUIREMENT, new ToolSpec(REQUIREMENT_ARGUMENTS, Set.of()));
        specs.put(VERIFY_PLAN, new ToolSpec(VERIFY_PLAN_ARGUMENTS, Set.of()));
        specs.put(NLS, new ToolSpec(NLS_QUERY_REQUIRED, NLS_QUERY_OPTIONAL));
        specs.put(CALL_API, new ToolSpec(CALL_API_REQUIRED, Set.of()));
        specs.put(OPEN_PAGE, new ToolSpec(OPEN_PAGE_REQUIRED, OPEN_PAGE_OPTIONAL));
        specs.put(SNAPSHOT, new ToolSpec(SNAPSHOT_REQUIRED, SNAPSHOT_OPTIONAL));
        specs.put(LOCATE_ELEMENT, new ToolSpec(LOCATE_REQUIRED, LOCATE_OPTIONAL));
        specs.put(PERFORM_ACTION, new ToolSpec(PERFORM_REQUIRED, PERFORM_OPTIONAL));
        specs.put(HANDLE_DIALOG, new ToolSpec(HANDLE_DIALOG_REQUIRED, Set.of()));
        specs.put(WAIT_FOR_DOWNLOAD, new ToolSpec(WAIT_FOR_DOWNLOAD_REQUIRED, WAIT_FOR_DOWNLOAD_OPTIONAL));
        specs.put(FILL_CONFIGURED_PASSWORD, new ToolSpec(FILL_PASSWORD_REQUIRED, Set.of()));
        specs.put(CLOSE_PAGE, new ToolSpec(Set.of(), Set.of()));
        specs.put(PAGE_DIAGNOSTICS, new ToolSpec(DIAGNOSTICS_REQUIRED, DIAGNOSTICS_OPTIONAL));
        specs.put(RUN_PLAN, new ToolSpec(RUN_PLAN_REQUIRED, RUN_PLAN_OPTIONAL));
        specs.put(LIST_WEBMCP_TOOLS, new ToolSpec(LIST_WEBMCP_ARGUMENTS, Set.of()));
        specs.put(CALL_WEBMCP_TOOL, new ToolSpec(CALL_WEBMCP_REQUIRED, CALL_WEBMCP_OPTIONAL));
        return java.util.Collections.unmodifiableMap(specs);
    }

    /** 服务端参数校验使用的 inputSchema；与 tools/list 由同一个构造器生成。 */
    public static ObjectNode toolSchema(String name) {
        Set<String> required = requiredArguments(name);
        Set<String> optional = new LinkedHashSet<>(allowedArguments(name));
        optional.removeAll(required);
        return (ObjectNode) tool(name, required, optional).get("inputSchema");
    }

    /** 本目录引用的全部 NLS 键（参数 + 工具），供启动期与测试校验。 */
    public static Set<String> nlsKeys() {
        Set<String> keys = new LinkedHashSet<>();
        keys.addAll(MESSAGE_KEYS);
        for (String argument : NLS_ARGUMENTS) {
            keys.add("mcp.arg." + argument + ".desc");
        }
        for (String name : List.of(PROMPT, CHECK, ANALYZE_REQUIREMENT, PLAN_REQUIREMENT, VERIFY_PLAN,
                NLS, OPEN_PAGE, SNAPSHOT, LOCATE_ELEMENT, PERFORM_ACTION, HANDLE_DIALOG,
                WAIT_FOR_DOWNLOAD, CLOSE_PAGE, PAGE_DIAGNOSTICS, RUN_PLAN, FILL_CONFIGURED_PASSWORD,
                LIST_WEBMCP_TOOLS, CALL_WEBMCP_TOOL, CALL_API)) {
            keys.add("mcp.tool." + name + ".desc");
        }
        return keys;
    }

    /**
     * 启动期校验：缺键与占位符残留在这里暴露，而不是等客户端调用时收到半截文案。
     *
     * <p>失败信息必须写清"缺哪些键、文件里有哪些语言、去改哪个文件"——运维看的是 stderr，
     * 没有第二行可查。</p>
     */
    public static void validateNls() {
        List<String> missing = new ArrayList<>();
        for (String key : nlsKeys()) {
            if (!McpNls.hasKey(key)) {
                missing.add(key);
            }
        }
        if (!missing.isEmpty()) {
            throw new IllegalStateException("NLS keys missing for language "
                    + McpNls.language() + ": " + missing + "; available languages="
                    + McpNls.availableLanguages() + "; add them to "
                    + System.getProperty(McpNls.FILE_PROPERTY, "mcp/mcp.nls.json"));
        }
        //  渲染一遍全部工具描述：占位符没给值、残留 {name} 都会在这里抛，而不是发给模型。
        //  必须与实际 tools/list 的装配面一致——call_api 由 ApiOperationProvider 决定，
        //  启动期少渲染它就等于把整面工具的文案校验让给客户端第一次请求。
        tools(true, true, true);
    }

    private static ObjectNode tool(String name, Set<String> arguments) {
        return tool(name, McpNls.t("mcp.tool." + name + ".desc", NLS_VARS), arguments, Set.of());
    }

    private static ObjectNode tool(String name, Set<String> required, Set<String> optional) {
        return tool(name, McpNls.t("mcp.tool." + name + ".desc", NLS_VARS), required, optional);
    }

    private static ObjectNode tool(String name, String description,
                                   Set<String> required, Set<String> optional) {
        ObjectNode tool = MAPPER.createObjectNode();
        tool.put("name", name);
        tool.put("description", description);

        ObjectNode schema = MAPPER.createObjectNode();
        schema.put("type", "object");
        ObjectNode properties = MAPPER.createObjectNode();
        //  Set.of 的迭代顺序随 JVM 每次启动变化（ImmutableCollections 的 SALT）：排序后再写入，
        //  否则同一份代码两次 tools/list 的 properties 顺序不同，客户端快照对比会误报变更。
        for (String argument : sorted(required)) {
            properties.set(argument, property(argument));
        }
        for (String argument : sorted(optional)) {
            if (!required.contains(argument)) {
                properties.set(argument, property(argument));
            }
        }
        ArrayNode requiredNode = MAPPER.createArrayNode();
        for (String argument : sorted(required)) {
            requiredNode.add(argument);
        }
        schema.set("properties", properties);
        schema.set("required", requiredNode);
        schema.put("additionalProperties", false);
        tool.set("inputSchema", schema);
        //  每条工具结果都带 structuredContent（普通结果用 toolResult 标记），schema 覆盖全部形态。
        tool.set("outputSchema", toolResultOutputSchema());
        //  MCP 2025-11-25 annotations：客户端可按只读提示自动放行，不必逐个审批。
        //  只声明真实成立的语义——不写 readOnlyHint=true 在写工具上（那是误导）。
        ObjectNode annotations = MAPPER.createObjectNode();
        annotations.put("readOnlyHint", READ_ONLY_TOOLS.contains(name));
        annotations.put("destructiveHint", DESTRUCTIVE_TOOLS.contains(name));
        annotations.put("idempotentHint", READ_ONLY_TOOLS.contains(name) || IDEMPOTENT_TOOLS.contains(name));
        //  open_page / run_plan / WebMCP 会访问沙箱内的页面（对工具而言仍是开放世界），不谎报 false。
        annotations.put("openWorldHint", (isHostTool(name) && !LIST_WEBMCP_TOOLS.equals(name))
                || CALL_API.equals(name));
        tool.set("annotations", annotations);
        return tool;
    }

    /**
     * 工具结果 structuredContent 的共同 schema。
     *
     * <p>普通结果带 {@code toolResult}；超时/忙/取消/禁用/治理决策各有自己的布尔或字符串标记。
     * 每个标记都声明类型，客户端拿它做的不只是“键存在”检查。</p>
     */
    private static ObjectNode toolResultOutputSchema() {
        ObjectNode schema = MAPPER.createObjectNode();
        ArrayNode alternatives = schema.putArray("anyOf");
        addResultVariant(alternatives, McpProtocol.TOOL_RESULT_MARKER, "boolean");
        addResultVariant(alternatives, "timedOut", "boolean");
        addResultVariant(alternatives, "busy", "boolean");
        addResultVariant(alternatives, "cancelled", "boolean");
        addResultVariant(alternatives, "browserToolsDisabled", "boolean");
        addResultVariant(alternatives, "decision", "string");
        return schema;
    }

    private static void addResultVariant(ArrayNode alternatives, String marker, String type) {
        ObjectNode variant = MAPPER.createObjectNode();
        variant.put("type", "object");
        ObjectNode properties = variant.putObject("properties");
        properties.putObject(marker).put("type", type);
        variant.putArray("required").add(marker);
        variant.put("additionalProperties", true);
        alternatives.add(variant);
    }

    private static List<String> sorted(Set<String> arguments) {
        List<String> ordered = new ArrayList<>(arguments);
        ordered.sort(Comparator.naturalOrder());
        return ordered;
    }

    private static ObjectNode property(String argument) {
        ObjectNode property = MAPPER.createObjectNode();
        switch (argument) {
            case "accept" -> property.put("type", "boolean");
            case "timeoutMs" -> {
                property.put("type", "integer");
                property.put("minimum", 0);
                property.put("maximum", ActionTypePolicy.MAX_TIMEOUT_MS);
                property.put("default", 0);
            }
            case "maxElements" -> {
                property.put("type", "integer");
                property.put("minimum", 1);
                property.put("maximum", McpBoundaries.MAX_SNAPSHOT_PAGE_ELEMENTS);
                property.put("default", McpBoundaries.DEFAULT_SNAPSHOT_PAGE_ELEMENTS);
            }
            case "refFormat" -> {
                property.put("type", "string");
                ArrayNode values = MAPPER.createArrayNode();
                values.add("role-name");
                values.add("index");
                values.add("index-v1");
                property.set("enum", values);
                property.put("default", "role-name");
            }
            case "offset" -> {
                property.put("type", "integer");
                property.put("minimum", 0);
            }
            case "by" -> {
                property.put("type", "string");
                ArrayNode values = MAPPER.createArrayNode();
                values.add("text");
                values.add("css");
                values.add("xpath");
                property.set("enum", values);
                property.put("default", "text");
            }
            case "nlsKeys" -> {
                property.put("type", "boolean");
                property.put("default", false);
            }
            case "includeOcclusion", "includeSnapshot" -> {
                property.put("type", "boolean");
                property.put("default", true);
            }
            case "includeScreenshot" -> {
                //  截图是不经文本脱敏的原始页面像素，必须显式 opt-in。
                property.put("type", "boolean");
                property.put("default", false);
            }
            case "fullPage" -> {
                property.put("type", "boolean");
                property.put("default", false);
            }
            case "maxConsoleErrors", "maxFailedRequests" -> {
                property.put("type", "integer");
                property.put("minimum", 0);
                property.put("maximum", McpBoundaries.MAX_DIAGNOSTIC_EVENTS);
                property.put("default", 20);
            }
            case "timeout" -> {
                property.put("type", "integer");
                property.put("minimum", 0);
                property.put("maximum", ActionTypePolicy.MAX_TIMEOUT_MS);
                property.put("default", 0);
            }
            case "settleMs" -> {
                property.put("type", "integer");
                property.put("minimum", 0);
                property.put("maximum", McpBoundaries.MAX_SETTLE_MS);
            }
            case "op" -> {
                property.put("type", "string");
                ArrayNode values = MAPPER.createArrayNode();
                values.add(NlsToolAdapter.OP_LOOKUP);
                values.add(NlsToolAdapter.OP_SEARCH);
                values.add(NlsToolAdapter.OP_LIST);
                values.add(NlsToolAdapter.OP_RELOAD);
                property.set("enum", values);
            }
            case "limit" -> {
                property.put("type", "integer");
                property.put("minimum", 1);
                property.put("maximum", NlsToolAdapter.MAX_LIMIT);
                property.put("default", NlsToolAdapter.DEFAULT_LIMIT);
            }
            case "operation" -> {
                property.put("type", "string");
                property.put("maxLength", 64);
                property.put("pattern", "^[A-Za-z][A-Za-z0-9._-]{0,63}$");
            }
            case "reference" -> {
                property.put("type", "string");
                property.put("maxLength", 256);
                property.put("pattern", "^[A-Za-z0-9][A-Za-z0-9._:-]{0,255}$");
            }
            case "secretRef" -> {
                //  业务凭据别名，不是路径：拒绝 ../、URL 与空白，防止把引用当成文件/网络入口。
                property.put("type", "string");
                property.put("maxLength", 128);
                property.put("pattern", "^[A-Za-z][A-Za-z0-9._:-]{0,127}$");
            }
            default -> property.put("type", "string");
        }
        property.put("description", McpNls.t("mcp.arg." + argument + ".desc", NLS_VARS));
        if ("action".equals(argument)) {
            ArrayNode values = MAPPER.createArrayNode();
            ACTION_ENUM.forEach(values::add);
            property.set("enum", values);
        }
        return property;
    }
}
