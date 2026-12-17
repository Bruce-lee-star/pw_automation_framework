package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.browser.BrowserToolHost;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.AgentGovernanceHarness;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.GovernanceAction;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolCallAuditEvent;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolRisk;
import com.hsbc.cmb.hk.dbb.automation.framework.common.api.ApiOperationProvider;
import com.hsbc.cmb.hk.dbb.automation.framework.common.security.SecretProvider;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.AuditJson;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.GovernanceContext;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.ToolRiskCatalog;

import java.io.BufferedReader;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.io.Reader;
import java.net.MalformedURLException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/**
 * IDE 入口协议桥（T13）：MCP over <b>stdio</b>，newline-delimited JSON 帧。
 *
 * <p><b>stdout 被协议独占</b>：本进程里只有 {@link #run} 的一处 {@code out.println} 写协议帧，
 * 全部诊断走 stderr。{@link #main} 还会做两件防御：① 协议输出绑定显式 UTF-8 的
 * {@link FileDescriptor#out}（不依赖 Windows 平台默认编码）；② 构造后立即把全局
 * {@code System.out} 指向 stderr，使任何后续第三方 {@code System.out.println} /
 * 默认 ConsoleAppender 都不会污染 JSON 帧。桥接层自身不 import slf4j，
 * CLI 的 stdout 也已被 {@link SkeletonToolAdapter} 收进内存流。</p>
 *
 * <p><b>框架不拥有业务凭据</b>：本类不发起补全、不实现加解密，也不自行联网取密；业务凭据只可由显式
 * 配置的业务 {@link SecretProvider} 按非敏感引用按需解析。未配置 provider 时不暴露密码填充工具。
 * 一次 IDE 会话里的「提示词 → 助手建议 → 门禁校验 → StepPlan」由 client 侧的助手补全，
 * 服务端只做协议桥与确定性校验。来源白名单由服务端配置，未配置时 {@code check} 工具 fail-closed 拒绝。</p>
 *
 * <p>启动方式（IDE MCP client 配置 command/args）：
 * {@code java -cp "<本模块 jar>:<pw-core jar>:<jackson jars>:<slf4j jars>"}
 * {@code -Dpw.mcp.approved.origins=codegen}
 * {@code com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.McpStdioServer}。</p>
 */
public final class McpStdioServer {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    /**
     * 没有组合根时的默认限流窗口（静态入口、直接喂帧的测试夹具）。
     *
     * <p>正常装配下由 {@link McpServerRuntime} 注入每实例一份 {@link ProtocolLimiters}：校验拒绝、
     * 交付证据（{@link ProtocolLimiters#outputFailure()}）与网络层拦截三类窗口都跟着桥实例走；
     * 这里只是 {@code limiters == null} 时的兼容兜底。</p>
     */
    private static final ProtocolLimiters PROCESS_LIMITERS = ProtocolLimiters.processWide();

    /** 回到生产状态：清空窗口并归还系统时钟，避免测试注入的时钟泄漏到下一条用例。 */
    static void resetOutputRejectionAuditLimiter() {
        PROCESS_LIMITERS.outputFailure().useClock(System::nanoTime);
    }

    /** 交付证据限流器的测试入口：注入时钟后会清空窗口状态。 */
    static void useOutputRejectionAuditClock(LongSupplier clock) {
        PROCESS_LIMITERS.outputFailure().useClock(clock);
    }

    /**
     * 浏览器工具宿主实现类名；未配置时浏览器工具整体不可用。
     *
     * <p>公开是为了让维护侧工具（{@code pw doctor} / {@code pw setup}）引用同一个键名，
     * 不在别处再抄一份字面量——键名分叉会让"预检说没问题、桥启动却找不到宿主"。</p>
     */
    public static final String BROWSER_HOST_PROPERTY = "pw.mcp.browser";
    /** Business-owned credential resolver; its implementation is loaded only when explicitly configured. */
    public static final String SECRET_PROVIDER_PROPERTY = "pw.mcp.secretProvider";
    public static final String SECRET_PROVIDER_CLASSPATH_PROPERTY = "pw.mcp.secretProvider.classpath";
    public static final String SECRET_PROVIDER_ENV = "PW_MCP_SECRET_PROVIDER";
    public static final String SECRET_PROVIDER_CLASSPATH_ENV = "PW_MCP_EXTENSION_CLASSPATH";
    public static final String EXTENSION_CLASSPATH_PROPERTY = "pw.mcp.extension.classpath";
    public static final String API_OPERATION_PROVIDER_PROPERTY = "pw.mcp.apiOperationProvider";
    public static final String API_OPERATION_PROVIDER_ENV = "PW_MCP_API_OPERATION_PROVIDER";
    private static volatile URLClassLoader extensionClassLoader;

    private McpStdioServer() {
    }

    /** stdio 进程入口：不调用 {@code System.exit}，由 stdin 关闭决定进程生命周期。 */
    public static void main(String[] args) throws IOException {
        PrintStream protocolOut = new PrintStream(
                new FileOutputStream(FileDescriptor.out), true, StandardCharsets.UTF_8);
        PrintStream diagnostics = new PrintStream(
                new FileOutputStream(FileDescriptor.err), true, StandardCharsets.UTF_8);
        System.setOut(diagnostics);
        System.setErr(diagnostics);
        try {
            //  文案在对外暴露任何东西之前先校验一次：缺键/占位符残留要在这里失败，
            //  而不是让客户端拿到 "!mcp.tool.snapshot.desc!" 这种半截描述。
            McpToolCatalog.validateNls();
            diagnostics.println("[mcp][info] nls=" + McpNls.language() + " (" + McpNls.source() + ") file="
                    + McpNls.file());
            //  业务页面文案是数据不是契约：缺文件只降级（nls 工具回 available=false），不影响启动
            McpProtocol.diagInfo(diagnostics, PageNls.describe());
            serve(protocolOut, diagnostics);
        } catch (RuntimeException | Error e) {
            //  启动失败时 stderr 首行必须是"做什么"，不是一坨栈：客户端只看得见这一行
            McpProtocol.diagError(diagnostics, "startup failed: " + startupHint(e));
            McpProtocol.diagError(diagnostics, "cause: " + e);
            throw e;
        }
    }

    /**
     * 启动失败的行动指引（测试可见）：把"哪里错了"翻译成"该做什么"。
     *
     * <p>栈只能告诉运维"哪里炸了"，操作者需要的是"改哪一行配置 / 补哪个文件"。</p>
     */
    static String startupHint(Throwable e) {
        String message = e.getMessage() == null ? "" : e.getMessage();
        if (message.contains(BROWSER_HOST_PROPERTY)) {
            return "browser tool host cannot be loaded; set -D" + BROWSER_HOST_PROPERTY
                    + "=<host class> and put that class on the classpath, or remove the property "
                    + "to run without browser tools";
        }
        if (message.contains(SECRET_PROVIDER_PROPERTY)) {
            return "business secret provider cannot be loaded; set -D" + SECRET_PROVIDER_PROPERTY
                    + "=<implementation class> and include the business implementation on the MCP classpath";
        }
        if (message.contains(API_OPERATION_PROVIDER_PROPERTY)) {
            return "business API operation provider cannot be loaded; set -D"
                    + API_OPERATION_PROVIDER_PROPERTY
                    + "=<implementation class> and include the business implementation on the MCP classpath";
        }
        if (message.contains("approvalSigningKey")
                || message.contains("approval file is configured")) {
            //  首选是“把密钥补上”，不是“把门禁关掉”：撞上这条的人多半刚配好审批文件。
            return "governance needs a signing key for its approval file; run 'pw setup' to create "
                    + "~/.pw/approval.key and pass -Dpw.mcp.governance.approvalSigningKey=<key>. "
                    + "If you did not intend to use approvals, remove the approvalFile property "
                    + "(approvals then stay in memory); set browserWrite=DENY only when you really "
                    + "want to disable write actions";
        }
        if (message.contains("[mcp][nls]") || message.contains("NLS keys missing")) {
            return "the MCP text bundle is missing or incomplete; check -D" + McpNls.DIR_PROPERTY
                    + " + -D" + McpNls.NAME_PROPERTY + " (or -D" + McpNls.FILE_PROPERTY
                    + " for a single file; omit both to use the bundled mcp/mcp.nls.json) and pick a"
                    + " declared language via -D" + McpNls.LOCALE_PROPERTY
                    + "=<zh-CN|en-US|zh-HK>; the cause line lists the missing keys and candidate files";
        }
        if (message.contains("principal")) {
            return "governance principal is missing; run 'pw setup' to write "
                    + "-Dpw.mcp.governance.principal=<your id> into the MCP launch command";
        }
        if (message.contains("audit")) {
            return "audit sink cannot be opened; check the audit file path and its permissions";
        }
        return "the MCP bridge cannot start; see the cause below and fix the reported configuration";
    }

    private static void serve(PrintStream protocolOut, PrintStream diagnostics) throws IOException {
        ApiToolAdapter api = loadApiTools(diagnostics);
        BrowserToolAdapter browser = loadBrowserTools(diagnostics);
        McpServerRuntime runtime = McpServerRuntime.bootstrap(api, browser, diagnostics);
        try {
            runtime.run(System.in, protocolOut);
        } finally {
            //  顺序固化在 runtime.close()：审计排空 → 浏览器 → 治理 → 扩展类加载器（幂等）。
            runtime.close();
        }
    }

    private static ApiToolAdapter loadApiTools(PrintStream err) {
        String className = configuredValue(API_OPERATION_PROVIDER_PROPERTY, API_OPERATION_PROVIDER_ENV);
        if (className == null || className.isBlank()) {
            return ApiToolAdapter.unavailable();
        }
        try {
            Class<?> type = Class.forName(className.trim(), true, extensionClassLoader());
            Object instance = type.getDeclaredConstructor().newInstance();
            if (!(instance instanceof ApiOperationProvider provider)) {
                throw new IllegalStateException(className + " does not implement "
                        + ApiOperationProvider.class.getName());
            }
            McpProtocol.diagInfo(err, "[mcp][info] business API operation provider enabled: " + className.trim());
            return new ApiToolAdapter(provider);
        } catch (ReflectiveOperationException | RuntimeException e) {
            throw new IllegalStateException("failed to load business API operation provider; check -D"
                    + API_OPERATION_PROVIDER_PROPERTY + " and the classpath", e);
        }
    }

    /**
     * 按系统属性 {@code pw.mcp.browser} 加载浏览器工具宿主；未配置时浏览器工具整体不可用。
     * 配置了但加载失败则 fail-fast（启动即失败），避免静默降级成"工具存在但永远报错"。
     */
    private static BrowserToolAdapter loadBrowserTools(PrintStream err) {
        String className = System.getProperty(BROWSER_HOST_PROPERTY);
        if (className == null || className.isBlank()) {
            return BrowserToolAdapter.unavailable();
        }
        try {
            //  与 secret / api provider 走同一个扩展类加载器：扩展 classpath 里的宿主实现用
            //  系统 ClassLoader 找不到（-cp 之外的 jar 只在这个 loader 上可见）。
            Class<?> type = Class.forName(className.trim(), true, extensionClassLoader());
            Object instance = type.getDeclaredConstructor().newInstance();
            if (!(instance instanceof BrowserToolHost host)) {
                throw new IllegalStateException(className + " does not implement "
                        + BrowserToolHost.class.getName());
            }
            SecretProvider secretProvider = loadSecretProvider(err);
            McpProtocol.diagInfo(err, "[mcp][info] browser tools enabled: " + className);
            return new BrowserToolAdapter(host, secretProvider);
        } catch (ReflectiveOperationException | RuntimeException e) {
            throw new IllegalStateException("failed to load browser host or business secret provider; check -D"
                    + BROWSER_HOST_PROPERTY + " / -D" + SECRET_PROVIDER_PROPERTY + " and the classpath", e);
        }
    }

    private static SecretProvider loadSecretProvider(PrintStream err) throws ReflectiveOperationException {
        String className = configuredValue(SECRET_PROVIDER_PROPERTY, SECRET_PROVIDER_ENV);
        if (className == null || className.isBlank()) {
            return null;
        }
        Class<?> type = Class.forName(className.trim(), true, extensionClassLoader());
        Object instance = type.getDeclaredConstructor().newInstance();
        if (!(instance instanceof SecretProvider provider)) {
            throw new IllegalStateException(className + " does not implement " + SecretProvider.class.getName());
        }
        McpProtocol.diagInfo(err, "[mcp][info] business secret provider enabled: " + className);
        return provider;
    }

    private static ClassLoader extensionClassLoader() {
        URLClassLoader current = extensionClassLoader;
        if (current != null) {
            return current;
        }
        synchronized (McpStdioServer.class) {
            current = extensionClassLoader;
            if (current != null) {
                return current;
            }
            String extensionClasspath = System.getProperty(EXTENSION_CLASSPATH_PROPERTY);
            if (extensionClasspath == null || extensionClasspath.isBlank()) {
                extensionClasspath = configuredValue(
                        SECRET_PROVIDER_CLASSPATH_PROPERTY, SECRET_PROVIDER_CLASSPATH_ENV);
            }
            if (extensionClasspath == null || extensionClasspath.isBlank()) {
                return McpStdioServer.class.getClassLoader();
            }
            URL[] urls;
            try {
                urls = java.util.Arrays.stream(extensionClasspath.split(
                                java.util.regex.Pattern.quote(java.io.File.pathSeparator)))
                        .map(String::trim)
                        .filter(part -> !part.isEmpty())
                        .map(McpStdioServer::extensionUrl)
                        .toArray(URL[]::new);
            } catch (RuntimeException e) {
                throw new IllegalStateException("invalid business extension classpath", e);
            }
            if (urls.length == 0) {
                throw new IllegalStateException("business extension classpath contains no entries");
            }
            current = new URLClassLoader(urls, McpStdioServer.class.getClassLoader());
            extensionClassLoader = current;
            return current;
        }
    }

    private static String configuredValue(String property, String environmentVariable) {
        String value = System.getProperty(property);
        return value == null || value.isBlank() ? System.getenv(environmentVariable) : value;
    }

    private static URL extensionUrl(String entry) {
        Path path = Path.of(entry).toAbsolutePath().normalize();
        if (!Files.isDirectory(path) && (!Files.isRegularFile(path)
                || !path.getFileName().toString().toLowerCase(java.util.Locale.ROOT).endsWith(".jar"))) {
            throw new IllegalArgumentException("each extension entry must be an existing directory or JAR");
        }
        try {
            return path.toUri().toURL();
        } catch (MalformedURLException e) {
            throw new IllegalArgumentException("invalid business extension classpath entry", e);
        }
    }

