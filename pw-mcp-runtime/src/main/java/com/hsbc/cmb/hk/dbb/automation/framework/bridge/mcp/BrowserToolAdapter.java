package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.browser.BrowserToolHost;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.ActionTypePolicy;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.BrowserCommandChannel;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.Command;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.CommandResult;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.LocatorSpec;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.MatchCandidate;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.PageDiagnostics;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.Snapshot;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.SnapshotVerificationResult;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.StepPlan;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.StepVerificationResult;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.WebMcpCallResult;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.WebMcpLimits;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.WebMcpListing;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.WebMcpTool;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.WebMcpToolHints;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.scope.ParamScopePolicy;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.navigation.SemanticElementException;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.navigation.SemanticElementResolver;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.navigation.SemanticMatch;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.observation.ObservedElement;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.observation.PageObservation;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.observation.PageObservationProvider;
import com.hsbc.cmb.hk.dbb.automation.framework.common.assertion.AssertionFailure;
import com.hsbc.cmb.hk.dbb.automation.framework.common.security.SecretProvider;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpJsonInts;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.AuditRedactor;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Function;

/**
 * 浏览器类 MCP 工具的业务适配器：把交互式会话、语义定位与受控动作拼成工具语义。
 *
 * <p><b>分层</b>：本类只依赖 pw-core 的 {@link BrowserToolHost} / {@link BrowserCommandChannel} /
 * {@link SemanticElementResolver} 契约，真实浏览器由注入的宿主提供；未注入宿主时所有浏览器工具
 * 明确不可用（协议层不列出），绝不静默降级成"假成功"。</p>
 *
 * <p><b>动作白名单</b>：与 {@link Command.ActionType} 同源的 10 个受控原语，
 * 不提供 eval、run-code、任意 JS 或网络改包能力。{@code target} 既接受 canonical 定位符
 * （如 {@code role=button;name=Submit}），也接受业务文案（先经语义解析再执行）。</p>
 */
public final class BrowserToolAdapter {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int MAX_URL_CHARS = McpBoundaries.MAX_URL_CHARS;
    private static final int MAX_TARGET_CHARS = McpBoundaries.MAX_TARGET_CHARS;
    private static final int MAX_INPUT_CHARS = McpBoundaries.MAX_INPUT_CHARS;
    private static final int MAX_TEXT_CHARS = McpBoundaries.MAX_TEXT_CHARS;
    /** 不传 maxElements 时的窗口大小；与校验上限分开，改默认值不会放宽契约。 */
    private static final int DEFAULT_SNAPSHOT_ELEMENTS = McpBoundaries.DEFAULT_SNAPSHOT_PAGE_ELEMENTS;
    /** 客户端显式请求时允许的最大窗口；超过按非法参数拒绝，而不是静默截断。 */
    private static final int MAX_SNAPSHOT_ELEMENTS = McpBoundaries.MAX_SNAPSHOT_PAGE_ELEMENTS;
    /** ref 形态的版本位：默认仍是 role/name 的 canonical 串，短索引需显式 opt-in。 */
    private static final String REF_SCHEMA_ROLE_NAME = "role-name";
    private static final String REF_SCHEMA_INDEX = "index-v1";
    private static final java.util.regex.Pattern INDEX_REF =
            java.util.regex.Pattern.compile("e\\d{1,9}");
    /** 单份快照的总元素硬上限：超过只保留前 N 个节点并声明不完整。 */
    private static final int MAX_SNAPSHOT_TOTAL_ELEMENTS = McpBoundaries.MAX_SNAPSHOT_TOTAL_ELEMENTS;
    /** snapshot 里最多报告多少组重复 role+name（{@code duplicated} 计数仍是全量）。 */
    private static final int MAX_DUPLICATE_GROUPS = McpBoundaries.MAX_DUPLICATE_GROUPS;
    /** 每个元素的祖先上下文上限（层数 / 字符数），避免快照响应膨胀。 */
    private static final int MAX_CONTEXT_DEPTH = McpBoundaries.MAX_CONTEXT_DEPTH;
    private static final int MAX_CONTEXT_CHARS = McpBoundaries.MAX_CONTEXT_CHARS;
    /** 纯文本摘要的 UTF-8 字节上限（不进 Snapshot 树、不改结构指纹）。 */
    private static final int MAX_SNAPSHOT_TEXT_BYTES = McpBoundaries.MAX_SNAPSHOT_TEXT_BYTES;
    /** run_plan 明细上限：失败步与断言失败各自最多输出这么多条，计数仍按全量。 */
    private static final int MAX_PLAN_DETAILS = McpBoundaries.MAX_PLAN_DETAILS;
    /** snapshotId 取 digest 前缀：够区分版本，又不必让模型回传 64 位。 */
    private static final int SNAPSHOT_ID_CHARS = 16;
    /**
     * 动作后默认稳定窗口：写操作与导航给短等待，避免 SPA 中间态；
     * {@code WAIT} 本身已等待，不叠加。客户端可用 settleMs 显式覆盖（0 = 关闭）。
     */
    private static final Map<Command.ActionType, Integer> DEFAULT_SETTLE_MS = Map.of(
            Command.ActionType.NAVIGATE, 500,
            Command.ActionType.CLICK, 500,
            Command.ActionType.FILL, 100,
            Command.ActionType.SELECT, 100,
            Command.ActionType.CHECK, 100,
            Command.ActionType.UNCHECK, 100,
            Command.ActionType.WAIT, 0,
            Command.ActionType.ASSERT_VISIBLE, 100,
            Command.ActionType.ASSERT_TEXT, 100,
            Command.ActionType.SWITCH_TO_POPUP, 500);
    /** 动作结果 delta 里最多列多少条变化；计数仍按全量，超出显式标记。 */
    private static final int MAX_DELTA_REFS = 50;
    /**
     * 需要"唯一目标"的动作：Playwright 对它们做 strict 判定，命中多个会直接抛
     * {@code strict mode violation}，且错误发生在动作阶段、文案里没有候选。
     *
     * <p>只列真正会因多命中而失败的动作；{@code WAIT} 单列不在此处——它本来就是"等到出现"，
     * 多命中不构成歧义。</p>
     */
    private static final Set<Command.ActionType> NEEDS_UNIQUE_TARGET = Set.of(
            Command.ActionType.CLICK, Command.ActionType.FILL, Command.ActionType.SELECT,
            Command.ActionType.CHECK, Command.ActionType.UNCHECK,
            Command.ActionType.ASSERT_VISIBLE, Command.ActionType.ASSERT_TEXT);
    /** 歧义诊断里最多回几个候选：够模型判断"是同名按钮还是整列"，又不至于让回执膨胀。 */
    private static final int MAX_AMBIGUOUS_CANDIDATES = 3;
    /** {@code locate_element} 的结构探测最多列几个候选（模型用来选 nth 或收窄选择器）。 */
    private static final int MAX_LOCATE_CANDIDATES = 5;
/**
     * 分页缓存有效期：超过后重采一次，用 digest 判断页面是否已变。
     *
     * <p>取 5 分钟而不是几秒：缓存命中率取决于两次翻页之间隔多久，而这间隔就是 LLM 的往返时间，
     * 实测常常超过 30 秒。过期一次不是"再读一遍内存"，而是再调一次全量 observation——
     * 25 页就等于 25 次全量观测，缓存形同虚设。</p>
     */
    private static final long SNAPSHOT_CACHE_TTL_MILLIS = 300_000L;
    /** 当前时间源：默认取系统时钟，测试可注入假时钟验证缓存过期行为。 */
    private java.util.function.LongSupplier clock = System::currentTimeMillis;
    /**
     * 分页缓存有效期（毫秒）：默认 5 分钟；测试可缩短以验证过期后重采。
     *
     * <p>{@code volatile}：这是 64 位字段，跨线程可见时不能被拆成两次 32 位写
     * （非原子的 long 写会让另一个线程读到"高 32 位是新值、低 32 位是旧值"的数）。</p>
     */
    private volatile long snapshotCacheTtlMillis = SNAPSHOT_CACHE_TTL_MILLIS;

    private final BrowserToolHost host;
    private final SecretProvider secretProvider;
    private BrowserCommandChannel channel;
    private PageObservationProvider observation;
    private String currentUrl;
    /**
     * 当前分页版本的完整元素表：第 2 页起直接切窗口，既不重采也不重算重复组/摘要。
     * 页面导航、关闭或任何动作后失效——宁可让客户端从头翻，也不给上一版本的旧元素。
     */
    private SnapshotPage snapshotPage;
    /** 客户端最近一次要的 ref 形态；动作后的后态快照必须沿用它，不能固定成 role-name。 */
    private volatile String lastRefFormat = REF_SCHEMA_ROLE_NAME;
    /** 客户端最近一次是否要 NLS 标注；同上，保证动作前后的元素描述口径一致。 */
    private volatile boolean lastNlsKeys;
    private volatile boolean lastIncludeOcclusion = true;
    /**
     * 最近一次 {@code list_webmcp_tools} 的结果（{@code frame + 名称} → 页面自述元数据）。
     * 调用只认这份名单：换页 / 关闭页面 / 工具注销即失效，杜绝"列一次、此后随便调"。
     */
    private Map<String, WebMcpTool> webMcpListing = Map.of();
    /** 工具名 → 注册它的 frame 列表；用于同名跨 frame 的歧义判定与提示。 */
    private Map<String, List<String>> webMcpFramesByName = Map.of();
    /**
     * 是否已在当前页面列举过 WebMCP 工具（区分"没列过"与"列了但列表为空"）。
     *
     * <p>{@code volatile}：列举与调用可能落在不同线程上，读到的必须是最近一次列举的结果，
     * 不能是上一轮的旧值。</p>
     */
    private volatile boolean webMcpListed;
    /** 通道报告 WebMCP 不可用时的原因；用于把"不支持"和"名字不在名单"区分开。 */
    private String webMcpUnavailableReason;
    /** 复位后置毒原因；非空时所有浏览器工具一律拒绝（保护"单线程串行"前提）。 */
    private volatile String poisonedReason;
    /**
     * 是否仍有被放弃会话的宿主收口在跑。
     *
     * <p>收口线程只调宿主，不再写本适配器的任何会话字段；但新调用若在收口完成前
     * {@code open_page}，宿主侧的“当前会话”可能被旧收口误关。这个门闩在 worker 归还
     * 票据之前就置位，新浏览器调用会被明确拒绝，直到收口结束。</p>
     */
    private volatile boolean sessionCleanupPending;
    /**
     * 最近一次翻页是否触发了重新采集（缓存过期后重跑一次全量观测）。
     *
     * <p>要显式告诉客户端：重采意味着观测层又跑了一遍，页面可能已经变了，
     * 而命中缓存只是切窗口。客户端据此判断手里的元素表有多新。</p>
     *
     * <p>{@code volatile}：写入方（采集线程）与读取方（组帧线程）可能不是同一个，
     * 不加可见性保证时读到的可能是上一次翻页留下的旧值。</p>
     */
    private volatile boolean recaptured;

    /**
     * 置毒：复位放弃卡死的 worker 后，浏览器侧不再接受任何调用。
     *
     * <p>被放弃的 worker 仍可能握着同一个 Playwright page；此时让新 worker 也去驱动它，
     * 两个线程会同时改同一个页面，快照缓存与 ref 索引随之失效。宁可要求重启服务，
     * 也不要在"看起来能用"的状态下产生错乱的定位。</p>
     */
    public void poison(String reason) {
        this.poisonedReason = reason == null || reason.isBlank()
                ? "browser tools are disabled after an in-flight reset; restart the bridge"
                : reason;
    }

    /**
     * 标准取消：关闭当前页面会话并作废旧 ref / WebMCP 名单，但不置毒整桥。
     *
     * <p>下一次 {@code open_page} 可重建会话；与 {@link #poison(String)} 的"放弃 worker 后
     * 永久禁用浏览器面"是两种不同重量的恢复手段。</p>
     */
    public void cancelCurrentSession() {
        try {
            if (host != null) {
                //  由宿主按“当前会话”粒度收口：绝不能先 closePage() 走 host.close()，
                //  那会在单会话靶场里触发 release→关掉整个 Playwright，下一次调用又要冷启动。
                host.cancelCurrentSession();
            } else if (channel != null) {
                closePage();
            }
        } finally {
            forgetCurrentSession();
        }
    }

    /**
     * 被放弃会话的宿主收口：只在 cleanup daemon 上调用，绝不写适配器字段。
     *
     * <p>字段（channel/snapshotPage/observation/currentUrl）必须在 worker 线程归还票据前
     * 由 {@link #forgetCurrentSession()} 清掉；cleanup 线程只碰宿主，避免与新调用的
     * {@code open_page} 形成 data race（评审 L3）。</p>
     */
    public void cancelHostSessionOnly() {
        if (host != null) {
            host.cancelCurrentSession();
        }
    }

    /**
     * run_plan 定向收口：只关宿主的 plan 靶场，绝不走 {@link #cancelCurrentSession()}。
     *
     * <p>被放弃的 run_plan worker 可能仍握着 plan 靶场的页面；它由 cleanup 车道收口即可。
     * 交互 harness 的 lastPage 属于另一个会话，取消一次批量执行不能把它一起关掉。</p>
     */
    public void cancelPlanSessionOnly() {
        if (host != null) {
            host.cancelPlanSession();
        }
    }

