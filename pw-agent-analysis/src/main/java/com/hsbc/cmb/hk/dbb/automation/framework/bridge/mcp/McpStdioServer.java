package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.browser.BrowserToolHost;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.AgentGovernanceHarness;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ApprovalStore;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.GovernanceAction;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolCallAuditEvent;
import com.hsbc.cmb.hk.dbb.automation.framework.common.api.ApiOperationProvider;
import com.hsbc.cmb.hk.dbb.automation.framework.common.security.SecretProvider;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.AuditSink;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.DefaultAgentGovernanceHarness;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.DefaultGovernancePolicy;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.FileApprovalStore;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.GovernanceContext;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.InMemoryApprovalStore;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.JsonlAuditSink;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.McpGovernanceConfig;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.StderrAuditSink;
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
import java.util.Deque;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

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
            diagnostics.println("[mcp] nls=" + McpNls.language() + " (" + McpNls.source() + ") file="
                    + McpNls.file());
            //  业务页面文案是数据不是契约：缺文件只降级（nls 工具回 available=false），不影响启动
            diagnostics.println("[mcp] " + PageNls.describe());
            serve(protocolOut, diagnostics);
        } catch (RuntimeException | Error e) {
            //  启动失败时 stderr 首行必须是"做什么"，不是一坨栈：客户端只看得见这一行
            diagnostics.println("[mcp] startup failed: " + startupHint(e));
            diagnostics.println("[mcp] cause: " + e);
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
        McpGovernanceConfig governanceConfig = McpGovernanceConfig.fromEnvironment();
        //  审批文件只有 ASK 档真的会被消费；DENY/ALLOW 下它只是留档（不需要签名密钥）。
        //  这里按"有没有密钥"决定存储类型：没有密钥却硬建 FileApprovalStore 会让桥起不来。
        ApprovalStore approvals;
        if (governanceConfig.approvalFile() == null
                || governanceConfig.approvalSigningKey() == null) {
            if (governanceConfig.approvalFile() != null) {
                diagnostics.println("[mcp] approval file is configured but browserWrite="
                        + governanceConfig.browserWritePolicy()
                        + ": approvals are not used, keeping the in-process store");
            }
            approvals = new InMemoryApprovalStore();
        } else {
            approvals = new FileApprovalStore(governanceConfig.approvalFile(),
                    governanceConfig.approvalSigningKey());
        }
        AuditSink auditSink = governanceConfig.auditFile() == null
                ? new StderrAuditSink(diagnostics)
                : new JsonlAuditSink(governanceConfig.auditFile());
        DefaultAgentGovernanceHarness governance = new DefaultAgentGovernanceHarness(
                governanceConfig, new DefaultGovernancePolicy(governanceConfig, approvals),
                approvals, auditSink);
        GovernanceContext context = new GovernanceContext(
                governanceConfig.sessionId(), governanceConfig.principal());
        diagnostics.println("[mcp] governance enabled: principal=" + governanceConfig.principal()
                + ", browserWrite=" + governanceConfig.browserWritePolicy());
        try {
            run(System.in, protocolOut, diagnostics, new SkeletonToolAdapter(), browser, api,
                    governance, context, governanceConfig.budget().maxExecutionMillis());
        } finally {
            browser.closeAll();
            governance.close();
            closeExtensionClassLoader(diagnostics);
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
            err.println("[mcp] business API operation provider enabled: " + className.trim());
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
            err.println("[mcp] browser tools enabled: " + className);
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
        err.println("[mcp] business secret provider enabled: " + className);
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

    private static void closeExtensionClassLoader(PrintStream err) {
        URLClassLoader loader = extensionClassLoader;
        extensionClassLoader = null;
        if (loader == null) {
            return;
        }
        try {
            loader.close();
        } catch (IOException e) {
            err.println("[mcp] business extension classloader close failed: " + e.getClass().getSimpleName());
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
        BlockReader reader = new BlockReader(
                new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8)));
        //  工具调用放到独立 worker：浏览器调用卡住时读循环仍能处理 ping / 下一条帧。
        //  单线程 executor 保证同一时刻只有一个工具在跑（浏览器 page 不是线程安全的）。
        //  pw/inflight/reset 会换一个新 worker：卡死的旧线程是 daemon，不再占住后续调用。
        AtomicReference<ExecutorService> workers = new AtomicReference<>(newToolWorker());
        AtomicInteger handled = new AtomicInteger();
        InFlight inFlight = new InFlight();
        AtomicInteger resets = new AtomicInteger();
        //  等待工具结果期间读到的后续帧先入队，处理完当前调用再按原顺序消费。
        Deque<JsonNode> queuedInbound = new ArrayDeque<>();
        //  进度帧由读循环统一写 stdout；worker 只投递到队列，保证一帧一行不被交错。
        Deque<JsonNode> outbound = new ArrayDeque<>();
        //  唯一的阻塞读点在独立读线程上：分发循环只从有界队列取帧，因此
        //  “客户端只写了半行”不会卡住 deadline 检查、ping 与取消/复位的处理。
        InboundQueue inbound = new InboundQueue(MAX_QUEUED_INBOUND);
        //  stdin 关闭是“全局事实”：工具调用等待期间也可能读到 EOF 哨兵，
        //  只在当次循环里记一个局部布尔会让分发循环再也看不到“输入已经结束”。
        AtomicBoolean inputClosed = new AtomicBoolean(false);
        startReader(reader, inbound);
        McpProtocol.ProgressSink progressSink = (token, progress, total, message) -> {
            ObjectNode frame = MAPPER.createObjectNode();
            frame.put("jsonrpc", "2.0");
            frame.put("method", "notifications/progress");
            ObjectNode params = frame.putObject("params");
            params.put("progressToken", token);
            params.put("progress", progress);
            params.put("total", total);
            if (message != null && !message.isBlank()) {
                params.put("message", message);
            }
            synchronized (outbound) {
                outbound.addLast(frame);
            }
        };
        try {
            while (true) {
                drainOutbound(out, outbound, handled);
                JsonNode request;
                if (!queuedInbound.isEmpty()) {
                    request = queuedInbound.removeFirst();
                    if (request == null) {
                        continue;
                    }
                } else {
                    //  常态阻塞等下一帧：空闲的常驻进程不该 100Hz 醒来轮询；
                    //  只有“输入已结束、可能还有遗留帧”这一种情况才做非阻塞取。
                    Inbound next = inputClosed.get() ? inbound.poll(0L) : inbound.take();
                    if (next == null) {
                        //  输入结束且队列已空：没有待处理帧了。
                        break;
                    }
                    if (next.isEof()) {
                        inputClosed.set(true);
                        continue;
                    }
                    if (next.prebuilt()) {
                        //  解析失败等“已组好的响应帧”：直接回给客户端，不进请求管线（否则 id 为空被静默丢弃）。
                        emit(out, next.frame());
                        handled.incrementAndGet();
                        continue;
                    }
                    request = next.frame();
                }
                JsonNode frame;
                String method = request.path("method").asText();
                if ("pw/inflight/reset".equals(method)) {
                    //  显式逃生舱：worker 卡死时 inFlight 永远不会自行释放，读循环必须能复位。
                    frame = resetInFlight(request, inFlight, workers, browserAdapter, governance, context,
                            resets, err);
                } else if ("tools/call".equals(method)) {
                    frame = callWithDeadline(request, adapter, browserAdapter, apiAdapter, governance, context,
                            workers.get(), timeoutMillis, inFlight, err, out, inbound, queuedInbound,
                            outbound, handled, workers, resets, inputClosed, progressSink);
                } else if ("notifications/cancelled".equals(method)) {
                    //  标准取消：只打标记，不置毒；页面会话由持有它的 worker 自己收口。
                    handleCancelNotification(request, inFlight, governance, context, err);
                    frame = null;
                } else {
                    frame = handleSafely(request, adapter, browserAdapter, apiAdapter, governance, context,
                            err, progressSink);
                }
                if (frame != null) {
                    emit(out, frame);
                    handled.incrementAndGet();
                }
            }
        } finally {
            drainOutbound(out, outbound, handled);
            //  不能用 shutdownNow()：超时后 worker 可能仍在跑，interrupt 会把半开连接和迟到审计
            //  一起打断。线程是 daemon，shutdown() 让它在进程退出前自然完成即可。
            workers.get().shutdown();
        }
        return handled.get();
    }

    private static ExecutorService newToolWorker() {
        return Executors.newSingleThreadExecutor(runnable -> {
            Thread t = new Thread(runnable, "pw-mcp-tool-worker");
            t.setDaemon(true);
            return t;
        });
    }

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
                                          AtomicReference<ExecutorService> workers,
                                          BrowserToolAdapter browserAdapter,
                                          AgentGovernanceHarness governance, GovernanceContext context,
                                          AtomicInteger resets, PrintStream err) {
        //  空转复位必须是纯查询：没有在途调用就没有“被放弃的 worker”，置毒只会让浏览器侧白白报废。
        if (!inFlight.busy()) {
            return resetFrame(request, inFlight, browserAdapter, resets.get(), false,
                    "nothing in flight; no state changed (reset only abandons a running call)");
        }
        int count = resets.incrementAndGet();
        boolean allowed = count <= MAX_INFLIGHT_RESETS;
        String abandonedTool = null;
        if (allowed) {
            abandonedTool = inFlight.reset();
            workers.getAndSet(newToolWorker()).shutdown();
            browserAdapter.poison("browser tools are disabled after an in-flight reset;"
                    + " the previous worker may still drive this page — restart the bridge");
            auditReset(governance, context, abandonedTool, count, err);
            err.println("[mcp] in-flight tool call (" + abandonedTool + ") reset on request;"
                    + " the previous worker was abandoned (its late result will still be audited);"
                    + " browser tools are now disabled until restart");
        } else {
            err.println("[mcp] in-flight reset refused: the limit of " + MAX_INFLIGHT_RESETS
                    + " resets per process is reached");
        }
        return resetFrame(request, inFlight, browserAdapter, count, allowed,
                allowed ? "previous worker abandoned and browser tools disabled;"
                + " reopen the page after restarting the bridge; late results are still audited"
                : "reset limit reached; restart the bridge instead");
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
                                   String abandonedTool, int resets, PrintStream err) {
        boolean abandoned = abandonedTool != null && !abandonedTool.isBlank();
        String tool = abandoned ? abandonedTool : RESET_TOOL_NAME;
        try {
            governance.audit(new ToolCallAuditEvent(
                    UUID.randomUUID().toString(), System.currentTimeMillis(),
                    context.sessionId(), context.principal(), tool,
                    "mcp-server", ToolRiskCatalog.riskOf(tool),
                    GovernanceAction.RESET,
                    "in-flight call abandoned by pw/inflight/reset; browser tools disabled until restart",
                    "", false, "browser tools disabled by reset", 0, 0, 0L, "", "",
                    Map.of("reset", "true", "resets", String.valueOf(resets),
                            "browserPoisoned", "true", "abandoned", String.valueOf(abandoned))));
        } catch (RuntimeException e) {
            System.err.println("[mcp] audit write failed for reset event: " + e);
            if (err != null) {
                err.println("[mcp] audit write failed for reset event: " + e);
            }
        }
    }

    /** 复位入口自身的名字：没有可放弃的调用时，用它作为审计里的 tool 字段。 */
    static final String RESET_TOOL_NAME = "pw/inflight/reset";

    /** 复位次数上限：超过就不再复位，要求重启服务。 */
    private static final int MAX_INFLIGHT_RESETS = 3;

    /** 有界读取的超限哨兵（不会与合法 JSON 帧混淆）。 */
    private static final String OVERSIZED_FRAME = "\u0000OVERSIZED_FRAME";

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

    /** 单帧输出：stdout 只在这里写，保证一帧一行且及时 flush。 */
    private static void emit(PrintStream out, JsonNode frame) throws IOException {
        out.println(MAPPER.writeValueAsString(frame));
        out.flush();
    }

    /** 把 worker 投递的进度帧交给读循环统一写出；帧数与 handled 计数同步。 */
    private static void drainOutbound(PrintStream out, Deque<JsonNode> outbound,
                                      AtomicInteger handled) throws IOException {
        while (true) {
            JsonNode frame;
            synchronized (outbound) {
                frame = outbound.pollFirst();
            }
            if (frame == null) {
                return;
            }
            emit(out, frame);
            handled.incrementAndGet();
        }
    }

    /** 非工具调用：同步处理，不走 worker（轻量、不碰浏览器）。 */
    private static JsonNode handleSafely(JsonNode request, SkeletonToolAdapter adapter,
                                         BrowserToolAdapter browserAdapter,
                                         ApiToolAdapter apiAdapter,
                                         AgentGovernanceHarness governance, GovernanceContext context,
                                         PrintStream err, McpProtocol.ProgressSink progressSink) {
        try {
            return McpProtocol.handle(request, adapter, browserAdapter, apiAdapter, governance, context,
                    progressSink);
        } catch (RuntimeException e) {
            err.println("[mcp] internal error: " + e);
            return McpProtocol.error(request.get("id"), McpProtocol.INTERNAL_ERROR,
                    "internal error (see server stderr)");
        }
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
    private static JsonNode callWithDeadline(JsonNode request, SkeletonToolAdapter adapter,
                                             BrowserToolAdapter browserAdapter,
                                             ApiToolAdapter apiAdapter,
                                             AgentGovernanceHarness governance, GovernanceContext context,
                                             ExecutorService workers, long timeoutMillis,
                                             InFlight inFlight, PrintStream err, PrintStream out,
                                             InboundQueue inbound, Deque<JsonNode> queuedInbound,
                                             Deque<JsonNode> outbound, AtomicInteger handled,
                                             AtomicReference<ExecutorService> workerRef,
                                             AtomicInteger resets, AtomicBoolean inputClosed,
                                             McpProtocol.ProgressSink progressSink) throws IOException {
        String tool = request.path("params").path("name").asText("");
        String requestId = request.hasNonNull("id") ? request.get("id").asText() : "";
        long generation = inFlight.enter(tool, requestId);
        if (generation < 0L) {
            return McpProtocol.error(request.get("id"), McpProtocol.INTERNAL_ERROR,
                    "previous tool call still running; send {\"method\":\"pw/inflight/reset\"} "
                            + "to abandon it, or wait for it to finish");
        }
        AtomicBoolean timedOut = new AtomicBoolean(false);
        AtomicBoolean cancelled = new AtomicBoolean(false);
        //  不吞掉 worker 的审计：超时/取消后完成的调用仍写真实结果，只追加中断标记。
        AgentGovernanceHarness lateAware = new AgentGovernanceHarness() {
            @Override
            public com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.GovernanceDecision decide(
                    com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolCallRequest request) {
                return governance.decide(request);
            }

            @Override
            public void audit(ToolCallAuditEvent event) {
                if (timedOut.get()) {
                    governance.audit(markLateCompletion(event, "timeout"));
                } else if (cancelled.get()) {
                    governance.audit(markLateCompletion(event, "cancel"));
                } else {
                    governance.audit(event);
                }
            }
        };
        Future<JsonNode> future;
        try {
            future = workers.submit(() -> {
                try {
                    return McpProtocol.handle(request, adapter, browserAdapter, apiAdapter, lateAware,
                            context, progressSink);
                } finally {
                    //  取消后的收口（关页面 / 清 ref / 作废 WebMCP 名单）必须由真正驱动过这个 page 的
                    //  线程执行：读线程在别人还在点击时关 context，就是在两个线程上同时驱动同一批对象。
                    if (inFlight.wasCancelledByClient(generation)) {
                        try {
                            browserAdapter.cancelCurrentSession();
                        } catch (RuntimeException e) {
                            err.println("[mcp] cancel cleanup failed: " + e);
                        }
                    }
                    inFlight.leave(generation);
                }
            });
        } catch (RejectedExecutionException e) {
            //  executor 已关闭：不释放 inFlight 会让之后每次调用都报“上一次还没回来”。
            inFlight.leave(generation);
            err.println("[mcp] tool worker rejected the call: " + e);
            return McpProtocol.error(request.get("id"), McpProtocol.INTERNAL_ERROR,
                    "tool worker is no longer available (see server stderr)");
        }
        long deadlineNanos = timeoutMillis > 0
                ? System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
                : Long.MAX_VALUE;
        boolean unbounded = deadlineNanos == Long.MAX_VALUE;
        boolean resetAbandoned = false;
        boolean waitingForInput = !inputClosed.get();
        while (!future.isDone()) {
            drainOutbound(out, outbound, handled);
            if (inFlight.cancellationRequested(generation)) {
                cancelled.set(true);
                break;
            }
            long waitMs = INBOUND_POLL_MILLIS;
            if (deadlineNanos != Long.MAX_VALUE) {
                long remaining = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
                if (remaining <= 0L) {
                    break;
                }
                waitMs = Math.min(waitMs, remaining);
            }
            //  等待期间只从队列取“完整帧”：半行留在读线程里，deadline 与取消检查照常推进。
            if (waitingForInput) {
                Inbound extra = pollOrNull(inbound, waitMs);
                if (extra == null) {
                    //  队列空：本轮没有输入，继续看结果。
                } else if (extra.isEof()) {
                    //  stdin 关了：不会再有输入，但本次调用仍按自己的 deadline 收尾。
                    inputClosed.set(true);
                    waitingForInput = false;
                } else if (extra.prebuilt()) {
                    emit(out, extra.frame());
                    handled.incrementAndGet();
                } else {
                    JsonNode frame = extra.frame();
                    String method = frame.path("method").asText();
                    if ("notifications/cancelled".equals(method)) {
                        if (handleCancelNotification(frame, inFlight, governance, context, err)) {
                            cancelled.set(true);
                            break;
                        }
                    } else if ("ping".equals(method) && unbounded && queuedInbound.isEmpty()) {
                        //  不限时调用期间存活探测必须能得到回答，否则客户端会判定失联。
                        //  有 deadline 时一律排队：保持“响应顺序 = 请求顺序”。
                        emit(out, handleSafely(frame, adapter, browserAdapter, apiAdapter, governance,
                                context, err, progressSink));
                        handled.incrementAndGet();
                    } else if ("pw/inflight/reset".equals(method) && unbounded && queuedInbound.isEmpty()) {
                        //  逃生舱必须能在调用执行期间生效（否则 worker 卡死 + 不限时 = 复位帧永远排不上）。
                        //  但只有“前面没有已排队帧”时才就地处理：有排队帧时它必须排队，否则会越过
                        //  更早到达的调用改变它们的执行结果。
                        emit(out, resetInFlight(frame, inFlight, workerRef, browserAdapter, governance,
                                context, resets, err));
                        handled.incrementAndGet();
                        resetAbandoned = true;
                        break;
                    } else if (queuedInbound.size() < MAX_QUEUED_INBOUND) {
                        queuedInbound.addLast(frame);
                    } else {
                        emit(out, McpProtocol.error(frame.get("id"), McpProtocol.INVALID_REQUEST,
                                "server is busy with a tool call; retry after it returns"));
                        handled.incrementAndGet();
                    }
                }
            }
            try {
                future.get(waitMs, TimeUnit.MILLISECONDS);
            } catch (TimeoutException ignored) {
                //  继续轮询：每次都先排进度帧、再看取消/复位/输入
                continue;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return McpProtocol.error(request.get("id"), McpProtocol.INTERNAL_ERROR,
                        "mcp read loop interrupted");
            } catch (Exception e) {
                err.println("[mcp] tool execution error: " + e);
                return McpProtocol.error(request.get("id"), McpProtocol.INTERNAL_ERROR,
                        "tool execution failed (see server stderr)");
            }
        }
        drainOutbound(out, outbound, handled);
        if (resetAbandoned) {
            future.cancel(false);
            return McpProtocol.cancelledToolResult(request.get("id"), tool,
                    "tool call abandoned by pw/inflight/reset; browser tools are disabled until"
                            + " the bridge restarts (text tools keep working)");
        }
        if (cancelled.get()) {
            //  cancel(false) 不打断 Playwright；页面会话由被取消的那个 worker 在返回时自己关闭，
            //  在那之前后续工具调用会被拒绝（避免两个线程驱动同一个 page）。
            future.cancel(false);
            return McpProtocol.cancelledToolResult(request.get("id"), tool,
                    "tool call cancelled by client; the page session closes when the abandoned call"
                            + " returns, and further tool calls are refused until then"
                            + " (pw/inflight/reset abandons it immediately and disables browser tools)");
        }
        if (!future.isDone()) {
            timedOut.set(true);
            future.cancel(false);
            auditTimeout(governance, context, request, timeoutMillis);
            return McpProtocol.timeoutToolResult(request.get("id"), tool, timeoutMillis);
        }
        try {
            return future.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return McpProtocol.error(request.get("id"), McpProtocol.INTERNAL_ERROR,
                    "mcp read loop interrupted");
        } catch (Exception e) {
            err.println("[mcp] tool execution error: " + e);
            return McpProtocol.error(request.get("id"), McpProtocol.INTERNAL_ERROR,
                    "tool execution failed (see server stderr)");
        }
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
                    Map.of("resultUnknown", "true", "timeoutMillis", Long.toString(timeoutMillis))));
        } catch (RuntimeException e) {
            //  审计写失败不能把超时结果变成读循环异常：客户端需要收到“结果未知”这一帧。
            System.err.println("[mcp] audit write failed for timeout event: " + e);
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
        if (!inFlight.cancel(requestId)) {
            //  没有在途调用、或 requestId 不是当前这一条：迟到的取消通知一律忽略。
            return false;
        }
        String abandoned = inFlight.currentTool();
        //  这里只记账与打标：真正的关闭动作由 worker 在返回时自己执行（见 callWithDeadline 的 finally）。
        auditCancelled(governance, context, abandoned);
        err.println("[mcp] in-flight tool call (" + abandoned + ") cancelled by client;"
                + " the owning worker closes the page session when it returns"
                + " (no other thread touches Playwright)");
        return true;
    }

    /** 取消审计：与 TIMEOUT/RESET 分开记账，避免把"客户端主动中止"读成"结果未知"或"能力关闭"。 */
    private static void auditCancelled(AgentGovernanceHarness governance, GovernanceContext context,
                                       String tool) {
        String safeTool = tool == null || tool.isBlank() ? "pw/notifications/cancelled" : tool;
        try {
            governance.audit(new ToolCallAuditEvent(
                    UUID.randomUUID().toString(), System.currentTimeMillis(),
                    context.sessionId(), context.principal(), safeTool,
                    ToolRiskCatalog.sourceOf(safeTool), ToolRiskCatalog.riskOf(safeTool),
                    GovernanceAction.CANCELLED, "cancelled by client via notifications/cancelled", "",
                    false, "cancel acknowledged; the owning worker closes the page session when it returns",
                    0, 0, 0L, "", "",
                    Map.of("cancelled", "true", "sessionClosedByWorker", "true",
                            "browserPoisoned", "false")));
        } catch (RuntimeException e) {
            System.err.println("[mcp] audit write failed for cancel event: " + e);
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
     * 等待工具结果时，“响应取消/复位/进度帧”这一侧的观察时间片（毫秒）。
     *
     * <p>只用于 {@code callWithDeadline} 的等待节奏：不是空闲轮询——空闲的分发循环已改为阻塞
     * {@code take()}，这里的时间片只决定一次调用进行中对外界刺激的响应粒度。</p>
     */
    private static final long INBOUND_POLL_MILLIS = 10L;

    /** 入站队列上限：满了就让读线程阻塞（stdin 背压），而不是把帧堆进堆内存。 */
    static final int MAX_QUEUED_INBOUND = 64;

    /**
     * 启动唯一的阻塞读线程。
     *
     * <p>为什么必须有这一层：{@code BufferedReader.ready()} 只保证“还有字符”，不保证“有完整行”。
     * 客户端把一帧拆成两段写（先半行、停顿、再补完）时，逐字符读会在 {@code read()} 上阻塞，
     * 整个分发循环随之停摆——deadline 不生效、取消收不到、ping 也没人回。把阻塞读挪到独立线程后，
     * 分发循环只见“完整帧或 EOF”，任何停顿都只表现为“队列暂时为空”。</p>
     */
    private static void startReader(BlockReader reader, InboundQueue inbound) {
        Thread thread = new Thread(() -> {
            try {
                while (true) {
                    String line = readBoundedLine(reader);
                    if (line == null) {
                        return;
                    }
                    Inbound item = toInbound(line);
                    if (item != null) {
                        inbound.put(item);
                    }
                }
            } catch (IOException e) {
                //  管道读取失败 == 输入结束：走 finally 投递 EOF。
            } catch (Throwable t) {
                //  读者线程自己死掉时也必须让分发循环知道“不会再有一帧”，否则桥会“活着但永不再响应”。
                System.err.println("[mcp] stdin reader terminated abnormally: " + t);
            } finally {
                //  所有退出路径（EOF / 异常 / 中断）都在这里投递一次 EOF，消灭“读者静默死亡”的窗口。
                putEofQuietly(inbound);
            }
        }, "pw-mcp-stdin-reader");
        thread.setDaemon(true);
        thread.start();
    }

    /**
     * 把一行原始字节变成入站项：解析失败在这里就变成“已经组好的响应帧”，
     * 而不是塞回请求管线（那条路径要求有 id，错误帧会因此永远发不出去）。
     */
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
            return Inbound.prebuilt(McpProtocol.parseError("request must be a JSON object"));
        }
        return Inbound.request(node);
    }

    private static void putEofQuietly(InboundQueue inbound) {
        try {
            inbound.put(Inbound.end());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static Inbound pollOrNull(InboundQueue inbound, long millis) throws IOException {
        return inbound.poll(millis);
    }

    /** 一个入站项：要么是待处理的请求，要么是“已经组好的响应帧”（解析错误 / 超限）。 */
    private record Inbound(JsonNode frame, boolean prebuilt, boolean stop) {
        static Inbound request(JsonNode frame) {
            return new Inbound(frame, false, false);
        }

        static Inbound prebuilt(JsonNode frame) {
            return new Inbound(frame, true, false);
        }

        static Inbound end() {
            return new Inbound(null, false, true);
        }

        boolean isEof() {
            return stop;
        }
    }

    /** 有界入站队列：{@code put} 在满时阻塞，读线程自然成为背压点。 */
    private static final class InboundQueue {
        private final java.util.concurrent.BlockingQueue<Inbound> queue;

        InboundQueue(int capacity) {
            this.queue = new java.util.concurrent.ArrayBlockingQueue<>(capacity);
        }

        void put(Inbound item) throws InterruptedException {
            queue.put(item);
        }

        /** 阻塞取下一帧：空闲时零唤醒，由读线程的 EOF 哨兵终结。 */
        Inbound take() throws IOException {
            try {
                return queue.take();
            } catch (InterruptedException e) {
                //  中断被视为“停止服务”：不让分发循环继续空转，也不把标记丢掉。
                Thread.currentThread().interrupt();
                return null;
            }
        }

        Inbound poll(long millis) throws IOException {
            try {
                return queue.poll(millis, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
    }

    /**
     * 在途状态 + 代际号：{@code pw/inflight/reset} 放弃旧 worker 后，它的 {@code finally}
     * 不得把新调用的标志清掉，否则两个工具调用会同时跑在同一个 page 上。
     */
    private static final class InFlight {
        private final AtomicBoolean busy = new AtomicBoolean();
        private final AtomicLong generation = new AtomicLong();
        private final AtomicReference<String> tool = new AtomicReference<>("");
        private final AtomicReference<String> requestId = new AtomicReference<>("");
        private final AtomicBoolean cancelRequested = new AtomicBoolean();

        /** 进入调用并返回本次代际；已有调用在跑时返回 -1。 */
        long enter(String toolName, String callId) {
            if (!busy.compareAndSet(false, true)) {
                return -1L;
            }
            tool.set(toolName == null ? "" : toolName);
            requestId.set(callId == null ? "" : callId);
            cancelRequested.set(false);
            return generation.get();
        }

        /** 当前在途工具名（无在途时为空串）；取消审计用它，避免把名字记成空。 */
        String currentTool() {
            return tool.get();
        }

        /**
         * 标准取消只认“正在跑的那一条”调用：{@code busy} 必须为真，且 requestId 必须匹配。
         *
         * <p>没有 busy 前置时，客户端给一条已经结束（或已超时）的请求补发取消，会命中
         * 遗留的 requestId，把用户刚重建的会话当成“这条调用的会话”处理掉。</p>
         */
        boolean cancel(String callId) {
            if (!busy.get()) {
                return false;
            }
            if (callId == null || callId.isBlank() || !callId.equals(requestId.get())) {
                return false;
            }
            return cancelRequested.compareAndSet(false, true);
        }

        /** 本代际是否已被客户端取消（复位会递增代际，从而让旧 worker 的标记失效）。 */
        boolean cancellationRequested(long enteredGeneration) {
            return cancelRequested.get() && generation.get() == enteredGeneration;
        }

        /** worker 在返回时用它判断“要不要顺手关掉被取消的页面会话”。 */
        boolean wasCancelledByClient(long enteredGeneration) {
            return cancelRequested.get() && generation.get() == enteredGeneration;
        }

        /** 仅当代际未变时释放，避免被 reset 放弃的旧 worker 误清新调用。 */
        void leave(long enteredGeneration) {
            if (generation.get() == enteredGeneration) {
                busy.set(false);
                tool.set("");
                //  requestId 与取消标记必须一起清：否则迟到的取消通知还能匹配到这条已经结束的调用。
                requestId.set("");
                cancelRequested.set(false);
            }
        }

        /** 复位：返回被放弃的在途工具名（没有在途调用时为空），并递增代际使旧 worker 的 leave 失效。 */
        String reset() {
            String abandoned = tool.getAndSet("");
            requestId.set("");
            boolean wasBusy = busy.getAndSet(false);
            generation.incrementAndGet();
            //  cancelRequested 有意不清：等待循环要据此立即返回取消结果，下一次 enter 再复位。
            return wasBusy ? abandoned : null;
        }

        /** 当前是否仍有调用在途。 */
        boolean busy() {
            return busy.get();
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