    /** 安静关闭单个组件：失败只记一行，不掩盖调用方要抛的异常（{@link McpServerRuntime} 也用它）。 */
    static void closeQuietly(String what, AutoCloseable closeable, PrintStream err) {
        if (closeable == null) {
            return;
        }
        try {
            closeable.close();
        } catch (Exception e) {
            McpProtocol.diagError(err, "[mcp][error] " + what + " close failed: " + e);
        }
    }

    static void closeExtensionClassLoader(PrintStream err) {
        URLClassLoader loader = extensionClassLoader;
        extensionClassLoader = null;
        if (loader == null) {
            return;
        }
        try {
            loader.close();
        } catch (IOException e) {
            McpProtocol.diagError(err, "[mcp][error] business extension classloader close failed: " + e.getClass().getSimpleName());
        }
    }

    /** 可测入口：未注入治理器时 fail-closed；返回已处理帧数。 */
    public static int run(InputStream in, PrintStream out, PrintStream err) throws IOException {
        return run(in, out, err, new SkeletonToolAdapter(), BrowserToolAdapter.unavailable());
    }

    /** 可注入文本适配层（测试用，治理 fail-closed）。返回已处理帧数。 */
    public static int run(InputStream in, PrintStream out, PrintStream err,
                          SkeletonToolAdapter adapter) throws IOException {
        return run(in, out, err, adapter, BrowserToolAdapter.unavailable());
    }

    /** 可注入文本 / 浏览器适配层（治理 fail-closed）。 */
    public static int run(InputStream in, PrintStream out, PrintStream err,
                          SkeletonToolAdapter adapter, BrowserToolAdapter browserAdapter)
            throws IOException {
        return run(in, out, err, adapter, browserAdapter,
                AgentGovernanceHarness.denyAll(), GovernanceContext.unknown());
    }

    /** 完整装配：可注入治理器与服务端上下文（生产入口 / 集成测试）。 */
    public static int run(InputStream in, PrintStream out, PrintStream err,
                          SkeletonToolAdapter adapter, BrowserToolAdapter browserAdapter,
                          AgentGovernanceHarness governance, GovernanceContext context)
            throws IOException {
        return run(in, out, err, adapter, browserAdapter, governance, context,
                DEFAULT_TOOL_TIMEOUT_MILLIS);
    }

    /** 默认工具 deadline：仅在调用方没显式给预算时用（生产入口传治理配置的值）。 */
    static final long DEFAULT_TOOL_TIMEOUT_MILLIS = 120_000L;

    /**
     * 完整装配 + 显式工具 deadline。
     *
     * @param timeoutMillis 单次工具调用的最长等待时间；≤0 表示不限时
     */
    public static int run(InputStream in, PrintStream out, PrintStream err,
                          SkeletonToolAdapter adapter, BrowserToolAdapter browserAdapter,
                          AgentGovernanceHarness governance, GovernanceContext context,
                          long timeoutMillis) throws IOException {
        return run(in, out, err, adapter, browserAdapter, ApiToolAdapter.unavailable(),
                governance, context, timeoutMillis);
    }

    /** 完整装配：可注入浏览器宿主、业务 API provider 与治理器。 */
    public static int run(InputStream in, PrintStream out, PrintStream err,
                          SkeletonToolAdapter adapter, BrowserToolAdapter browserAdapter,
                          ApiToolAdapter apiAdapter,
                          AgentGovernanceHarness governance, GovernanceContext context,
                          long timeoutMillis) throws IOException {
        return runWithMetrics(in, out, err, adapter, browserAdapter, apiAdapter, governance, context,
                timeoutMillis, new McpMetrics());
    }

    /**
     * 分发循环主实现（带显式指标，供 {@code serve} 在关闭时打印线程汇总）。
     *
     * <p>线程所有权：读线程只碰 stdin 与入站队列；分发线程是唯一 stdout 写点；
     * 工具 worker 是唯一碰 Playwright 的线程；审计写线程只碰审计 sink。任一侧都不得越界。</p>
     */
    static int runWithMetrics(InputStream in, PrintStream out, PrintStream err,
                              SkeletonToolAdapter adapter, BrowserToolAdapter browserAdapter,
                              ApiToolAdapter apiAdapter,
                              AgentGovernanceHarness governance, GovernanceContext context,
                              long timeoutMillis, McpMetrics metrics) throws IOException {
        return runWithMetrics(in, out, err, adapter, browserAdapter, apiAdapter, governance, context,
                timeoutMillis, metrics, false);
    }

    /**
     * 分发循环主实现（可要求 MCP 生命周期握手）。
     *
     * <p>{@code requireInitialize=true} 时，{@code initialize} 之前的 {@code tools/list}、
     * {@code tools/call} 一律以 JSON-RPC {@code -32002} 拒绝；{@code ping}、取消通知与内部复位
     * 不受限——它们是诊断/逃生通道，不属于业务能力面。生产 runtime 走严格模式，
     * 直接喂帧的单元测试走兼容模式，避免测试夹具集体改写。</p>
     */
    static int runWithMetrics(InputStream in, PrintStream out, PrintStream err,
                              SkeletonToolAdapter adapter, BrowserToolAdapter browserAdapter,
                              ApiToolAdapter apiAdapter,
                              AgentGovernanceHarness governance, GovernanceContext context,
                              long timeoutMillis, McpMetrics metrics,
                              boolean requireInitialize) throws IOException {
        return runWithMetrics(in, out, err, adapter, browserAdapter, apiAdapter, governance, context,
                timeoutMillis, metrics, requireInitialize, PROCESS_LIMITERS);
    }

    /**
     * 同上，校验拒绝的限流窗口由组合根注入（每个桥实例一份）。
     *
     * <p>每个实例各自计窗口：一个 JVM 里跑两个桥（测试最常这么干）时，第一个实例的拒绝
     * 不该静默吃掉第二个实例的配额。</p>
     */
    /**
     * 关停链：顺序与预算都是数据，不靠 nesting 的书写顺序表达。
     *
     * <p>顺序有依赖：出站排空 → 读线程 → worker → 会话收口 → stdout。任一阶段超时都不阻断后续，
     * 但"谁先谁后"必须只有一个地方说了算——所以它从 {@code runWithMetrics} 里搬了出来。</p>
     */
    private static void registerShutdownStages(RuntimeLifecycle lifecycle, OutboundQueues outbound,
                                               PrintStream protocolOut, StdinReader stdin,
                                               ToolWorkerPool pool, SessionCleanupLane cleanupLane,
                                               AtomicInteger handled, McpMetrics metrics,
                                               PrintStream err) {
        lifecycle.onClose(10, "outbound-drain", SHUTDOWN_STAGE_BUDGET_MILLIS, () -> {
            try {
                outbound.drainAtShutdown(protocolOut, handled, metrics, err);
            } catch (IOException e) {
                McpProtocol.diagWarn(err, "outbound drain failed at shutdown: " + e);
            }
        });
        lifecycle.onClose(20, "stdin", SHUTDOWN_STAGE_BUDGET_MILLIS,
                () -> stdin.close(StdinReader.DEFAULT_CLOSE_JOIN_MILLIS));
        lifecycle.onClose(30, "workers", SHUTDOWN_STAGE_BUDGET_MILLIS,
                () -> pool.close(WORKER_CLOSE_GRACE_MILLIS));
        //  order 35：worker 是唯一提交者，必须排在它之后；又必须在 stdout 之前收口，
        //  否则收口线程可能正在驱动 page 时协议流已关。
        lifecycle.onClose(35, "session-cleanup", SHUTDOWN_STAGE_BUDGET_MILLIS, cleanupLane::close);
        lifecycle.onClose(40, "stdout", SHUTDOWN_STAGE_BUDGET_MILLIS, () -> {
            //  先把排空循环停手，再关流：前一个阶段（outbound-drain）可能已超时被放弃，
            //  它仍在跑时与 close 并发写同一帧会被记成 [mcp][error]，掩盖真实故障。
            outbound.stopAccepting();
            protocolOut.close();
        });
    }

    /** 进度通知的出站形状只在这里定义：工具侧只说"到哪了"，怎么出帧由分发循环决定。 */
    private static McpProtocol.ProgressSink progressSinkFor(OutboundQueues outbound,
                                                            McpMetrics metrics) {
        return (token, progress, total, message) -> {
            ObjectNode frame = MAPPER.createObjectNode();
            frame.put("jsonrpc", "2.0");
            frame.put("method", "notifications/progress");
            ObjectNode params = frame.putObject("params");
            params.set("progressToken", token);
            params.put("progress", progress);
            params.put("total", total);
            if (message != null && !message.isBlank()) {
                params.put("message", message);
            }
            outbound.enqueueProgress(frame, metrics);
        };
    }

