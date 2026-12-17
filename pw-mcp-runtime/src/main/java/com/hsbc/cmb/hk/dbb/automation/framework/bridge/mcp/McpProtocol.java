package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.AgentGovernanceHarness;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.GovernanceAction;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.GovernanceDecision;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolCallAuditEvent;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolCallRequest;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.intent.cli.SkeletonCli;
import com.hsbc.cmb.hk.dbb.automation.framework.common.api.ApiOperationProvider;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.AuditJson;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.AuditRedactor;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.GovernanceContext;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.ToolResultSanitizer;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.ToolRiskCatalog;

import java.io.IOException;
import java.io.PrintStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

/**
 * 最小 MCP / JSON-RPC 2.0 编解码（<b>手写、零 MCP SDK</b>）。
 *
 * <p>只实现 stdio 桥需要的四个方法：{@code initialize}、{@code tools/list}、
 * {@code tools/call}、{@code ping}；未实现的能力不假声明，也不回成功空列表——
 * {@code resources/*} 与 {@code prompts/*} 一律回 {@code METHOD_NOT_FOUND}。不引入 SDK 是刻意的：官方 SDK 通常带
 * HTTP/SSE transport 与网络客户端；协议层不接触业务凭据或网络。业务凭据若启用，仅由单独配置的
 * {@link com.hsbc.cmb.hk.dbb.automation.framework.common.security.SecretProvider} 负责按引用解析；
 * 可选的 {@link ApiOperationProvider} 只开放业务仓注册的 API 操作，不接收任意 URL 或 HTTP method。
 * 这两项都不改变本类的 JSON-RPC 编解码职责。当前 reactor 也没有「禁网络客户端」的 ArchUnit 规则，
 * 靠不引入依赖来保证更可靠。</p>
 *
 * <p>退出码语义（对齐 {@link SkeletonCli}）：{@code 0} = 可采信；{@code 1} = 建议被拒或
 * 不等价，是<b>正常 tool result</b>（{@code isError=true}，模型可读诊断后重试）；
 * {@code 2} = 用法/IO/解析失败，映射 JSON-RPC {@code -32602}，不把 CLI 的
 * {@code System.exit} 语义带进协议。</p>
 */
public final class McpProtocol {

    /**
     * 本桥首选的 MCP 协议版本（客户端未声明或声明的版本不支持时回退到它）。
     *
     * <p>服务端只声明<b>自己实现</b>的版本，不假装支持整条协议链。当前实现覆盖 tools 子集
     * （含 listChanged）、按需进度通知与标准取消；不声明 logging / elicitation，也不把进度
     * 伪造成 capability。声明新版本不等于实现该版本的全部能力。</p>
     */
    public static final String PROTOCOL_VERSION = "2025-11-25";

    /** 可协商的协议版本（新 → 旧）。握手时回显客户端请求的受支持版本。 */
    public static final java.util.List<String> SUPPORTED_PROTOCOL_VERSIONS =
            java.util.List.of(PROTOCOL_VERSION, "2025-06-18", "2024-11-05");

    public static final int PARSE_ERROR = -32700;
    public static final int INVALID_REQUEST = -32600;
    public static final int METHOD_NOT_FOUND = -32601;
    public static final int INVALID_PARAMS = -32602;
    public static final int INTERNAL_ERROR = -32603;

    /** 普通工具结果的统一标记：让 outputSchema 能覆盖“成功但没有特殊状态”的形态。 */
    public static final String TOOL_RESULT_MARKER = "toolResult";

    private static final String SERVER_NAME = "pw-agent-driver-mcp";

    /** 兜底版本：只在构建资源缺失（例如直接从 target/classes 跑、没走 Maven）时使用。 */
    private static final String FALLBACK_SERVER_VERSION = "1.0.0";

    /** 构建版本：与 {@code pw version} 同一来源（pom）。 */
    static String serverVersion() {
        try (java.io.InputStream in = McpProtocol.class.getResourceAsStream("/mcp-bridge.properties")) {
            if (in != null) {
                java.util.Properties props = new java.util.Properties();
                props.load(in);
                String version = props.getProperty("version");
                if (version != null && !version.isBlank() && !version.startsWith("${")) {
                    return version.trim();
                }
            }
        } catch (java.io.IOException e) {
            //  读不到构建资源时退回兜底值，握手不因此失败；记录到 stderr 供排障
            diagWarn("mcp-bridge.properties unreadable: " + e.getMessage());
        }
        return FALLBACK_SERVER_VERSION;
    }
    private static final int MAX_DIAGNOSTIC_CHARS = 200;
    /** 人读摘要里只写长度、不展开的正文参数（骨架/需求/计划/页面输入）。 */
    private static final Set<String> SUMMARY_OMITTED_FIELDS = Set.of(
            "skeletonJson", "suggestionText", "requirementText", "planJson", "inputJson",
            "secretRef", "reference");
    /** 参数摘要长度：与 {@code ApprovalPending.MAX_SUMMARY_CHARS} 对齐，人要在终端一眼看完。 */
    private static final int MAX_SUMMARY_CHARS = 200;
    /** 整数只接受十进制写法；允许 `.0` 仅是枚举归一化所需，指数/十六进制/后缀一律拒绝。 */
    private static final Pattern DECIMAL_INTEGER = Pattern.compile("-?(?:0|[1-9]\\d*)");
    /** 枚举候选来自服务端 schema，允许 1.0 这类等价十进制写法；客户端实参仍须是 JSON 整数字面量。 */
    private static final Pattern DECIMAL_INTEGER_ENUM = Pattern.compile("-?(?:0|[1-9]\\d*)(?:\\.0+)?");
    private static final Pattern DECIMAL_NUMBER =
            Pattern.compile("-?(?:0|[1-9]\\d*)(?:\\.\\d+)?(?:[eE][+-]?\\d+)?");
    private static final BigDecimal DECIMAL_LONG_MIN = BigDecimal.valueOf(Long.MIN_VALUE);
    private static final BigDecimal DECIMAL_LONG_MAX = BigDecimal.valueOf(Long.MAX_VALUE);
    /**
     * schema 里 {@code pattern} 的编译缓存。
     *
     * <p>参数校验在每次 tools/call 的同步段上，而 pattern 只来自服务端目录（数量固定）。
     * 每次调用 {@code Pattern.compile} 是纯粹重复工作；缓存后失效面也只有"目录里的正则写错了"，
     * 那种情况会在第一次校验时以 {@code PatternSyntaxException}（IllegalArgumentException 的子类）
     * 变成参数错误，而不会静默放过。</p>
     */
    private static final java.util.concurrent.ConcurrentHashMap<String, Pattern> PATTERN_CACHE =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final ProtocolLimiters PROCESS_LIMITERS = ProtocolLimiters.processWide();

    private static final ObjectMapper MAPPER = new ObjectMapper();
    /** 异常路径的票据条数上限；达到后按登记顺序淘汰最旧一条并告警，不清空仍在途的票据。 */
    static final int MAX_RESULT_CALL_IDS = 1024;

    /**
     * 异常路径的票据<b>字节</b>上限。
     *
     * <p>只按条数设限等于没设限：一帧上限 {@code MAX_STDOUT_FRAME_BYTES}=8MB，1024 帧最坏可留 8GB。
     * 正常路径每帧写出即取走，这里兜底的是"结果生成了但没走到写出"的那些帧（预算拒绝、worker 丢弃、
     * 进程收尾）。32MB 足够覆盖真实并发（一帧几 KB 到几百 KB），又能在异常路径及早止损。</p>
     */
    static final long MAX_RESULT_RETAINED_BYTES = 32L * 1024 * 1024;

    /** 校验拒绝里"工具名未知"时审计事件使用的固定占位名（明细与抑制汇总共用）。 */
    static final String VALIDATION_TOOL = "pw/bridge/validation";

    /**
     * 结果帧对象 → 唯一 {@code _callId}。
     *
     * <p>只按对象身份关联，不用内容相等：客户端常复用 JSON-RPC id，内容相同的两个结果也不能串。
     * 写出侧无论成功还是拒绝都会取走，避免跨轮次残留；用 {@link LinkedHashMap} 保留登记顺序，
     * 溢出时只淘汰最旧一条。</p>
     */
    private static final Map<IdentityFrameKey, Ticket> RESULT_CALL_IDS = new LinkedHashMap<>();

    /** 当前登记表占用的估算字节数，与 {@link #RESULT_CALL_IDS} 同锁维护。 */
    private static long retainedResultBytes;

    /**
     * 一张票据：调用标识 + 该帧的估算负载字节。
     *
     * <p>字节只按 {@code result.content[*].text} 计——文本是结果帧的全部体积来源，避开了为"量大小"
     * 而把整个节点序列化一遍（那才是真正的浪费）。</p>
     */
    private record Ticket(String callId, long bytes) {
    }

    /**
     * stderr 分级出口的兼容别名；实现已拆到 {@link McpDiagnostics}，治理层无需再反向依赖协议层。
     *
     * <p>本桥不提供 MCP {@code logging/setLevel}，也不发 {@code notifications/message}；
     * 这三级是固定文本前缀，不伪装成可配置的日志能力。</p>
     */
    public static void diagInfo(String message) {
        McpDiagnostics.info(message);
    }

    public static void diagInfo(PrintStream out, String message) {
        McpDiagnostics.info(out, message);
    }

    public static void diagWarn(String message) {
        McpDiagnostics.warn(message);
    }

    public static void diagWarn(PrintStream out, String message) {
        McpDiagnostics.warn(out, message);
    }

    /** 审计写失败、启动失败等已改变调用结论或可用性的事件走 error 级。 */
    public static void diagError(String message) {
        McpDiagnostics.error(message);
    }

    public static void diagError(PrintStream out, String message) {
        McpDiagnostics.error(out, message);
    }