    /** 在 worker 线程清空会话字段；调用方保证此刻没有别的线程在读写这些字段。 */
    public void forgetCurrentSession() {
        channel = null;
        snapshotPage = null;
        observation = null;
        currentUrl = null;
        resetWebMcpListing();
    }

    /** worker 归还票据前置位：新浏览器调用必须等旧会话收口结束。 */
    public void beginSessionCleanup() {
        sessionCleanupPending = true;
    }

    /** cleanup 结束（含超时置毒）后放行；置毒时 {@link #call} 仍会先拒绝。 */
    public void endSessionCleanup() {
        sessionCleanupPending = false;
    }

    /** 是否已置毒（诊断用）。 */
    public boolean isPoisoned() {
        return poisonedReason != null;
    }

    /** 置毒原因；未置毒时为空串。供协议层把“为什么不能用、怎么恢复”原样回给客户端。 */
    public String poisonReason() {
        String reason = poisonedReason;
        return reason == null ? "" : reason;
    }

    public BrowserToolAdapter(BrowserToolHost host) {
        this(host, null);
    }

    public BrowserToolAdapter(BrowserToolHost host, SecretProvider secretProvider) {
        this.host = host;
        this.secretProvider = secretProvider;
        installOutboundGuard();
    }

    /**
     * 把入口那套出站判据装进宿主的网络层。
     *
     * <p>原先 {@link OutboundUrlPolicy} 只在 {@code open_page} / {@code run_plan} 的入口跑一次，
     * 页面自己发起的子资源、302 与 {@code fetch} 无人检查；宿主在 WARN 模式下更是完全不装路由。
     * 装上去之后，"桥允许什么"与"页面能连什么"用的是同一个判据。</p>
     *
     * <p>宿主不接受守卫（旧实现 / 纯离线靶场）时只告警不阻断启动：入口校验仍在，能力面不因此丢失。</p>
     */
    private void installOutboundGuard() {
        if (host == null) {
            return;
        }
        try {
            host.installOutboundGuard(this::rejectOutboundRequest);
        } catch (RuntimeException e) {
            McpProtocol.diagWarn("browser host refused the outbound guard; only entry checks apply: " + e);
        }
    }

    /**
     * 网络层拦截的证据出口。
     *
     * <p>宿主被拦下的请求只写自己的日志，审计里查不到——而"谁在什么时候试图连哪里"是安全证据。
     * 拒绝时先落证据再返回原因，宿主是否记日志都不影响证据完整性。回调必须允许并发调用
     * （它跑在浏览器网络线程上），且不得抛异常影响路由。</p>
     */
    private volatile BiConsumer<String, String> outboundBlockedSink = (url, reason) -> { };

    /** 装上证据出口；传 {@code null} 表示不需要证据（例如纯 CLI 场景）。 */
    public void onOutboundBlocked(BiConsumer<String, String> sink) {
        this.outboundBlockedSink = sink == null ? (url, reason) -> { } : sink;
    }

    /** 网络层裁决：拒绝时先留证，再把可读原因交回宿主。 */
    private String rejectOutboundRequest(String url) {
        String reason = outboundRejection(url);
        if (reason == null) {
            return null;
        }
        try {
            outboundBlockedSink.accept(url, reason);
        } catch (RuntimeException e) {
            //  证据写失败不能把请求变成"放行"，也不能让路由回调抛异常。
            McpProtocol.diagWarn("outbound block evidence failed: " + e);
        }
        return reason;
    }

    /** 网络层裁决：复用入口判据，拒绝时把可读原因交回宿主写日志。 */
    static String outboundRejection(String url) {
        try {
            OutboundUrlPolicy.validate(url);
            return null;
        } catch (IllegalArgumentException e) {
            return e.getMessage();
        }
    }

    /** 未装配浏览器宿主：浏览器工具不可用（协议层不列出，调用返回 -32601）。 */
    public static BrowserToolAdapter unavailable() {
        return new BrowserToolAdapter(null);
    }

    /**
     * 测试钩子：注入时间源与缓存有效期。
     *
     * <p>翻页缓存的过期行为必须能被确定性验证——"60 秒后翻页不重采"这种断言
     * 不能靠真实等待，也不该只靠读常量。</p>
     */
    void useClock(java.util.function.LongSupplier newClock, long cacheTtlMillis) {
        this.clock = newClock;
        this.snapshotCacheTtlMillis = cacheTtlMillis;
    }

    public boolean isAvailable() {
        return host != null;
    }

    public boolean supportsSecretFilling() {
        return host != null && secretProvider != null;
    }

    /** 进程收尾：关闭当前会话并释放宿主资源（幂等）。 */
    public void closeAll() {
        if (channel != null) {
            closePage();
        }
        if (host != null) {
            host.closeAll();
        }
    }

    /** 工具调用结果；{@code argumentError} 非空表示参数/用法错误（映射 JSON-RPC -32602）。 */
    public record Result(String text, boolean isError, String argumentError, String imageBase64) {
        Result(String text, boolean isError, String argumentError) {
            this(text, isError, argumentError, null);
        }

        static Result ok(String text) {
            return new Result(text, false, null);
        }

        static Result failed(String text) {
            return new Result(text, true, null);
        }

        static Result argument(String message) {
            return new Result(message, true, message);
        }

        static Result withImage(String text, String imageBase64) {
            return new Result(text, false, null, imageBase64);
        }
    }

    /**
     * 执行一个浏览器工具。
     *
     * @param name 已通过白名单校验的工具名
     * @param args 已通过额外字段校验的参数对象
     */
    public Result call(String name, JsonNode args) {
        if (host == null) {
            return Result.failed("browser tools are not enabled on this server");
        }
        String poison = poisonedReason;
        if (poison != null) {
            //  复位后旧 worker 可能还在驱动同一个 page：新调用一律拒绝，直到服务重启。
            //  让新调用与旧调用并行会把"单线程串行"这个前提打破，ref 与元素表就地对不上了。
            return Result.failed(poison);
        }
        if (sessionCleanupPending) {
            //  标准取消的宿主收口还没结束：此刻 open_page 会把宿主“当前会话”换成新的，
            //  旧收口随后关的就不是它自己那一页。宁可让调用方重试一次。
            return Result.failed("previous browser session is still being closed; retry after it finishes");
        }
        try {
            return switch (name) {
                case McpToolCatalog.OPEN_PAGE -> openPage(args);
                case McpToolCatalog.SNAPSHOT -> snapshot(args);
                case McpToolCatalog.LOCATE_ELEMENT -> locateElement(args);
                case McpToolCatalog.PERFORM_ACTION -> performAction(args);
                case McpToolCatalog.HANDLE_DIALOG -> handleDialog(args);
                case McpToolCatalog.WAIT_FOR_DOWNLOAD -> waitForDownload(args);
                case McpToolCatalog.FILL_CONFIGURED_PASSWORD -> fillConfiguredPassword(args);
                case McpToolCatalog.CLOSE_PAGE -> closePage();
                case McpToolCatalog.PAGE_DIAGNOSTICS -> pageDiagnostics(args);
                case McpToolCatalog.RUN_PLAN -> runPlan(args);
                case McpToolCatalog.LIST_WEBMCP_TOOLS -> listWebMcpTools();
                case McpToolCatalog.CALL_WEBMCP_TOOL -> callWebMcpTool(args);
                default -> Result.argument("unknown browser tool: " + name);
            };
        } catch (SemanticElementException e) {
            //  定位失败不是参数错误：回 tool result + 候选，模型会换定位方式而不是改 schema。
            ObjectNode payload = MAPPER.createObjectNode();
            payload.put("found", false);
            payload.put("reason", truncate(AuditRedactor.text(e.getMessage()), MAX_TEXT_CHARS));
            payload.set("candidates", candidateNodes(e.candidates()));
            return Result.failed(payload.toString());
        } catch (IllegalArgumentException e) {
            return Result.argument(e.getMessage());
        } catch (RuntimeException e) {
            return Result.failed(describe(e));
        }
    }

    /**
     * 导航/切页后的最终落点复核：与入口参数共用同一策略，命中时补上 action 与 finalUrl。
     *
     * <p>这是事后检测，不能撤回已经发出的跳转请求；STRICT 宿主逐请求路由仍是主要阻断控制。</p>
     */
    private static Result rejectObservedUrl(String observed, String tool, String action) {
        Result blocked = rejectOutboundUrl(observed, tool);
        if (blocked == null) {
            return null;
        }
        try {
            JsonNode node = MAPPER.readTree(blocked.text());
            if (node.isObject()) {
                ObjectNode refusal = (ObjectNode) node;
                refusal.put("action", action == null ? "" : action);
                refusal.put("finalUrl", truncate(AuditRedactor.text(observed), MAX_TEXT_CHARS));
                //  入口拒绝与落点拒绝是两种控制：前者没发请求，后者请求已经发出去了。
                //  运维需要能区分"策略挡住了"和"跳转已经发生、只是被终止"，所以显式标注。
                refusal.put("blockedOn", "landing");
                return Result.failed(refusal.toString());
            }
        } catch (IOException | RuntimeException e) {
            McpProtocol.diagWarn("blocked result could not be enriched; using original refusal: " + e);
        }
        return blocked;
    }

    /** 桥级出站目标护栏：任何作为工具参数进入的 URL 都必须在触达宿主前通过同一策略。 */
    private static Result rejectOutboundUrl(String url, String tool) {
        try {
            OutboundUrlPolicy.validate(url);
            return null;
        } catch (RuntimeException e) {
            ObjectNode refusal = MAPPER.createObjectNode();
            refusal.put("success", false);
            refusal.put("tool", tool);
            refusal.put("blocked", true);
            //  入口拒绝：请求没有发出。与 after-navigation 的 "landing" 拒绝区分开，
            //  前者说明策略生效，后者说明跳转已经发生、只是被终止（需要复核宿主行为）。
            refusal.put("blockedOn", "entry");
            refusal.put("reason", truncate(AuditRedactor.text(e.getMessage()), MAX_TEXT_CHARS));
            refusal.put("remediation", "Use a server-approved http(s) origin; file targets require server-side"
                    + " scheme and fixture-root configuration");
            return Result.failed(refusal.toString());
        }
    }

    /**
     * 计划内 NAVIGATE 的拒绝要带步骤序号：调用方需要知道是哪一步越权，而不是只收到一份
     * “整份计划被拒”的结果。与入口目标共用同一条策略，不改变 fail-closed 语义。
     */
    private static Result rejectPlanNavigateUrl(String url, int step) {
        Result blocked = rejectOutboundUrl(url, McpToolCatalog.RUN_PLAN);
        if (blocked == null) {
            return null;
        }
        try {
            JsonNode node = MAPPER.readTree(blocked.text());
            if (node.isObject()) {
                ObjectNode refusal = (ObjectNode) node;
                refusal.put("step", step);
                return Result.failed(refusal.toString());
            }
        } catch (IOException | RuntimeException e) {
            McpProtocol.diagWarn("blocked plan result could not be enriched; using original refusal: " + e);
        }
        return blocked;
    }

    private Result openPage(JsonNode args) {
        String url = required(args, "url", MAX_URL_CHARS);
        Result blocked = rejectOutboundUrl(url, McpToolCatalog.OPEN_PAGE);
        if (blocked != null) {
            return blocked;
        }
        if (channel != null) {
            return Result.failed("a page is already open; call close_page first");
        }
        channel = host.open(url);
        observation = host.observationProvider();
        String landed = channel.currentUrl();
        Result observedBlocked = landed == null || landed.isBlank()
                ? null : rejectObservedUrl(landed, McpToolCatalog.OPEN_PAGE, "open_page");
        if (observedBlocked != null) {
            cancelCurrentSession();
            return observedBlocked;
        }
        currentUrl = landed == null || landed.isBlank() ? url : landed;
        // 新页面 = 新版本：旧 snapshotId 对应的元素表不得再用于翻页
        snapshotPage = null;
        // 新页面 = 新的 WebMCP 名单：旧页面列出的工具不得在新页面继续可用
        resetWebMcpListing();
        Snapshot snapshot = channel.snapshot();
        ObjectNode payload = MAPPER.createObjectNode();
        payload.put("opened", true);
        payload.put("url", url);
        payload.put("pageRef", snapshot.pageRef());
        payload.put("digest", snapshot.snapshotDigest());
        payload.put("elements", snapshot.elements().size());
        return Result.ok(payload.toString());
    }