    static int runWithMetrics(InputStream in, PrintStream out, PrintStream err,
                              SkeletonToolAdapter adapter, BrowserToolAdapter browserAdapter,
                              ApiToolAdapter apiAdapter,
                              AgentGovernanceHarness governance, GovernanceContext context,
                              long timeoutMillis, McpMetrics metrics,
                              boolean requireInitialize, ProtocolLimiters limiters) throws IOException {
        ProtocolLimiters windows = limiters == null ? PROCESS_LIMITERS : limiters;
        //  stdout 写入移到独立线程：客户端不读管道时，分发线程仍能处理 ping / 取消 / 复位。
        RuntimeLifecycle lifecycle = new RuntimeLifecycle("pw-mcp-run", err);
        lifecycle.start();
        PrintStream synchronousOut = out;
        AsyncOutputStream asyncOut = new AsyncOutputStream(
                synchronousOut, McpThreads.STDOUT_WRITER, metrics, err);
        out = new ProtocolOut(asyncOut);
        //  lambda 捕获需要 effectively final：out 参数在上面被重新赋值过。
        PrintStream protocolOut = out;
        BlockReader reader = new BlockReader(
                new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8)));
        //  工具调用放到独立 worker：浏览器调用卡住时读循环仍能处理 ping / 下一条帧。
        //  单线程 slot 保证同一时刻只有一个工具在跑（浏览器 page 不是线程安全的）。
        //  pw/inflight/reset 通过 pool.nextGeneration() 换新 worker：卡死的旧线程是 daemon，不再占用后续调用。
        ToolWorkerPool pool = new ToolWorkerPool(metrics, err);
        //  被放弃调用的会话收口走一条常驻车道：不再每次取消都新建线程，也让归属可结算。
        SessionCleanupLane cleanupLane = new SessionCleanupLane(err, metrics);
        lifecycle.own(cleanupLane.thread());
        AtomicInteger handled = new AtomicInteger();
        InFlight inFlight = new InFlight();
        AtomicInteger resets = new AtomicInteger();
        boolean initialized = !requireInitialize;
        //  等待工具结果期间读到的后续帧先入队，处理完当前调用再按原顺序消费。
        Deque<JsonNode> queuedInbound = new ArrayDeque<>();
        //  出站分两条：进度帧可丢最旧，控制通知（尤其 list_changed）是能力契约，绝不丢。
        OutboundQueues outbound = new OutboundQueues();
        int announcedToolFace = toolFaceVersion(browserAdapter, apiAdapter);
        //  唯一的阻塞读点在独立读线程上：分发循环只从有界队列取帧，因此
        //  “客户端只写了半行”不会卡住 deadline 检查、ping 与取消/复位的处理。
        InboundQueue inbound = new InboundQueue(MAX_QUEUED_INBOUND, metrics);
        StdinReader stdin = new StdinReader(() -> readBoundedLine(reader), inbound, line -> {
            Inbound item = toInbound(line);
            return item == null || inbound.put(item);
        }, err, metrics);
        stdin.start();
        registerShutdownStages(lifecycle, outbound, protocolOut, stdin, pool, cleanupLane,
                handled, metrics, err);
        McpProtocol.ProgressSink progressSink = progressSinkFor(outbound, metrics);
        try {
            while (true) {
                announcedToolFace = reconcileToolFace(announcedToolFace, browserAdapter, apiAdapter, outbound);
                outbound.drain(out, handled, metrics, err);
                JsonNode request;
                if (!queuedInbound.isEmpty()) {
                    request = queuedInbound.removeFirst();
                    if (request == null) {
                        continue;
                    }
                } else {
                    //  常态阻塞等下一帧：空闲的常驻进程不该 100Hz 醒来轮询。
                    //  只有“输入已结束、可能还有遗留帧”这一种情况才做非阻塞取。
                    Inbound next = stdin.isTerminated() ? inbound.poll(0L) : inbound.take();
                    if (next == null) {
                        //  终态判据是“读线程已结束 + 队列已空”；被中断时也退出，绝不空转。
                        if (stdin.isTerminated() && inbound.isEmpty()) {
                            break;
                        }
                        if (Thread.currentThread().isInterrupted()) {
                            break;
                        }
                        continue;
                    }
                    if (next.prebuilt()) {
                        if (emitPrebuiltGuarded(out, next.frame(), governance, context, metrics, err, windows)) {
                            handled.incrementAndGet();
                        }
                        continue;
                    }
                    request = next.frame();
                }
                JsonNode frame;
                String method = request.path("method").asText();
                if (!request.has("id") && !"notifications/cancelled".equals(method)) {
                    //  通知不得进入请求管线；带 id 但取值非法的帧仍交给协议层回 Invalid Request。
                    continue;
                }
                if (!initialized && isCapabilityRequest(method)) {
                    //  MCP 生命周期：未完成 initialize 之前不得暴露工具能力面。
                    frame = McpProtocol.error(request.path("id"), -32002,
                            "Server not initialized: send initialize before " + method);
                } else if (HEALTH_METHOD.equals(method)) {
                    //  只读断面：故意不要求 initialize——进程起不来的现场最需要它。
                    frame = healthSnapshot(request, lifecycle, metrics, pool, inFlight, inbound, outbound,
                            ToolInvoker.view(AdapterToolInvoker.capabilitiesOf(browserAdapter, apiAdapter)));
                } else if ("pw/inflight/reset".equals(method)) {
                    //  显式逃生舱：worker 卡死时 inFlight 永远不会自行释放，读循环必须能复位。
                    frame = resetInFlight(request, inFlight, pool, browserAdapter, governance, context,
                            resets, metrics, err);
                } else if ("tools/call".equals(method)) {
                    //  一次调用的全部协作对象集中传：参数表不再随新增依赖继续膨胀。
                    frame = callWithDeadline(new CallScope(request, adapter, browserAdapter, apiAdapter,
                            governance, context, pool, timeoutMillis, inFlight, err, out, inbound,
                            queuedInbound, outbound, handled, resets, metrics, progressSink, lifecycle,
                            cleanupLane, windows));
                } else if ("notifications/cancelled".equals(method)) {
                    //  标准取消：只打标记，不置毒；页面会话由持有它的 worker 自己收口。
                    handleCancelNotification(request, inFlight, governance, context, err);
                    frame = null;
                } else {
                    frame = handleSafely(request, adapter, browserAdapter, apiAdapter, governance, context,
                            err, progressSink, windows);
                }
                if (frame != null) {
                    emitGuarded(out, frame, governance, context, metrics, windows);
                    handled.incrementAndGet();
                    if ("initialize".equals(method) && frame.path("error").isMissingNode()) {
                        initialized = true;
                    }
                }
                announcedToolFace = reconcileToolFace(announcedToolFace, browserAdapter, apiAdapter, outbound);
            }
        } finally {
            //  顺序由注册时的 order 决定（排空出站 → 停读线程 → 停 worker → 关输出），
            //  每段各自有预算：某一段卡住只记一条 warn 并继续，不会把整个关闭挂死。
            int leftovers = lifecycle.shutdown();
            if (err != null) {
                McpProtocol.diagInfo(err, "threads: " + metrics.summary());
                if (leftovers > 0) {
                    McpProtocol.diagWarn(err, leftovers + " runtime thread(s) still alive after shutdown ("
                            + lifecycle.summary() + ")");
                }
            }
        }
        return handled.get();
    }

    /** 只有能力面方法要求 initialize；诊断/逃生通道不受生命周期闸门限制。 */
    private static boolean isCapabilityRequest(String method) {
        return "tools/list".equals(method) || "tools/call".equals(method);
    }

    /**
     * 工具 worker 关闭宽限期。
     *
     * <p>取 500ms 而不是“等到在途调用结束”：在途调用已有自己的 deadline，关闭路径再等一遍
     * 会把“取消/超时回执”的时延叠加上去（实测 2s 宽限让一次标准取消的端到端耗时从 ~1s 涨到
     * ~3.2s）。这里只等“马上就要结束”的收尾，剩下的交给 daemon 线程自然完成。</p>
     */
    static final int WORKER_CLOSE_GRACE_MILLIS = 500;

    /** 关闭阶段对 deferred 控制通知的有界重试次数。 */
    static final int SHUTDOWN_DRAIN_ATTEMPTS = 5;

    /**
     * 关停链每一阶段的预算。
     *
     * <p>取 2s：比任何一个阶段"正常收尾"的实测耗时都高一个数量级（stdin join 1s、worker 宽限
     * 0.5s），因此正常路径永远不会踩到；只有真卡住（客户端不读管道、浏览器不响应关闭）才会超时，
     * 超时后记一条 warn 并继续下一段，而不是让整个进程挂在 finally 里。</p>
     */
    static final int SHUTDOWN_STAGE_BUDGET_MILLIS = 2_000;

    /** 进度帧队列上限：满了丢最旧，绝不阻塞 worker。 */
    static final int MAX_QUEUED_OUTBOUND = 64;

    /**
     * 控制帧队列上限。
     *
     * <p>控制帧（能力变更通知一类）不该丢，但"绝不丢"不等于"无限攒"：一个每帧几十字节的通知
     * 队列若没有上限，唯一的结局是被某个生产端 bug 撑到 OOM，那时连诊断信息都发不出去。
     * 64 条远高于真实上限（一次会话的能力变更是个位数），到顶说明生产端有循环，丢最旧并告警
     * 比沉默地吃内存更可诊断。</p>
     */
    static final int MAX_QUEUED_CONTROL = 64;

    /** busy 回执的重试提示上限：瞬态冲突不该提示模型空等一整个 deadline。 */
    static final long MAX_BUSY_RETRY_AFTER_MILLIS = 1_000L;

    /** 审计队列上限：1024 条事件足够吸收一次工具调用的突发审计。 */
    static final int AUDIT_QUEUE_CAPACITY = 1_024;

    /**
     * 显式复位在途状态：放弃卡死的 worker、换一个新的单线程执行器，并把浏览器侧置毒。
     *
     * <p>没有这个入口时，worker 若永不返回，{@code inFlight} 会让之后每次调用都立即失败，
     * 只能重启桥。复位后旧线程仍是 daemon，它的迟到结果照常写审计（标 {@code lateCompletion}），
     * 但不再占用后续调用的执行位。</p>
     *
     * <p><b>置毒的原因</b>：被放弃的 worker 仍可能握着同一个 Playwright page，而新 worker 拿到的是
     * 同一个 {@link BrowserToolAdapter}。两个线程同时驱动一个页面会让快照缓存与 ref 索引失效——
     * 这正是"单线程串行"这个前提要防的事。因此复位后浏览器工具一律拒绝，直到服务重启；
     * 文本类工具（prompt / check / analyze / verify）不受影响，仍可继续用。</p>
     *
     * <p>复位次数有上限：每次复位都会遗弃一个仍握着浏览器会话的 daemon 线程，
     * 反复复位等于一边泄漏会话一边让状态更乱。</p>
     */
    private static JsonNode resetInFlight(JsonNode request, InFlight inFlight,
                                          ToolWorkerPool pool,
                                          BrowserToolAdapter browserAdapter,
                                          AgentGovernanceHarness governance, GovernanceContext context,
                                          AtomicInteger resets, McpMetrics metrics, PrintStream err) {
        //  空转复位必须是纯查询：没有在途调用就没有“被放弃的 worker”，置毒只会让浏览器侧白白报废。
        if (!inFlight.busy()) {
            return resetFrame(request, inFlight, browserAdapter, resets.get(), false,
                    "nothing in flight; no state changed (reset only abandons a running call)");
        }
        if (resets.get() >= MAX_INFLIGHT_RESETS) {
            McpProtocol.diagWarn(err, "[mcp][warn] in-flight reset refused: the limit of " + MAX_INFLIGHT_RESETS
                    + " resets per process is reached");
            return resetFrame(request, inFlight, browserAdapter, resets.get(), false,
                    "reset limit reached; restart the bridge instead");
        }
        //  认领结局是复位的唯一线性化点：抢不到说明 worker 已先完成，页面有效，这次复位什么都没放弃。
        Call claimed = inFlight.claimReset();
        if (claimed == null) {
            return resetFrame(request, inFlight, browserAdapter, resets.get(), false,
                    "the in-flight call already completed; no state changed");
        }
        int count = resets.incrementAndGet();
        String abandonedTool = claimed.tool;
        //  只有被放弃的调用可能正握着 page 时才需要置毒：prompt/check 这类纯文本调用
        //  没有浏览器会话，误置毒会让整个桥只剩重启一条路。
        boolean browserTool = McpToolCatalog.isHostTool(abandonedTool);
        try {
            pool.nextGeneration();
            metrics.reset();
            if (browserTool) {
                browserAdapter.poison("browser tools are disabled after an in-flight reset;"
                        + " the previous worker may still drive this page — restart the bridge");
            }
            auditReset(governance, context, abandonedTool, claimed.requestId(), count,
                    browserAdapter.isPoisoned(), err);
            McpProtocol.diagInfo(err, "[mcp][info] in-flight tool call (" + abandonedTool + ") reset on request;"
                    + " the previous worker was abandoned (its late result will still be audited);"
                    + (browserAdapter.isPoisoned() ? " browser tools are now disabled until restart"
                            : " browser tools remain available"));
        } catch (RuntimeException e) {
            //  防御性上限/换代失败不能把分发循环打死；只有浏览器调用才需要保住置毒现场。
            if (browserTool) {
                browserAdapter.poison("in-flight reset claimed the call but worker rotation failed: " + e);
            }
            McpProtocol.diagError(err, "[mcp][error] in-flight reset could not rotate the worker: " + e);
        }
        //  list_changed 不在这里逐点发送：分发循环用工具面指纹统一比对，覆盖所有置毒路径。
        boolean browserPoisoned = browserAdapter.isPoisoned();
        return resetFrame(request, inFlight, browserAdapter, count, true,
                "previous worker abandoned;"
                + (browserPoisoned
                        ? " browser tools disabled; reopen the page after restarting the bridge"
                        : " browser tools remain available")
                + "; late results are still audited");
    }

    /**
     * 复位响应帧：字段含义必须一致。
     *
     * <p>{@code reset} 表示“确实放弃了一个在途调用”，不是“当前没有在途调用”——两者在空闲复位时
     * 会给出互相矛盾的结论（reset=true 但什么都没做）。</p>
     */
    private static JsonNode resetFrame(JsonNode request, InFlight inFlight,
                                       BrowserToolAdapter browserAdapter, int resets,
                                       boolean abandoned, String note) {
        if (!request.hasNonNull("id")) {
            return null;
        }
        ObjectNode frame = MAPPER.createObjectNode();
        frame.put("jsonrpc", "2.0");
        frame.set("id", request.get("id"));
        ObjectNode result = frame.putObject("result");
        result.put("reset", abandoned);
        result.put("inFlight", inFlight.busy());
        result.put("browserPoisoned", browserAdapter.isPoisoned());
        //  这是一个"能力破坏"入口：复位一旦置毒，浏览器工具直到重启都不可用。
        //  只报 browserPoisoned 让调用方以为"重开页面即可"；把结论单列出来，
        //  任何不读 note 的客户端也能一眼看出这次调用永久改变了工具面。
        result.put("capabilityDowngraded", abandoned && browserAdapter.isPoisoned());
        result.put("resets", resets);
        result.put("resetLimit", MAX_INFLIGHT_RESETS);
        result.put("note", note);
        return frame;
    }

    /**
     * 复位审计：一次复位改变的是“桥的能力集”（浏览器工具被永久禁用），必须留痕。
     *
     * <p>只记“被放弃的调用”不够：事后排查看到一堆工具失败，却找不到是哪一次复位造成的。
     * 因此这里既记录被放弃的工具，也记录复位本身与置毒结果。</p>
     */
    private static void auditReset(AgentGovernanceHarness governance, GovernanceContext context,
                                   String abandonedTool, String callId, int resets,
                                   boolean browserPoisoned, PrintStream err) {
        boolean abandoned = abandonedTool != null && !abandonedTool.isBlank();
        String tool = abandoned ? abandonedTool : RESET_TOOL_NAME;
        String disposition = browserPoisoned
                ? "browser tools disabled by reset until restart"
                : "browser tools remain available; text tools unaffected";
        try {
            governance.audit(new ToolCallAuditEvent(
                    UUID.randomUUID().toString(), System.currentTimeMillis(),
                    context.sessionId(), context.principal(), tool,
                    "mcp-server", ToolRiskCatalog.riskOf(tool),
                    GovernanceAction.RESET,
                    "in-flight call abandoned by pw/inflight/reset; " + disposition,
                    "", false, disposition, 0, 0, 0L, "", "",
                    withCallIdentity(Map.of("reset", "true", "resets", String.valueOf(resets),
                            "browserPoisoned", String.valueOf(browserPoisoned),
                            "capabilityDowngraded", String.valueOf(browserPoisoned && abandoned),
                            "abandoned", String.valueOf(abandoned)), callId)));
        } catch (RuntimeException e) {
            McpProtocol.diagError("audit write failed for reset event: " + e);
            if (err != null) {
                McpProtocol.diagError(err, "audit write failed for reset event: " + e);
            }
        }
    }

    /** 复位入口自身的名字：没有可放弃的调用时，用它作为审计里的 tool 字段。 */
    static final String RESET_TOOL_NAME = "pw/inflight/reset";

    /**
     * 只读健康断面方法名。
     *
     * <p>刻意<b>不</b>做成 {@code tools/list} 里的工具：那样会把运维面暴露给模型、占掉工具选择
     * 预算、还要两套 NLS 文案与风险分级；而诊断要的是"任何时刻能读一次"，与
     * {@code pw/inflight/reset} 同层的 internal method 才是合适的位置。</p>
     */
    static final String HEALTH_METHOD = "pw/health";

    /** 复位次数上限：超过就不再复位，要求重启服务。 */
    private static final int MAX_INFLIGHT_RESETS = 3;

    /**
     * 有界读取的超限哨兵（不会与合法 JSON 帧混淆）。
     *
     * <p>带一个进程级随机后缀：原来是一个固定字面量，客户端只要手工发一行
     * {@code \u0000OVERSIZED_FRAME} 就能让审计里的"真超限"与"伪造超限"无法区分
     * （只伤自己，但会污染排障）。后缀不入任何文档，客户端无从构造。</p>
     */
    private static final String OVERSIZED_FRAME = "\u0000OVERSIZED_FRAME:" + UUID.randomUUID();

    /**
     * 有界逐行读取：超过 {@link McpBoundaries#MAX_FRAME_CHARS} 后继续读到行尾再返回，
     * 避免把超限行的剩余部分误当成下一帧。
     */
    private static String readBoundedLine(BlockReader reader) throws IOException {
        StringBuilder sb = new StringBuilder(256);
        int ch;
        boolean overflow = false;
        while ((ch = reader.read()) != -1) {
            if (ch == '\n') {
                break;
            }
            if (!overflow) {
                if (sb.length() >= McpBoundaries.MAX_FRAME_CHARS) {
                    overflow = true;
                    sb.setLength(0);
                } else {
                    sb.append((char) ch);
                }
            }
        }
        if (ch == -1 && sb.isEmpty() && !overflow) {
            return null;
        }
        return overflow ? OVERSIZED_FRAME : sb.toString();
    }

    /** 单帧输出：stdout 只在这里写，整帧一次入队，保证一帧一行且及时 flush。 */
    private static void emit(PrintStream out, JsonNode frame) throws IOException {
        emit(out, frame, false, false);
    }

    /** 通过预留配额写出 -32603；原帧因预算被拒时仍能给出可诊断回执。 */
    private static void emitCritical(PrintStream out, JsonNode frame) throws IOException {
        emit(out, frame, true, false);
    }

    /** 通过控制预留配额写出能力变更通知；它不随数据预算一起降级。 */
    private static void emitControl(PrintStream out, JsonNode frame) throws IOException {
        emit(out, frame, false, true);
    }

    private static void emit(PrintStream out, JsonNode frame, boolean critical, boolean control)
            throws IOException {
        if (frame == null) {
            //  notification 与无 id 的 reset 合法地没有响应；写出字面量 null 会污染协议流。
            return;
        }
        byte[] bytes = (MAPPER.writeValueAsString(frame) + "\n").getBytes(StandardCharsets.UTF_8);
        if (out instanceof ProtocolOut protocolOut) {
            if (critical) {
                protocolOut.async.writeCritical(bytes);
            } else if (control) {
                protocolOut.async.writeControl(bytes);
            } else {
                protocolOut.async.writeFrame(bytes);
            }
            return;
        }
        if (bytes.length > McpBoundaries.MAX_STDOUT_FRAME_BYTES) {
            throw new AsyncOutputStream.OversizedFrameRejection(bytes.length);
        }
        out.write(bytes, 0, bytes.length);
        out.flush();
        if (out.checkError()) {
            throw new IOException("protocol stdout write failed");
        }
    }

    /**
     * 带审计上下文的受保护写出：结果帧被预算拒绝时，先补一条控制面证据再回 -32603。
     *
     * <p>工具执行结果与结果交付是两件事：审计里的 succeeded 仍描述工具执行，
     * OUTPUT_REJECTED 则解释客户端为什么只看到 -32603。</p>
     */
    static void emitGuarded(PrintStream out, JsonNode frame,
                            AgentGovernanceHarness governance,
                            GovernanceContext context) throws IOException {
        emitGuarded(out, frame, governance, context, null, null);
    }

    static void emitGuarded(PrintStream out, JsonNode frame,
                            AgentGovernanceHarness governance,
                            GovernanceContext context, McpMetrics metrics) throws IOException {
        emitGuarded(out, frame, governance, context, metrics, null);
    }

    static void emitGuarded(PrintStream out, JsonNode frame,
                            AgentGovernanceHarness governance,
                            GovernanceContext context, McpMetrics metrics,
                            ProtocolLimiters limiters) throws IOException {
        String callId = McpProtocol.takeResultCallId(frame);
        try {
            emit(out, frame);
        } catch (AsyncOutputStream.OversizedFrameRejection e) {
            //  ProtocolOut 侧的 AsyncOutputStream 已计数；裸 PrintStream 路径必须同口径留证。
            if (metrics != null && !(out instanceof ProtocolOut)) {
                metrics.stdoutRejected();
            }
            if (frame == null || frame.get("id") == null || frame.get("id").isNull()) {
                throw e;
            }
            auditOutputRejected(governance, context, frame, callId, e, limiters);
            //  单帧过大是内容粒度问题：回可操作的结构化提示，让模型改用 offset 翻页重试。
            try {
                emit(out, oversizedResult(frame.get("id"), e.getMessage()));
            } catch (AsyncOutputStream.BudgetRejection fallbackFailure) {
                McpProtocol.diagWarn("oversized-frame fallback was rejected; sending -32603: "
                        + fallbackFailure.getMessage());
                emitCritical(out, McpProtocol.error(frame.get("id"), McpProtocol.INTERNAL_ERROR,
                        fallbackFailure.getMessage()));
            }
        } catch (AsyncOutputStream.BudgetRejection e) {
            if (frame == null || frame.get("id") == null || frame.get("id").isNull()) {
                throw e;
            }
            auditOutputRejected(governance, context, frame, callId, e, limiters);
            try {
                emitCritical(out, McpProtocol.error(frame.get("id"), McpProtocol.INTERNAL_ERROR,
                        e.getMessage()));
            } catch (AsyncOutputStream.BudgetRejection fallbackFailure) {
                McpProtocol.diagWarn("critical stdout budget exhausted; -32603 was not delivered: "
                        + fallbackFailure.getMessage());
                throw fallbackFailure;
            }
        } catch (IOException e) {
            //  容量拒绝与普通 I/O 失败是两类交付证据，前者仍只由 OUTPUT_REJECTED 表示。
            auditOutputDeliveryFailed(governance, context, frame, callId, e, limiters);
            throw e;
        }
    }

    /** 无调用 id 的预建错误帧无法回 -32603；预算拒绝只留诊断，不能让桥退出。 */
    static boolean emitPrebuiltGuarded(PrintStream out, JsonNode frame,
                                       AgentGovernanceHarness governance,
                                       GovernanceContext context, McpMetrics metrics,
                                       PrintStream err) throws IOException {
        return emitPrebuiltGuarded(out, frame, governance, context, metrics, err, null);
    }

    static boolean emitPrebuiltGuarded(PrintStream out, JsonNode frame,
                                       AgentGovernanceHarness governance,
                                       GovernanceContext context, McpMetrics metrics,
                                       PrintStream err, ProtocolLimiters limiters) throws IOException {
        try {
            emitGuarded(out, frame, governance, context, metrics, limiters);
            return true;
        } catch (AsyncOutputStream.BudgetRejection e) {
            if (err != null) {
                McpProtocol.diagWarn(err,
                        "protocol error frame was not delivered: " + e.getMessage());
            }
            return false;
        }
    }

    /** 大帧降级结果：仍是 MCP tool result，但明确告诉模型下一次应该怎么缩小响应。 */
    private static ObjectNode oversizedResult(JsonNode id, String detail) {
        ObjectNode fallback = MAPPER.createObjectNode();
        fallback.put("jsonrpc", "2.0");
        fallback.set("id", id);
        ObjectNode result = fallback.putObject("result");
        result.put(McpProtocol.TOOL_RESULT_MARKER, true);
        result.put("isError", true);
        ObjectNode text = result.putArray("content").addObject();
        text.put("type", "text");
        text.put("text", "Response exceeded the protocol output limit. Retry with offset/limit"
                + " paging or request fewer fields. " + detail);
        ObjectNode structured = result.putObject("structuredContent");
        //  outputSchema 的 anyOf 每个变体都要求结构化载荷自身带一个标记键：
        //  只在 result 上写 toolResult，structuredContent 就成了"没有任何变体成立"的裸对象，
        //  严格校验 outputSchema 的客户端会直接判为协议违规。标记必须落在 structuredContent 里。
        structured.put(McpProtocol.TOOL_RESULT_MARKER, true);
        structured.put("tooLarge", true);
        structured.put("retryWith", "offset/limit paging");
        return fallback;
    }

    /**
     * 追加一条 OUTPUT_REJECTED 控制面审计：以唯一 {@code callId} 配对，
     * 只有拿不到调用票据时才退回客户端可复用的 {@code rpcid} 作为辅助线索。
     *
     * <p>这里只记录预算拒绝；普通 stdout I/O 失败走 {@link #auditOutputDeliveryFailed}，
     * 避免把“容量不足”与“管道断了”混成同一个决策。</p>
     */
    static void auditOutputRejected(AgentGovernanceHarness governance,
                                    GovernanceContext context, JsonNode frame,
                                    String callId, IOException cause) {
        auditOutputRejected(governance, context, frame, callId, cause, null);
    }

    /** 同上，限流窗口由组合根注入；{@code null} 退回进程级兜底（仅静态入口与测试夹具使用）。 */
    static void auditOutputRejected(AgentGovernanceHarness governance,
                                    GovernanceContext context, JsonNode frame,
                                    String callId, IOException cause,
                                    ProtocolLimiters limiters) {
        auditOutputFailure(governance, context, frame, callId, cause,
                GovernanceAction.OUTPUT_REJECTED, limiters);
    }

    /** 普通 stdout I/O 失败同样是可审计的交付证据，但不占用 OUTPUT_REJECTED 口径。 */
    static void auditOutputDeliveryFailed(AgentGovernanceHarness governance,
                                          GovernanceContext context, JsonNode frame,
                                          String callId, IOException cause) {
        auditOutputDeliveryFailed(governance, context, frame, callId, cause, null);
    }

    /** 同上，限流窗口由组合根注入。 */
    static void auditOutputDeliveryFailed(AgentGovernanceHarness governance,
                                          GovernanceContext context, JsonNode frame,
                                          String callId, IOException cause,
                                          ProtocolLimiters limiters) {
        auditOutputFailure(governance, context, frame, callId, cause,
                GovernanceAction.OUTPUT_DELIVERY_FAILED, limiters);
    }

    /**
     * 交付证据共用一条按类别窗口限流的通道：正常逐条留证，抑制期只写一条汇总。
     * {@code Acquisition.summary()} 的含义是“有被折叠的条数要交代”，不是“本条就是汇总行”，
     * 窗口翻转时它可能与放行同时成立——此时必须先补一条结转汇总，再写本窗口第一条明细，
     * 否则上一窗口的折叠量会被这条明细静默覆盖。
     */
    private static void auditOutputFailure(AgentGovernanceHarness governance,
                                           GovernanceContext context, JsonNode frame,
                                           String callId, IOException cause,
                                           GovernanceAction action,
                                           ProtocolLimiters limiters) {
        String frameKind = auditableFrameKind(frame);
        if (governance == null || context == null || frameKind.isEmpty()) {
            return;
        }
        boolean budgetRejection = action == GovernanceAction.OUTPUT_REJECTED;
        String category = budgetRejection ? "output-rejected" : "output-delivery-failed";
        McpProtocol.AuditLimiter.Acquisition acquisition =
                (limiters == null ? PROCESS_LIMITERS : limiters).outputFailure()
                        .acquire(category + ":" + frameKind);
        if (acquisition.summary()) {
            writeOutputFailureAudit(governance, context, frameKind, "", "",
                    0, acquisition.suppressed(), cause, action);
        }
        if (!acquisition.audited()) {
            return;
        }
        writeOutputFailureAudit(governance, context, frameKind, callId,
                frame.path("id").asText(""), rejectedFrameBytes(frame), 0L, cause, action);
    }

    /** 窗口已经关闭的交付证据抑制批次：由 runtime 的低频结转线程调用（进程级兜底窗口）。 */
    static void drainExpiredOutputFailureAuditSuppressions(AgentGovernanceHarness governance,
                                                           GovernanceContext context) {
        drainExpiredOutputFailureAuditSuppressions(governance, context, null);
    }

    /** 同上，限流窗口由组合根指定（必须与写入明细时传入的是同一实例）。 */
    static void drainExpiredOutputFailureAuditSuppressions(AgentGovernanceHarness governance,
                                                           GovernanceContext context,
                                                           ProtocolLimiters limiters) {
        drainOutputFailureAuditSuppressions(governance, context, true, limiters);
    }

    /** 进程关闭前的最后结转：尾部窗口未到点也必须留下计数。 */
    static void drainAllOutputFailureAuditSuppressions(AgentGovernanceHarness governance,
                                                       GovernanceContext context) {
        drainAllOutputFailureAuditSuppressions(governance, context, null);
    }

    /** 同上，限流窗口由组合根指定。 */
    static void drainAllOutputFailureAuditSuppressions(AgentGovernanceHarness governance,
                                                       GovernanceContext context,
                                                       ProtocolLimiters limiters) {
        drainOutputFailureAuditSuppressions(governance, context, false, limiters);
    }

    private static void drainOutputFailureAuditSuppressions(AgentGovernanceHarness governance,
                                                            GovernanceContext context,
                                                            boolean expiredOnly,
                                                            ProtocolLimiters limiters) {
        if (governance == null || context == null) {
            return;
        }
        McpProtocol.AuditLimiter outputFailure =
                (limiters == null ? PROCESS_LIMITERS : limiters).outputFailure();
        List<McpProtocol.AuditLimiter.Suppression> drained = expiredOnly
                ? outputFailure.drainExpired()
                : outputFailure.drainAll();
        for (McpProtocol.AuditLimiter.Suppression suppression : drained) {
            String category = suppression.category();
            int separator = category.lastIndexOf(':');
            if (separator <= 0 || separator == category.length() - 1) {
                McpProtocol.diagWarn("unrecognized output audit limiter category: " + category);
                continue;
            }
            String actionKind = category.substring(0, separator);
            String frameKind = category.substring(separator + 1);
            GovernanceAction action = "output-rejected".equals(actionKind)
                    ? GovernanceAction.OUTPUT_REJECTED
                    : GovernanceAction.OUTPUT_DELIVERY_FAILED;
            writeOutputFailureAudit(governance, context, frameKind, "", "", 0,
                    suppression.count(), null, action);
        }
    }

    /**
     * 落一条交付证据。{@code suppressed > 0} 表示这是限流汇总行：不带 callid/rpcid，
     * 只交代“这个类别在这个窗口里还有多少条没逐条落盘”，避免把 N 次丢失挂到某一个调用上。
     */
    private static void writeOutputFailureAudit(AgentGovernanceHarness governance,
                                                GovernanceContext context,
                                                String frameKind, String callId, String rpcId,
                                                int frameBytes, long suppressed,
                                                IOException cause, GovernanceAction action) {
        boolean summary = suppressed > 0L;
        boolean budgetRejection = action == GovernanceAction.OUTPUT_REJECTED;
        Map<String, String> metadata = new LinkedHashMap<>();
        metadata.put(AuditJson.AUDIT_PHASE,
                budgetRejection ? "output-rejected" : "output-delivery-failed");
        if (budgetRejection) {
            metadata.put(AuditJson.OUTPUT_REJECTED_FLAG, "true");
        }
        metadata.put(AuditJson.FRAME_KIND, frameKind);
        if (summary) {
            metadata.put(AuditJson.OUTPUT_REJECTION_SUMMARY, "true");
            metadata.put(AuditJson.SUPPRESSED, Long.toString(suppressed));
        } else {
            if (callId != null && !callId.isBlank()) {
                metadata.put(AuditJson.CALL_ID, callId);
            }
            if (rpcId != null && !rpcId.isBlank()) {
                metadata.put(AuditJson.RPC_ID, rpcId);
            }
        }
        ToolCallAuditEvent event = new ToolCallAuditEvent(
                UUID.randomUUID().toString(),
                System.currentTimeMillis(),
                context.sessionId(),
                context.principal(),
                "protocol",
                "output",
                ToolRisk.LOW,
                action,
                summary
                        ? (budgetRejection
                                ? "output rejection delivery audit suppressed by limiter"
                                : "output delivery failure audit suppressed by limiter")
                        : cause.getMessage(),
                "",
                false,
                summary
                        ? suppressed + (budgetRejection
                                ? " response frames were rejected by stdout budget;"
                                : " response frames failed stdout delivery;")
                                + " only a summary is audited"
                        : (budgetRejection
                                ? "response frame was rejected by stdout budget"
                                : "response frame could not be delivered through stdout"),
                0,
                frameBytes,
                0L,
                "",
                "",
                metadata);
        try {
            governance.audit(event);
        } catch (RuntimeException e) {
            McpProtocol.diagWarn("output delivery audit failed: " + e);
        }
    }

    /** 被拒帧本应写出的字节数；序列化失败时退回节点文本，口径保持“这条响应有多长”。 */
    private static int rejectedFrameBytes(JsonNode frame) {
        try {
            return MAPPER.writeValueAsString(frame).getBytes(StandardCharsets.UTF_8).length;
        } catch (JsonProcessingException e) {
            return frame.toString().getBytes(StandardCharsets.UTF_8).length;
        }
    }

    /** 只有能代表一次请求交付结果的帧才留证：工具结果或 JSON-RPC error。 */
    private static String auditableFrameKind(JsonNode frame) {
        if (frame == null) {
            return "";
        }
        if (frame.has("error")) {
            return AuditJson.FRAME_KIND_ERROR;
        }
        if (frame.has("result") && frame.path("result").has("structuredContent")) {
            return AuditJson.FRAME_KIND_RESULT;
        }
        return "";
    }

    /** 持有异步写入面的 PrintStream；协议帧只允许走整帧写入，禁止 PrintStream 切片。 */
    static final class ProtocolOut extends PrintStream {
        private final AsyncOutputStream async;

        ProtocolOut(AsyncOutputStream async) {
            super(async, true, StandardCharsets.UTF_8);
            this.async = async;
        }

        @Override
        public void write(int b) {
            throw new IllegalStateException("protocol stdout requires complete frame writes");
        }

        @Override
        public void write(byte[] bytes, int offset, int length) {
            throw new IllegalStateException("protocol stdout requires complete frame writes");
        }
    }

    /**
     * 出站帧分两类：进度帧可以丢最旧以免拖慢 worker；控制帧是能力契约的一部分，正常路径绝不丢，
     * 只有队列突破 {@link #MAX_QUEUED_CONTROL}（意味着生产端出错）时才丢最旧并告警。
     *
     * <p>控制帧走独立预留配额；即便预留也耗尽，它也只会被放回队首等待下一轮排空，
     * 并计入 {@code outboundDeferred}，不会像进度帧那样被丢弃。两类都由分发循环统一写出，
     * 仍然保证 stdout 单一写者、一帧一行。</p>
     */
    static final class OutboundQueues {
        private final Deque<JsonNode> progress = new ArrayDeque<>();
        private final Deque<JsonNode> control = new ArrayDeque<>();
        private final Set<JsonNode> deferredControl =
                Collections.newSetFromMap(new IdentityHashMap<>());
        /**
         * 关停已进入"关协议输出"阶段。
         *
         * <p>有界关停允许某个阶段超时后被放弃，那条排空线程仍在跑；若此时 stdout 阶段关掉
         * {@code protocolOut}，两者就会并发写同一帧，抛出 "protocol stdout is closed" 并被记成
         * {@code [mcp][error]}——现场看起来像故障，实际只是关停竞态。置位后排空循环在下一帧前
         * 自行退出，入队方也不再往一个即将关闭的流里塞帧。</p>
         */
        private volatile boolean stopped;

        void enqueueProgress(JsonNode frame, McpMetrics metrics) {
            if (stopped) {
                metrics.outboundDropped();
                return;
            }
            synchronized (progress) {
                if (progress.size() >= MAX_QUEUED_OUTBOUND) {
                    progress.removeFirst();
                    metrics.outboundDropped();
                }
                progress.addLast(frame);
            }
        }

        void enqueueControl(JsonNode frame) {
            if (stopped) {
                McpProtocol.diagWarn("control notification dropped: protocol output is closing");
                return;
            }
            boolean overflowed = false;
            synchronized (control) {
                //  到顶只可能是生产端出 bug（真实会话的能力变更是个位数）：丢最旧并留痕，
                //  宁可少一条刷新信号，也不让队列无界增长到把进程撑死。
                if (control.size() >= MAX_QUEUED_CONTROL) {
                    JsonNode dropped = control.pollFirst();
                    if (dropped != null) {
                        deferredControl.remove(dropped);
                        overflowed = true;
                    }
                }
                control.addLast(frame);
            }
            //  stderr 是阻塞式 I/O，不能持队列锁写，否则会卡住 drain 与其它入队方。
            if (overflowed) {
                McpProtocol.diagWarn("control queue overflow: oldest capability notification dropped");
            }
        }

        /** 三条队列的当前深度（{@code pw/health} 用）：只读内存、不加锁、不影响入队。 */
        int progressDepth() {
            synchronized (progress) {
                return progress.size();
            }
        }

        int controlDepth() {
            synchronized (control) {
                return control.size();
            }
        }

        /** deferred 是"发出去但还没收到响应"的集合：与 control 深度不等时说明客户端在压着不读。 */
        int deferredDepth() {
            synchronized (control) {
                return deferredControl.size();
            }
        }

        void drain(PrintStream out, AtomicInteger handled, McpMetrics metrics,
                   PrintStream err) throws IOException {
            if (stopped) {
                return;
            }
            drainOne(control, out, handled, metrics, err, true, deferredControl, () -> !stopped);
            drainOne(progress, out, handled, metrics, err, false, null);
        }

        /**
         * 关闭阶段排空：deferred 的控制通知是能力契约，不能只 drain 一次就关流。
         *
         * <p>客户端可能在关闭窗口内恢复读取，异步写线程随之释放预留配额；这里做有界重试给它
         * 送达机会。每次尝试的入队自带等待预算（见 AsyncOutputStream），retry 不是忙等。
         * 重试耗尽仍未送达则显式写错误诊断，不让通知静默消失。</p>
         */
        void drainAtShutdown(PrintStream out, AtomicInteger handled, McpMetrics metrics,
                             PrintStream err) throws IOException {
            for (int attempt = 0; attempt < SHUTDOWN_DRAIN_ATTEMPTS; attempt++) {
                drainOne(control, out, handled, metrics, err, true, deferredControl, () -> !stopped);
                synchronized (control) {
                    if (control.isEmpty()) {
                        break;
                    }
                }
            }
            boolean outstanding;
            synchronized (control) {
                outstanding = !control.isEmpty();
            }
            if (outstanding && err != null) {
                McpProtocol.diagError(err, "control notification was not delivered at shutdown after "
                        + SHUTDOWN_DRAIN_ATTEMPTS + " attempts; clients must refresh tool capabilities");
            }
            drainOne(progress, out, handled, metrics, err, false, null);
        }

        /**
         * 关闭窗口的收口点：先让排空循环停手，再关协议输出。
         *
         * <p>由 {@code stdout} 关停阶段在被 close 之前调用。它是幂等的，重复置位无副作用。</p>
         */
        void stopAccepting() {
            stopped = true;
        }

        static void drainOne(Deque<JsonNode> queue, PrintStream out,
                             AtomicInteger handled, McpMetrics metrics,
                             PrintStream err, boolean control,
                             Set<JsonNode> deferred) throws IOException {
            drainOne(queue, out, handled, metrics, err, control, deferred, null);
        }

        static void drainOne(Deque<JsonNode> queue, PrintStream out,
                             AtomicInteger handled, McpMetrics metrics,
                             PrintStream err, boolean control,
                             Set<JsonNode> deferred, BooleanSupplier stillRunning) throws IOException {
            while (true) {
                if (stillRunning != null && !stillRunning.getAsBoolean()) {
                    //  关闭已越过"放弃等待"这条线：再写一帧就会与 stdout 关闭并发。
                    return;
                }
                JsonNode frame;
                synchronized (queue) {
                    frame = queue.pollFirst();
                }
                if (frame == null) {
                    return;
                }
                try {
                    if (control) {
                        emitControl(out, frame);
                    } else {
                        emitGuarded(out, frame, null, null, metrics);
                    }
                    if (deferred != null) {
                        synchronized (queue) {
                            deferred.remove(frame);
                        }
                    }
                    handled.incrementAndGet();
                } catch (AsyncOutputStream.BudgetRejection e) {
                    if (control) {
                        boolean firstDeferral = true;
                        synchronized (queue) {
                            if (deferred != null) {
                                firstDeferral = deferred.add(frame);
                            }
                            queue.addFirst(frame);
                        }
                        if (firstDeferral) {
                            metrics.outboundDeferred();
                            if (err != null) {
                                McpProtocol.diagWarn(err,
                                        "control notification deferred: " + e.getMessage());
                            }
                        }
                        return;
                    }
                    metrics.outboundDropped();
                    if (err != null) {
                        McpProtocol.diagWarn(err, "outbound notification dropped: " + e.getMessage());
                    }
                }
            }
        }
    }

    /**
     * 工具面指纹：只取真正决定 tools/list 内容的状态。
     *
     * <p>用指纹而不是“每个置毒点记得发一次通知”：取消收口超时、复位失败回退路径都会置毒，
     * 靠调用点记忆必然漏。分发循环每轮比对，变化即发一次标准通知。</p>
     */
    static int toolFaceVersion(BrowserToolAdapter browser, ApiToolAdapter api) {
        //  tools/list 只关心“浏览器面是否可用”：未装配宿主时再置毒也不会改变工具清单。
        boolean browserUsable = browser != null && browser.isAvailable() && !browser.isPoisoned();
        int version = 17;
        version = 31 * version + (browserUsable ? 1 : 0);
        version = 31 * version + (browserUsable && browser.supportsSecretFilling() ? 1 : 0);
        version = 31 * version + (api != null && api.isAvailable() ? 1 : 0);
        return version;
    }

    private static int reconcileToolFace(int announced, BrowserToolAdapter browser,
                                         ApiToolAdapter api, OutboundQueues outbound) {
        int current = toolFaceVersion(browser, api);
        if (current != announced) {
            announceToolsListChanged(outbound);
        }
        return current;
    }

    /** 工具面变化的标准通知；置毒后浏览器工具会永久从 tools/list 移除。 */
    private static void announceToolsListChanged(OutboundQueues outbound) {
        ObjectNode frame = MAPPER.createObjectNode();
        frame.put("jsonrpc", "2.0");
        frame.put("method", "notifications/tools/list_changed");
        outbound.enqueueControl(frame);
    }

    /** 非工具调用：同步处理，不走 worker（轻量、不碰浏览器）。 */
    private static JsonNode handleSafely(JsonNode request, SkeletonToolAdapter adapter,
                                         BrowserToolAdapter browserAdapter,
                                         ApiToolAdapter apiAdapter,
                                         AgentGovernanceHarness governance, GovernanceContext context,
                                         PrintStream err, McpProtocol.ProgressSink progressSink,
                                         ProtocolLimiters limiters) {
        try {
            return McpProtocol.handle(request, adapter, browserAdapter, apiAdapter, governance, context,
                    progressSink, limiters);
        } catch (RuntimeException e) {
            McpProtocol.diagError(err, "[mcp][error] internal error: " + e);
            return McpProtocol.internalError(request.get("id"), "request dispatch", e);
        }
    }

    /**
     * 把进度通知绑定到一次调用票据：主循环一旦认领超时/取消，worker 的迟到完成就不再发进度帧。
     *
     * <p>审计必须保留真实迟到结果，协议通知却不能引用已经结束的请求——两者语义不同。
     */
    static McpProtocol.ProgressSink callProgress(Call call, McpProtocol.ProgressSink delegate) {
        if (delegate == null) {
            return null;
        }
        return (token, progress, total, message) -> {
            if (call.progressActive()) {
                delegate.onProgress(token, progress, total, message);
            }
        };
    }

    /**
     * 已有调用在途时的 busy 回帧。
     *
     * <p>剩余预算可能接近整个 deadline；把它直接提示给模型会诱导“等 30 秒再试”，
     * 而这个冲突多半只是一个尚未收口的瞬态。给一个短重试窗口即可。</p>
     */
    private static JsonNode busyResult(JsonNode request, String tool, long timeoutMillis,
                                       InFlight inFlight, AgentGovernanceHarness governance,
                                       GovernanceContext context) {
        long remaining = timeoutMillis > 0
                ? timeoutMillis - TimeUnit.NANOSECONDS.toMillis(
                        System.nanoTime() - inFlight.currentStartedAtNanos())
                : MAX_BUSY_RETRY_AFTER_MILLIS;
        long retryAfterMillis = Math.min(MAX_BUSY_RETRY_AFTER_MILLIS, Math.max(1L, remaining));
        auditRejected(governance, context, tool,
                "another tool call is still in flight; busy result returned",
                Map.of("busy", "true", "retryAfterMillis", Long.toString(retryAfterMillis)),
                rpcIdOf(request));
        return McpProtocol.busyToolResult(request.get("id"), tool, retryAfterMillis);
    }

    /**
     * 给治理器套一层“迟到结局”改写：超时/取消/复位之后 worker 才完成的调用，
     * 仍要写真实结果，但必须带上 {@code lateCompletion} 标记，否则审计与副作用互相矛盾。
     *
     * <p>结局归属放在 {@link InFlight} 的票据上（而不是调用栈局部）：超时返回主循环后，
     * 迟到的取消/复位仍需要能认领同一次调用，否则页面直到进程退出都没人关。
     * 意图审计能力必须原样透传——它是 fail-closed 的执行前闸门，不能在这一层被吞掉。</p>
     */
    private static AgentGovernanceHarness lateAwareGovernance(AgentGovernanceHarness governance,
                                                              Call call,
                                                              AtomicBoolean timedOut,
                                                              AtomicBoolean cancelled) {
        return new LateAwareGovernance(governance, call, timedOut, cancelled);
    }

    /** {@link #lateAwareGovernance} 的委托实现；单独成型便于在用例里直接驱动。 */
    private static final class LateAwareGovernance implements AgentGovernanceHarness,
            McpProtocol.IntentAuditCapable {

        private final AgentGovernanceHarness delegate;
        private final Call call;
        private final AtomicBoolean timedOut;
        private final AtomicBoolean cancelled;

        LateAwareGovernance(AgentGovernanceHarness delegate, Call call, AtomicBoolean timedOut,
                            AtomicBoolean cancelled) {
            this.delegate = delegate;
            this.call = call;
            this.timedOut = timedOut;
            this.cancelled = cancelled;
        }

        @Override
        public com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.GovernanceDecision decide(
                com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolCallRequest request) {
            return delegate.decide(request);
        }

        @Override
        public void auditIntent(
                com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolCallRequest request,
                com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.GovernanceDecision decision,
                ToolCallAuditEvent event) {
            if (delegate instanceof McpProtocol.IntentAuditCapable capable) {
                capable.auditIntent(request, decision, event);
                return;
            }
            throw new IllegalStateException("governance harness does not support fail-closed intent audit");
        }

        @Override
        public void audit(ToolCallAuditEvent event) {
            String abandonReason = call.abandonReason();
            if (abandonReason != null) {
                delegate.audit(markLateCompletion(event, abandonReason));
            } else if (timedOut.get()) {
                delegate.audit(markLateCompletion(event, "timeout"));
            } else if (cancelled.get()) {
                delegate.audit(markLateCompletion(event, "cancel"));
            } else {
                delegate.audit(event);
            }
        }
    }

    /**
     * 一次 {@code tools/call} 需要的全部协作对象。
     *
     * <p>这些引用彼此无关（请求帧、适配器、线程池、队列、计量、生命周期），
     * 但都属于"这一次调用"的上下文，散在 21 个位置上既读不下去、也容易在新增依赖时错位。
     * 打包成一个值对象后，签名只剩一个参数，新增一项也不影响调用方顺序。</p>
     */
    private record CallScope(JsonNode request, SkeletonToolAdapter adapter,
                             BrowserToolAdapter browserAdapter, ApiToolAdapter apiAdapter,
                             AgentGovernanceHarness governance, GovernanceContext context,
                             ToolWorkerPool pool, long timeoutMillis,
                             InFlight inFlight, PrintStream err, PrintStream out,
                             InboundQueue inbound, Deque<JsonNode> queuedInbound,
                             OutboundQueues outbound, AtomicInteger handled,
                             AtomicInteger resets, McpMetrics metrics,
                             McpProtocol.ProgressSink progressSink,
                             RuntimeLifecycle lifecycle,
                             SessionCleanupLane cleanupLane,
                             ProtocolLimiters limiters) {
    }

    /**
     * 工具调用：在 worker 上执行并限时等待。
     *
     * <p>超时回 <b>tool result</b>（{@code timedOut} / {@code resultUnknown}）并写一条「结果未知」审计，
     * 但不打断 worker——强行 Thread.interrupt 对阻塞的 Playwright 调用无效，
     * 且可能把客户端连接留在半开状态。worker 最终完成时
     * 仍写它的真实结果，并标记 {@code lateCompletion=true}，避免审计与副作用互相矛盾。
     * 超时期间用 {@code inFlight} 立即拒绝后续工具调用，不让它们排队等满额超时；
     * 卡死的 worker 可用 {@code pw/inflight/reset} 显式放弃并换新执行器。</p>
     *
     * <p>超时不回 JSON-RPC 错误：请求本身合法，只是没在 deadline 内回来。做成 tool result，
     * 模型才能读到"超时了、结果未知、调用可能还在跑"，进而先核对页面状态而不是盲目重试。</p>
     */
    private static JsonNode callWithDeadline(CallScope scope) throws IOException {
        //  参数对象只解决"签名读不下去"：方法体 400 行仍然用这些本地终态引用，
        //  免得每一处都写成 scope.xxx()，也顺手保证它们不可被重写。
        JsonNode request = scope.request();
        SkeletonToolAdapter adapter = scope.adapter();
        BrowserToolAdapter browserAdapter = scope.browserAdapter();
        ApiToolAdapter apiAdapter = scope.apiAdapter();
        AgentGovernanceHarness governance = scope.governance();
        GovernanceContext context = scope.context();
        ToolWorkerPool pool = scope.pool();
        long timeoutMillis = scope.timeoutMillis();
        InFlight inFlight = scope.inFlight();
        PrintStream err = scope.err();
        PrintStream out = scope.out();
        InboundQueue inbound = scope.inbound();
        Deque<JsonNode> queuedInbound = scope.queuedInbound();
        OutboundQueues outbound = scope.outbound();
        AtomicInteger handled = scope.handled();
        AtomicInteger resets = scope.resets();
        McpMetrics metrics = scope.metrics();
        McpProtocol.ProgressSink progressSink = scope.progressSink();
        RuntimeLifecycle lifecycle = scope.lifecycle();
        SessionCleanupLane cleanupLane = scope.cleanupLane();
        ProtocolLimiters limiters = scope.limiters();
        String tool = request.path("params").path("name").asText("");
        String requestId = request.hasNonNull("id") ? request.get("id").asText() : "";
        Call call = inFlight.enter(tool, requestId);
        if (call == null) {
            return busyResult(request, tool, timeoutMillis, inFlight, governance, context);
        }
        AtomicBoolean timedOut = new AtomicBoolean(false);
        AtomicBoolean cancelled = new AtomicBoolean(false);
        AgentGovernanceHarness lateAware = lateAwareGovernance(governance, call, timedOut, cancelled);
        CompletableFuture<JsonNode> resultFuture = new CompletableFuture<>();
        long submittedAtNanos = System.nanoTime();
        AtomicLong startedAtNanos = new AtomicLong();
        ToolWorkerSlot worker = pool.current();
        try {
            worker.submit(() -> {
                //  第一件事就是记“我真正开始跑了”：这个时延是“调用还没开始就被 deadline 判超时”的先兆。
                startedAtNanos.set(System.nanoTime());
                String toolName = request.path("params").path("name").asText("");
                JsonNode outcome = null;
                AtomicReference<Throwable> failure = new AtomicReference<>();
                try {
                    if (call.outcome() == CALL_ABANDONED) {
                        //  取消/复位发生在任务排队期间：工具绝不能照常执行（写动作的副作用不可撤销）。
                        //  结果帧对客户端已无意义（取消回执已发），只完成 future 让分发线程收口。
                        outcome = McpProtocol.cancelledToolResult(request.get("id"), toolName,
                                "tool call was abandoned before it started; no side effect was performed");
                    } else {
                        outcome = McpProtocol.handle(request, adapter, browserAdapter, apiAdapter, lateAware,
                                context, callProgress(call, progressSink), limiters);
                        //  先认领“完成”，再发信号：若分发线程已经抢到 ABANDONED，这里 CAS 失败，
                        //  finally 就按取消契约收口页面。
                        call.complete();
                    }
                } catch (Throwable t) {
                    failure.set(t);
                    worker.recordTaskCrash();
                } finally {
                    //  先解 busy，再发结果，最后做清理：收口可能卡在原生 close 上，
                    //  而“是否 busy”和“客户端能否继续”都不该由它决定。
                    boolean abandoned = call.isAbandoned();
                    boolean abandonBrowser = abandoned && McpToolCatalog.isHostTool(toolName);
                    if (abandonBrowser) {
                        browserAdapter.beginSessionCleanup();
                        browserAdapter.forgetCurrentSession();
                    }
                    inFlight.leave(call);
                    Throwable thrown = failure.get();
                    if (thrown == null) {
                        resultFuture.complete(outcome);
                    } else {
                        resultFuture.completeExceptionally(thrown);
                    }
                    if (abandonBrowser) {
                        try {
                            cleanupAbandonedSession(browserAdapter, err, cleanupLane);
                        } finally {
                            browserAdapter.endSessionCleanup();
                        }
                    }
                }
                //  CompletableFuture 负责把结果/异常交给分发线程，submit 的 Future 不再被读取。
                return null;
            });
        } catch (RejectedExecutionException e) {
            //  executor 已关闭：不释放 inFlight 会让之后每次调用都报“上一次还没回来”。
            inFlight.leave(call);
            McpProtocol.diagError(err, "[mcp][error] tool worker rejected the call: " + e);
            return McpProtocol.internalError(request.get("id"), "worker submit", e);
        }
        //  orTimeout 使用 JDK 的延迟任务：没有 10ms 定时器被叫醒，只有结果/输入/截止三个事件源。
        CompletableFuture<JsonNode> guardedResult = resultFuture.copy();
        if (timeoutMillis > 0) {
            guardedResult.orTimeout(timeoutMillis, TimeUnit.MILLISECONDS);
        }
        //  有界队列把背压一路传回 stdin 读线程：工具卡住期间客户端持续灌帧不能无界吃堆。
        BlockingQueue<Inbound> liveFrames = new ArrayBlockingQueue<>(MAX_QUEUED_INBOUND);
        AtomicReference<CompletableFuture<Inbound>> frameWaiter =
                new AtomicReference<>(new CompletableFuture<>());
        AtomicBoolean inputClosed = new AtomicBoolean();
        Thread pump = McpThreads.newDaemon(INFLIGHT_PUMP_THREAD, () -> {
            while (!Thread.currentThread().isInterrupted()
                    && pumpOne(() -> inbound.take(), liveFrames, frameWaiter, inputClosed)) {
                //  单步搬运；中断只允许发生在“帧已入 liveFrames”之后，收尾排空才能接手。
            }
        }, err, metrics);
        pump.start();
        //  观察线程只在本调用期间存在一条（InFlight 串行化保证同一时刻只有一个调用），
        //  登记归属：调用结束没退出就是泄漏，由关闭后的 aliveThreads 断面暴露。
        lifecycle.own(pump);
        boolean resetAbandoned = false;
        boolean timedOutByFuture = false;
        boolean waitingForInput = true;
        try {
            while (!resultFuture.isDone() && !timedOutByFuture && !resetAbandoned) {
                outbound.drain(out, handled, metrics, err);
                if (call.cancelRequested.get()) {
                    cancelled.set(true);
                    break;
                }
                //  先挂等待再查队列：pump 只会完成“被换出去的那一个”future。
                //  反过来（先 poll 再取 future）会读到刚换上的新 future，把已入队的帧睡到下一次唤醒。
                CompletableFuture<Inbound> waiter = frameWaiter.get();
                Inbound extra = liveFrames.poll();
                if (extra == null) {
                    if (inputClosed.get()) {
                        waitingForInput = false;
                    }
                    try {
                        if (waitingForInput) {
                            CompletableFuture.anyOf(guardedResult, waiter).get();
                        } else {
                            guardedResult.get();
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return McpProtocol.internalError(request.get("id"), "read loop interrupt", e);
                    } catch (ExecutionException e) {
                        Throwable cause = e.getCause();
                        if (cause instanceof TimeoutException) {
                            timedOutByFuture = true;
                            //  在线性化点立即标记：worker 若在结果帧构造前完成，迟到审计也必须按超时处理。
                            timedOut.set(true);
                            call.settleProgress();
                            break;
                        }
                        McpProtocol.diagError(err, "[mcp][error] tool execution error: " + cause);
                        return McpProtocol.internalError(request.get("id"), "tool worker", cause);
                    }
                    continue;
                }
                if (extra.prebuilt()) {
                    emitGuarded(out, extra.frame(), governance, context, metrics, limiters);
                    handled.incrementAndGet();
                    continue;
                }
                JsonNode frame = extra.frame();
                String method = frame.path("method").asText();
                if ("notifications/cancelled".equals(method)) {
                    String cancelId = frame.path("params").path("requestId").asText("");
                    //  只对“确实是当前票据的那一条”认领取消：先比对 requestId，再抢 outcome。
                    //  抢不到（worker 已先认领 COMPLETED）就当作迟到取消忽略，回真实结果。
                    if (claimCancel(cancelId, inFlight, call, governance, context, err)) {
                        cancelled.set(true);
                        break;
                    }
                } else if ("ping".equals(method)) {
                    //  存活探测不参与工具保序：生产恒为 bounded 调用，若也排队，工具卡住时
                    //  客户端会先判定连接失效。ping 无状态，立即回。
                    emitGuarded(out, handleSafely(frame, adapter, browserAdapter, apiAdapter, governance,
                                    context, err, progressSink, limiters),
                            governance, context, metrics, limiters);
                    handled.incrementAndGet();
                } else if ("pw/inflight/reset".equals(method)) {
                    //  逃生舱属于控制面，与 ping、取消同级：必须就地处理，不能被任何已排队的
                    //  业务帧门控。它只作用于“当前在途调用”，不改变排队帧自身的执行顺序。
                    emitGuarded(out, resetInFlight(frame, inFlight, pool, browserAdapter, governance,
                                    context, resets, metrics, err),
                            governance, context, metrics, limiters);
                    handled.incrementAndGet();
                    resetAbandoned = true;
                    break;
                } else if (queuedInbound.size() < MAX_QUEUED_INBOUND) {
                    queuedInbound.addLast(frame);
                } else if (frame.hasNonNull("id")) {
                    auditRejected(governance, context, method,
                            "inbound queue is full while a tool call is running",
                            Map.of("inboundQueueFull", "true", "method", method),
                            rpcIdOf(frame));
                    emitGuarded(out, McpProtocol.error(frame.get("id"), McpProtocol.INTERNAL_ERROR,
                            "server is busy with a tool call and the inbound queue is full;"
                            + " retry after it returns"), governance, context, metrics, limiters);
                    handled.incrementAndGet();
                } else {
                    //  JSON-RPC 通知没有 id，不得回响应；队列满时只能丢弃并留证。
                    auditRejected(governance, context, method,
                            "inbound notification dropped while a tool call is running",
                            Map.of("inboundQueueFull", "true", "method", method),
                            rpcIdOf(frame));
                    McpProtocol.diagWarn(err, "[mcp][warn] dropped inbound notification while busy: "
                            + frame.path("method").asText(""));
                }
            }
        } finally {
            finishPump(pump, liveFrames, queuedInbound, out, handled, governance, context, metrics,
                    limiters);
        }
        outbound.drain(out, handled, metrics, err);
        recordWorkerStartLatency(submittedAtNanos, startedAtNanos, metrics, err);
        if (resetAbandoned) {
            //  不 cancel future：复位已把 outcome 置为 ABANDONED。任务若还在队列里，它会很快
            //  被 worker 取到、看到 ABANDONED 直接跳过执行并收口会话；cancel 会把队列项删掉，
            //  连这次收口都不会发生。
            return McpProtocol.cancelledToolResult(request.get("id"), tool,
                    "tool call abandoned by pw/inflight/reset; "
                            + (browserAdapter.isPoisoned()
                                    ? "browser tools are disabled until the bridge restarts"
                                    : "browser tools remain available")
                            + " (text tools keep working)");
        }
        if (cancelled.get()) {
            return cancelledToolFrame(request, tool);
        }
        if (!resultFuture.isDone() || timedOutByFuture) {
            return deadlineToolFrame(request, tool, timeoutMillis, call, governance, context,
                    metrics, timedOut);
        }
        return awaitToolResult(resultFuture, request, err);
    }

    /**
     * 取消后的结果帧：会话所有权还在 worker 手上，所以这里只能解释"为什么现在不能再用"。
     *
     * <p>刻意不撤销提交：任务若还在池队列里被移除，worker 的 finally 不会执行——会话没人收口，
     * inFlight 也会永久 busy。所有权只能交给 worker 自己归还。</p>
     */
    private static JsonNode cancelledToolFrame(JsonNode request, String tool) {
        return McpProtocol.cancelledToolResult(request.get("id"), tool,
                "tool call cancelled by client; the page session closes when the abandoned call"
                        + " returns, and further tool calls are refused until then"
                        + " (pw/inflight/reset abandons it immediately and disables browser tools)");
    }

    /**
     * 超过 deadline 的结果帧：客户端侧已经结束，但 worker 还在跑。
     *
     * <p>迟到 worker 仍要写真实审计、收口自己的会话并释放 inFlight，所以同样不撤销提交；
     * 这里只做三件事——标记超时、停掉进度通知、记下"结果未知"。</p>
     */
    private static JsonNode deadlineToolFrame(JsonNode request, String tool, long timeoutMillis,
                                              Call call, AgentGovernanceHarness governance,
                                              GovernanceContext context, McpMetrics metrics,
                                              AtomicBoolean timedOut) {
        timedOut.set(true);
        call.settleProgress();
        metrics.callTimeout();
        auditTimeout(governance, context, request, timeoutMillis);
        return McpProtocol.timeoutToolResult(request.get("id"), tool, timeoutMillis);
    }

    /** worker 结果的取值点：中断与异常都不能让读循环退出，只能变成一条错误帧。 */
    private static JsonNode awaitToolResult(CompletableFuture<JsonNode> resultFuture,
                                            JsonNode request, PrintStream err) {
        try {
            return resultFuture.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return McpProtocol.internalError(request.get("id"), "read loop interrupt", e);
        } catch (Exception e) {
            McpProtocol.diagError(err, "[mcp][error] tool execution error: " + e);
            return McpProtocol.internalError(request.get("id"), "tool worker", e);
        }
    }

    /**
     * 被放弃调用的会话收口：有界执行，超时就置毒并留证。
     *
     * <p>无界 close 会把 worker 永久钉在 finally 里；即使 inFlight 已先释放，next task 也会排在
     * 它后面。2 秒收不住说明原生 close 已挂死——继续驱动这张 page 只会产生更乱的现场，
     * 因此把浏览器面置毒（文本工具不受影响），让下一次调用明确失败而不是假装可用。</p>
     */
    private static void cleanupAbandonedSession(BrowserToolAdapter browserAdapter, PrintStream err,
                                                SessionCleanupLane lane) {
        boolean finished = lane.submitAndWait(() -> {
            try {
                //  只调宿主：适配器字段已由 worker 在归还票据前清空，收口线程不再写字段。
                browserAdapter.cancelHostSessionOnly();
            } catch (Throwable t) {
                //  包括 Error：收口失败不能再抛回线程池，否则 leave 之后的现场无人知晓。
                McpProtocol.diagError(err, "[mcp][error] cancel cleanup failed: " + t);
            }
        }, CANCEL_CLEANUP_MILLIS);
        if (!finished) {
            browserAdapter.poison("cancel cleanup exceeded " + CANCEL_CLEANUP_MILLIS
                    + "ms; browser tools are disabled until restart");
            McpProtocol.diagWarn(err, "[mcp][warn] cancel cleanup still running after " + CANCEL_CLEANUP_MILLIS
                    + "ms; browser tools are now disabled until restart");
            McpThreads.dumpThreads(McpThreads.CANCEL_CLEANUP, err);
        }
    }

    /**
     * 记录“任务从投递到真正开始执行”的时延。
     *
     * <p>0 表示任务从未开始（队列里被 deadline 抢先，或已被 reset 取消）；这种情形由超时/取消
     * 各自的结果帧解释。超过阈值时打一行 WARN 并计入汇总的 {@code startMax}，让下一次现场
     * 不必再靠猜“线程是不是没起来”。</p>
     */
    private static void recordWorkerStartLatency(long submittedAtNanos, AtomicLong startedAtNanos,
                                                 McpMetrics metrics, PrintStream err) {
        long started = startedAtNanos.get();
        if (started == 0L) {
            return;
        }
        long latencyMillis = TimeUnit.NANOSECONDS.toMillis(started - submittedAtNanos);
        if (metrics != null) {
            metrics.workerStartLatency(latencyMillis);
        }
        if (latencyMillis > WORKER_START_WARN_MILLIS && err != null) {
            McpProtocol.diagInfo(err, "[mcp][info] tool worker started " + latencyMillis
                    + "ms after submit; the call may be judged timed out before it actually runs");
        }
    }

    /** 从 JSON-RPC 帧取客户端请求 id；中断类审计用它把 intent 与超时/取消/复位对上。 */
    private static String rpcIdOf(JsonNode frame) {
        if (frame == null || !frame.hasNonNull("id") || !frame.get("id").isValueNode()) {
            return "";
        }
        return frame.get("id").asText();
    }

    /** 中断事件同时写 callid 与 rpcid：前者供审计配对，后者对应客户端可见的 id。 */
    private static Map<String, String> withCallIdentity(Map<String, String> metadata, String callId) {
        Map<String, String> result = new LinkedHashMap<>(metadata);
        if (callId != null && !callId.isBlank()) {
            result.put(AuditJson.CALL_ID, callId);
            result.put(AuditJson.RPC_ID, callId);
        }
        return result;
    }

    /** 超时审计：明确“结果未知”，不冒充 DENY 已阻止副作用；风险等级取该工具的实际等级。 */
    private static void auditTimeout(AgentGovernanceHarness governance, GovernanceContext context,
                                     JsonNode request, long timeoutMillis) {
        String tool = request.path("params").path("name").asText("");
        try {
            governance.audit(new ToolCallAuditEvent(
                    UUID.randomUUID().toString(), System.currentTimeMillis(),
                    context.sessionId(), context.principal(), tool,
                    ToolRiskCatalog.sourceOf(tool), ToolRiskCatalog.riskOf(tool),
                    GovernanceAction.TIMEOUT, "execution deadline exceeded; result unknown", "",
                    false, timeoutMillis + " ms deadline exceeded; result unknown",
                    0, 0, timeoutMillis, "", "",
                    withCallIdentity(Map.of("auditphase", "interrupt", "resultUnknown", "true",
                            "timeoutMillis", Long.toString(timeoutMillis)), rpcIdOf(request))));
        } catch (RuntimeException e) {
            //  审计写失败不能把超时结果变成读循环异常：客户端需要收到“结果未知”这一帧。
            McpProtocol.diagError("audit write failed for timeout event: " + e);
        }
    }

    /**
     * 标准取消：只放弃当前在途调用与页面会话，不碰 poisonedReason。
     *
     * <p>与 {@code pw/inflight/reset} 的关键区别：这里换掉 worker 是为了避免旧线程继续驱动已关闭的页，
     * 但浏览器工具仍然可用——下一次 {@code open_page} 就能重建会话。requestId 不匹配时不动作，
     * 防止迟到的取消通知误伤另一个调用。</p>
     */
    private static boolean handleCancelNotification(JsonNode notification, InFlight inFlight,
                                                    AgentGovernanceHarness governance,
                                                    GovernanceContext context, PrintStream err) {
        String requestId = notification.path("params").path("requestId").asText("");
        return claimCancel(requestId, inFlight, null, governance, context, err);
    }

    /**
     * 认领一次客户端取消：两条入口（读循环就地处理、pump 帧分支）共用这一份。
     *
     * <p>取消有两处入口是协议决定的（通知可能在任何线程被读到），但处置只能有一种口径：
     * 比对 requestId → 抢 outcome → 记 CANCELLED 审计 → 打日志，然后由调用方决定怎么回帧。
     * 此前两处各写一遍，任何一处调整措辞或审计都会被另一处悄悄推翻。</p>
     *
     * @param current 正在等结果的调用；只有它才知道"取消是不是迟到"（可为 null）
     * @return 是否认领成功
     */
    private static boolean claimCancel(String cancelId, InFlight inFlight, Call current,
                                       AgentGovernanceHarness governance, GovernanceContext context,
                                       PrintStream err) {
        Call claimed = inFlight.abandonCurrent(cancelId, "cancel");
        if (claimed == null) {
            //  没有在途调用、或 requestId 不是当前这一条、或 worker 已先完成：迟到取消一律忽略。
            if (current != null && current.matches(cancelId)) {
                McpProtocol.diagWarn(err, "[mcp][warn] cancel arrived after the call finished; ignored"
                        + " (result is already on its way)");
            }
            return false;
        }
        //  这里只记账与打标：真正的关闭动作由 worker 在返回时自己执行（见 callWithDeadline 的 finally）。
        auditCancelled(governance, context, claimed.tool, claimed.requestId());
        McpProtocol.diagWarn(err, "[mcp][warn] in-flight tool call (" + claimed.tool + ") cancelled by client;"
                + " the owning worker closes the page session when it returns"
                + " (no other thread touches Playwright)");
        return true;
    }

    /**
     * 拒绝也要留痕：busy 与入站队列满都没有进入工具治理域，不能因此从审计里消失。
     *
     * <p>用 DENY 的“没有副作用”语义，但靠 metadata 区分是被桥的串行约束拒绝，
     * 而不是策略引擎判定的高危工具。</p>
     */
    static void auditRejected(AgentGovernanceHarness governance, GovernanceContext context,
                              String tool, String reason, Map<String, String> metadata,
                              String callId) {
        String safeTool = tool == null || tool.isBlank() ? "pw/bridge/rejected" : tool;
        try {
            governance.audit(new ToolCallAuditEvent(
                    UUID.randomUUID().toString(), System.currentTimeMillis(),
                    context.sessionId(), context.principal(), safeTool,
                    ToolRiskCatalog.sourceOf(safeTool), ToolRiskCatalog.riskOf(safeTool),
                    GovernanceAction.DENY, reason, "", false, reason,
                    0, 0, 0L, "", "", withCallIdentity(metadata, callId)));
        } catch (RuntimeException e) {
            McpProtocol.diagError("audit write failed for bridge rejection: " + e);
        }
    }

    /** 取消审计：与 TIMEOUT/RESET 分开记账，避免把"客户端主动中止"读成"结果未知"或"能力关闭"。 */
    private static void auditCancelled(AgentGovernanceHarness governance, GovernanceContext context,
                                       String tool, String callId) {
        String safeTool = tool == null || tool.isBlank() ? "pw/notifications/cancelled" : tool;
        try {
            governance.audit(new ToolCallAuditEvent(
                    UUID.randomUUID().toString(), System.currentTimeMillis(),
                    context.sessionId(), context.principal(), safeTool,
                    ToolRiskCatalog.sourceOf(safeTool), ToolRiskCatalog.riskOf(safeTool),
                    GovernanceAction.CANCELLED, "cancelled by client via notifications/cancelled", "",
                    false, "cancel acknowledged; the owning worker closes the page session when it returns",
                    0, 0, 0L, "", "",
                    withCallIdentity(Map.of("cancelled", "true", "sessionClosedByWorker", "true",
                            "browserPoisoned", "false"), callId)));
        } catch (RuntimeException e) {
            McpProtocol.diagError("audit write failed for cancel event: " + e);
        }
    }

    /** worker 在超时后才完成时，保留其真实审计并追加标记，使两事件可被对账。 */
    private static ToolCallAuditEvent markLateCompletion(ToolCallAuditEvent event, String interruptedBy) {
        Map<String, String> metadata = new HashMap<>(event.metadata());
        metadata.put("lateCompletion", "true");
        metadata.put("interruptedBy", interruptedBy);
        return new ToolCallAuditEvent(
                event.eventId(), event.timestampMillis(), event.sessionId(), event.principal(),
                event.tool(), event.source(), event.risk(), event.decision(), event.decisionReason(),
                event.approvalId(), event.succeeded(), event.failureReason(), event.argumentBytes(),
                event.resultBytes(), event.durationMillis(), event.requestFingerprint(),
                event.resultFingerprint(), metadata);
    }

    /**
     * 逐行剥离 UTF-8 BOM：Windows 上的 PowerShell 7 默认 {@code $OutputEncoding} 带
     * {@code EF-BB-BF}，管道写入 native stdin 时首帧会带 BOM；MCP 的 {@code initialize}
     * 恰好是第一帧，若不剥离会直接回 {@code -32700} 并丢掉握手。
     */
    private static String stripBom(String line) {
        return !line.isEmpty() && line.charAt(0) == '\uFEFF' ? line.substring(1) : line;
    }

    /**
     * 组装 {@code pw/health} 的只读断面。
     *
     * <p>设计原则：<b>只读、零副作用、不阻塞</b>。每个字段都来自一次内存读，不做文件 I/O、
     * 不碰浏览器、不加锁——否则"查健康"本身会在故障现场变成新的故障点。</p>
     *
     * <p>字段分四层：{@code ok/degraded/reasons} 给脚本一个布尔入口与降级原因；{@code capabilities}
     * 与 {@code tools/list} 同源（都走 {@link ToolInvoker#view}），不再让"浏览器已置毒、健康断面仍报 ok"
     * 这种事发生；{@code lifecycle/threads/inflight/queues} 给运维定位"堵在哪一层"；
     * {@code metrics} 保留既有的单行摘要口径，不重造计数器。</p>
     */
    static ObjectNode healthSnapshot(JsonNode request, RuntimeLifecycle lifecycle, McpMetrics metrics,
                                     ToolWorkerPool pool, InFlight inFlight, InboundQueue inbound,
                                     OutboundQueues outbound, ToolInvoker.CapabilityView caps) {
        ObjectNode frame = MAPPER.createObjectNode();
        frame.put("jsonrpc", "2.0");
        frame.set("id", request.get("id"));
        ObjectNode result = frame.putObject("result");

        RuntimeLifecycle.Status status = lifecycle == null ? null : lifecycle.status();
        //  ok 是"还能正常干活"的唯一布尔入口：既要桥没在关停，也要没有能力面降级。
        boolean lifecycleHealthy = status == null || status == RuntimeLifecycle.Status.NEW
                || status == RuntimeLifecycle.Status.RUNNING;
        boolean degraded = caps != null && caps.degraded();
        result.put("ok", lifecycleHealthy && !degraded);
        result.put("degraded", degraded);
        ArrayNode reasons = result.putArray("reasons");
        if (!lifecycleHealthy) {
            reasons.add("lifecycle " + status.name() + ": the bridge is shutting down and accepts no new calls");
        }
        if (degraded) {
            caps.reasons().forEach(reasons::add);
        }

        ObjectNode capsNode = result.putObject("capabilities");
        capsNode.put("browserUsable", caps != null && caps.browserUsable());
        capsNode.put("secretFilling", caps != null && caps.secretFilling());
        capsNode.put("apiUsable", caps != null && caps.apiAvailable());
        result.put("protocolVersion", McpProtocol.PROTOCOL_VERSION);

        ObjectNode life = result.putObject("lifecycle");
        life.put("status", status == null ? "unmanaged" : status.name());
        life.put("ownedThreads", lifecycle == null ? -1 : lifecycle.ownedRegistered());
        life.put("aliveThreads", lifecycle == null ? -1 : lifecycle.ownedAlive());

        ObjectNode threads = result.putObject("threads");
        threads.put("workerThreads", pool == null ? -1 : pool.liveThreads());

        ObjectNode call = result.putObject("inflight");
        boolean busy = inFlight != null && inFlight.busy();
        call.put("busy", busy);
        call.put("tool", inFlight == null ? "" : inFlight.currentTool());
        long startedAt = inFlight == null ? 0L : inFlight.currentStartedAtNanos();
        call.put("elapsedMillis", busy && startedAt > 0L
                ? TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt) : 0L);

        ObjectNode queues = result.putObject("queues");
        queues.put("inbound", inbound == null ? -1 : inbound.depth());
        if (outbound != null) {
            queues.put("outboundProgress", outbound.progressDepth());
            queues.put("outboundControl", outbound.controlDepth());
            queues.put("outboundDeferred", outbound.deferredDepth());
        }

        result.put("metrics", metrics == null ? "" : metrics.summary());
        return frame;
    }

    /** 在途调用期间专门阻塞读入站帧的观察线程；空闲时不存在，调用结束即中断。 */
    private static final String INFLIGHT_PUMP_THREAD = "pw-mcp-inflight-pump";
    /** 观察线程退出宽限期：只等它把已经取出的帧交回，不做无界收口。 */
    private static final long INFLIGHT_PUMP_JOIN_MILLIS = 200L;

    /** 一次工具调用的结局归属：RUNNING → COMPLETED（worker 认领）或 ABANDONED（分发线程认领）。 */
    static final int CALL_RUNNING = 0;
    static final int CALL_COMPLETED = 1;
    static final int CALL_ABANDONED = 2;

    /** worker 从 submit 到开始执行超过这个时延就要留痕：它解释“为什么调用还没跑就被判超时”。 */
    private static final long WORKER_START_WARN_MILLIS = 500L;

    /** 被放弃调用的会话收口预算：超过它说明原生 close 已挂死，置毒比无限等更安全。 */
    private static final long CANCEL_CLEANUP_MILLIS = 2_000L;

    /** 入站队列上限：满了就让读线程阻塞（stdin 背压），而不是把帧堆进堆内存。 */
    static final int MAX_QUEUED_INBOUND = 64;

    /**
     * 中断 pump 后收尾：必须与 pump 的存活状态共同排空，不能在队列暂时为空时先退出。
     * 满队列下的 put 会在排空让出容量后才完成，早退会把 pump 手里的帧永远留在队列里。
     */
    static void finishPump(Thread pump, BlockingQueue<Inbound> liveFrames,
                           Deque<JsonNode> queuedInbound, PrintStream out,
                           AtomicInteger handled, AgentGovernanceHarness governance,
                           GovernanceContext context, McpMetrics metrics) throws IOException {
        finishPump(pump, liveFrames, queuedInbound, out, handled, governance, context, metrics, null);
    }

    static void finishPump(Thread pump, BlockingQueue<Inbound> liveFrames,
                           Deque<JsonNode> queuedInbound, PrintStream out,
                           AtomicInteger handled, AgentGovernanceHarness governance,
                           GovernanceContext context, McpMetrics metrics,
                           ProtocolLimiters limiters) throws IOException {
        pump.interrupt();
        long deadline = System.nanoTime()
                + TimeUnit.MILLISECONDS.toNanos(INFLIGHT_PUMP_JOIN_MILLIS);
        while (pump.isAlive() && System.nanoTime() < deadline) {
            Inbound pending;
            try {
                pending = liveFrames.poll(10L, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            if (pending != null) {
                deliverPumpFrame(pending, queuedInbound, out, handled, governance, context, metrics,
                    limiters);
            }
        }
        try {
            long remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
            pump.join(Math.max(0L, remaining));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        Inbound pending;
        while ((pending = liveFrames.poll()) != null) {
            deliverPumpFrame(pending, queuedInbound, out, handled, governance, context, metrics,
                    limiters);
        }
    }

    private static void deliverPumpFrame(Inbound pending, Deque<JsonNode> queuedInbound,
                                         PrintStream out, AtomicInteger handled,
                                         AgentGovernanceHarness governance,
                                         GovernanceContext context, McpMetrics metrics,
                                         ProtocolLimiters limiters)
            throws IOException {
        if (pending.prebuilt()) {
            //  已组好的错误帧没有 id，不能塞回请求管线；这里按原顺序直接写出。
            emitGuarded(out, pending.frame(), governance, context, metrics, limiters);
            handled.incrementAndGet();
        } else if (queuedInbound.size() >= MAX_QUEUED_INBOUND) {
            //  队列是"交回请求管线"的唯一通道，上界必须在这一处也成立：pump 排空时可能已经有
            //  MAX_QUEUED_INBOUND 个帧在等，再追加就突破了声明的不变量。拒绝并如实回错误帧，
            //  好过悄悄堆进堆内存。
            JsonNode dropped = pending.frame();
            emitGuarded(out, McpProtocol.error(dropped == null ? null : dropped.get("id"),
                    McpProtocol.INTERNAL_ERROR,
                    "inbound queue is full during an in-flight call (" + MAX_QUEUED_INBOUND
                            + "); this request was not accepted"), governance, context, metrics, limiters);
            handled.incrementAndGet();
        } else {
            queuedInbound.addLast(pending.frame());
        }
    }

    /**
     * 把一行原始字节变成入站项：解析失败在这里就变成“已经组好的响应帧”，
     * 而不是塞回请求管线（那条路径要求有 id，错误帧会因此永远发不出去）。
     */
    @FunctionalInterface
    interface InboundSource {
        Inbound take();
    }

    /**
     * 把一帧从 stdin 队列搬到在途等待队列。
     *
     * <p>中断必须发生在帧已经进入 {@code liveFrames} 之后：收尾路径会排空 liveFrames，
     * 但拿不到 pump 手里尚未入队的帧。入队本身被中断时先清标志重试，入队成功后再恢复中断状态退出。</p>
     */
    static boolean pumpOne(InboundSource inbound,
                           BlockingQueue<Inbound> liveFrames,
                           AtomicReference<CompletableFuture<Inbound>> frameWaiter,
                           AtomicBoolean inputClosed) {
        Inbound item = inbound.take();
        boolean interrupted = Thread.currentThread().isInterrupted();
        if (item == null) {
            if (interrupted) {
                return false;
            }
            inputClosed.set(true);
            frameWaiter.get().complete(null);
            return false;
        }
        boolean queued = false;
        while (!queued) {
            try {
                liveFrames.put(item);
                queued = true;
            } catch (InterruptedException e) {
                interrupted = true;
                Thread.interrupted();
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
        frameWaiter.getAndSet(new CompletableFuture<>()).complete(item);
        return true;
    }

    private static Inbound toInbound(String line) {
        String frameLine = stripBom(line);
        if (frameLine.isBlank()) {
            return null;
        }
        if (OVERSIZED_FRAME.equals(frameLine)) {
            return Inbound.prebuilt(McpProtocol.error(null, McpProtocol.INVALID_REQUEST,
                    "frame exceeds " + McpBoundaries.MAX_FRAME_CHARS + " chars"));
        }
        JsonNode node;
        try {
            node = MAPPER.readTree(frameLine);
        } catch (JsonProcessingException e) {
            return Inbound.prebuilt(McpProtocol.parseError("invalid JSON request"));
        }
        if (node == null || !node.isObject()) {
            //  解析是成功的：数组/标量帧属于 Invalid Request，不能冒充 Parse Error。
            return Inbound.prebuilt(McpProtocol.invalidRequest("request must be a JSON object"));
        }
        return Inbound.request(node);
    }

    /**
     * 在途状态：只保存“当前调用票据”的指针。
     *
     * <p>为什么不再是共享字段：reset 会允许新调用在旧 worker 返回前进入。若 outcome/requestId/
     * abandoned 挂在 InFlight 上，旧 worker 的 {@code completeCall()} 会抢走新调用的 RUNNING，
     * 旧 finally 又会把新调用的 requestId 清掉。改成 {@link Call} 票据后，worker 只读写自己那张
     * 票据，{@code leave} 也只在自己仍是 current 时才清指针，跨代互不污染。</p>
     */
    static final class InFlight {
        private final Object lock = new Object();
        private Call current;

        /** 进入调用并返回本次票据；已有调用在跑时返回 {@code null}。 */
        Call enter(String toolName, String callId) {
            synchronized (lock) {
                if (current != null) {
                    return null;
                }
                current = new Call(toolName == null ? "" : toolName, callId == null ? "" : callId);
                return current;
            }
        }

        /**
         * 取消/复位认领“放弃当前调用”：id 必须匹配且 outcome 仍是 RUNNING。
         *
         * <p>返回票据表示认领成功；返回 null 表示没有在途调用、id 不匹配，或 worker 已先完成。
         * 只有认领成功才置 cancel/abandoned 标记，避免迟到通知污染下一条。</p>
         */
        Call abandonCurrent(String callId, String reason) {
            synchronized (lock) {
                Call call = current;
                if (call == null || !call.matches(callId)) {
                    return null;
                }
                if (!call.outcome.compareAndSet(CALL_RUNNING, CALL_ABANDONED)) {
                    return null;
                }
                call.cancelRequested.set(true);
                call.abandoned.set(true);
                call.abandonReason.compareAndSet(null, reason);
                return call;
            }
        }

        /**
         * 复位认领：原子完成“CAS outcome→ABANDONED + 摘除 current”，成功后才允许换代/置毒。
         *
         * <p>失败（worker 已先完成）时不改任何状态；这修掉了“abandonCall 成功但 resetIfBusy
         * 输掉 CAS 仍换代置毒”的自相矛盾。</p>
         */
        Call claimReset() {
            synchronized (lock) {
                Call call = current;
                if (call == null) {
                    return null;
                }
                if (!call.outcome.compareAndSet(CALL_RUNNING, CALL_ABANDONED)) {
                    return null;
                }
                call.abandoned.set(true);
                call.abandonReason.compareAndSet(null, "reset");
                current = null;
                return call;
            }
        }

        /** worker 归还票据：只有自己仍是 current 时才清指针，旧代 leave 不会清新调用。 */
        void leave(Call call) {
            synchronized (lock) {
                if (current == call) {
                    current = null;
                }
            }
        }

        /** 当前是否仍有调用在途。 */
        boolean busy() {
            synchronized (lock) {
                return current != null;
            }
        }

        /** 当前在途工具名；无在途时为空串。取消审计用它，避免把名字记成空。 */
        String currentTool() {
            synchronized (lock) {
                return current == null ? "" : current.tool;
            }
        }

        /** 当前调用进入时间：用于告诉被拒绝的调用还需等多久，不暴露票据本身。 */
        long currentStartedAtNanos() {
            synchronized (lock) {
                return current == null ? 0L : current.startedAtNanos;
            }
        }
    }

    /** 一次工具调用的私有状态；随调用创建、随 worker finally 归还，不跨代共享。 */
    static final class Call {
        private final String tool;
        private final String requestId;
        private final long startedAtNanos;
        private final AtomicBoolean cancelRequested = new AtomicBoolean();
        private final AtomicBoolean abandoned = new AtomicBoolean();
        private final AtomicInteger outcome = new AtomicInteger(CALL_RUNNING);
        private final AtomicReference<String> abandonReason = new AtomicReference<>();
        private final AtomicBoolean progressSettled = new AtomicBoolean();

        Call(String tool, String requestId) {
            this.tool = tool;
            this.requestId = requestId;
            this.startedAtNanos = System.nanoTime();
        }

        boolean matches(String callId) {
            return callId != null && !callId.isBlank() && callId.equals(requestId);
        }

        /** 被放弃调用的客户端 id：超时/取消/复位审计靠它和 intent 的 rpcid 对账。 */
        String requestId() {
            return requestId;
        }

        int outcome() {
            return outcome.get();
        }

        /** worker 认领“跑完了”；抢不到说明已被取消/复位认领，最终必须由 worker 收口。 */
        boolean complete() {
            return outcome.compareAndSet(CALL_RUNNING, CALL_COMPLETED);
        }

        /** 是否要按“放弃”收口：显式 abandoned 标记或 outcome 已被认领为 ABANDONED。 */
        boolean isAbandoned() {
            return abandoned.get() || outcome.get() == CALL_ABANDONED;
        }

        /** 主循环认领超时后关闭进度通道，不撤销 worker 的审计与会话收口责任。 */
        void settleProgress() {
            progressSettled.set(true);
        }

        boolean progressActive() {
            return !progressSettled.get() && !isAbandoned();
        }

        String abandonReason() {
            return abandonReason.get();
        }
    }

    /**
     * 块读适配：{@link #readBoundedLine} 保持逐字符语义，但底层每 8192 字符才做一次 Reader 调用，
     * 避免 2M 字符帧触发 200 万次同步读取。
     */
    private static final class BlockReader {
        private static final int BUFFER_SIZE = 8192;

        private final Reader delegate;
        private final char[] buffer = new char[BUFFER_SIZE];
        private int position;
        private int length;

        private BlockReader(Reader delegate) {
            this.delegate = delegate;
        }

        private int read() throws IOException {
            if (position >= length) {
                length = delegate.read(buffer, 0, buffer.length);
                position = 0;
                if (length <= 0) {
                    return -1;
                }
            }
            return buffer[position++];
        }

    }
}