    /**
     * 进度通知出口：只有客户端在 {@code tools/call.params._meta.progressToken} 明确请求时才回调。
     *
     * <p>协议层只负责按规范组帧语义，真正的 stdout 写入由 stdio server 完成——stdout 仍只有一处
     * 写协议帧，避免 worker 与读循环互相交错写出半行。</p>
     */
    @FunctionalInterface
    public interface ProgressSink {
        void onProgress(JsonNode token, int progress, int total, String message);
    }

    private static final ProgressSink NO_PROGRESS = (token, progress, total, message) -> { };

    /**
     * 执行前同步审计能力：刻意在 MCP 侧定义，而不是给 pw-core 的治理接口加方法。
     *
     * <p>这样 {@code -pl pw-mcp-runtime} 不需要本地先装一份新版 pw-core；没实现此能力的
     * 治理器在真正执行前直接 fail-closed，不会退化成“先执行、后补审计”。</p>
     */
    public interface IntentAuditCapable {
        void auditIntent(ToolCallRequest request, GovernanceDecision decision, ToolCallAuditEvent event);
    }

    private McpProtocol() {
    }

    /** 处理一条请求（浏览器工具不可用、治理 fail-closed）；返回 {@code null} 表示 notification。 */
    public static JsonNode handle(JsonNode request, SkeletonToolAdapter adapter) {
        return handle(request, adapter, BrowserToolAdapter.unavailable());
    }

    /** 处理一条请求（未注入治理器时 fail-closed）；返回 {@code null} 表示 notification。 */
    public static JsonNode handle(JsonNode request, SkeletonToolAdapter adapter,
                                  BrowserToolAdapter browserAdapter) {
        return handle(request, adapter, browserAdapter, ApiToolAdapter.unavailable(),
                AgentGovernanceHarness.denyAll(), GovernanceContext.unknown());
    }

    /** 处理一条请求（可注入治理器与服务端上下文）；返回 {@code null} 表示 notification。 */
    public static JsonNode handle(JsonNode request, SkeletonToolAdapter adapter,
                                  BrowserToolAdapter browserAdapter,
                                  AgentGovernanceHarness governance,
                                  GovernanceContext context) {
        return handle(request, adapter, browserAdapter, ApiToolAdapter.unavailable(), governance, context);
    }

    /** 处理一条请求；API 工具只能调用业务 provider 明确注册的操作。 */
    public static JsonNode handle(JsonNode request, SkeletonToolAdapter adapter,
                                  BrowserToolAdapter browserAdapter, ApiToolAdapter apiAdapter,
                                  AgentGovernanceHarness governance, GovernanceContext context) {
        return handle(request, adapter, browserAdapter, apiAdapter, governance, context, NO_PROGRESS);
    }

    /** 处理一条请求，并在客户端请求 progressToken 时发出进度通知。 */
    public static JsonNode handle(JsonNode request, SkeletonToolAdapter adapter,
                                  BrowserToolAdapter browserAdapter, ApiToolAdapter apiAdapter,
                                  AgentGovernanceHarness governance, GovernanceContext context,
                                  ProgressSink progress) {
        return handle(request, adapter, browserAdapter, apiAdapter, governance, context, progress,
                PROCESS_LIMITERS);
    }

    /** 同上，校验拒绝的限流窗口由组合根持有（每个桥实例一份）。 */
    public static JsonNode handle(JsonNode request, SkeletonToolAdapter adapter,
                                  BrowserToolAdapter browserAdapter, ApiToolAdapter apiAdapter,
                                  AgentGovernanceHarness governance, GovernanceContext context,
                                  ProgressSink progress, ProtocolLimiters limiters) {
        BrowserToolAdapter browser = browserAdapter == null
                ? BrowserToolAdapter.unavailable() : browserAdapter;
        ApiToolAdapter api = apiAdapter == null ? ApiToolAdapter.unavailable() : apiAdapter;
        return handle(request, AdapterToolInvoker.of(adapter, browser, api), governance, context,
                progress, limiters);
    }

    /**
     * 处理一条请求，工具执行面由调用方注入。
     *
     * <p>协议层只依赖 {@link ToolInvoker}：哪个工具由哪类宿主实现、宿主是否在位，全在装配处决定。
     * 新增一类工具宿主（WebMCP 独立通道、DB 工具）不需要再改这里。</p>
     */
    public static JsonNode handle(JsonNode request, ToolInvoker invoker,
                                  AgentGovernanceHarness governance, GovernanceContext context,
                                  ProgressSink progress) {
        return handle(request, invoker, governance, context, progress, PROCESS_LIMITERS);
    }

    /**
     * 同上，但由调用方持有审计限流窗口。
     *
     * <p>限流器不再是 {@code static}：一个 JVM 里两个桥实例（测试最常这么干）不应共享同一条
     * "每分钟每类 64 条"的配额，否则第二个实例会莫名静默。{@code null} 表示沿用进程默认窗口。</p>
     */
    public static JsonNode handle(JsonNode request, ToolInvoker invoker,
                                  AgentGovernanceHarness governance, GovernanceContext context,
                                  ProgressSink progress, ProtocolLimiters limiters) {
        ProtocolLimiters windows = limiters == null ? PROCESS_LIMITERS : limiters;
        if (invoker == null) {
            throw new IllegalArgumentException("tool invoker must not be null");
        }
        if (request == null || !request.isObject()) {
            return invalidRequest("request must be a JSON object");
        }
        boolean hasId = request.has("id");
        JsonNode id = request.get("id");
        if (!"2.0".equals(text(request.get("jsonrpc")))) {
            return invalidRequest(usableRequestId(id), "jsonrpc must be the string \"2.0\"");
        }
        if (hasId && !isValidRequestId(id)) {
            return invalidRequest(usableRequestId(id),
                    "id must be a string or integer when present");
        }
        if (!hasId) {
            return null;
        }
        String method = text(request.get("method"));
        if ((method == null || method.isEmpty())
                && (request.has("result") || request.has("error"))) {
            //  带 result 或 error 而没有 method，说明这是客户端发来的**响应帧**。本桥不向客户端发请求，
            //  所以它只可能是误发或探测；而 JSON-RPC 明确禁止对响应再回帧——回 -32600 会凭空多出一个
            //  无人认领的 id，规范客户端还会判定自己的协议栈错乱。静默丢弃并留诊断即可。
            diagWarn("dropped inbound JSON-RPC response frame (id=" + id
                    + "): responses must not be answered");
            return null;
        }
        if (method == null || method.isEmpty()) {
            return error(id, INVALID_REQUEST, "method is required");
        }
        JsonNode params = request.get("params");
        if ("tools/call".equals(method)) {
            if (params == null || !params.isObject()) {
                return error(id, INVALID_PARAMS, "tools/call params must be a JSON object");
            }
        } else if (params != null && !params.isNull() && !params.isObject()
                && ("initialize".equals(method) || "ping".equals(method)
                    || method.endsWith("/list"))) {
            return error(id, INVALID_PARAMS, method + " params must be a JSON object when present");
        }
        AgentGovernanceHarness effectiveGovernance = governance == null
                ? AgentGovernanceHarness.denyAll() : governance;
        GovernanceContext effectiveContext = context == null
                ? GovernanceContext.unknown() : context;
        ProgressSink effectiveProgress = progress == null ? NO_PROGRESS : progress;
        ToolInvoker.Capabilities caps = invoker.capabilities();
        //  能力面推导只此一处（{@link ToolInvoker#view}）：pw/health 读同一份结论。
        boolean browserUsable = ToolInvoker.view(caps).browserUsable();
        try {
            return switch (method) {
                case "initialize" -> response(id, initializeResult(caps.browserAvailable(),
                    caps.browserPoisoned(), caps.apiAvailable(), caps.secretFilling(),
                    text(request.path("params").get("protocolVersion"))));
                case "ping" -> response(id, MAPPER.createObjectNode());
                case "tools/list" -> response(id, toolsListResult(
                        browserUsable, caps.secretFilling(), caps.apiAvailable()));
                case "resources/list", "prompts/list" -> error(id, METHOD_NOT_FOUND,
                        method + " is not implemented by this server; only the tools capability is advertised");
                case "tools/call" -> callTool(request.get("params"), id, invoker,
                        effectiveGovernance, effectiveContext, effectiveProgress, windows);
                case "shutdown", "exit" -> error(id, METHOD_NOT_FOUND,
                        method + " is not implemented by this stdio bridge; close stdin to stop it");
                case "resources/read", "resources/subscribe", "resources/unsubscribe", "prompts/get" ->
                        error(id, METHOD_NOT_FOUND, method + " is not implemented by this server;"
                                + " only the tools capability is advertised");
                default -> error(id, METHOD_NOT_FOUND, "unknown method: " + method);
            };
        } catch (IllegalArgumentException e) {
            return error(id, INVALID_PARAMS, e.getMessage());
        } catch (IOException e) {
            return internalError(id, "tool IO", e);
        } catch (RuntimeException e) {
            return internalError(id, "request dispatch", e);
        }
    }

    /** 顶层 JSON 解析失败时回帧（此时没有可用 id）。 */
    public static JsonNode parseError(String message) {
        return error(NullNode.getInstance(), PARSE_ERROR, message);
    }

    /** 解析成功但不是合法 JSON-RPC Request 对象：规范上是 Invalid Request，不是 Parse Error。 */
    public static JsonNode invalidRequest(String message) {
        return invalidRequest(null, message);
    }

    /** 能读出 id 时保留它；只有连 id 都不可用才回 null——与 missing method 的错误帧一致。 */
    public static JsonNode invalidRequest(JsonNode id, String message) {
        return error(id, INVALID_REQUEST, message);
    }