    /**
     * 有界快照。同名同 role 的元素<b>全部保留</b>——遮罩 / 对话框里常有一个与底层页面同名的按钮，
     * 丢掉它们会让助手无法完成「点遮罩里的 Continue」。重复组里每个元素都带可执行 ref：
     * 第 0 个补上显式 {@code nth=0}（否则 {@code getByRole} 命中多个节点触发 strict violation），
     * 其余沿用快照采集时分配的 nth；同时给出祖先 {@code context}，便于按所属容器选择。
     *
     * <p>重复只作为提示（{@code duplicated} / {@code duplicateGroups}），不裁掉任何元素。</p>
     *
     * <p><b>分页</b>：{@code offset} / {@code maxElements} 只影响返回窗口，不影响 {@code digest}
     * 与重复统计——{@code total} 始终是全量，{@code truncatedForMcp} 表示窗口之后还有元素，
     * 客户端用 {@code offset + returned} 继续翻页。默认窗口与旧行为一致（0 / 200）。</p>
     *
     * <p><b>版本令牌</b>：首页返回 {@code snapshotId}（digest 前 16 位）；{@code offset > 0}
     * 必须回传，服务端比对不符即 {@code -32602 "snapshot changed; restart paging"}。
     * 同一版本的后续页命中缓存（TTL 5 分钟），不再重采页面，也不再重发
     * {@code textSummary} / {@code duplicateGroups}（{@code omitted} 声明省略了哪些字段）。</p>
     *
     * <p><b>缺省即默认</b>：元素里与页级 {@code defaults} 相同的字段一律省略，
     * {@code text} 与 {@code name} 相同时也不重复传输（页级 {@code textFallback="name"} 声明这一约定）。
     * 客户端读到缺省字段时取 {@code defaults} 里的同名值即可还原，信息不丢。
     * {@code defaults} 与 {@code textFallback} 每页都带，翻到第几页都能独立解读。</p>
     *
     * <p>遮挡检测会额外遍历页面 DOM，默认开启以识别被 overlay/dialog 遮挡的页面元素；
     * 可传 {@code includeOcclusion=false} 关闭。该选项在同一分页快照中必须保持一致。</p>
     */
    private Result snapshot(JsonNode args) {
        int offset = optionalInt(args, "offset", 0);
        int maxElements = optionalInt(args, "maxElements", DEFAULT_SNAPSHOT_ELEMENTS);
        String requestedId = optional(args, "snapshotId");
        if (offset < 0) {
            throw new IllegalArgumentException("offset must be >= 0");
        }
        if (maxElements < 1 || maxElements > MAX_SNAPSHOT_ELEMENTS) {
            throw new IllegalArgumentException(
                    "maxElements must be between 1 and " + MAX_SNAPSHOT_ELEMENTS
                            + " (default " + DEFAULT_SNAPSHOT_ELEMENTS + ")");
        }
        String refFormat = refFormatOf(args);
        boolean nlsKeys = optionalBoolean(args, "nlsKeys", false);
        boolean includeOcclusion = optionalBoolean(args, "includeOcclusion", true);
        if (offset > 0 && (requestedId == null || requestedId.isBlank())) {
            throw new IllegalArgumentException(
                    "snapshotId from the first page is required when offset > 0; "
                            + "restart paging at offset=0");
        }
        BrowserCommandChannel channel = requireChannel();
        SnapshotPage page;
        if (offset == 0) {
            page = capture(channel, channel.snapshot(), refFormat, nlsKeys, includeOcclusion);
            snapshotPage = page;
            recaptured = false;
        } else {
            page = pageFor(channel, requestedId.trim(), refFormat, nlsKeys, includeOcclusion);
            //  同一快照的 ref 形态在首采时就定了：翻页改形态会让两页的 ref 互不兼容
            if (!page.refSchema().equals(refFormat)) {
                throw new IllegalStateException("refFormat cannot change within one snapshot "
                        + "(snapshot is " + page.refSchema() + ", request was " + refFormat
                        + "); restart paging at offset=0");
            }
            //  nlsKeys 同理：一页标了、一页没标，客户端会以为"这段没有 key"
            if (page.nlsKeys() != nlsKeys) {
                throw new IllegalStateException("nlsKeys cannot change within one snapshot "
                        + "(snapshot was taken with nlsKeys=" + page.nlsKeys()
                        + "); restart paging at offset=0");
            }
            if (page.includeOcclusion() != includeOcclusion) {
                throw new IllegalStateException("includeOcclusion cannot change within one snapshot "
                        + "(snapshot was taken with includeOcclusion=" + page.includeOcclusion()
                        + "); restart paging at offset=0");
            }
        }
        rememberRefSchema(page);
        return page(page, offset, maxElements);
    }

    /**
     * 记住客户端最近一次要的 ref 形态与 NLS 标注开关。
     *
     * <p>{@code perform_action} 会在动作后直接回带一份后态快照，但这份快照此前固定按
     * {@code role-name} 采：客户端要的是 {@code index} 时，回执里的 {@code eN} 既不是它认识的
     * 形态，也不会进入缓存，下一次拿它当 {@code target} 只会收到一句"请用 refFormat=index"——
     * 而它本来就是那么要的。记住最后口径，让动作后的快照与上一个快照同源同形。</p>
     */
    private void rememberRefSchema(SnapshotPage page) {
        if (page != null) {
            lastRefFormat = page.refSchema();
            lastNlsKeys = page.nlsKeys();
            lastIncludeOcclusion = page.includeOcclusion();
        }
    }

    /** 布尔参数：只认 JSON 布尔，字符串不猜（避免 "false" 被当成 true）。 */
    private static boolean optionalBoolean(JsonNode args, String name, boolean fallback) {
        JsonNode node = args == null ? null : args.get(name);
        return node != null && node.isBoolean() ? node.asBoolean() : fallback;
    }

    /** refFormat 只接受两种形态；未知值必须报错，不能回落到默认值假装成功。 */
    private static String refFormatOf(JsonNode args) {
        String raw = optional(args, "refFormat");
        if (raw == null || raw.isBlank()) {
            return REF_SCHEMA_ROLE_NAME;
        }
        String value = raw.trim().toLowerCase(java.util.Locale.ROOT);
        return switch (value) {
            //  两种写法都收：对外文档写 index，回执里的版本位叫 index-v1
            case REF_SCHEMA_ROLE_NAME -> REF_SCHEMA_ROLE_NAME;
            case "index", REF_SCHEMA_INDEX -> REF_SCHEMA_INDEX;
            default -> throw new IllegalArgumentException(
                    "refFormat must be " + REF_SCHEMA_ROLE_NAME + " or index (refs are "
                            + REF_SCHEMA_INDEX + "), default " + REF_SCHEMA_ROLE_NAME);
        };
    }

    /** 命中缓存直接切窗口；缓存缺失/过期/令牌不符时重采一次，用 digest 判断是否同一版本。 */
    private SnapshotPage pageFor(BrowserCommandChannel channel, String requestedId, String refFormat,
                                 boolean nlsKeys, boolean includeOcclusion) {
        SnapshotPage cached = snapshotPage;
        if (cached != null && !cached.snapshotId().equals(requestedId)) {
            throw new IllegalArgumentException("snapshot changed; restart paging at offset=0");
        }
        if (cached != null) {
            if (!cached.refSchema().equals(refFormat)) {
                throw new IllegalStateException("refFormat cannot change within one snapshot "
                        + "(snapshot is " + cached.refSchema() + ", request was " + refFormat
                        + "); restart paging at offset=0");
            }
            if (cached.nlsKeys() != nlsKeys) {
                throw new IllegalStateException("nlsKeys cannot change within one snapshot "
                        + "(snapshot was taken with nlsKeys=" + cached.nlsKeys()
                        + "); restart paging at offset=0");
            }
            if (cached.includeOcclusion() != includeOcclusion) {
                throw new IllegalStateException("includeOcclusion cannot change within one snapshot "
                        + "(snapshot was taken with includeOcclusion=" + cached.includeOcclusion()
                        + "); restart paging at offset=0");
            }
        }
        if (cached != null
                && clock.getAsLong() - cached.capturedAtMillis() <= snapshotCacheTtlMillis) {
            recaptured = false;
            return cached;
        }
        String captureRefFormat = cached == null ? refFormat : cached.refSchema();
        boolean captureNlsKeys = cached == null ? nlsKeys : cached.nlsKeys();
        boolean captureOcclusion = cached == null ? includeOcclusion : cached.includeOcclusion();
        SnapshotPage fresh = capture(channel, channel.snapshot(), captureRefFormat,
                captureNlsKeys, captureOcclusion);
        if (!fresh.snapshotId().equals(requestedId)) {
            throw new IllegalArgumentException(
                    "snapshot changed; restart paging at offset=0");
        }
        snapshotPage = fresh;
        //  过期后重采：响应里必须说明这一页来自一次新的全量观测，而不是缓存切片
        recaptured = true;
        return fresh;
    }

    /** 一次性构建整份元素表（含重复组与文本摘要）；后续页只做数组切片。 */
    private SnapshotPage capture(BrowserCommandChannel channel, Snapshot snapshot, String refFormat,
                                 boolean nlsKeys, boolean includeOcclusion) {
        List<Snapshot.ElementState> all = snapshot.elements();
        //  总元素硬上限：超大页面只保留前 N 个节点，不为读不完的清单把内存吃光。
        //  超限时 complete=false 并给出分次抓取的建议，而不是假装页面就这么多元素。
        int capped = Math.min(all.size(), MAX_SNAPSHOT_TOTAL_ELEMENTS);
        boolean cappedByLimit = capped < all.size();
        List<Snapshot.ElementState> kept = cappedByLimit ? all.subList(0, capped) : all;
        Map<String, Integer> tally = new HashMap<>();
        for (Snapshot.ElementState state : kept) {
            String key = identityKey(state);
            if (key != null) {
                tally.merge(key, 1, Integer::sum);
            }
        }
        Map<Snapshot.ElementState, String> contexts = new IdentityHashMap<>();
        collectContexts(snapshot.roots(), List.of(), contexts);
        Map<String, Boolean> occlusion = includeOcclusion
                ? occlusionByRef(host.observationProvider(), snapshot.pageRef(), capped)
                : Map.of();

        //  先收集元素取值、再算页级默认值：默认值必须基于<b>整份快照</b>而不是当前页，
        //  否则同一元素翻到不同页会得到不同的默认解释。
        List<ElementDraft> drafts = new ArrayList<>(kept.size());
        ArrayNode duplicateGroups = MAPPER.createArrayNode();
        Set<String> reported = new LinkedHashSet<>();
        int duplicated = 0;
        //  index-v1：ref 换成 eN（省 24% 载荷），但真定位符仍留在 ElementState 里供解析
        boolean indexRefs = REF_SCHEMA_INDEX.equals(refFormat);
        int position = 0;
        for (Snapshot.ElementState state : kept) {
            String key = identityKey(state);
            Integer sameNameCount = key == null ? null : tally.get(key);
            if (sameNameCount != null && sameNameCount > 1) {
                duplicated++;
                if (reported.add(key) && duplicateGroups.size() < MAX_DUPLICATE_GROUPS) {
                    ObjectNode node = MAPPER.createObjectNode();
                    node.put("role", state.role());
                    node.put("name", truncate(state.name(), MAX_TEXT_CHARS));
                    node.put("count", sameNameCount);
                    duplicateGroups.add(node);
                }
            }
            //  遮挡表按 role/name canonical 建键：与对外 ref 的形态无关
            String canonicalRef = repeatedRef(state, sameNameCount);
            Boolean occluded = occlusion.get(canonicalRef);
            if (occluded == null) {
                occluded = occlusion.get(roleNameKey(state.role(), state.name(), nthOf(canonicalRef)));
            }
            String ref = indexRefs ? "e" + position : canonicalRef;
            position++;
            drafts.add(new ElementDraft(ref, state.role(), state.name(),
                    truncate(state.text(), MAX_TEXT_CHARS), state.visible(), state.enabled(),
                    state.depth(), state.frameId(),
                    contexts.get(state) == null ? "" : contexts.get(state), occluded,
                    nlsKeys ? nlsKeyOf(state) : null));
        }
        ElementDefaults defaults = ElementDefaults.of(drafts);
        ArrayNode nodes = MAPPER.createArrayNode();
        for (ElementDraft draft : drafts) {
            nodes.add(elementNode(draft, defaults));
        }
        TextSummary summary = textSummary(channel.ariaTextLines());
        String digest = snapshot.snapshotDigest();
        String snapshotId = digest.length() <= SNAPSHOT_ID_CHARS
                ? digest : digest.substring(0, SNAPSHOT_ID_CHARS);
        return new SnapshotPage(snapshotId, snapshot.pageRef(), digest,
                snapshot.isComplete() && !cappedByLimit,
                kept.size(), all.size(), cappedByLimit, duplicated, duplicateGroups, nodes, defaults,
                summary.text(), summary.bytes(), summary.truncated(), clock.getAsLong(),
                refFormat, nlsKeys, includeOcclusion, indexRefs ? List.copyOf(kept) : null);
    }

    private Result page(SnapshotPage page, int offset, int maxElements) {
        return Result.ok(pageNode(page, offset, maxElements).toString());
    }

