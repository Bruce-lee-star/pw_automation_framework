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
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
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
 * <p><b>框架仍零 LLM / 零凭据 / 零出网</b>：本类不发起补全、不读凭据、不创建任何网络连接；
 * 一次 IDE 会话里的「提示词 → 助手建议 → 门禁校验 → StepPlan」由 client 侧的助手补全，
 * 服务端只做协议桥与确定性校验。唯一服务端配置是已批准来源白名单
 * （{@code -Dpw.mcp.approved.origins} 或 {@code PW_MCP_APPROVED_ORIGINS}），未配置时
 * {@code check} 工具 fail-closed 拒绝。</p>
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
        BrowserToolAdapter browser = loadBrowserTools(diagnostics);
        McpGovernanceConfig governanceConfig = McpGovernanceConfig.fromEnvironment();
        //  审批文件由服务端配置指定；ASK 档缺文件在配置解析阶段就失败，这里只服务 DENY/ALLOW。
        ApprovalStore approvals = governanceConfig.approvalFile() == null
                ? new InMemoryApprovalStore()
                : new FileApprovalStore(governanceConfig.approvalFile(),
                        governanceConfig.approvalSigningKey());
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
            run(System.in, protocolOut, diagnostics, new SkeletonToolAdapter(), browser,
                    governance, context, governanceConfig.budget().maxExecutionMillis());
        } finally {
            browser.closeAll();
            governance.close();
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
            Class<?> type = Class.forName(className);
            Object instance = type.getDeclaredConstructor().newInstance();
            if (!(instance instanceof BrowserToolHost host)) {
                throw new IllegalStateException(className + " does not implement "
                        + BrowserToolHost.class.getName());
            }
            err.println("[mcp] browser tools enabled: " + className);
            return new BrowserToolAdapter(host);
        } catch (ReflectiveOperationException | RuntimeException e) {
            throw new IllegalStateException("failed to load browser tool host " + className
                    + "; check -D" + BROWSER_HOST_PROPERTY + " and the classpath", e);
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
        BlockReader reader = new BlockReader(
                new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8)));
        //  工具调用放到独立 worker：浏览器调用卡住时读循环仍能处理 ping / 下一条帧。
        //  单线程 executor 保证同一时刻只有一个工具在跑（浏览器 page 不是线程安全的）。
        //  pw/inflight/reset 会换一个新 worker：卡死的旧线程是 daemon，不再占住后续调用。
        AtomicReference<ExecutorService> workers = new AtomicReference<>(newToolWorker());
        int handled = 0;
        String line;
        InFlight inFlight = new InFlight();
        try {
            while ((line = readBoundedLine(reader)) != null) {
                String frameLine = stripBom(line);
                if (frameLine.isBlank()) {
                    continue;
                }
                if (OVERSIZED_FRAME.equals(frameLine)) {
                    emit(out, McpProtocol.error(null, McpProtocol.INVALID_REQUEST,
                            "frame exceeds " + McpBoundaries.MAX_FRAME_CHARS + " chars"));
                    handled++;
                    continue;
                }
                JsonNode request;
                try {
                    request = MAPPER.readTree(frameLine);
                } catch (JsonProcessingException e) {
                    emit(out, McpProtocol.parseError("invalid JSON request"));
                    handled++;
                    continue;
                }
                if (request == null || !request.isObject()) {
                    emit(out, McpProtocol.parseError("request must be a JSON object"));
                    handled++;
                    continue;
                }
                JsonNode frame;
                String method = request.path("method").asText();
                if ("pw/inflight/reset".equals(method)) {
                    //  显式逃生舱：worker 卡死时 inFlight 永远不会自行释放，读循环必须能复位。
                    frame = resetInFlight(request, inFlight, workers, err);
                } else if ("tools/call".equals(method)) {
                    //  工具调用带 deadline：超时回错误帧并写审计；worker 上的实际调用
                    //  无法可靠中断（Playwright 不响应 interrupt），但读循环不再被它拖死。
                    frame = callWithDeadline(request, adapter, browserAdapter, governance, context,
                            workers.get(), timeoutMillis, inFlight, err);
                } else {
                    frame = handleSafely(request, adapter, browserAdapter, governance, context, err);
                }
                if (frame != null) {
                    emit(out, frame);
                    handled++;
                }
            }
        } finally {
            //  不能用 shutdownNow()：超时后 worker 可能仍在跑，interrupt 会把半开连接和迟到审计
            //  一起打断。线程是 daemon，shutdown() 让它在进程退出前自然完成即可。
            workers.get().shutdown();
        }
        return handled;
    }

    private static ExecutorService newToolWorker() {
        return Executors.newSingleThreadExecutor(runnable -> {
            Thread t = new Thread(runnable, "pw-mcp-tool-worker");
            t.setDaemon(true);
            return t;
        });
    }

    /**
     * 显式复位在途状态：放弃卡死的 worker 并换一个新的单线程执行器。
     *
     * <p>没有这个入口时，worker 若永不返回，{@code inFlight} 会让之后每次调用都立即失败，
     * 只能重启桥。复位后旧线程仍是 daemon，它的迟到结果照常写审计（标 {@code lateCompletion}），
     * 但不再占用后续调用的执行位。</p>
     */
    private static JsonNode resetInFlight(JsonNode request, InFlight inFlight,
                                          AtomicReference<ExecutorService> workers, PrintStream err) {
        if (!request.hasNonNull("id")) {
            //  notification 不回复；复位仍然生效
            inFlight.reset();
            workers.getAndSet(newToolWorker()).shutdown();
            return null;
        }
        boolean wasBusy = inFlight.reset();
        ExecutorService previous = workers.getAndSet(newToolWorker());
        previous.shutdown();
        if (wasBusy) {
            err.println("[mcp] in-flight tool call reset on request; the previous worker was abandoned"
                    + " (its late result will still be audited)");
        }
        ObjectNode frame = MAPPER.createObjectNode();
        frame.put("jsonrpc", "2.0");
        frame.set("id", request.get("id"));
        ObjectNode result = frame.putObject("result");
        result.put("reset", wasBusy);
        result.put("inFlight", false);
        result.put("note", "previous worker abandoned; late results are still audited");
        return frame;
    }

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

    /** 非工具调用：同步处理，不走 worker（轻量、不碰浏览器）。 */
    private static JsonNode handleSafely(JsonNode request, SkeletonToolAdapter adapter,
                                         BrowserToolAdapter browserAdapter,
                                         AgentGovernanceHarness governance, GovernanceContext context,
                                         PrintStream err) {
        try {
            return McpProtocol.handle(request, adapter, browserAdapter, governance, context);
        } catch (RuntimeException e) {
            err.println("[mcp] internal error: " + e);
            return McpProtocol.error(request.get("id"), McpProtocol.INTERNAL_ERROR,
                    "internal error (see server stderr)");
        }
    }

    /**
     * 工具调用：在 worker 上执行并限时等待。
     *
     * <p>超时后回错误帧并写一条「结果未知」审计，但不打断 worker——强行 Thread.interrupt
     * 对阻塞的 Playwright 调用无效，且可能把客户端连接留在半开状态。worker 最终完成时
     * 仍写它的真实结果，并标记 {@code lateCompletion=true}，避免审计与副作用互相矛盾。
     * 超时期间用 {@code inFlight} 立即拒绝后续工具调用，不让它们排队等满额超时；
     * 卡死的 worker 可用 {@code pw/inflight/reset} 显式放弃并换新执行器。</p>
     */
    private static JsonNode callWithDeadline(JsonNode request, SkeletonToolAdapter adapter,
                                             BrowserToolAdapter browserAdapter,
                                             AgentGovernanceHarness governance, GovernanceContext context,
                                             ExecutorService workers, long timeoutMillis,
                                             InFlight inFlight, PrintStream err) {
        long generation = inFlight.enter();
        if (generation < 0L) {
            return McpProtocol.error(request.get("id"), McpProtocol.INTERNAL_ERROR,
                    "previous tool call still running; send {\"method\":\"pw/inflight/reset\"} "
                            + "to abandon it, or wait for it to finish");
        }
        AtomicBoolean timedOut = new AtomicBoolean(false);
        //  不吞掉 worker 的审计：超时后完成的调用仍写真实结果，只追加 lateCompletion 标记。
        AgentGovernanceHarness lateAware = new AgentGovernanceHarness() {
            @Override
            public com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.GovernanceDecision decide(
                    com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolCallRequest request) {
                return governance.decide(request);
            }

            @Override
            public void audit(ToolCallAuditEvent event) {
                governance.audit(timedOut.get() ? markLateCompletion(event) : event);
            }
        };
        Future<JsonNode> future = workers.submit(() -> {
            try {
                return McpProtocol.handle(request, adapter, browserAdapter, lateAware, context);
            } finally {
                inFlight.leave(generation);
            }
        });
        try {
            return timeoutMillis > 0
                    ? future.get(timeoutMillis, TimeUnit.MILLISECONDS)
                    : future.get();
        } catch (TimeoutException e) {
            timedOut.set(true);
            //  cancel(false) 在 FutureTask 上即使任务已启动也会返回 true；不能在此时清 inFlight，
            //  否则仍在跑的 worker 会让后续调用排队。inFlight 只由 worker 的 finally 释放。
            future.cancel(false);
            auditTimeout(governance, context, request, timeoutMillis);
            return McpProtocol.error(request.get("id"), McpProtocol.INTERNAL_ERROR,
                    "tool execution exceeded " + timeoutMillis + " ms deadline; result unknown");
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

    /** worker 在超时后才完成时，保留其真实审计并追加标记，使两事件可被对账。 */
    private static ToolCallAuditEvent markLateCompletion(ToolCallAuditEvent event) {
        Map<String, String> metadata = new HashMap<>(event.metadata());
        metadata.put("lateCompletion", "true");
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
     * 在途状态 + 代际号：{@code pw/inflight/reset} 放弃旧 worker 后，它的 {@code finally}
     * 不得把新调用的标志清掉，否则两个工具调用会同时跑在同一个 page 上。
     */
    private static final class InFlight {
        private final AtomicBoolean busy = new AtomicBoolean();
        private final AtomicLong generation = new AtomicLong();

        /** 进入调用并返回本次代际；已有调用在跑时返回 -1。 */
        long enter() {
            if (!busy.compareAndSet(false, true)) {
                return -1L;
            }
            return generation.get();
        }

        /** 仅当代际未变时释放，避免被 reset 放弃的旧 worker 误清新调用。 */
        void leave(long enteredGeneration) {
            if (generation.get() == enteredGeneration) {
                busy.set(false);
            }
        }

        /** 复位：返回复位前是否有调用在跑；递增代际使旧 worker 的 leave 失效。 */
        boolean reset() {
            boolean wasBusy = busy.get();
            generation.incrementAndGet();
            busy.set(false);
            return wasBusy;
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