    public static JsonNode error(JsonNode id, int code, String message) {
        return error(id, code, message, null);
    }

    public static JsonNode error(JsonNode id, int code, String message, JsonNode data) {
        ObjectNode frame = MAPPER.createObjectNode();
        frame.put("jsonrpc", "2.0");
        frame.set("id", id == null ? NullNode.getInstance() : id);
        ObjectNode error = MAPPER.createObjectNode();
        error.put("code", code);
        error.put("message", message == null ? "" : message);
        if (data != null && !data.isNull()) {
            error.set("data", data);
        }
        frame.set("error", error);
        return ToolResultSanitizer.sanitize(frame);
    }

    /**
     * 内部错误：stdio 客户端读不到 stderr，消息里必须带可行动的根因摘要。
     *
     * <p>摘要取异常首行、去掉换行并限长；完整帧仍走 {@link ToolResultSanitizer}，
     * stderr 与审计保留原始异常，不给客户端栈或凭据。</p>
     */
    public static JsonNode internalError(JsonNode id, String phase, Throwable cause) {
        String where = phase == null || phase.isBlank() ? "request" : phase;
        String summary = diagnosticSummary(cause);
        ObjectNode data = MAPPER.createObjectNode();
        data.put("phase", where);
        data.put("type", cause == null ? "UnknownError" : cause.getClass().getSimpleName());
        data.put("reason", summary);
        data.put("remediation", "Check pw doctor and audit records; do not retry blindly");
        return error(id, INTERNAL_ERROR, "internal error in " + where + ": " + summary, data);
    }

    private static String diagnosticSummary(Throwable cause) {
        if (cause == null) {
            return "no exception detail";
        }
        String message = cause.getMessage();
        if (message == null || message.isBlank()) {
            return cause.getClass().getSimpleName();
        }
        String oneLine = message.replace('\r', ' ').replace('\n', ' ').trim();
        return oneLine.length() > MAX_DIAGNOSTIC_CHARS
                ? oneLine.substring(0, MAX_DIAGNOSTIC_CHARS) + "…" : oneLine;
    }

    private static JsonNode response(JsonNode id, JsonNode result) {
        ObjectNode frame = MAPPER.createObjectNode();
        frame.put("jsonrpc", "2.0");
        frame.set("id", id);
        frame.set("result", result);
        return frame;
    }

    /**
     * 握手结果：回显客户端请求且本桥支持的版本；未声明或不兼容时回退到 {@link #PROTOCOL_VERSION}。
     *
     * <p>不兼容时回退（而不是报错）是 MCP 的约定：服务端报出自己唯一的版本，客户端据此判断
     * 能否继续。回显受支持版本则让老客户端不必为了新服务端改配置。</p>
     */
    static String negotiateProtocolVersion(String requested) {
        //  List.of(...).contains(null) 会抛 NPE（不可变集合元素禁止 null）：
        //  无 params 的 initialize 因此会变成 internal error。先判空再查表。
        return requested != null && SUPPORTED_PROTOCOL_VERSIONS.contains(requested)
                ? requested : PROTOCOL_VERSION;
    }

    private static ObjectNode initializeResult(boolean browserAvailable, boolean browserPoisoned,
                                               boolean apiAvailable, boolean secretToolsAvailable,
                                               String requestedVersion) {
        ObjectNode result = MAPPER.createObjectNode();
        result.put("protocolVersion", negotiateProtocolVersion(requestedVersion));
        ObjectNode capabilities = MAPPER.createObjectNode();
        ObjectNode toolsCapability = MAPPER.createObjectNode();
        //  置毒会让 tools/list 永久少一组浏览器工具，必须让客户端通过标准通知重新拉取。
        toolsCapability.put("listChanged", true);
        capabilities.set("tools", toolsCapability);
        //  progress 由 _meta.progressToken 按需触发；logging/setLevel 与 notifications/message
        //  均未实现，因此都不声明——假声明会让客户端误判能力面。
        result.set("capabilities", capabilities);
        ObjectNode serverInfo = MAPPER.createObjectNode();
        serverInfo.put("name", SERVER_NAME);
        serverInfo.put("version", serverVersion());
        result.set("serverInfo", serverInfo);
        boolean browserUsable = browserAvailable && !browserPoisoned;
        //  工具清单从目录生成：instructions 与 tools/list 永远同一份事实，不再手写漏项。
        StringBuilder toolList = new StringBuilder();
        for (JsonNode tool : McpToolCatalog.tools(browserUsable,
                browserUsable && secretToolsAvailable, apiAvailable)) {
            if (toolList.length() > 0) {
                toolList.append(", ");
            }
            toolList.append(tool.path("name").asText());
        }
        String poisonNote = browserPoisoned
                ? " Browser tools are DISABLED for the rest of this process: a previous pw/inflight/reset"
                        + " abandoned a worker that may still drive the page. Restart the bridge to re-enable"
                        + " them; text tools keep working."
                : "";
        result.put("instructions", "Tools: " + toolList + ". Tool list changes are announced with "
                + "notifications/tools/list_changed; tools/list is not paginated and returns no cursor. "
                + "This server never calls an LLM or accepts arbitrary network targets; business API "
                + "operations are explicitly registered. One JSON-RPC object per line; batch frames are "
                + "not supported. Pass params._meta.progressToken to receive start/end "
                + "notifications/progress (0/1 only, no intermediate percentage). Send "
                + "notifications/cancelled with the in-flight requestId to cancel it: the page session "
                + "is closed (next open_page rebuilds it) but browser tools stay enabled; after a result "
                + "with cancelled=true, ignore any late result for that requestId. pw/inflight/reset is "
                + "the heavyweight alternative that abandons the worker and disables browser tools until "
                + "restart. Lifecycle shutdown/exit are not implemented; close stdin to stop this stdio "
                + "bridge. Only the tools capability is advertised; resources/list, resources/read,"
                + " resources/subscribe, resources/unsubscribe, prompts/list and prompts/get are not"
                + " implemented and return METHOD_NOT_FOUND rather than success with empty data."
                + poisonNote);
        return result;
    }

    private static ObjectNode toolsListResult(boolean includeBrowserTools, boolean includeSecretTools,
                                              boolean includeApiTools) {
        ObjectNode result = MAPPER.createObjectNode();
        result.set("tools", McpToolCatalog.tools(includeBrowserTools,
                includeBrowserTools && includeSecretTools, includeApiTools));
        return result;
    }

    /** 校验拒绝：响应码保持协议原样，审计补足"被拒尝试"这条证据。 */
    private static JsonNode rejectedToolCall(JsonNode id, AgentGovernanceHarness governance,
                                             GovernanceContext context, JsonNode params,
                                             AtomicReference<ToolCallRequest> requestRef,
                                             String tool, String category, String reason, int code,
                                             ProtocolLimiters limiters) {
        requestRef.set(auditValidationRejection(governance, context, params, tool, category, reason,
                limiters));
        return error(id, code, reason);
    }

    /**
     * 参数/工具校验失败发生在治理域之前，不能靠 `governance.decide` 留痕。
     *
     * <p>这里只写 result 级 DENY 事件：没有副作用、不占执行预算、不做意图配对。调用方仍拿到原来的
     * JSON-RPC 错误；审计侧则能回答"这个工具名/参数被拒过"，不会只剩策略拒绝有记录。
     * 返回带 {@code _callId} 的请求，供带结果体的拒绝帧在输出被预算拒绝时配对。</p>
     */
    private static ToolCallRequest auditValidationRejection(AgentGovernanceHarness governance,
                                                             GovernanceContext context, JsonNode params,
                                                             String tool, String category, String reason,
                                                             ProtocolLimiters limiters) {
        if (governance == null || category == null) {
            return null;
        }
        AuditLimiter.Acquisition acquisition = limiters.validation().acquire(category);
        if (acquisition.summary()) {
            auditValidationSuppressed(governance, context, tool, category, acquisition.suppressed());
        }
        if (!acquisition.audited()) {
            return null;
        }
        String safeTool = tool == null || tool.isBlank() ? VALIDATION_TOOL : tool;
        Map<String, String> attributes = new LinkedHashMap<>();
        String callId = UUID.randomUUID().toString();
        attributes.put("_callId", callId);
        attributes.put("argumentBytes", Integer.toString(
                params == null ? 0 : params.toString().getBytes(StandardCharsets.UTF_8).length));
        attributes.put("toolSource", ToolRiskCatalog.sourceOf(safeTool));
        attributes.put("_validationCategory", category);
        ToolCallRequest request = new ToolCallRequest(safeTool, ToolRiskCatalog.sourceOf(safeTool),
                ToolRiskCatalog.riskOf(safeTool), context.sessionId(), context.principal(),
                attributes, validationDigests(params));
        GovernanceDecision decision = GovernanceDecision.deny("validation: " + reason);
        Map<String, String> metadata = new LinkedHashMap<>();
        metadata.put(AuditJson.AUDIT_PHASE, "result");
        metadata.put(AuditJson.CALL_ID, callId);
        metadata.put("validation", "true");
        metadata.put("validationCategory", category);
        if (acquisition.summary() || acquisition.truncated()) {
            metadata.put("validationAuditTruncated", "true");
            metadata.put("validationAuditSuppressed", Long.toString(acquisition.suppressed()));
        }
        ToolCallAuditEvent event = new ToolCallAuditEvent(
                UUID.randomUUID().toString(), System.currentTimeMillis(),
                request.sessionId(), request.principal(), request.tool(), request.source(),
                request.risk(), GovernanceAction.DENY, decision.reason(), "", false, reason,
                Integer.parseInt(request.attribute("argumentBytes")), 0, 0L,
                request.fingerprint(), "", metadata);
        writeValidationAuditEvent(governance, event);
        return request;
    }