    /** 分页载荷构帧：snapshot 工具与动作回带共用同一份结构，避免两处口径漂移。 */
    private ObjectNode pageNode(SnapshotPage page, int offset, int maxElements) {
        ArrayNode window = MAPPER.createArrayNode();
        for (int i = offset; i < page.total() && window.size() < maxElements; i++) {
            window.add(page.elements().get(i));
        }
        ObjectNode payload = MAPPER.createObjectNode();
        payload.put("snapshotId", page.snapshotId());
        payload.put("url", page.pageRef());
        payload.put("digest", page.digest());
        payload.put("complete", page.complete());
        payload.put("total", page.total());
        //  两个分页口径恒在：客户端不该靠"字段在不在"判断页面是否被截断
        payload.put("totalElements", page.totalElements());
        payload.put("cappedByLimit", page.cappedByLimit());
        payload.put("refSchema", page.refSchema());
        if (page.nlsKeys()) {
            //  显式声明本页带 key 标注：没标注的元素要么文本未命中、要么多个 key 争用
            payload.put("nlsKeys", true);
            payload.put("nlsKeysNote", "elements carry \"nls\" only when the text maps to exactly one key; "
                    + "otherwise use the nls tool (op=search) to pick one");
        }
        payload.put("offset", offset);
        payload.put("returned", window.size());
        payload.put("truncatedForMcp", page.cappedByLimit() || offset + window.size() < page.total());
        payload.put("duplicated", page.duplicated());
        //  本次是否重采：命中缓存只是切窗口，重采意味着又跑了一次全量观测
        payload.put("recaptured", recaptured);
        //  页级默认值：元素里缺省的字段按这里的值还原（同一快照的所有页共用一份）
        payload.set("defaults", page.defaults().toNode());
        //  text 缺省即 name：声明一次，客户端不必逐元素猜
        payload.put("textFallback", "name");
        if (page.cappedByLimit()) {
            //  超限必须说清楚：给了多少、卡在哪个上限、接下来怎么办
            payload.put("elementLimit", MAX_SNAPSHOT_TOTAL_ELEMENTS);
            //  duplicated 只统计被保留的那一段，口径必须写明，否则会被读成“全页重复度”
            payload.put("duplicatedScope", "retained");
            payload.put("suggestion", "page has " + page.totalElements()
                    + " elements; only the first " + MAX_SNAPSHOT_TOTAL_ELEMENTS
                    + " are included. narrow the scope (scroll to a region, focus a container, "
                    + "or filter by role) and snapshot again");
        }
        if (offset == 0) {
            payload.set("duplicateGroups", page.duplicateGroups());
            payload.put("textSummary", page.textSummary());
            payload.put("textSummaryBytes", page.textSummaryBytes());
            payload.put("textSummaryTruncated", page.textSummaryTruncated());
        } else {
            ArrayNode omitted = MAPPER.createArrayNode();
            omitted.add("textSummary");
            omitted.add("textSummaryBytes");
            omitted.add("textSummaryTruncated");
            omitted.add("duplicateGroups");
            payload.set("omitted", omitted);
        }
        payload.set("elements", window);
        return payload;
    }

    /**
     * 一次分页版本的只读快照；字段都在首次采集时算好，后续页不再重采/重算。
     *
     * <p>{@code refSchema} 是 ref 形态的版本位，客户端据此知道自己拿到的是 canonical 串还是 {@code eN}；
     * {@code indexSource} 只在 index-v1 下保留元素状态，供 {@code eN} 反查真定位符——role-name
     * 快照不持有它，避免为没开的功能常驻 20k 元素。</p>
     */
    private record SnapshotPage(String snapshotId, String pageRef, String digest, boolean complete,
                                int total, int totalElements, boolean cappedByLimit,
                                int duplicated, ArrayNode duplicateGroups,
                                ArrayNode elements, ElementDefaults defaults,
                                String textSummary, int textSummaryBytes,
                                boolean textSummaryTruncated, long capturedAtMillis,
                                String refSchema, boolean nlsKeys, boolean includeOcclusion,
                                List<Snapshot.ElementState> indexSource) {
    }

    /**
     * 一个元素的待序列化取值。
     *
     * <p>先收集取值、再按页级默认值决定哪些字段可以省略：默认值必须基于<b>整份快照</b>统计，
     * 否则同一元素翻到不同页会得到不同解释。</p>
     */
    private record ElementDraft(String ref, String role, String name, String text,
                                boolean visible, boolean enabled, int depth,
                                String frame, String context, Boolean occluded, String nlsKey) {
    }

    /**
     * 元素对应的业务 NLS key：先按 name（可访问名）找，找不到再按 text 全文找。
     *
     * <p><b>只认唯一命中</b>（{@link PageNls#uniqueKeyFor}）：{@code Cancel} / {@code Continue}
     * 在业务表里被多个功能各自定义，猜一个等于让生成脚本断言到别的功能。宁可不标。</p>
     *
     * <p>没配业务表时 {@link PageNls#current()} 是空表，这里每个元素多一次空查，
     * 成本可忽略；开启后元素多出 {@code "nls":"key"} 约 20 字节，所以是显式开关而非默认。</p>
     */
    private static String nlsKeyOf(Snapshot.ElementState state) {
        if (!PageNls.current().available()) {
            return null;
        }
        String byName = PageNls.uniqueKeyFor(state.name());
        return byName != null ? byName : PageNls.uniqueKeyFor(state.text());
    }

/**
 * 页级默认值：元素里与默认值相同的字段一律省略，客户端按"缺省即默认"还原。
 *
 * <p>取值规则分两类：</p>
 * <ul>
 *   <li>{@code visible} / {@code enabled} 用语义默认（{@code true}）：可见 / 可用是常态，
 *       缺省即默认，客户端不必读 {@code defaults} 也知道缺了什么；</li>
 *   <li>{@code depth} 取整份快照的众数（树深没有统一语义约定，按页面实际分布取值）；</li>
 *   <li>{@code frame} / {@code context} 在<b>整份快照恒定</b>时把那个常量提到页级声明一次，
 *       否则回落到常规值（{@code "main"} / 空串）——刻意不用众数：众数会让"在弹层里"
 *       这种上下文信息整段消失，客户端反而看不出元素属于哪个容器。</li>
 * </ul>
 *
 * <p>无论哪种情况，被省略的值都能从页级 {@code defaults} 还原——信息不丢，只是换了位置。
 * 默认值必须基于<b>整份快照</b>而不是当前页统计，否则同一元素翻到不同页会得到不同解释。</p>
 */
    private record ElementDefaults(boolean visible, boolean enabled, int depth,
                                   String frame, String context) {

        static ElementDefaults of(List<ElementDraft> drafts) {
            return new ElementDefaults(true, true,
                    intMode(drafts, ElementDraft::depth),
                    constantOr(drafts, ElementDraft::frame, "main"),
                    constantOr(drafts, ElementDraft::context, ""));
        }

        /** 整数众数；打平取先出现的那个（统计顺序 = 快照顺序，结果稳定）。 */
        private static int intMode(List<ElementDraft> drafts, Function<ElementDraft, Integer> getter) {
            Map<Integer, Integer> counts = new LinkedHashMap<>();
            for (ElementDraft draft : drafts) {
                counts.merge(getter.apply(draft), 1, Integer::sum);
            }
            int best = 0;
            int bestCount = 0;
            for (Map.Entry<Integer, Integer> entry : counts.entrySet()) {
                if (entry.getValue() > bestCount) {
                    best = entry.getKey();
                    bestCount = entry.getValue();
                }
            }
            return best;
        }

        /**
         * 整份快照里都相同就返回那个常量；否则返回常规默认。
         *
         * <p>整页恒定时省得最多（每个元素都省一个字段），不恒定时也只多留一个字段。</p>
         */
        private static <T> T constantOr(List<ElementDraft> drafts,
                                        Function<ElementDraft, T> getter, T fallback) {
            if (drafts.isEmpty()) {
                return fallback;
            }
            T first = getter.apply(drafts.get(0));
            for (ElementDraft draft : drafts) {
                if (!Objects.equals(first, getter.apply(draft))) {
                    return fallback;
                }
            }
            return first;
        }

        /** 页级默认值节点：客户端按"缺省即默认"还原元素里被省略的字段。 */
        ObjectNode toNode() {
            ObjectNode node = MAPPER.createObjectNode();
            node.put("visible", visible);
            node.put("enabled", enabled);
            node.put("depth", depth);
            node.put("frame", frame);
            node.put("context", context);
            return node;
        }
    }

    private record TextSummary(String text, int bytes, boolean truncated) {
    }


    /**
     * aria 纯文本摘要：按 UTF-8 字节上限累加，超限即停并显式标记，绝不切出半个 UTF-8 字符。
     * 摘要来自通道的 aria 原文，不进 Snapshot 树，因此不影响 digest / 结构指纹与元素截断边界。
     */
    private static TextSummary textSummary(List<String> lines) {
        StringBuilder summary = new StringBuilder();
        int bytes = 0;
        boolean truncated = false;
        for (String line : lines == null ? List.<String>of() : lines) {
            int lineBytes = line.getBytes(StandardCharsets.UTF_8).length;
            int separator = summary.length() == 0 ? 0 : 1;
            if (bytes + separator + lineBytes > MAX_SNAPSHOT_TEXT_BYTES) {
                truncated = true;
                break;
            }
            if (summary.length() > 0) {
                summary.append('\n');
            }
            summary.append(line);
            bytes += separator + lineBytes;
        }
        return new TextSummary(summary.toString(), bytes, truncated);
    }

    /**
     * 观测层遮挡判定 → 元素索引。按「定位符 canonical」与「role + name + nth」双重键索引：
     * 后者兼容快照 nth=0 不带后缀、观测用 NLS key 生成 canonical 的情况。
     * 观测失败时返回空表 —— occluded 是附加提示，不拖垮快照本身。
     */
    private static Map<String, Boolean> occlusionByRef(PageObservationProvider provider, String pageRef,
                                                       int maxElements) {
        if (provider == null || maxElements == 0) {
            return Map.of();
        }
        try {
            Map<String, Boolean> result = new HashMap<>();
            for (ObservedElement element : provider.observe(pageRef, maxElements).elements()) {
                LocatorSpec locator = element.primaryLocator();
                if (locator == null || element.occluded() == null) {
                    continue;
                }
                result.put(locator.canonical(), element.occluded());
                result.put(roleNameKey(locator.role(), locator.name(), locator.nth()), element.occluded());
            }
            return result;
        } catch (RuntimeException e) {
            return Map.of();
        }
    }

    private static String roleNameKey(String role, String name, int nth) {
        String r = role == null ? "" : role.trim().toLowerCase(Locale.ROOT);
        String n = name == null ? "" : name.trim().toLowerCase(Locale.ROOT);
        return r + '\u0000' + n + '\u0000' + nth;
    }