    /** 抑制期间的汇总事件：审计文件仍能回答"这一窗口到底吞了多少同类拒绝"。 */
    private static void auditValidationSuppressed(AgentGovernanceHarness governance,
                                                  GovernanceContext context, String tool,
                                                  String category, long suppressed) {
        String safeTool = tool == null || tool.isBlank() ? VALIDATION_TOOL : tool;
        String callId = UUID.randomUUID().toString();
        Map<String, String> attributes = new LinkedHashMap<>();
        attributes.put("_callId", callId);
        attributes.put("argumentBytes", "0");
        attributes.put("toolSource", ToolRiskCatalog.sourceOf(safeTool));
        attributes.put("_validationCategory", category);
        attributes.put("suppressed", Long.toString(suppressed));
        Map<String, String> digests = Map.of("suppressed", Long.toString(suppressed));
        ToolCallRequest request = new ToolCallRequest(safeTool, ToolRiskCatalog.sourceOf(safeTool),
                ToolRiskCatalog.riskOf(safeTool), context.sessionId(), context.principal(),
                attributes, digests);
        Map<String, String> metadata = new LinkedHashMap<>();
        metadata.put(AuditJson.AUDIT_PHASE, "result");
        metadata.put(AuditJson.CALL_ID, callId);
        metadata.put("validation", "true");
        metadata.put("validationCategory", category);
        metadata.put("validationAuditSummary", "true");
        metadata.put("validationAuditTruncated", "true");
        metadata.put("validationAuditSuppressed", Long.toString(suppressed));
        ToolCallAuditEvent event = new ToolCallAuditEvent(
                UUID.randomUUID().toString(), System.currentTimeMillis(),
                request.sessionId(), request.principal(), request.tool(), request.source(),
                request.risk(), GovernanceAction.DENY,
                "validation: suppressed " + suppressed + " " + category + " rejections",
                "", false, "validation audit suppressed", 0, 0, 0L,
                request.fingerprint(), "", metadata);
        writeValidationAuditEvent(governance, event);
    }

    /** 校验拒绝与抑制汇总共用同一落盘与告警语义。 */
    private static void writeValidationAuditEvent(AgentGovernanceHarness governance,
                                                  ToolCallAuditEvent event) {
        try {
            governance.audit(event);
        } catch (RuntimeException e) {
            //  校验拒绝没有副作用；审计失败只告警，不把 INVALID_PARAMS 变成 INTERNAL_ERROR。
            diagWarn("audit write failed for validation rejection: " + e);
        }
    }

    /** 畸形载荷也要绑定原始字节摘要，否则同一工具的所有拒绝指纹恒定。 */
    private static Map<String, String> validationDigests(JsonNode params) {
        Map<String, String> digests = new LinkedHashMap<>();
        if (params == null) {
            return digests;
        }
        if (params.isObject()) {
            params.fieldNames().forEachRemaining(field ->
                    digests.put(field, sha256(nodeText(params.get(field)))));
        } else {
            digests.put("value", sha256(nodeText(params)));
        }
        return digests;
    }

    /** 所有工具帧都在同一出口绑定调用票据，输出被拒时才能按 callId 而不是可复用的 rpcId 配对。 */
    private static JsonNode callTool(JsonNode params, JsonNode id, ToolInvoker invoker,
                                     AgentGovernanceHarness governance,
                                     GovernanceContext context, ProgressSink progress,
                                     ProtocolLimiters limiters) throws IOException {
        AtomicReference<ToolCallRequest> requestRef = new AtomicReference<>();
        ToolCall call = validateToolCall(params, id, invoker, governance, context, requestRef,
                limiters);
        JsonNode frame = call.rejection() != null
                ? call.rejection()
                : executeToolCall(call, invoker, governance, context, progress, requestRef);
        registerResultCallId(frame, requestRef.get());
        return frame;
    }

    /** 通过入口校验的一次调用；{@code rejection} 非空表示已被拒并留痕，不必再执行。 */
    private record ToolCall(JsonNode id, JsonNode params, String name, JsonNode arguments,
                            JsonNode progressToken, JsonNode rejection) {
    }

    /**
     * 入口校验：信封内的工具名、参数面、装配在位、置毒四条都在这里短路。
     *
     * <p>与执行分开的理由是这两段的失败语义完全不同：这里全都是"没有进入治理域"的拒绝
     * （工具名/参数/provider 缺失/能力置毒），执行段才是"进了治理、动了副作用、必须审计"。
     * 混在一个方法里时，任何新增拒绝条件都要判断自己该写 intent 还是写 validation 事件。</p>
     */
    private static ToolCall validateToolCall(JsonNode params, JsonNode id, ToolInvoker invoker,
                                             AgentGovernanceHarness governance,
                                             GovernanceContext context,
                                             AtomicReference<ToolCallRequest> requestRef,
                                             ProtocolLimiters limiters) {
        if (params == null || !params.isObject()) {
            return rejected(id, governance, context, params, requestRef, limiters, null, "params-type",
                    "params must be an object", INVALID_PARAMS);
        }
        String name = text(params.get("name"));
        if (name == null || name.isEmpty()) {
            return rejected(id, governance, context, params, requestRef, limiters, null, "tool-name",
                    "tool name is required", INVALID_PARAMS);
        }
        if (!McpToolCatalog.isExposed(name)) {
            //  tools/call 方法本身存在，缺的是合法工具名：MCP 示例把这一类归为 -32602。
            if (McpToolCatalog.IMPACT.equals(name)) {
                return rejected(id, governance, context, params, requestRef, limiters, name, "unknown-tool",
                        "tool 'impact' is not exposed by this server; use the local CLI instead",
                        INVALID_PARAMS);
            }
            return rejected(id, governance, context, params, requestRef, limiters, name, "unknown-tool",
                    "unknown tool: " + name, INVALID_PARAMS);
        }
        //  进度 token 也是请求参数的一部分：非法类型不进入治理与工具执行，但必须留痕。
        JsonNode progressToken;
        try {
            progressToken = readProgressToken(params);
        } catch (IllegalArgumentException e) {
            return rejected(id, governance, context, params, requestRef, limiters, name, "progress-token",
                    e.getMessage(), INVALID_PARAMS);
        }
        JsonNode arguments = params.get("arguments");
        if (arguments == null || arguments.isNull()) {
            arguments = MAPPER.createObjectNode();
        }
        if (!arguments.isObject()) {
            return rejected(id, governance, context, params, requestRef, limiters, name, "arguments-type",
                    "arguments must be an object", INVALID_PARAMS);
        }
        Set<String> allowed = McpToolCatalog.allowedArguments(name);
        Iterator<String> fields = arguments.fieldNames();
        while (fields.hasNext()) {
            String field = fields.next();
            if (!allowed.contains(field)) {
                return rejected(id, governance, context, params, requestRef, limiters, name, "unsupported-argument",
                        "unsupported argument: " + field, INVALID_PARAMS);
            }
        }
        String argumentError = validateArguments(name, arguments);
        if (argumentError != null) {
            return rejected(id, governance, context, params, requestRef, limiters, name, "schema",
                    argumentError, INVALID_PARAMS);
        }
        ToolInvoker.Rejection unavailable = invoker.rejection(name);
        if (unavailable != null) {
            return rejected(id, governance, context, params, requestRef, limiters, name, "provider-unavailable",
                    unavailable.reason(), unavailable.code());
        }
        //  置毒必须在治理之前短路：审批是稀缺人力，不能花在注定执行失败的请求上。
        ToolInvoker.Capabilities caps = invoker.capabilities();
        if (McpToolCatalog.isHostTool(name) && caps.browserPoisoned()) {
            requestRef.set(auditValidationRejection(governance, context, params, name,
                    "browser-poisoned", caps.poisonReason(), limiters));
            ObjectNode disabled = MAPPER.createObjectNode();
            disabled.put("browserToolsDisabled", true);
            disabled.put("tool", name);
            disabled.put("reason", caps.poisonReason());
            disabled.put("remediation", "restart the bridge to re-enable browser tools;"
                    + " text tools (prompt/check/analyze_requirement/plan_requirement/verify_plan)"
                    + " keep working");
            return new ToolCall(id, params, name, arguments, progressToken,
                    simpleToolResult(id, disabled.toString(), true, disabled));
        }
        return new ToolCall(id, params, name, arguments, progressToken, null);
    }

    /** 一条已留痕的拒绝：把帧装进 {@link ToolCall}，让调用点只有一条返回形状。 */
    private static ToolCall rejected(JsonNode id, AgentGovernanceHarness governance,
                                     GovernanceContext context, JsonNode params,
                                     AtomicReference<ToolCallRequest> requestRef,
                                     ProtocolLimiters limiters, String name,
                                     String category, String message, int code) {
        return new ToolCall(id, params, name, null, null,
                rejectedToolCall(id, governance, context, params, requestRef, name, category,
                        message, code, limiters));
    }

    /** 执行一段已通过入口校验、且已进入治理域的调用：决策 → 意图审计 → 执行 → 结果审计。 */
    private static JsonNode executeToolCall(ToolCall call, ToolInvoker invoker,
                                            AgentGovernanceHarness governance,
                                            GovernanceContext context, ProgressSink progress,
                                            AtomicReference<ToolCallRequest> requestRef)
            throws IOException {
        JsonNode id = call.id();
        String name = call.name();
        JsonNode arguments = call.arguments();
        ToolCallRequest request = governanceRequest(id, name, arguments, call.params(), context,
                invoker);
        requestRef.set(request);
        long started = System.nanoTime();
        GovernanceDecision decision = governance.decide(request);
        if (!decision.permitsExecution()) {
            ObjectNode denied = governanceResult(request, decision);
            auditQuietly(governance, request, decision, MAPPER.writeValueAsString(denied),
                    false, decision.reason(), started);
            //  isError 的判据是"这条调用还会不会有结果"，而不是"工具是否故障"：
            //  DENY 是终态——不改变策略就永远失败，必须让客户端/模型看到失败；
            //  APPROVAL_REQUIRED 是"停在这里等签核"——带 approvalId 与 CLI 提示，不是失败。
            //  把两者都报 false 会让 DENY 在只看 isError 的客户端里渲染成"调用成功"。
            return simpleToolResult(id, denied.toString(), !decision.requiresApproval(), denied);
        }
        //  执行前先同步落盘意图审计：磁盘满/锁超时/链锚点损坏都必须在这里拒绝执行，
        //  不能等动作已发生后再发现“审计写失败只打了 stderr”。
        try {
            auditIntent(governance, request, decision, started);
        } catch (RuntimeException e) {
            return internalError(id, "intent audit", e);
        }
        return invokeAndAudit(call, invoker, governance, context, progress, request, decision, started);
    }

    /**
     * 执行 + 结果审计：从这里开始每一步都会产生"已经动过手"的证据，必须成对落盘。
     *
     * <p>与入口校验分开后，两段的共同点只剩"都要审计"，差别却很清楚：校验段写的是被拒证据，
     * 这里是 intent 之后的真实执行证据（含 NLS 前后快照）。</p>
     */
    private static JsonNode invokeAndAudit(ToolCall call, ToolInvoker invoker,
                                           AgentGovernanceHarness governance,
                                           GovernanceContext context, ProgressSink progress,
                                           ToolCallRequest request, GovernanceDecision decision,
                                           long started) throws IOException {
        JsonNode id = call.id();
        String name = call.name();
        JsonNode arguments = call.arguments();
        JsonNode progressToken = call.progressToken();
        boolean progressRequested = progressToken != null;
        ProgressSink sink = progress == null ? NO_PROGRESS : progress;
        if (progressRequested) {
            sink.onProgress(progressToken, 0, 1, "tool call started: " + name);
        }
        String nlsBefore = McpToolCatalog.NLS.equals(name) ? PageNls.describe() : null;
        ToolInvoker.Result outcome;
        try {
            outcome = invoker.invoke(name, arguments);
        } catch (IllegalArgumentException e) {
            //  参数错误由 handle 统一映射 -32602，不降级成内部错误。
            throw e;
        } catch (Exception e) {
            auditQuietly(governance, request, decision,
                    "tool execution threw " + e.getClass().getSimpleName(),
                    false, "exception: " + e.getClass().getSimpleName(), started);
            return internalError(id, "tool execution", e);
        } finally {
            if (progressRequested) {
                sink.onProgress(progressToken, 1, 1, "tool call finished: " + name);
            }
        }
        if (outcome.argumentError() != null) {
            //  适配器在深层才发现参数不合语义：仍是调用方的问题，回 -32602 而不是工具失败。
            auditQuietly(governance, request, decision, outcome.argumentError(), false,
                    outcome.argumentError(), started);
            return error(id, INVALID_PARAMS, outcome.argumentError());
        }
        if (outcome.protocolErrorCode() != 0) {
            auditQuietly(governance, request, decision, outcome.protocolErrorMessage(), false,
                    outcome.protocolErrorMessage(), started);
            return error(id, outcome.protocolErrorCode(), outcome.protocolErrorMessage());
        }
        ToolCallRequest auditedRequest = request;
        if (nlsBefore != null) {
            Map<String, String> attributes = new LinkedHashMap<>(request.attributes());
            attributes.put("_nlsBefore", nlsBefore);
            attributes.put("_nlsAfter", PageNls.describe());
            auditedRequest = new ToolCallRequest(request.tool(), request.source(), request.risk(),
                    request.sessionId(), request.principal(), attributes, request.argumentDigests());
        }
        auditQuietly(governance, auditedRequest, decision, outcome.text(), !outcome.isError(),
                outcome.failureReason(), started);
        return outcome.imageBase64() != null && !outcome.isError()
                ? imageToolResult(id, outcome.text(), outcome.imageBase64())
                : simpleToolResult(id, outcome.text(), outcome.isError());
    }

    /**
     * 按 tools/list 的同一份 inputSchema 做服务端校验。
     *
     * <p>只实现本目录实际用到的 JSON Schema 子集（required/type/enum/min/max/length/pattern）。
     * 整数接受适配层也已接受的数字字符串，但枚举与布尔不接受字符串猜测：schema 说什么就是什么。</p>
     */
    private static String validateArguments(String name, JsonNode arguments) {
        ObjectNode schema = McpToolCatalog.toolSchema(name);
        for (JsonNode required : schema.path("required")) {
            String field = required.asText();
            JsonNode value = arguments.get(field);
            if (value == null || value.isNull()) {
                return "argument '" + field + "' is required";
            }
        }
        JsonNode properties = schema.path("properties");
        Iterator<String> fields = arguments.fieldNames();
        while (fields.hasNext()) {
            String field = fields.next();
            JsonNode rule = properties.get(field);
            JsonNode value = arguments.get(field);
            if (rule == null || value == null || value.isNull()) {
                continue;
            }
            String type = rule.path("type").asText("string");
            BigDecimal number = null;
            String scalar = value.isValueNode() ? value.asText() : value.toString();
            try {
                switch (type) {
                    case "string" -> {
                        if (!value.isTextual()) {
                            return "argument '" + field + "' must be a string";
                        }
                    }
                    case "boolean" -> {
                        //  与适配层 optionalBoolean 同源：只接受 JSON 布尔，不把 "true" 悄悄当 false。
                        if (!value.isBoolean()) {
                            return "argument '" + field + "' must be a boolean";
                        }
                        scalar = Boolean.toString(value.asBoolean());
                    }
                    case "integer" -> {
                        BigDecimal parsed = finiteNumber(value, field, "integer");
                        if (parsed.compareTo(DECIMAL_LONG_MIN) < 0
                                || parsed.compareTo(DECIMAL_LONG_MAX) > 0) {
                            return "argument '" + field + "' must be an integer";
                        }
                        number = parsed;
                        scalar = parsed.toBigIntegerExact().toString();
                    }
                    case "number" -> {
                        number = finiteNumber(value, field, "number");
                        scalar = normalizedNumber(number);
                    }
                    case "object" -> {
                        if (!value.isObject()) {
                            return "argument '" + field + "' must be an object";
                        }
                    }
                    case "array" -> {
                        if (!value.isArray()) {
                            return "argument '" + field + "' must be an array";
                        }
                    }
                    default -> {
                        //  目录没有声明的类型不猜：由适配器按自身契约处理。
                    }
                }
            } catch (IllegalArgumentException e) {
                return e.getMessage();
            }
            if (rule.has("enum")) {
                boolean matched = false;
                for (JsonNode candidate : rule.path("enum")) {
                    if (scalar.equals(normalizeEnumCandidate(candidate, type))) {
                        matched = true;
                        break;
                    }
                }
                if (!matched) {
                    return "argument '" + field + "' must be one of " + rule.path("enum");
                }
            }
            if (number != null && rule.has("minimum")
                    && number.compareTo(schemaDecimal(rule.path("minimum"))) < 0) {
                return "argument '" + field + "' must be >= " + rule.path("minimum").asText();
            }
            if (number != null && rule.has("maximum")
                    && number.compareTo(schemaDecimal(rule.path("maximum"))) > 0) {
                return "argument '" + field + "' must be <= " + rule.path("maximum").asText();
            }
            if ("string".equals(type) && value.isTextual()) {
                String text = value.asText();
                if (rule.has("minLength") && text.length() < rule.path("minLength").asInt()) {
                    return "argument '" + field + "' is too short";
                }
                if (rule.has("maxLength") && text.length() > rule.path("maxLength").asInt()) {
                    return "argument '" + field + "' is too long";
                }
                if (rule.has("pattern")) {
                    String regex = rule.path("pattern").asText();
                    Pattern compiled = PATTERN_CACHE.computeIfAbsent(regex, Pattern::compile);
                    if (!compiled.matcher(text).matches()) {
                        return "argument '" + field + "' has an invalid format";
                    }
                }
            }
        }
        return null;
    }

    private static ToolCallRequest governanceRequest(JsonNode id, String tool, JsonNode arguments,
                                                      JsonNode params, GovernanceContext context,
                                                      ToolInvoker invoker) {
        Map<String, String> attributes = new LinkedHashMap<>();
        //  _ 前缀不进请求指纹，但会随审计事件落盘：intent/result 靠它配对，审批绑定不受影响。
        attributes.put("_callId", UUID.randomUUID().toString());
        String rpcId = id == null ? null : (id.isIntegralNumber() ? id.asText() : text(id));
        if (rpcId != null && !rpcId.isBlank()) {
            attributes.put("_rpcId", rpcId);
        }
        //  只序列化一次，两个口径一起算：字节数进审计（体积可读），字符数进预算
        //  （{@code maxInputChars} 的名字就是字符，拿字节去比会让中文文本提前约 3 倍被拒）。
        String argumentJson = arguments.toString();
        attributes.put("argumentBytes",
                Integer.toString(argumentJson.getBytes(StandardCharsets.UTF_8).length));
        attributes.put("argumentChars", Integer.toString(argumentJson.length()));
        attributes.put("toolSource", ToolRiskCatalog.sourceOf(tool));
        //  "_" 前缀不进指纹：人读摘要只用于 pending 展示，不改变审批与请求的绑定关系。
        attributes.put("_argumentSummary", summarizeArguments(arguments));
        //  nls 的 op 是控制面动作（尤其 reload），必须能在审计里单独检索，不能只看 tool 名。
        if (McpToolCatalog.NLS.equals(tool)) {
            String op = text(arguments.get("op"));
            if (op != null && !op.isBlank()) {
                attributes.put("_nlsOp", op.trim());
            }
        }
        JsonNode approval = params == null ? null : params.get("approval");
        if (approval != null && approval.isObject()) {
            String approvalId = text(approval.get("id"));
            if (approvalId != null && !approvalId.isBlank()) {
                attributes.put("_approvalId", approvalId.trim());
            }
        }
        Map<String, String> digests = new LinkedHashMap<>();
        //  指纹必须绑定"原始字节"：脱敏会把 token=… 整段替换成 <redacted>、还会截断到 1000 字符，
        //  于是只有 token 不同（或差异在 1000 字符之后）的两次请求会算出同一个指纹，
        //  一次批准就覆盖了另一条请求。脱敏只用于展示（审计、pending 摘要），不参与绑定。
        arguments.fieldNames().forEachRemaining(field ->
                digests.put(field, sha256(nodeText(arguments.get(field)))));
        //  WebMCP 审批不能只绑定客户端传来的工具名：同名工具换到另一个 frame/URL 后，
        //  同一个 grant 不能继续生效。身份由服务端从最近一次列举里解析，client 无法伪造。
        attributes.putAll(invoker.governanceAttributes(tool, arguments));
        digests.putAll(invoker.governanceDigests(tool, arguments));
        return new ToolCallRequest(tool, ToolRiskCatalog.sourceOf(tool), ToolRiskCatalog.riskOf(tool),
                context.sessionId(), context.principal(), attributes, digests);
    }