    private static int nthOf(String ref) {
        int i = ref.lastIndexOf(";nth=");
        if (i < 0) {
            return 0;
        }
        try {
            return Integer.parseInt(ref.substring(i + ";nth=".length()));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** 重复组统一给 ref 补显式 nth（含 nth=0），保证每个 ref 单独命中一个节点。 */
    private static String repeatedRef(Snapshot.ElementState state, Integer sameNameCount) {
        String ref = state.ref();
        if (sameNameCount == null || sameNameCount <= 1 || ref.contains(";nth=")) {
            return ref;
        }
        // 快照采集只在 nth>0 时写入 ;nth=N，缺这一段即第 0 个；不解析 ref 也能确定索引。
        return ref + ";nth=0";
    }

    /** 分组键（role + 可访问名，去首尾空白 + 小写）；无名称元素不参与重复统计。 */
    private static String identityKey(Snapshot.ElementState state) {
        String name = state.name();
        if (name == null || name.isBlank()) {
            return null;
        }
        String role = state.role() == null ? "" : state.role().trim().toLowerCase(Locale.ROOT);
        return role + '\u0000' + name.trim().toLowerCase(Locale.ROOT);
    }

    /** 从快照树还原祖先链，供助手区分页面按钮与遮罩/对话框里的同名按钮。 */
    private static void collectContexts(List<Snapshot.ElementState> nodes, List<String> ancestors,
                                        Map<Snapshot.ElementState, String> contexts) {
        for (Snapshot.ElementState node : nodes) {
            contexts.put(node, truncate(String.join(" > ", ancestors), MAX_CONTEXT_CHARS));
            List<String> chain = new ArrayList<>(ancestors);
            String role = node.role() == null ? "" : node.role();
            String name = node.name() == null ? "" : node.name().trim();
            chain.add(name.isEmpty() ? role : role + " \"" + truncate(name, 40) + "\"");
            if (chain.size() > MAX_CONTEXT_DEPTH) {
                chain = chain.subList(chain.size() - MAX_CONTEXT_DEPTH, chain.size());
            }
            collectContexts(node.children(), chain, contexts);
        }
    }

    /**
     * 定位探测：默认按业务文案做语义定位；{@code by=css|xpath} 时改为结构探测。
     *
     * <p>结构分支是为"role 定位不到"的元素准备的（无 role 的 div、表格行、只靠属性可辨的控件）：
     * 模型先用它确认选择器命中几个、分别是哪个，再决定 {@code ;nth=<i>} 还是继续收窄。
     * 该分支只读，不产生任何动作。</p>
     */
    private Result locateElement(JsonNode args) {
        String by = optional(args, "by");
        String mode = by == null || by.isBlank() ? "text" : by.trim().toLowerCase(Locale.ROOT);
        if ("css".equals(mode) || "xpath".equals(mode)) {
            return locateByStructure(args, mode);
        }
        if (!"text".equals(mode)) {
            throw new IllegalArgumentException("by must be one of text, css, xpath; got '" + by + "'");
        }
        String text = required(args, "text", MAX_TARGET_CHARS);
        Set<String> roles = parseRoles(optional(args, "roles"));
        PageObservation page = currentObservation();
        try {
            SemanticMatch match = new SemanticElementResolver().resolve(page, text, roles);
            ObjectNode payload = MAPPER.createObjectNode();
            payload.put("found", true);
            payload.put("role", match.element().role());
            payload.put("name", match.element().name());
            payload.put("text", truncate(match.element().text(), MAX_TEXT_CHARS));
            payload.put("score", match.score());
            payload.put("locator", match.locator().canonical());
            payload.set("candidates", candidateNodes(match.candidates()));
            return Result.ok(payload.toString());
        } catch (SemanticElementException e) {
            ObjectNode payload = MAPPER.createObjectNode();
            payload.put("found", false);
            payload.put("reason", truncate(AuditRedactor.text(e.getMessage()), MAX_TEXT_CHARS));
            payload.set("candidates", candidateNodes(e.candidates()));
            return Result.ok(payload.toString());
        }
    }

    /**
     * 结构探测：{@code by=css|xpath} + {@code selector} → 命中数 + 前若干个候选摘要。
     *
     * <p>与动作前的预检共用 {@link BrowserCommandChannel#count} / {@link BrowserCommandChannel#matches}，
     * 因此"探测到的命中数"与"动作会不会因多命中失败"永远是同一个口径——这正是探测的意义。</p>
     */
    private Result locateByStructure(JsonNode args, String mode) {
        String selector = required(args, "selector", MAX_TARGET_CHARS);
        LocatorSpec spec = "css".equals(mode) ? LocatorSpec.css(selector) : LocatorSpec.xpath(selector);
        BrowserCommandChannel channel = requireChannel();
        ObjectNode payload = MAPPER.createObjectNode();
        payload.put("by", mode);
        payload.put("locator", spec.canonical());
        int hits;
        try {
            hits = channel.count(spec);
        } catch (RuntimeException e) {
            payload.put("found", false);
            payload.put("reason", truncate(describe(e), MAX_TEXT_CHARS));
            return Result.ok(payload.toString());
        }
        if (hits < 0) {
            payload.put("found", false);
            payload.put("reason", McpNls.t("mcp.err.countUnsupported"));
            return Result.ok(payload.toString());
        }
        payload.put("found", hits > 0);
        payload.put("hits", hits);
        if (hits > 0) {
            ArrayNode candidates = payload.putArray("candidates");
            ArrayNode details = payload.putArray("candidateDetails");
            try {
                appendMatchCandidates(candidates, details,
                        channel.matchCandidates(spec, MAX_LOCATE_CANDIDATES));
            } catch (RuntimeException ignored) {
                //  候选只是诊断信息，取不到就只报数量；但必须留痕，不能静默吞异常。
                McpProtocol.diagWarn("locate candidates unavailable (continuing)");
            }
        }
        if (hits == 0) {
            payload.put("reason", McpNls.t("mcp.err.locateNoMatch"));
        } else if (hits > 1) {
            payload.put("reason", McpNls.t("mcp.err.locateAmbiguous",
                    Map.of("hits", String.valueOf(hits), "last", String.valueOf(hits - 1))));
        }
        return Result.ok(payload.toString());
    }

    /**
     * 动作前的歧义预检：只拦"已经命中多个"，不拦"此刻 0 个"。
     *
     * <p>0 命中必须放行——动作自带自动等待，元素可能只是还没渲染；在这里判失败会把 SPA 的正常
     * 渲染窗口全变成假失败。命中多个则无解：越早失败越省事，动作阶段失败还要白等一个 timeout，
     * 且 Playwright 的 strict 文案里没有候选。</p>
     *
     * <p>通道不支持计数（{@code count < 0}）或探针本身异常时一律放行：预检是增强，
     * 不能成为新的失败来源。</p>
     */
    private Result rejectAmbiguousTarget(BrowserCommandChannel channel, Command.ActionType action,
                                         LocatorSpec locator) {
        if (locator == null || locator.hasNth() || !NEEDS_UNIQUE_TARGET.contains(action)) {
            return null;
        }
        int hits;
        try {
            hits = channel.count(locator);
        } catch (RuntimeException probeFailure) {
            return null;
        }
        if (hits <= 1) {
            return null;
        }
        ObjectNode payload = MAPPER.createObjectNode();
        payload.put("success", false);
        payload.put("action", action.name());
        payload.put("locator", locator.canonical());
        payload.put("hits", hits);
        payload.put("reason", McpNls.t("mcp.err.targetAmbiguous",
                Map.of("hits", String.valueOf(hits), "last", String.valueOf(hits - 1))));
        ArrayNode candidates = payload.putArray("candidates");
        ArrayNode details = payload.putArray("candidateDetails");
        try {
            appendMatchCandidates(candidates, details,
                    channel.matchCandidates(locator, MAX_AMBIGUOUS_CANDIDATES));
        } catch (RuntimeException ignored) {
            //  候选只是诊断信息：拿不到就只报数量，不把预检变成另一种失败；留痕但不外泄异常内容。
            McpProtocol.diagWarn("ambiguous candidates unavailable (continuing)");
        }
        return new Result(payload.toString(), true, null);
    }

    /**
     * 设置“下一个 JavaScript 对话框”的处置策略。
     *
     * <p>只接受布尔值，且一次性生效：对话框会阻塞页面线程，必须在监听器里立即
     * accept/dismiss；一次性策略避免一次 accept 之后所有对话框都被默认接受。</p>
     */
    private Result handleDialog(JsonNode args) {
        JsonNode raw = args == null ? null : args.get("accept");
        if (raw == null || !raw.isBoolean()) {
            throw new IllegalArgumentException("accept is required and must be a boolean");
        }
        BrowserCommandChannel channel = requireChannel();
        CommandResult result = channel.setNextDialogPolicy(raw.booleanValue());
        ObjectNode payload = MAPPER.createObjectNode();
        payload.put("success", result.success());
        payload.put("message", truncate(result.message(), MAX_TEXT_CHARS));
        payload.put("nextDialog", raw.booleanValue() ? "accept" : "dismiss");
        mergeResultDetails(payload, result);
        return new Result(payload.toString(), !result.success(), null);
    }

    /**
     * 点击必填 target 并在同一次调用内等待下载落盘；等待上限由通道收敛，返回值只暴露
     * 建议文件名、落盘路径、字节数与 URL，不暴露页面可控的任意路径。
     */
    private Result waitForDownload(JsonNode args) {
        int timeoutMs = optionalInt(args, "timeoutMs", 0);
        if (timeoutMs < 0 || timeoutMs > ActionTypePolicy.MAX_TIMEOUT_MS) {
            throw new IllegalArgumentException("timeoutMs must be between 0 and "
                    + ActionTypePolicy.MAX_TIMEOUT_MS);
        }
        LocatorSpec locator = resolveTarget(required(args, "target", MAX_TARGET_CHARS));
        BrowserCommandChannel channel = requireChannel();
        CommandResult result = channel.clickAndWaitDownload(locator, timeoutMs);
        ObjectNode payload = MAPPER.createObjectNode();
        payload.put("success", result.success());
        payload.put("message", truncate(result.message(), MAX_TEXT_CHARS));
        mergeResultDetails(payload, result);
        return new Result(payload.toString(), !result.success(), null);
    }

    /**
     * 受控动作：动作集合与执行层 {@link Command.ActionType} 同源；动作后默认等待稳定并回带变化。
     *
     * <p>返回值同时保留旧字段（success/action/locator/message/snapshotDigest）与新增的
     * {@code snapshot}/{@code delta}：老客户端按旧字段读不受影响，新客户端一轮就能拿到后态。</p>
     */
    private Result performAction(JsonNode args) {
        Command.ActionType action = parseAction(required(args, "action", 64));
        String rawTarget = optional(args, "target");
        String value = optional(args, "value");
        String url = optional(args, "url");
        int timeout = optionalInt(args, "timeout", 0);
        if (timeout != 0 && (timeout < 1 || timeout > ActionTypePolicy.MAX_TIMEOUT_MS)) {
            throw new IllegalArgumentException("timeout must be between 1 and "
                    + ActionTypePolicy.MAX_TIMEOUT_MS);
        }
        int settleMs = optionalBoundedInt(args, "settleMs", 0,
                McpBoundaries.MAX_SETTLE_MS, DEFAULT_SETTLE_MS.get(action));
        boolean includeSnapshot = optionalBoolean(args, "includeSnapshot", true);
        int maxElements = optionalInt(args, "maxElements", DEFAULT_SNAPSHOT_ELEMENTS);
        if (maxElements < 1 || maxElements > MAX_SNAPSHOT_ELEMENTS) {
            throw new IllegalArgumentException(
                    "maxElements must be between 1 and " + MAX_SNAPSHOT_ELEMENTS
                            + " (default " + DEFAULT_SNAPSHOT_ELEMENTS + ")");
        }

        LocatorSpec locator = null;
        if (action == Command.ActionType.NAVIGATE || action == Command.ActionType.SWITCH_TO_POPUP) {
            if (rawTarget != null && !rawTarget.isBlank()) {
                throw new IllegalArgumentException("target is not used by " + action);
            }
        } else if (action == Command.ActionType.WAIT) {
            if (rawTarget != null && !rawTarget.isBlank()) {
                locator = resolveTarget(required(args, "target", MAX_TARGET_CHARS));
            }
        } else {
            locator = resolveTarget(required(args, "target", MAX_TARGET_CHARS));
        }

        Map<String, String> params = new LinkedHashMap<>();
        if (action == Command.ActionType.NAVIGATE) {
            url = required(args, "url", MAX_URL_CHARS);
            Result blocked = rejectOutboundUrl(url, McpToolCatalog.PERFORM_ACTION);
            if (blocked != null) {
                return blocked;
            }
            //  与 open_page 同一条 fail-closed 护栏：站内跳转也不得逃逸靶场。
            try {
                requireChannel().validateTarget(url);
            } catch (RuntimeException e) {
                ObjectNode refusal = MAPPER.createObjectNode();
                refusal.put("success", false);
                refusal.put("action", action.name());
                refusal.put("url", url);
                refusal.put("reason", truncate(describe(e), MAX_TEXT_CHARS));
                return Result.failed(refusal.toString());
            }
            params.put("url", url);
        } else if (url != null && !url.isBlank()) {
            throw new IllegalArgumentException("url is only valid for NAVIGATE");
        }

        switch (action) {
            case FILL, SELECT -> {
                String writeValue = requireValue(action.name(), value);
                params.put(action == Command.ActionType.FILL ? "value" : "option", writeValue);
            }
            case ASSERT_TEXT -> params.put("text", resolveExpectedText(requireValue(action.name(), value)));
            default -> {
                //  其余动作不需要 value；忽略多余输入，避免老客户端传空串导致误判。
            }
        }
        if (timeout > 0) {
            params.put("timeoutMs", String.valueOf(timeout));
        }

        BrowserCommandChannel channel = requireChannel();
        //  先验后点：命中多于一个且定位符没声明 nth 时，动作注定在 strict 判定处失败。
        //  在这里拦下，模型拿到的是"命中 3 个，候选是谁，要么加 nth 要么收窄选择器"，
        //  而不是 Playwright 那句不带候选的 strict mode violation。
        Result ambiguous = rejectAmbiguousTarget(channel, action, locator);
        if (ambiguous != null) {
            return ambiguous;
        }
        Snapshot before = includeSnapshot ? channel.snapshot() : null;
        CommandResult result = channel.execute(new Command(action, locator, params));
        // 动作可能改了 DOM：旧分页版本立即失效，避免后续页返回上一版的元素
        snapshotPage = null;
        if (result.success()) {
            try {
                //  显式 0 也调用一次：no-op 通道立即返回，且回执里的 settleMs 与实际调用一致
                channel.settle(settleMs);
            } catch (RuntimeException ignored) {
                // settle 是稳定性增强，不把等待异常冒充动作失败；留痕但不外泄异常内容。
                McpProtocol.diagWarn("settle unavailable (continuing)");
            }
            if (action == Command.ActionType.NAVIGATE || action == Command.ActionType.SWITCH_TO_POPUP) {
                //  页面已换，上一页的 WebMCP 名单不能再作为调用白名单；必须重新列举。
                resetWebMcpListing();
                //  换页/导航后观测源必须跟着换：否则 locate_element 还在读上一张页面（popup 一关就报
                //  Target closed），回执里的 URL 也停在切页之前。
                try {
                    observation = host.observationProvider();
                    String live = channel.currentUrl();
                    if (live != null && !live.isBlank()) {
                        Result observedBlocked = rejectObservedUrl(
                                live, McpToolCatalog.PERFORM_ACTION, action.name());
                        if (observedBlocked != null) {
                            cancelCurrentSession();
                            return observedBlocked;
                        }
                        currentUrl = live;
                    }
                } catch (RuntimeException e) {
                    //  宿主不提供观测（测试桩）或页面已关闭：保留原观测源，不在这里把定位能力打掉。
                    McpProtocol.diagWarn("observation refresh after page switch failed (continuing)");
                }
            }
        }

        ObjectNode payload = MAPPER.createObjectNode();
        payload.put("success", result.success());
        payload.put("action", action.name());
        payload.put("locator", locator == null ? "" : locator.canonical());
        if (url != null && !url.isBlank()) {
            payload.put("url", url);
        }
        payload.put("message", truncate(result.message(), MAX_TEXT_CHARS));
        if (result.snapshotDigest() != null) {
            payload.put("snapshotDigest", result.snapshotDigest());
        }
        //  ASSERT_TEXT 等断言失败的结构化明细（expected/actual）直接进载荷，不靠解析文案。
        mergeResultDetails(payload, result);
        if (includeSnapshot) {
            Snapshot after = channel.snapshot();
            if (before != null && after != null) {
                payload.set("delta", deltaNode(before, after));
            }
            //  通道拿不到后态快照时跳过快照载荷：动作已成功，不为了附加诊断把成功改成失败。
            if (after != null) {
                //  沿用客户端上一个快照的 ref 形态与 NLS 口径：固定成 role-name 会让要 index 的
                //  客户端拿到一批它认不了的 eN，还会在下次调用时被要求"改用 index"。
                SnapshotPage page = capture(channel, after, lastRefFormat, lastNlsKeys,
                        lastIncludeOcclusion);
                payload.set("snapshot", pageNode(page, 0, maxElements));
                //  后态快照就是这个版本的有效观测：写回缓存，回执里的 ref / snapshotId 才真能用，
                //  否则客户端必须再发一次 snapshot 才能继续动作，白付一次全量观测。
                snapshotPage = page;
            }
            payload.put("settleMs", settleMs);
        }
        return new Result(payload.toString(), !result.success(), null);
    }

    private static Command.ActionType parseAction(String raw) {
        String normalized = raw.toUpperCase(Locale.ROOT);
        for (Command.ActionType candidate : Command.ActionType.values()) {
            if (candidate.name().equals(normalized)) {
                return candidate;
            }
        }
        String allowed = String.join(", ",
                java.util.Arrays.stream(Command.ActionType.values())
                        .map(Command.ActionType::name).toList());
        throw new IllegalArgumentException("unsupported action: " + normalized + " (allowed: " + allowed + ")");
    }

    /** ASSERT_TEXT 的期望值既接受字面文案，也接受 NLS key（解析为当前页面语言）。 */
    private static String resolveExpectedText(String value) {
        PageNls.Entry entry = PageNls.lookup(value);
        if (entry != null) {
            String localized = entry.visible(PageNls.language());
            if (localized != null && !localized.isBlank()) {
                return localized;
            }
        }
        return value;
    }

    /** 带上下界的可选整数：越界属于参数错误，不静默回落到默认值。 */
    private static int optionalBoundedInt(JsonNode args, String name, int min, int max, int fallback) {
        int value = optionalInt(args, name, fallback);
        if (value < min || value > max) {
            throw new IllegalArgumentException(name + " must be between " + min + " and " + max);
        }
        return value;
    }

    /**
     * 前后态差异：ref 稳定键按 canonical 串 + 重复序号构造，避免同名同 role 的元素互相覆盖。
     * appeared/disappeared/changed 的条数按全量统计，列表受 MAX_DELTA_REFS 约束并显式声明截断。
     */
    private static ObjectNode deltaNode(Snapshot before, Snapshot after) {
        Map<String, Snapshot.ElementState> oldByRef = indexElements(before);
        Map<String, Snapshot.ElementState> newByRef = indexElements(after);
        ArrayNode appeared = MAPPER.createArrayNode();
        ArrayNode disappeared = MAPPER.createArrayNode();
        ArrayNode changed = MAPPER.createArrayNode();
        int appearedCount = 0;
        int disappearedCount = 0;
        int changedCount = 0;
        for (Map.Entry<String, Snapshot.ElementState> entry : newByRef.entrySet()) {
            String ref = entry.getKey();
            Snapshot.ElementState previous = oldByRef.get(ref);
            if (previous == null) {
                appearedCount++;
                if (appeared.size() < MAX_DELTA_REFS) {
                    appeared.add(ref);
                }
                continue;
            }
            ArrayNode fields = changedFields(previous, entry.getValue());
            if (fields.size() > 0) {
                changedCount++;
                if (changed.size() < MAX_DELTA_REFS) {
                    ObjectNode node = MAPPER.createObjectNode();
                    node.put("ref", ref);
                    node.set("fields", fields);
                    changed.add(node);
                }
            }
        }
        for (String ref : oldByRef.keySet()) {
            if (!newByRef.containsKey(ref)) {
                disappearedCount++;
                if (disappeared.size() < MAX_DELTA_REFS) {
                    disappeared.add(ref);
                }
            }
        }
        ObjectNode delta = MAPPER.createObjectNode();
        delta.put("appearedCount", appearedCount);
        delta.put("disappearedCount", disappearedCount);
        delta.put("changedCount", changedCount);
        delta.put("truncated", appearedCount > appeared.size()
                || disappearedCount > disappeared.size() || changedCount > changed.size());
        delta.set("appeared", appeared);
        delta.set("disappeared", disappeared);
        delta.set("changed", changed);
        return delta;
    }

    private static Map<String, Snapshot.ElementState> indexElements(Snapshot snapshot) {
        Map<String, Snapshot.ElementState> result = new LinkedHashMap<>();
        Map<String, Integer> seen = new HashMap<>();
        for (Snapshot.ElementState element : snapshot == null ? List.<Snapshot.ElementState>of()
                : snapshot.elements()) {
            String base = element.ref() == null || element.ref().isBlank()
                    ? roleNameKey(element.role(), element.name(), 0) : element.ref();
            int occurrence = seen.merge(base, 1, Integer::sum);
            result.put(occurrence == 1 ? base : base + ";nth=" + (occurrence - 1), element);
        }
        return result;
    }

    private static ArrayNode changedFields(Snapshot.ElementState before, Snapshot.ElementState after) {
        ArrayNode fields = MAPPER.createArrayNode();
        if (!Objects.equals(before.role(), after.role())) {
            fields.add("role");
        }
        if (!Objects.equals(before.name(), after.name())) {
            fields.add("name");
        }
        if (!Objects.equals(before.text(), after.text())) {
            fields.add("text");
        }
        if (before.visible() != after.visible()) {
            fields.add("visible");
        }
        if (before.enabled() != after.enabled()) {
            fields.add("enabled");
        }
        return fields;
    }

    private Result fillConfiguredPassword(JsonNode args) {
        if (secretProvider == null) {
            return Result.failed("business SecretProvider is not configured");
        }
        String secretRef = required(args, "secretRef", MAX_TARGET_CHARS);
        String target = required(args, "target", MAX_TARGET_CHARS);

        BrowserCommandChannel activeChannel = requireChannel();
        LocatorSpec locator = resolveTarget(target);
        try {
            CommandResult result = activeChannel.fillSecret(locator, () -> secretProvider.resolve(secretRef));
            snapshotPage = null;
            ObjectNode payload = MAPPER.createObjectNode();
            payload.put("success", result.success());
            payload.put("action", "FILL_CONFIGURED_PASSWORD");
            payload.put("locator", locator.canonical());
            if (!result.success()) {
                payload.put("message", "configured password fill failed; secret value omitted");
            }
            return new Result(payload.toString(), !result.success(), null);
        } catch (RuntimeException e) {
            McpProtocol.diagWarn("configured password fill failed: " + e.getClass().getName()
                    + ": " + AuditRedactor.text(String.valueOf(e.getMessage())));
            return Result.failed("configured password fill failed; secret value omitted");
        }
    }

    /** 排障工具：截图走 image content block，文本摘要在这里统一脱敏，避免页面把敏感串带进上下文。 */
    private Result pageDiagnostics(JsonNode args) {
        boolean includeScreenshot = optionalBoolean(args, "includeScreenshot", false);
        boolean fullPage = optionalBoolean(args, "fullPage", false);
        int consoleLimit = optionalBoundedInt(args, "maxConsoleErrors", 0,
                McpBoundaries.MAX_DIAGNOSTIC_EVENTS, 20);
        int requestLimit = optionalBoundedInt(args, "maxFailedRequests", 0,
                McpBoundaries.MAX_DIAGNOSTIC_EVENTS, 20);
        PageDiagnostics diagnostics = requireChannel().diagnostics(
                consoleLimit, requestLimit, includeScreenshot, fullPage);
        ObjectNode payload = MAPPER.createObjectNode();
        payload.put("url", truncate(AuditRedactor.text(diagnostics.url()), MAX_TEXT_CHARS));
        payload.put("title", truncate(AuditRedactor.text(diagnostics.title()), MAX_TEXT_CHARS));
        payload.put("fullPage", fullPage);
        //  即使通道误带了图片，也只有显式 opt-in 才允许出域：图片不经过文本脱敏。
        boolean screenshotIncluded = includeScreenshot && diagnostics.screenshotBase64() != null;
        payload.put("screenshotIncluded", screenshotIncluded);
        if (includeScreenshot && diagnostics.screenshotReason() != null
                && !diagnostics.screenshotReason().isBlank()) {
            //  screenshotReason 来自页面/宿主文本，与 url/title/consoleErrors 一样走统一脱敏入口。
            payload.put("screenshotReason",
                    truncate(AuditRedactor.text(diagnostics.screenshotReason()), MAX_TEXT_CHARS));
        }
        payload.put("truncated", diagnostics.truncated());
        payload.set("consoleErrors", redactedLines(diagnostics.consoleErrors()));
        payload.set("failedRequests", redactedLines(diagnostics.failedRequests()));
        if (screenshotIncluded) {
            return Result.withImage(payload.toString(), diagnostics.screenshotBase64());
        }
        return Result.ok(payload.toString());
    }

    private static ArrayNode redactedLines(List<String> lines) {
        ArrayNode nodes = MAPPER.createArrayNode();
        for (String line : lines == null ? List.<String>of() : lines) {
            nodes.add(truncate(AuditRedactor.text(line), MAX_TEXT_CHARS));
        }
        return nodes;
    }

    private Result closePage() {
        if (channel == null) {
            return Result.ok("{\"closed\":false,\"reason\":\"no page open\"}");
        }
        try {
            host.close(channel);
        } finally {
            channel = null;
            observation = null;
            currentUrl = null;
            snapshotPage = null;
            resetWebMcpListing();
        }
        return Result.ok("{\"closed\":true}");
    }

    /**
     * 为治理层补充 WebMCP 的目标身份（只展示、不进指纹）。
     *
     * <p>审批人需要看到这次调用落在哪个 frame 的哪个页面上；下划线前缀与
     * {@code _argumentSummary} 一样不参与请求指纹。</p>
     */
    public Map<String, String> governanceAttributes(String tool, JsonNode arguments) {
        String identity = webMcpImplementationDigest(tool, arguments);
        return identity.isEmpty() ? Map.of() : Map.of("_webMcpImplementation", identity);
    }

    /**
     * 为治理层补充 WebMCP 的实现身份指纹。
     *
     * <p>身份取 {@code frame + 工具名 + 未截断 frameUrl 摘要}，不含页面自述的 description/schema/hints：
     * 后者是<b>不可信内容</b>，参与治理会让页面自己影响放行口径；frame 与 URL 才是调用会落到
     * 哪段页面代码的实现身份。</p>
     */
    public Map<String, String> governanceDigests(String tool, JsonNode arguments) {
        String identity = webMcpImplementationDigest(tool, arguments);
        return identity.isEmpty() ? Map.of() : Map.of("webMcpImplementation", identity);
    }

    private String webMcpImplementationDigest(String tool, JsonNode arguments) {
        if (!McpToolCatalog.CALL_WEBMCP_TOOL.equals(tool) || arguments == null
                || !arguments.isObject()) {
            return "";
        }
        String name = optional(arguments, "tool");
        if (name == null || name.isBlank()) {
            return "";
        }
        String frame;
        try {
            frame = requestedFrame(arguments);
        } catch (IllegalArgumentException e) {
            //  非法 frame 会在工具执行前被参数校验拒绝；这里不给它一个可批准的伪身份。
            return "";
        }
        if (frame == null) {
            List<String> frames = webMcpFramesByName.getOrDefault(name, List.of());
            if (frames.size() != 1) {
                return "";
            }
            frame = frames.get(0);
        }
        WebMcpTool listed = webMcpListing.get(WebMcpTool.callKey(frame, name));
        return listed == null ? "" : implementationId(listed);
    }

    /** WebMCP 调用目标的实现身份：页面描述变化不改变它，frame 实例/URL 变化会改变它。 */
    static String implementationId(WebMcpTool tool) {
        //  用未截断 URL 的摘要，避免长 URL 尾部差异被展示截断吞掉后仍被当成同一实现。
        //  frameIdentity 绑定物理 frame 实例：同 URL 的不同 frame（或顺序重排后的旧 ref）
        //  不得共用同一实现身份，从而无法复用旧审批/白名单。
        String canonical = tool.callKey() + '\n' + tool.frameUrlDigest()
                + '\n' + (tool.frameIdentity() == null ? "" : tool.frameIdentity());
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256")
                    .digest(canonical.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required by the WebMCP boundary", e);
        }
    }

    /**
     * 列出页面注册的 WebMCP 工具，并把结果固定为下一步调用的白名单。
     *
     * <p>通道报告不支持时返回 {@code isError=true} 的结构化失败（{@code supported=false} + 原因）：
     * "浏览器没开 WebMCP"与"页面没有注册工具"必须能被区分，不能被压成同一个空列表。
     * 名单以 {@code frame + 名称} 为键：同名工具分布在多个 frame 时仍可区分。</p>
     */
    private Result listWebMcpTools() {
        BrowserCommandChannel channel = requireChannel();
        WebMcpListing listing = channel.webMcpTools(WebMcpLimits.DEFAULT_LIST_TIMEOUT_MS);
        webMcpListed = true;
        if (!listing.supported()) {
            webMcpListing = Map.of();
            webMcpFramesByName = Map.of();
            webMcpUnavailableReason = listing.reason();
            ObjectNode payload = MAPPER.createObjectNode();
            payload.put("supported", false);
            payload.put("reason", listing.reason());
            payload.put("count", 0);
            payload.set("tools", MAPPER.createArrayNode());
            return Result.failed(payload.toString());
        }
        Map<String, WebMcpTool> index = new LinkedHashMap<>();
        ArrayNode tools = MAPPER.createArrayNode();
        for (WebMcpTool tool : listing.tools()) {
            index.putIfAbsent(tool.callKey(), tool);
            tools.add(webMcpToolNode(tool));
        }
        webMcpListing = Map.copyOf(index);
        webMcpFramesByName = framesByName(index.values());
        webMcpUnavailableReason = null;
        ObjectNode payload = MAPPER.createObjectNode();
        payload.put("supported", true);
        payload.put("count", index.size());
        payload.put("truncated", listing.truncated());
        payload.put("frames", listing.frames());
        payload.put("framesScanned", listing.framesScanned());
        payload.put("framesFailed", listing.framesFailed());
        payload.put("trusted", false);
        payload.put("source", "page");
        payload.set("tools", tools);
        return Result.ok(payload.toString());
    }

    /**
     * 调用最近一次列出过的 WebMCP 工具。
     *
     * <p>fail-closed 门禁：未列举过 → 拒绝；{@code frame + 名称} 不在名单 → 拒绝；同名跨 frame
     * 未点名 frame → 歧义拒绝（给出候选 frame）；输入不是 JSON 对象 → 参数错误 <b>且不触达浏览器</b>。</p>
     *
     * <p><b>调用前重新校验注册态</b>：名单是列举那一刻的快照，页面可能已注销工具或 frame 已重建。
     * 因此执行前重新列举一次，目标必须仍在同一 frame 且实现身份（frame + 名称 + 未截断 URL 摘要）未变；
     * 否则驱逐该条并拒绝，要求重新列举——不靠匹配 Playwright 的错误文案猜"是不是注销了"。</p>
     */
    private Result callWebMcpTool(JsonNode args) {
        String tool = required(args, "tool", WebMcpLimits.MAX_NAME_CHARS);
        String requestedFrame = requestedFrame(args);
        if (webMcpUnavailableReason != null) {
            return Result.failed(webMcpRefusal(
                    "WebMCP is unavailable on this page: " + webMcpUnavailableReason));
        }
        if (!webMcpListed) {
            return Result.failed(webMcpRefusal(
                    "call list_webmcp_tools first: WebMCP calls are restricted to the latest listing"));
        }

        String frame;
        if (requestedFrame != null) {
            if (!webMcpListing.containsKey(WebMcpTool.callKey(requestedFrame, tool))) {
                return Result.failed(webMcpRefusal("tool '" + tool
                        + "' is not in the latest list_webmcp_tools result for frame '"
                        + requestedFrame + "'"));
            }
            frame = requestedFrame;
        } else {
            List<String> frames = webMcpFramesByName.getOrDefault(tool, List.of());
            if (frames.isEmpty()) {
                return Result.failed(webMcpRefusal(
                        "tool '" + tool + "' is not in the latest list_webmcp_tools result"));
            }
            if (frames.size() > 1) {
                ObjectNode payload = webMcpRefusalNode("tool '" + tool + "' is registered in multiple frames "
                        + frames + "; call it again with frame set to one of them");
                payload.put("ambiguous", true);
                ArrayNode framesNode = payload.putArray("frames");
                frames.forEach(framesNode::add);
                return Result.failed(payload.toString());
            }
            frame = frames.get(0);
        }

        WebMcpTool listed = webMcpListing.get(WebMcpTool.callKey(frame, tool));
        WebMcpListing fresh = requireChannel().webMcpTools(WebMcpLimits.DEFAULT_LIST_TIMEOUT_MS);
        if (!fresh.supported()) {
            return Result.failed(webMcpRefusal("WebMCP became unavailable: " + fresh.reason()));
        }
        WebMcpTool current = findByCallKey(fresh.tools(), frame, tool);
        if (current == null) {
            evictWebMcpTool(frame, tool);
            return Result.failed(webMcpRefusal("tool '" + tool + "' is no longer registered in frame '"
                    + frame + "'; call list_webmcp_tools again"));
        }
        if (listed != null && !implementationId(listed).equals(implementationId(current))) {
            evictWebMcpTool(frame, tool);
            return Result.failed(webMcpRefusal("tool '" + tool + "' in frame '" + frame
                    + "' identity changed; call list_webmcp_tools again"));
        }

        Map<String, Object> input = parseWebMcpInput(optional(args, "inputJson"));
        WebMcpCallResult outcome = requireChannel().callWebMcpTool(
                frame, tool, input, WebMcpLimits.DEFAULT_CALL_TIMEOUT_MS);
        snapshotPage = null;
        ObjectNode payload = MAPPER.createObjectNode();
        payload.put("tool", tool);
        payload.put("frame", frame);
        payload.put("listed", true);
        payload.put("isError", outcome.isError());
        payload.put("result", outcome.text());
        payload.put("resultTruncated", outcome.truncated());
        payload.put("trusted", false);
        payload.put("source", "page");
        return new Result(payload.toString(), outcome.isError(), null);
    }

    /** 可选 frame 参数：空白视作未指定；超长属于参数错误。 */
    private static String requestedFrame(JsonNode args) {
        String frame = optional(args, "frame");
        if (frame == null || frame.isBlank()) {
            return null;
        }
        String trimmed = frame.trim();
        if (trimmed.length() > WebMcpLimits.MAX_FRAME_REF_CHARS) {
            throw new IllegalArgumentException(
                    "frame exceeds " + WebMcpLimits.MAX_FRAME_REF_CHARS + " characters");
        }
        return trimmed;
    }

    /** 在给定列表里按 {@code frame + 名称} 精确匹配。 */
    private static WebMcpTool findByCallKey(List<WebMcpTool> tools, String frame, String name) {
        String key = WebMcpTool.callKey(frame, name);
        for (WebMcpTool tool : tools) {
            if (tool.callKey().equals(key)) {
                return tool;
            }
        }
        return null;
    }

    /** 工具名 → 注册它的 frame 列表（顺序稳定，便于歧义提示）。 */
    private static Map<String, List<String>> framesByName(Collection<WebMcpTool> tools) {
        Map<String, LinkedHashSet<String>> byName = new LinkedHashMap<>();
        for (WebMcpTool tool : tools) {
            byName.computeIfAbsent(tool.name(), key -> new LinkedHashSet<>()).add(tool.frame());
        }
        Map<String, List<String>> result = new LinkedHashMap<>();
        byName.forEach((name, frames) -> result.put(name, List.copyOf(frames)));
        return Map.copyOf(result);
    }

    /** 注销/身份变化后把该条从名单里驱逐：后续调用必须重新列举，不能继续用陈旧快照。 */
    private void evictWebMcpTool(String frame, String tool) {
        Map<String, WebMcpTool> next = new LinkedHashMap<>(webMcpListing);
        next.remove(WebMcpTool.callKey(frame, tool));
        webMcpListing = Map.copyOf(next);
        webMcpFramesByName = framesByName(next.values());
    }

    /** 页面工具元数据节点：页面自述字段一律带 {@code page*Hint} 前缀并标注不可信。 */
    private static ObjectNode webMcpToolNode(WebMcpTool tool) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("name", tool.name());
        node.put("frame", tool.frame());
        node.put("frameUrl", tool.frameUrl());
        node.put("description", tool.description());
        node.put("inputSchema", tool.inputSchemaJson());
        if (tool.inputSchemaTruncated()) {
            node.put("inputSchemaTruncated", true);
        }
        WebMcpToolHints hints = tool.hints();
        putHint(node, "pageReadOnlyHint", hints.readOnly());
        putHint(node, "pageUntrustedContentHint", hints.untrustedContent());
        putHint(node, "pageConsequentialHint", hints.consequential());
        node.put("trusted", false);
        return node;
    }

    /** 未声明的提示不输出字段：不能把"页面没说"伪造成 false。 */
    private static void putHint(ObjectNode node, String field, Boolean value) {
        if (value != null) {
            node.put(field, value);
        }
    }

    private static String webMcpRefusal(String reason) {
        return webMcpRefusalNode(reason).toString();
    }

    private static ObjectNode webMcpRefusalNode(String reason) {
        ObjectNode payload = MAPPER.createObjectNode();
        payload.put("listed", false);
        payload.put("reason", reason);
        payload.put("trusted", false);
        payload.put("source", "page");
        return payload;
    }

    /** inputJson → 有界 Map；非法 JSON / 非对象 / 超长一律参数错误（不进入浏览器）。 */
    private static Map<String, Object> parseWebMcpInput(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        if (json.length() > WebMcpLimits.MAX_INPUT_CHARS) {
            throw new IllegalArgumentException(
                    "inputJson exceeds " + WebMcpLimits.MAX_INPUT_CHARS + " characters");
        }
        JsonNode node;
        try {
            node = MAPPER.readTree(json);
        } catch (IOException e) {
            throw new IllegalArgumentException("inputJson is not valid JSON");
        }
        if (node == null || !node.isObject()) {
            throw new IllegalArgumentException("inputJson must be a JSON object");
        }
        return MAPPER.convertValue(node, new TypeReference<Map<String, Object>>() { });
    }

    private void resetWebMcpListing() {
        webMcpListing = Map.of();
        webMcpFramesByName = Map.of();
        webMcpListed = false;
        webMcpUnavailableReason = null;
    }

    /**
     * 执行整份计划并透出失败明细。
     *
     * <p>{@code StepVerifier} 的逐步结果与 {@code plan.steps()} <b>按索引一一对应</b>，因此失败详情
     * 可以带上「第几步 / 动作 / 目标定位符」，而不是只给一句 {@code allPassed=false}：
     * <ul>
     *   <li>{@code failedSteps}：失败步摘要（索引、动作、目标、断言计数、后态指纹）；</li>
     *   <li>{@code failures}：断言级明细（所属步索引 + message / expected / actual）。</li>
     * </ul>
     * 明细条数有上限（{@code MAX_PLAN_DETAILS}），但 {@code failureCount} / {@code failedStepCount}
     * 始终是按全量统计的真实值，{@code detailsTruncated} 明确指出是否被裁剪 —— 不静默丢信息。</p>
     *
     * <p>刻意<b>不回显</b>命令参数（{@code params}）：FILL 的输入值可能含口令 / 账号，只暴露
     * 动作类型与目标定位符。</p>
     */
    private Result runPlan(JsonNode args) {
        String planJson = required(args, "planJson", MAX_INPUT_CHARS);
        String targetUrl = optional(args, "targetUrl");
        StepPlan plan = StepPlan.parse(planJson);
        ParamScopePolicy.validatePlan(plan);
        String url = targetUrl == null || targetUrl.isBlank() ? navigateUrl(plan) : targetUrl;
        if (url == null || url.isBlank()) {
            throw new IllegalArgumentException(
                    "targetUrl is required when the plan has no NAVIGATE step");
        }
        Result blocked = rejectOutboundUrl(url, McpToolCatalog.RUN_PLAN);
        if (blocked != null) {
            return blocked;
        }
        //  整份计划一次交给宿主执行，所以必须在派发前把每个 NAVIGATE 都过一遍护栏；
        //  否则第一步合法、第二步内网地址仍会被宿主顺序执行，事后复核已经太晚。
        for (int i = 0; i < plan.steps().size(); i++) {
            Command command = plan.steps().get(i);
            if (command.action() != Command.ActionType.NAVIGATE) {
                continue;
            }
            Result stepBlocked = rejectPlanNavigateUrl(command.params().get("url"), i);
            if (stepBlocked != null) {
                return stepBlocked;
            }
        }
        StepVerificationResult result = host.runPlan(plan, url);
        //  批量计划在宿主自己的通道上执行；交互会话的 channel 不是它的最终落点。
        //  宿主未给出 finalUrl 时退回本次计划声明的目标 URL（入口已按同一策略校验），
        //  保证最终落点护栏一定被调用，而不是因为空值被整段跳过。
        String live = result.finalUrl();
        String observed = live == null || live.isBlank() ? url : live;
        Result observedBlocked = rejectObservedUrl(observed, McpToolCatalog.RUN_PLAN, "run_plan");
        if (observedBlocked != null) {
            //  落点属于 plan 靶场：只收口 plan 会话，绝不关掉交互 harness.lastPage。
            cancelPlanSessionOnly();
            return observedBlocked;
        }
        snapshotPage = null;

        ArrayNode failedSteps = MAPPER.createArrayNode();
        ArrayNode failures = MAPPER.createArrayNode();
        int failedStepCount = 0;
        int failureCount = 0;
        boolean truncated = false;
        List<SnapshotVerificationResult> perStep = result.perStep();
        for (int i = 0; i < perStep.size(); i++) {
            SnapshotVerificationResult step = perStep.get(i);
            if (step.allPassed()) {
                continue;
            }
            Command command = i < plan.steps().size() ? plan.steps().get(i) : null;
            failedStepCount++;
            if (failedSteps.size() < MAX_PLAN_DETAILS) {
                failedSteps.add(failedStepNode(i, command, step));
            } else {
                truncated = true;
            }
            for (AssertionFailure failure : step.failures()) {
                failureCount++;
                if (failures.size() < MAX_PLAN_DETAILS) {
                    failures.add(failureNode(i, command, failure));
                } else {
                    truncated = true;
                }
            }
        }

        ObjectNode payload = MAPPER.createObjectNode();
        payload.put("finalUrl", truncate(AuditRedactor.text(observed), MAX_TEXT_CHARS));
        payload.put("allPassed", result.allPassed());
        payload.put("steps", result.steps());
        payload.put("passedSteps", result.passedSteps());
        payload.put("checkedExpectations", result.checkedExpectations());
        payload.put("passedExpectations", result.passedExpectations());
        payload.put("failedStepCount", failedStepCount);
        payload.put("failureCount", failureCount);
        payload.put("detailsTruncated", truncated);
        payload.set("failedSteps", failedSteps);
        payload.set("failures", failures);
        return new Result(payload.toString(), !result.allPassed(), null);
    }

    /** 失败步摘要：按计划索引关联动作与目标，附断言计数与后态指纹，便于直接定位到计划行。 */
    private static ObjectNode failedStepNode(int index, Command command, SnapshotVerificationResult step) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("index", index);
        node.put("action", actionName(command));
        node.put("target", targetRef(command));
        node.put("checkedExpectations", step.checked());
        node.put("passedExpectations", step.passed());
        node.put("failureCount", step.failures().size());
        if (step.actualDigest() != null) {
            node.put("digest", step.actualDigest());
        }
        return node;
    }