    private static ObjectNode governanceResult(ToolCallRequest request, GovernanceDecision decision) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("tool", request.tool());
        node.put("decision", decision.action().name());
        node.put("reason", decision.reason());
        node.put("approved", false);
        //  拒绝与"等签核"都是**没有执行**，但两者的 isError 与后续动作都相反：DENY 是终态失败
        //  （isError=true，改调用或改策略才可能成功），APPROVAL_REQUIRED 是挂起态
        //  （isError=false，带 approvalId 等人签核）。这两个字段是给人读的解释层，
        //  isError 是给只看布尔值的客户端用的，三者必须一致，不能互相替代。
        node.put("executed", false);
        node.put("outcome", decision.requiresApproval() ? "APPROVAL_REQUIRED" : "DENIED_NOT_EXECUTED");
        if (!decision.requiresApproval()) {
            node.put("remediation", "the tool did not run; adjust the call or ask a human to relax the policy");
        }
        node.put("requestFingerprint", request.fingerprint());
        if (decision.requiresApproval()) {
            node.put("approvalRequired", true);
            node.put("approvalId", decision.approvalId());
            node.put("expiresAtMillis", decision.expiresAtMillis());
            node.put("approvalTransport", "tools/call.params.approval.id");
            node.put("approvalCli", "pw approve --pending " + decision.approvalId());
        }
        return node;
    }

    /** 只按对象身份比较的键；{@link LinkedHashMap} 仅负责保留登记顺序。 */
    private static final class IdentityFrameKey {
        private final JsonNode frame;

        private IdentityFrameKey(JsonNode frame) {
            this.frame = frame;
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof IdentityFrameKey key && key.frame == frame;
        }

        @Override
        public int hashCode() {
            return System.identityHashCode(frame);
        }
    }

    /** 结果帧与唯一调用票据绑定；写出侧取走后即失效。 */
    static void registerResultCallId(JsonNode frame, ToolCallRequest request) {
        String callId = request == null ? null : request.attribute("_callId");
        if (frame == null || callId == null || callId.isBlank()) {
            return;
        }
        long bytes = framePayloadBytes(frame);
        boolean overflowed = false;
        synchronized (RESULT_CALL_IDS) {
            // 正常路径每帧都会取走；这里只兜底防止异常路径长期累积——条数与字节两道闸都要守住。
            while (!RESULT_CALL_IDS.isEmpty()
                    && (RESULT_CALL_IDS.size() >= MAX_RESULT_CALL_IDS
                    || retainedResultBytes + bytes > MAX_RESULT_RETAINED_BYTES)) {
                Iterator<Map.Entry<IdentityFrameKey, Ticket>> oldest =
                        RESULT_CALL_IDS.entrySet().iterator();
                Map.Entry<IdentityFrameKey, Ticket> evicted = oldest.next();
                retainedResultBytes -= evicted.getValue().bytes();
                oldest.remove();
                overflowed = true;
            }
            RESULT_CALL_IDS.put(new IdentityFrameKey(frame), new Ticket(callId, bytes));
            retainedResultBytes += bytes;
        }
        //  stderr 是阻塞式 I/O，不能持注册表锁写，否则会连带卡住其他帧的登记/取用。
        if (overflowed) {
            diagWarn("result call-id registry overflowed; evicted the oldest ticket");
        }
    }

    /** 取走结果帧对应的调用票据；同一帧只返回一次。 */
    static String takeResultCallId(JsonNode frame) {
        if (frame == null) {
            return null;
        }
        synchronized (RESULT_CALL_IDS) {
            Ticket ticket = RESULT_CALL_IDS.remove(new IdentityFrameKey(frame));
            if (ticket == null) {
                return null;
            }
            retainedResultBytes -= ticket.bytes();
            if (retainedResultBytes < 0) {
                //  账本与表同锁维护；出现负数说明有不配对的释放，归零而不是让后续淘汰算出负预算。
                retainedResultBytes = 0;
            }
            return ticket.callId();
        }
    }

    /**
     * 结果帧的估算负载字节：数 {@code result.content[*].text} 与 {@code result.structuredContent}
     * 里的全部文本，不为量大小而序列化整个节点。
     *
     * <p>只数 {@code content} 会低估：快照类结果的主要体积在 {@code structuredContent} 里，
     * 漏算等于给字节闸留了个后门。</p>
     */
    private static long framePayloadBytes(JsonNode frame) {
        JsonNode result = frame.path("result");
        long total = 0;
        JsonNode content = result.path("content");
        if (content.isArray()) {
            for (JsonNode item : content) {
                total += textBytes(item.get("text"));
            }
        }
        return total + textBytes(result.get("structuredContent"));
    }

    /**
     * 递归累计节点里的文本 <b>UTF-8 字节数</b>；不为"量大小"把整棵子树序列化一遍。
     *
     * <p>{@code String.length()} 数的是 UTF-16 码元：中文 1 个码元占 3 字节，emoji 代理对 2 个码元占
     * 4 字节。按码元累计会让 32MB 字节闸在中文结果下实际放到约 96MB。</p>
     */
    private static long textBytes(JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return 0;
        }
        if (node.isTextual()) {
            return node.asText().getBytes(StandardCharsets.UTF_8).length;
        }
        if (node.isContainerNode()) {
            long total = 0;
            for (JsonNode child : node) {
                total += textBytes(child);
            }
            return total;
        }
        return node.asText("").getBytes(StandardCharsets.UTF_8).length;
    }

    /** 当前登记表占用的估算字节；供单测断言"异常路径不会无限留帧"。 */
    static long retainedResultBytes() {
        synchronized (RESULT_CALL_IDS) {
            return retainedResultBytes;
        }
    }

    /**
     * 记录审计事件：执行前的意图审计负责 fail-closed；结果审计尽量同步上抛失败。
     *
     * <p>生产装配的异步 sink 只在意图通道等待落盘确认；拒绝/待审批没有副作用，仍保留降级告警。</p>
     */
    private static void auditQuietly(AgentGovernanceHarness governance, ToolCallRequest request,
                                     GovernanceDecision decision, String resultText, boolean succeeded,
                                     String failureReason, long started) {
        if (decision.permitsExecution()) {
            audit(governance, request, decision, resultText, succeeded, failureReason, started);
            return;
        }
        try {
            audit(governance, request, decision, resultText, succeeded, failureReason, started);
        } catch (RuntimeException e) {
            diagError("audit write failed for non-executed decision: " + e);
        }
    }

    private static void auditIntent(AgentGovernanceHarness governance, ToolCallRequest request,
                                    GovernanceDecision decision, long started) {
        if (!(governance instanceof IntentAuditCapable capable)) {
            throw new IllegalStateException("governance harness does not support fail-closed intent audit");
        }
        capable.auditIntent(request, decision, auditEvent(request, decision, "", false,
                "", started, "intent"));
    }

    private static void audit(AgentGovernanceHarness governance, ToolCallRequest request,
                              GovernanceDecision decision, String resultText, boolean succeeded,
                              String failureReason, long started) {
        governance.audit(auditEvent(request, decision, resultText, succeeded,
                failureReason, started, "result"));
    }

    private static ToolCallAuditEvent auditEvent(ToolCallRequest request, GovernanceDecision decision,
                                                 String resultText, boolean succeeded,
                                                 String failureReason, long started, String phase) {
        String text = resultText == null ? "" : resultText;
        int argumentBytes = Integer.parseInt(request.attribute("argumentBytes"));
        //  签核人写进 metadata：授权文件里已签名绑定，这里让审计也能直接回答"谁批的"。
        Map<String, String> metadata = new LinkedHashMap<>();
        //  键名与 AuditRedactor.key 的落盘形态一致；读侧仍兼容旧的大小写写法。
        metadata.put(AuditJson.AUDIT_PHASE, phase);
        String callId = request.attribute("_callId");
        if (callId != null && !callId.isBlank()) {
            metadata.put(AuditJson.CALL_ID, callId);
        }
        //  客户端 id 与审计 callId 是两套身份；中断事件只有前者，靠 rpcid 也能对上 intent。
        String rpcId = request.attribute("_rpcId");
        if (rpcId != null && !rpcId.isBlank()) {
            metadata.put(AuditJson.RPC_ID, rpcId);
        }
        metadata.put("approvalid", decision.approvalId() == null ? "" : decision.approvalId());
        if (!decision.approver().isEmpty()) {
            metadata.put("approver", decision.approver());
        }
        //  _ 前缀属性不进指纹；这里把明确标成控制面的变化写进审计，便于回答“落在哪个工具实现上”。
        request.attributes().forEach((key, value) -> {
            if (key.startsWith("_nls") || key.startsWith("_webMcp") || "_rpcId".equals(key)) {
                metadata.put(key.substring(1), value);
            }
        });
        return new ToolCallAuditEvent(
                UUID.randomUUID().toString(),
                System.currentTimeMillis(),
                request.sessionId(),
                request.principal(),
                request.tool(),
                request.source(),
                request.risk(),
                decision.action(),
                decision.reason(),
                decision.approvalId(),
                succeeded,
                failureReason,
                argumentBytes,
                text.getBytes(StandardCharsets.UTF_8).length,
                (System.nanoTime() - started) / 1_000_000L,
                request.fingerprint(),
                sha256(text),
                metadata);
    }

    /**
     * 人读参数摘要（写进 pending，供 {@code pw approve} 显示）：键名 + 脱敏后的标量值，
     * 正文类参数只给长度。排序后拼接，同一次调用每次得到同一串。
     */
    private static String summarizeArguments(JsonNode arguments) {
        java.util.TreeMap<String, String> parts = new java.util.TreeMap<>();
        arguments.fields().forEachRemaining(entry -> {
            String field = entry.getKey();
            JsonNode value = entry.getValue();
            if (SUMMARY_OMITTED_FIELDS.contains(field)) {
                parts.put(field, "<" + nodeText(value).length() + " chars>");
            } else if (value != null && value.isValueNode()) {
                parts.put(field, AuditRedactor.value(field, nodeText(value)));
            } else {
                parts.put(field, "<json>");
            }
        });
        StringBuilder summary = new StringBuilder();
        for (Map.Entry<String, String> part : parts.entrySet()) {
            if (summary.length() > 0) {
                summary.append("; ");
            }
            summary.append(part.getKey()).append('=').append(part.getValue());
        }
        return summary.length() <= MAX_SUMMARY_CHARS
                ? summary.toString()
                : summary.substring(0, MAX_SUMMARY_CHARS) + "…";
    }

    private static String nodeText(JsonNode node) {
        if (node == null || node.isNull()) {
            return "";
        }
        return node.isTextual() ? node.asText() : node.toString();
    }

    private static String sha256(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required by the governance boundary", e);
        }
    }

    /**
     * 超时结果：<b>tool result</b>而不是 JSON-RPC 错误帧。
     *
     * <p>超时不是协议错误：请求本身合法，只是执行没在 deadline 内回来。做成 tool result，
     * 模型侧就能读到结构化的 {@code timedOut} / {@code resultUnknown}，据此决定
     * "重试"还是"先查页面状态"——回 -32603 的话模型只会看到一个没有细节的通用错误。</p>
     *
     * <p>{@code resultUnknown=true} 表示副作用是否已经发生<b>无法确定</b>：
     * 调用可能仍在跑，也可能已落地。模型必须先核对页面状态，不能盲目重试。</p>
     *
     * @param timeoutMillis 触发超时的 deadline
     * @param tool 被调用的工具名（写进结果，便于模型定位）
     */
    public static JsonNode timeoutToolResult(JsonNode id, String tool, long timeoutMillis) {
        ObjectNode structured = MAPPER.createObjectNode();
        structured.put("timedOut", true);
        structured.put("resultUnknown", true);
        structured.put("timeoutMillis", timeoutMillis);
        structured.put("tool", tool == null ? "" : tool);
        structured.put("message", "tool execution exceeded " + timeoutMillis
                + " ms deadline; the result is unknown and the call may still be running");
        ObjectNode payload = MAPPER.createObjectNode();
        payload.set("timedOut", structured.get("timedOut"));
        payload.set("resultUnknown", structured.get("resultUnknown"));
        payload.put("timeoutMillis", timeoutMillis);
        payload.put("tool", tool == null ? "" : tool);
        payload.put("message", structured.path("message").asText());
        return simpleToolResult(id, payload.toString(), true, structured);
    }

    /**
     * 在途冲突结果：串行排队期间的第二次调用是正常可恢复状态，不是内部错误。
     *
     * <p>超时后旧 worker 可能仍未归还票据，此时新调用会立即撞上 busy。用结构化 tool result
     * 返回 {@code busy/retryAfterMillis}，模型可以等待或选择 reset 逃生舱；回 -32603 只会让它
     * 误以为服务端坏了。</p>
     */
    public static JsonNode busyToolResult(JsonNode id, String tool, long retryAfterMillis) {
        long retry = Math.max(1L, retryAfterMillis);
        ObjectNode structured = MAPPER.createObjectNode();
        structured.put("busy", true);
        structured.put("retryAfterMillis", retry);
        structured.put("tool", tool == null ? "" : tool);
        structured.put("message", "another tool call is still in flight; retry after approximately "
                + retry + " ms, or send {\"method\":\"pw/inflight/reset\"} to abandon it"
                + " (browser tools stay disabled until restart)");
        ObjectNode payload = MAPPER.createObjectNode();
        payload.set("busy", structured.get("busy"));
        payload.set("retryAfterMillis", structured.get("retryAfterMillis"));
        payload.put("tool", structured.path("tool").asText());
        payload.put("message", structured.path("message").asText());
        return simpleToolResult(id, payload.toString(), true, structured);
    }

    /**
     * 标准取消结果：<b>tool result</b>而不是 JSON-RPC 错误。
     *
     * <p>{@code sessionCloseDeferred=true} 如实告诉模型：取消回执只表示“放弃这次调用”，
     * 页面由仍在运行的 worker 在返回时关闭；在它返回前，后续工具调用会被拒绝。把回执写成
     * {@code sessionClosed=true} 会让客户端立刻 {@code open_page} 并撞上 “a page is already open”。</p>
     */
    public static JsonNode cancelledToolResult(JsonNode id, String tool, String reason) {
        ObjectNode structured = MAPPER.createObjectNode();
        structured.put("cancelled", true);
        structured.put("sessionClosed", false);
        structured.put("sessionCloseDeferred", true);
        structured.put("browserPoisoned", false);
        structured.put("tool", tool == null ? "" : tool);
        structured.put("message", reason == null || reason.isBlank()
                ? "tool call cancelled; the owning worker closes the page session when it returns"
                : reason);
        return simpleToolResult(id, structured.toString(), true, structured);
    }

    /** 带 PNG 截图的结果：图片作为独立 image content block，文本块仍保留可机器读取的摘要。 */
    public static JsonNode imageToolResult(JsonNode id, String text, String base64Png) {
        ObjectNode result = MAPPER.createObjectNode();
        ArrayNode content = MAPPER.createArrayNode();
        ObjectNode textBlock = MAPPER.createObjectNode();
        textBlock.put("type", "text");
        textBlock.put("text", text == null ? "" : text);
        content.add(textBlock);
        if (base64Png != null && !base64Png.isBlank()) {
            ObjectNode image = MAPPER.createObjectNode();
            image.put("type", "image");
            image.put("data", base64Png);
            image.put("mimeType", "image/png");
            content.add(image);
        }
        result.set("content", content);
        result.put("isError", false);
        ObjectNode structured = MAPPER.createObjectNode();
        structured.put(TOOL_RESULT_MARKER, true);
        structured.put("isError", false);
        structured.put("hasImage", base64Png != null && !base64Png.isBlank());
        result.set("structuredContent", structured);
        return ToolResultSanitizer.sanitize(response(id, result));
    }

    static JsonNode simpleToolResult(JsonNode id, String text, boolean isError) {
        ObjectNode structured = MAPPER.createObjectNode();
        structured.put(TOOL_RESULT_MARKER, true);
        structured.put("isError", isError);
        return simpleToolResult(id, text, isError, structured);
    }

    private static JsonNode simpleToolResult(JsonNode id, String text, boolean isError,
                                             JsonNode structuredContent) {
        ObjectNode result = MAPPER.createObjectNode();
        ArrayNode content = MAPPER.createArrayNode();
        ObjectNode textBlock = MAPPER.createObjectNode();
        textBlock.put("type", "text");
        textBlock.put("text", text);
        content.add(textBlock);
        result.set("content", content);
        result.put("isError", isError);
        if (structuredContent != null) {
            result.set("structuredContent", structuredContent);
        }
        return ToolResultSanitizer.sanitize(response(id, result));
    }

    static String firstLine(String diagnostics) {
        if (diagnostics == null || diagnostics.isBlank()) {
            return "no diagnostics";
        }
        String first = diagnostics.trim().lines().findFirst().orElse("no diagnostics");
        return first.length() > MAX_DIAGNOSTIC_CHARS
                ? first.substring(0, MAX_DIAGNOSTIC_CHARS) + "…" : first;
    }

    /**
     * MCP 的 progressToken 允许 string 或 integer；原样保留 JSON 类型，通知必须回显同一个值。
     * 空白字符串与未提供等价，其他类型在审计前按非法参数拒绝。
     */
    private static JsonNode readProgressToken(JsonNode params) {
        JsonNode meta = params.get("_meta");
        if (meta == null || meta.isNull()) {
            return null;
        }
        if (!meta.isObject()) {
            throw new IllegalArgumentException("params._meta must be an object");
        }
        JsonNode token = meta.get("progressToken");
        if (token == null || token.isNull()) {
            return null;
        }
        if (token.isTextual()) {
            return token.asText().isBlank() ? null : token;
        }
        if (token.isIntegralNumber()) {
            return token;
        }
        throw new IllegalArgumentException("progressToken must be a string or integer");
    }

    static String text(JsonNode node) {
        return node != null && node.isTextual() ? node.asText() : null;
    }

    /** JSON-RPC id 必须是字符串或整数；显式 null、布尔、小数、对象、数组都是非法请求。 */
    private static boolean isValidRequestId(JsonNode id) {
        return id != null && !id.isNull() && (id.isTextual() || id.isIntegralNumber());
    }

    /** 可读性id才回显：对象/数组 id 不原样塞回错误帧。 */
    private static JsonNode usableRequestId(JsonNode id) {
        return id != null && id.isValueNode() ? id : null;
    }

    /**
     * 标量数值统一解析：只接受十进制写法，JSON 数字与可解析的数字字符串同义。
     *
     * <p>整数拒绝指数、十六进制、类型后缀和前导加号；数值用 {@link BigDecimal} 保留精度，
     * 不再经 double 把超过 2^53 的整数悄悄改写。NaN / Infinity 自然不匹配十进制正则。</p>
     */
    private static BigDecimal finiteNumber(JsonNode value, String field, String type) {
        return finiteNumber(value, field, type,
                "integer".equals(type) ? DECIMAL_INTEGER : DECIMAL_NUMBER);
    }

    private static BigDecimal finiteNumber(JsonNode value, String field, String type,
                                           Pattern pattern) {
        String raw;
        String article = "integer".equals(type) ? "an" : "a";
        if (value.isNumber()) {
            raw = value.asText();
        } else if (value.isTextual()) {
            raw = value.asText().trim();
        } else {
            throw new IllegalArgumentException("argument '" + field + "' must be " + article + " " + type);
        }
        if (!pattern.matcher(raw).matches()) {
            throw new IllegalArgumentException("argument '" + field + "' must be " + article + " " + type);
        }
        try {
            return new BigDecimal(raw);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("argument '" + field + "' must be " + article + " " + type);
        }
    }

    private static BigDecimal schemaDecimal(JsonNode node) {
        try {
            return new BigDecimal(nodeText(node));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("schema bound must be a decimal number", e);
        }
    }

    /** 枚举比较按数值归一化：1、1.0、1.00 是同一个整数/数值标量。 */
    private static String normalizedNumber(BigDecimal value) {
        return value.stripTrailingZeros().toPlainString();
    }

    /** 枚举候选与输入按 schema 类型归一，杜绝跨类型 asText 碰撞。 */
    static String normalizeEnumCandidate(JsonNode candidate, String type) {
        if (candidate == null || candidate.isNull()) {
            return null;
        }
        try {
            return switch (type) {
                case "boolean" -> {
                    if (candidate.isBoolean()) {
                        yield Boolean.toString(candidate.asBoolean());
                    }
                    String raw = candidate.isTextual() ? candidate.asText().trim() : "";
                    if (!"true".equalsIgnoreCase(raw) && !"false".equalsIgnoreCase(raw)) {
                        yield null;
                    }
                    yield raw.toLowerCase(Locale.ROOT);
                }
                case "integer" -> {
                    BigDecimal parsed = finiteNumber(candidate, "enum", "integer", DECIMAL_INTEGER_ENUM);
                    if (parsed.compareTo(DECIMAL_LONG_MIN) < 0
                            || parsed.compareTo(DECIMAL_LONG_MAX) > 0) {
                        yield null;
                    }
                    yield parsed.toBigIntegerExact().toString();
                }
                case "number" -> normalizedNumber(finiteNumber(candidate, "enum", "number"));
                case "string" -> candidate.isTextual() ? candidate.asText() : null;
                default -> candidate.isValueNode() ? candidate.asText() : candidate.toString();
            };
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** 整数参数：越界或非整数直接报错，绝不静默回退到适配器默认值。 */
    static int integer(JsonNode node, String field) {
        if (node == null || node.isNull()) {
            throw new IllegalArgumentException("argument '" + field + "' must be an integer");
        }
        BigDecimal parsed = finiteNumber(node, field, "integer");
        if (parsed.compareTo(BigDecimal.valueOf(Integer.MIN_VALUE)) < 0
                || parsed.compareTo(BigDecimal.valueOf(Integer.MAX_VALUE)) > 0) {
            throw new IllegalArgumentException("argument '" + field + "' must fit in int");
        }
        return parsed.intValueExact();
    }

    /** 校验拒绝限流器的测试入口：注入时钟后会清空窗口状态。 */
    static void useValidationAuditClock(LongSupplier clock) {
        PROCESS_LIMITERS.validation().useClock(clock);
    }

    static void resetValidationAuditLimiter() {
        PROCESS_LIMITERS.validation().reset();
    }

    /** 窗口已经关闭的抑制批次：由 runtime 的低频结转线程调用。 */
    static void drainExpiredValidationAuditSuppressions(AgentGovernanceHarness governance,
                                                        GovernanceContext context) {
        drainExpiredValidationAuditSuppressions(governance, context, PROCESS_LIMITERS);
    }

    /** 同上，窗口实例由组合根指定。 */
    static void drainExpiredValidationAuditSuppressions(AgentGovernanceHarness governance,
                                                        GovernanceContext context,
                                                        ProtocolLimiters limiters) {
        drainValidationAuditSuppressions(governance, context, true,
                limiters == null ? PROCESS_LIMITERS : limiters);
    }

    /** 进程关闭前的最后结转：即使窗口还没到点，也不能把尾部计数带进坟墓。 */
    static void drainAllValidationAuditSuppressions(AgentGovernanceHarness governance,
                                                    GovernanceContext context) {
        drainAllValidationAuditSuppressions(governance, context, PROCESS_LIMITERS);
    }

    /** 同上，窗口实例由组合根指定。 */
    static void drainAllValidationAuditSuppressions(AgentGovernanceHarness governance,
                                                    GovernanceContext context,
                                                    ProtocolLimiters limiters) {
        drainValidationAuditSuppressions(governance, context, false,
                limiters == null ? PROCESS_LIMITERS : limiters);
    }

    private static void drainValidationAuditSuppressions(AgentGovernanceHarness governance,
                                                         GovernanceContext context,
                                                         boolean expiredOnly,
                                                         ProtocolLimiters limiters) {
        if (governance == null || context == null) {
            return;
        }
        List<AuditLimiter.Suppression> drained = expiredOnly
                ? limiters.validation().drainExpired()
                : limiters.validation().drainAll();
        for (AuditLimiter.Suppression suppression : drained) {
            //  汇总行代表一个类别而不是某次调用：tool 用固定占位名（与明细对未知工具的口径一致），
            //  类别继续走 validationCategory，避免把 "schema" 之类的类别名写成工具名。
            auditValidationSuppressed(governance, context, VALIDATION_TOOL,
                    suppression.category(), suppression.count());
        }
    }

    /**
     * 按类别、按时间窗的审计限流器；被抑制的数量不丢，汇总后仍能落盘。
     *
     * <p>校验拒绝与输出交付证据共用同一限流语义，但各自持有实例，互不挤占配额。</p>
     */
    static final class AuditLimiter {
        static final int MAX_PER_CATEGORY = 64;
        static final long FLUSH_INTERVAL_MILLIS = TimeUnit.SECONDS.toMillis(15L);
        private static final long WINDOW_NANOS = TimeUnit.MINUTES.toNanos(1);

        private volatile LongSupplier clock;
        private final Map<String, Bucket> buckets = new ConcurrentHashMap<>();

        AuditLimiter(LongSupplier clock) {
            this.clock = clock;
        }

        void useClock(LongSupplier newClock) {
            clock = newClock;
            buckets.clear();
        }

        void reset() {
            buckets.clear();
        }

        Acquisition acquire(String category) {
            long now = clock.getAsLong();
            Bucket bucket = buckets.computeIfAbsent(category, key -> new Bucket(now));
            synchronized (bucket) {
                long carry = 0L;
                if (now - bucket.windowStartNanos >= WINDOW_NANOS) {
                    carry = bucket.suppressed;
                    bucket.windowStartNanos = now;
                    bucket.audited = 0L;
                    bucket.suppressed = 0L;
                }
                if (bucket.audited < MAX_PER_CATEGORY) {
                    bucket.audited++;
                    return new Acquisition(true, carry > 0L, carry, bucket.suppressed > 0L);
                }
                bucket.suppressed++;
                boolean summary = carry > 0L || bucket.suppressed == 1L
                        || bucket.suppressed % MAX_PER_CATEGORY == 0L;
                return new Acquisition(false, summary,
                        Math.max(carry, bucket.suppressed), true);
            }
        }

        /** 只结转已经关窗的类别；与 {@link #acquire} 共用同一把桶锁，计数不会双写。 */
        List<Suppression> drainExpired() {
            return drain(true);
        }

        /** 关闭前无条件结转所有尾部计数，哪怕窗口尚未到点。 */
        List<Suppression> drainAll() {
            return drain(false);
        }

        private List<Suppression> drain(boolean expiredOnly) {
            long now = clock.getAsLong();
            List<Suppression> drained = new ArrayList<>();
            for (Map.Entry<String, Bucket> entry : buckets.entrySet()) {
                Bucket bucket = entry.getValue();
                synchronized (bucket) {
                    boolean due = !expiredOnly
                            || now - bucket.windowStartNanos >= WINDOW_NANOS;
                    if (!due || bucket.suppressed <= 0L) {
                        continue;
                    }
                    drained.add(new Suppression(entry.getKey(), bucket.suppressed));
                    bucket.windowStartNanos = now;
                    bucket.audited = 0L;
                    bucket.suppressed = 0L;
                }
            }
            return drained;
        }

        private static final class Bucket {
            private long windowStartNanos;
            private long audited;
            private long suppressed;

            private Bucket(long windowStartNanos) {
                this.windowStartNanos = windowStartNanos;
            }
        }

        record Suppression(String category, long count) {
        }

        record Acquisition(boolean audited, boolean summary, long suppressed,
                           boolean truncated) {
        }
    }
}