    /** 断言级明细：期望 vs 实际 + 所属步，message 保持原样（含框架给出的期望/实际摘要）。 */
    private static ObjectNode failureNode(int index, Command command, AssertionFailure failure) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("step", index);
        node.put("action", actionName(command));
        node.put("target", targetRef(command));
        node.put("message", truncate(AuditRedactor.text(failure.getMessage()), MAX_TEXT_CHARS));
        node.put("expected", describeValue(failure.getExpected()));
        node.put("actual", describeValue(failure.getActual()));
        return node;
    }

    private static String actionName(Command command) {
        return command == null ? "" : command.action().name();
    }

    private static String targetRef(Command command) {
        return command == null ? "" : command.targetRef();
    }

    /** 值统一转字符串后截断：避免 Jackson 序列化任意对象图（可能是页面对象 / 大数组）。 */
    private static String describeValue(Object value) {
        return value == null ? "" : truncate(String.valueOf(value), MAX_TEXT_CHARS);
    }

    /**
     * canonical 定位符直接解析；其余视为业务文案，先做语义定位并取首选定位符。
     * 这样助手既可以用 {@code locate_element} 的返回值，也可以直接描述"点登录"。
     */
    private LocatorSpec resolveTarget(String target) {
        //  双读：ref 既可能是 canonical 串（role-name），也可能是 eN 短索引（index-v1）
        LocatorSpec byIndex = resolveIndexRef(target);
        if (byIndex != null) {
            return byIndex;
        }
        if (target.startsWith("role=") || target.startsWith("text=")
                || target.startsWith("id=") || target.startsWith("testid=") || target.startsWith("css=")) {
            return LocatorSpec.parse(target);
        }
        //  XPath 两种惯用写法都收：显式 `xpath=`，以及直接以 `//` / `(//` 开头的表达式
        //  （后者是团队在 XPath 工具里复制出来的最常见形态）。不收这两种，
        //  `xpath=//div` 会被当成业务文案去做语义匹配——最终报的是"找不到元素"，与真实原因无关。
        if (target.startsWith("xpath=")) {
            return LocatorSpec.xpath(target.substring("xpath=".length()));
        }
        if (target.startsWith("//") || target.startsWith("(//")) {
            return LocatorSpec.xpath(target);
        }
        //  `name=` 不是可独立成立的定位符（可访问名必须挂在某个 role 上）。以前它被当成前缀收下、
        //  再由 parse 抛 "Cannot parse"，最终被归一成 INVALID_PARAMS —— 模型会以为自己参数写错。
        if (target.startsWith("name=")) {
            throw new IllegalArgumentException("target '" + target + "' is not a standalone locator; "
                    + "use role=<role>;name=<text> (or ;nameKey=<nlsKey>), or css=/xpath= instead");
        }
        return new SemanticElementResolver().resolve(currentObservation(), target, Set.of()).locator();
    }

    /**
     * {@code eN} 反查真定位符：只在 index-v1 快照下成立。
     *
     * <p>形态不匹配时给可执行错误（"用快照原样返回的 ref"），而不是退化成语义定位——
     * 语义定位可能命中另一个同名元素，那是最坏的一种"看起来成功"。</p>
     *
     * @return 解析到的定位符；传入的不是索引形态时返回 null，交回原解析链
     */
    private LocatorSpec resolveIndexRef(String target) {
        if (target == null || !INDEX_REF.matcher(target).matches()) {
            return null;
        }
        SnapshotPage cached = snapshotPage;
        if (cached == null) {
            throw new IllegalArgumentException("target " + target + " is an index ref but no snapshot is cached; "
                    + "call snapshot first and pass refs exactly as returned");
        }
        if (cached.indexSource() == null) {
            throw new IllegalArgumentException("target " + target + " is an index ref but this snapshot uses "
                    + cached.refSchema() + " refs; pass refs exactly as returned, or request index refs with "
                    + "refFormat=" + REF_SCHEMA_INDEX);
        }
        int index = Integer.parseInt(target.substring(1));
        if (index >= cached.indexSource().size()) {
            throw new IllegalArgumentException("target " + target + " is out of range: the snapshot holds "
                    + cached.indexSource().size() + " elements (e0..e" + (cached.indexSource().size() - 1)
                    + "); take refs from a fresh snapshot");
        }
        return cached.indexSource().get(index).locator();
    }

    private PageObservation currentObservation() {
        if (observation != null) {
            return observation.observe(currentUrl);
        }
        return toObservation(requireChannel().snapshot());
    }

    /** 快照 → 观测的回退路径：宿主不提供观测 SPI 时仍可用 role/name 做语义定位。 */
    private static PageObservation toObservation(Snapshot snapshot) {
        List<ObservedElement> elements = new ArrayList<>();
        for (Snapshot.ElementState state : snapshot.elements()) {
            LocatorSpec locator;
            try {
                locator = state.locator();
            } catch (RuntimeException e) {
                continue;
            }
            elements.add(new ObservedElement(state.role(), state.name(), state.text(),
                    state.enabled(), state.visible(), List.of(locator), Map.of()));
        }
        return new PageObservation(snapshot.pageRef(), snapshot.pageRef(), elements, "snapshot");
    }

    /**
     * 元素序列化：与页级默认值相同的字段省略，{@code text} 与 {@code name} 相同时也省略。
     *
     * <p><b>缺省即默认</b>：客户端读到缺省的 {@code visible} / {@code enabled} / {@code depth} /
     * {@code frame} / {@code context} 时，取同一页 {@code defaults} 里对应字段的值；
     * {@code text} 缺省表示它与 {@code name} 相同（页级 {@code textDefaultsToName} 已声明这一约定）。
     * 这不是"信息丢失"：被省略的值都能从页级声明还原。</p>
     */
    private static ObjectNode elementNode(ElementDraft draft, ElementDefaults defaults) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("ref", draft.ref());
        node.put("role", draft.role());
        node.put("name", draft.name());
        if (draft.nlsKey() != null) {
            //  只给唯一命中的 key：多 key 争用时留空，由 nls(op=search) 让模型自己选
            node.put("nls", draft.nlsKey());
        }
        // 未知就不输出字段：不能把「未提供判定」误报成「未遮挡」
        if (draft.occluded() != null) {
            node.put("occluded", draft.occluded());
        }
        // text 与 name 相同就不重复传输：省掉的是纯冗余，name 已经带着同样的信息
        if (!Objects.equals(draft.text(), draft.name())) {
            node.put("text", draft.text());
        }
        if (draft.visible() != defaults.visible()) {
            node.put("visible", draft.visible());
        }
        if (draft.enabled() != defaults.enabled()) {
            node.put("enabled", draft.enabled());
        }
        if (draft.depth() != defaults.depth()) {
            node.put("depth", draft.depth());
        }
        if (!Objects.equals(draft.frame(), defaults.frame())) {
            node.put("frame", draft.frame());
        }
        if (!Objects.equals(draft.context(), defaults.context())) {
            node.put("context", draft.context());
        }
        return node;
    }

    /**
     * 同时写旧式 {@code candidates}（字符串）与结构化 {@code candidateDetails}。
     *
     * <p>旧客户端只读字符串，新客户端/AI 读 role/name、定位符与 CSS/XPath 兜底。
     * {@code executable=false} 表示该项只是旧通道的展示摘要，不得直接回传执行。
     * 框架不替调用方选候选，因此这里只做无损投影。</p>
     */
    private static void appendMatchCandidates(ArrayNode candidates, ArrayNode details,
                                              List<MatchCandidate> matches) {
        for (MatchCandidate match : matches) {
            candidates.add(match.primaryLocator());
            details.add(matchCandidateNode(match));
        }
    }

    private static ObjectNode matchCandidateNode(MatchCandidate match) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("index", match.index());
        node.put("executable", match.executable());
        node.put("label", match.displayLabel());
        if (match.role() != null) {
            node.put("role", match.role());
        }
        if (match.name() != null) {
            node.put("name", match.name());
        }
        node.put("locator", match.primaryLocator());
        ArrayNode alternatives = node.putArray("alternatives");
        match.alternativeLocators().forEach(alternatives::add);
        return node;
    }

    private static ArrayNode candidateNodes(List<SemanticMatch.Candidate> candidates) {
        ArrayNode nodes = MAPPER.createArrayNode();
        if (candidates == null) {
            return nodes;
        }
        for (SemanticMatch.Candidate candidate : candidates) {
            ObjectNode node = MAPPER.createObjectNode();
            node.put("label", candidate.label());
            node.put("role", candidate.role());
            node.put("score", candidate.score());
            node.put("locator", candidate.locator());
            nodes.add(node);
        }
        return nodes;
    }

    private static String navigateUrl(StepPlan plan) {
        return plan.steps().stream()
                .filter(command -> command.action() == Command.ActionType.NAVIGATE)
                .map(command -> command.params().get("url"))
                .filter(url -> url != null && !url.isBlank())
                .findFirst()
                .orElse(null);
    }

    private BrowserCommandChannel requireChannel() {
        if (channel == null) {
            throw new IllegalStateException("no page is open; call open_page first");
        }
        return channel;
    }

    private static Set<String> parseRoles(String raw) {
        if (raw == null || raw.isBlank()) {
            return Set.of();
        }
        Set<String> roles = new LinkedHashSet<>();
        for (String part : raw.split("[,;\\s]+")) {
            if (!part.isBlank()) {
                roles.add(part.trim().toLowerCase(Locale.ROOT));
            }
        }
        return roles;
    }

    private static String required(JsonNode args, String name, int maxChars) {
        String value = optional(args, name);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " is required and must not be blank");
        }
        if (value.length() > maxChars) {
            throw new IllegalArgumentException(name + " exceeds " + maxChars + " characters");
        }
        return value;
    }

    private static String requireValue(String action, String value) {
        if (value == null || value.isEmpty()) {
            throw new IllegalArgumentException(action + " requires a non-empty value");
        }
        if (value.length() > MAX_TARGET_CHARS) {
            throw new IllegalArgumentException("value exceeds " + MAX_TARGET_CHARS + " characters");
        }
        return value;
    }

    private static String optional(JsonNode args, String name) {
        JsonNode node = args == null ? null : args.get(name);
        return node != null && node.isTextual() ? node.textValue() : null;
    }

    /**
     * 可选整数参数：schema 声明为 integer，但客户端常把数字写成字符串，两种都接受；
     * 非整数一律拒绝，不做静默回退（静默回退会让 {@code maxElements=0} 变成"默认 200"）。
     */
    private static int optionalInt(JsonNode args, String name, int fallback) {
        JsonNode node = args == null ? null : args.get(name);
        if (node == null || node.isNull()) {
            return fallback;
        }
        //  asInt() 对超出 int 范围的 LongNode/BigIntegerNode 会静默截断低位，
        //  让 offset=4294967296 回绕成 0 并绕过所有上下界检查；与配置侧共用无损口径。
        Integer integral = McpJsonInts.of(node);
        if (integral != null) {
            return integral;
        }
        if (node.isTextual() && node.asText().trim().matches("-?\\d{1,9}")) {
            return Integer.parseInt(node.asText().trim());
        }
        throw new IllegalArgumentException(name + " must be an integer");
    }

    /**
     * 结构化载荷的保留字段：CommandResult.details 来自宿主/页面，不能覆盖这些字段的类型与取值。
     * 一旦允许 details 写入 success/action/url，布尔与枚举字段会被替换成字符串，回执结构自相矛盾。
     */
    private static final Set<String> RESERVED_RESULT_KEYS = Set.of(
            "success", "action", "locator", "url", "message", "snapshotDigest",
            "delta", "snapshot", "settleMs", "nextDialog");

    /**
     * 把宿主的 details 并入结构化载荷：跳过保留字段，文本统一走脱敏入口再截断。
     */
    private static void mergeResultDetails(ObjectNode payload, CommandResult result) {
        result.details().forEach((key, detail) -> {
            if (!RESERVED_RESULT_KEYS.contains(key)) {
                payload.put(key, truncate(AuditRedactor.text(detail), MAX_TEXT_CHARS));
            }
        });
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return "";
        }
        return value.length() <= max ? value : value.substring(0, max) + "…";
    }

    private static String describe(RuntimeException e) {
        String message = AuditRedactor.text(e.getMessage());
        String text = e.getClass().getSimpleName() + (message.isEmpty() ? "" : ": " + message);
        return truncate(text, MAX_TEXT_CHARS);
    }
}
