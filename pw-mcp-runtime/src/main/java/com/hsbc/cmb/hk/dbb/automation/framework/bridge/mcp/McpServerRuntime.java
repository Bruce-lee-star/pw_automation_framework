package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp;

import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.AgentGovernanceHarness;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ApprovalStore;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.GovernanceAction;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolCallAuditEvent;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolRisk;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.AuditSink;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.DefaultAgentGovernanceHarness;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.DefaultGovernancePolicy;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.FileApprovalStore;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.GovernanceContext;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.GovernanceState;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.InMemoryApprovalStore;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.JsonlAuditSink;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.McpGovernanceConfig;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.StderrAuditSink;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 进程级组合根：把「审计 → 浏览器 → 治理 → 扩展类加载器」这四件事的创建与关闭收在一个对象里。
 *
 * <p>为什么需要它：关闭顺序此前散在 {@code serve} 的 {@code finally} 里，任何一个新增资源
 * 都只能靠“记得在同一段里加一行”来保证顺序；一旦某条路径（异常、EOF、SIGTERM）绕开它，
 * 迟到审计与浏览器收口就会静默丢失。这里把顺序固化成一个方法，并给 SIGTERM 一个幂等入口。</p>
 *
 * <p>生命周期：{@link #bootstrap} 之后必须 {@link #close()}；{@link #run} 只负责分发，
 * 不负责关资源——读线程与 worker 的收敛发生在 {@code runWithMetrics} 自己的 finally 里，
 * 因为它们是“每次 run 一份”，而本对象持有的是“每进程一份”。</p>
 */
final class McpServerRuntime implements AutoCloseable {

    /** 控制面审计事件：不在 tools/list，也不计入工具执行次数。 */
    private static final String POLICY_TOOL = "governance_policy_change";

    private final McpGovernanceConfig governanceConfig;
    private final ApiToolAdapter api;
    private final BrowserToolAdapter browser;
    private final DefaultAgentGovernanceHarness governance;
    private final GovernanceContext context;
    private final AsyncAuditSink auditSink;
    private final McpMetrics metrics;
    private final PrintStream err;
    private final AtomicBoolean closed = new AtomicBoolean();
    /** 让第二个 close 等到第一个真正收口，而不是在 hook 仍在关浏览器时提前返回。 */
    private final java.util.concurrent.locks.ReentrantLock closeLock =
            new java.util.concurrent.locks.ReentrantLock();
    /** 本实例的线程归属：worker/审计/清理都落在这个组里，关闭只收自己的线程。 */
    private final ThreadGroup threadGroup;
    /** 限流汇总结转线程：窗口到期后把尾部计数写成审计，不等下一次同类事件。 */
    private final Thread limiterFlushThread;
    /** 进程级线程归属（{@link #limiterFlushThread} 这类不属于单轮 run 的线程）。 */
    private final RuntimeLifecycle processLifecycle;
    private final AtomicBoolean limiterFlushStopping = new AtomicBoolean();
    /**
     * 结转线程的等待/唤醒监视器。
     *
     * <p>用它替代 {@code Thread.sleep} + {@code interrupt}：睡眠中的线程只能靠打断叫醒，
     * 于是"停止"与"打断"被绑在一起，任何一次误打断都会让尾部计数悄悄丢掉。这里停与跑
     * 是同一把监视器上的两个状态，{@link #notifyAll()} 一次即可。</p>
     */
    private final Object flushMonitor = new Object();
    /**
     * 本实例的审计限流窗口。
     *
     * <p>原先这两只限流器是 {@code static final}：同一 JVM 里第二个桥会继承第一个的配额，
     * 测试也只能靠 reset 钩子串行跑。现在窗口跟着实例走，由这里下发到协议层与分发循环。</p>
     */
    private final ProtocolLimiters limiters = new ProtocolLimiters();
    /** 网络层拦截证据的工具名与限流类别：与入口/落点拒绝区分开，便于审计按类聚合。 */
    static final String OUTBOUND_BLOCKED_TOOL = "pw/bridge/outbound";
    private static final String OUTBOUND_BLOCKED_CATEGORY = "outbound-blocked";
    private Thread shutdownHook;

    private McpServerRuntime(McpGovernanceConfig governanceConfig, ApiToolAdapter api,
                             BrowserToolAdapter browser, DefaultAgentGovernanceHarness governance,
                             GovernanceContext context, AsyncAuditSink auditSink, McpMetrics metrics,
                             PrintStream err, ThreadGroup threadGroup) {
        this.governanceConfig = governanceConfig;
        this.api = api;
        this.browser = browser;
        this.governance = governance;
        this.context = context;
        this.auditSink = auditSink;
        this.metrics = metrics;
        this.err = err;
        this.threadGroup = threadGroup;
        //  进程级线程归属：limiter flush 不在 runWithMetrics 的那轮 lifecycle 里，
        //  却同样是"关桥必须结算为 0"的线程。给它一个自己的生命周期实例，
        //  让 pw/health 与关闭日志不必再靠名字前缀去猜。
        this.processLifecycle = new RuntimeLifecycle("pw-mcp-process", err);
        this.limiterFlushThread = McpThreads.newDaemon(McpThreads.AUDIT_LIMITER_FLUSH,
                this::flushExpiredAuditLimiters, err, metrics);
        this.processLifecycle.own(limiterFlushThread);
        this.processLifecycle.start();
        //  网络层拦截只有在运行时装上出口之后才会进审计：纯 CLI / 靶场用法保持"只拦不记账"。
        if (browser != null) {
            browser.onOutboundBlocked(this::auditOutboundBlocked);
        }
    }

    /**
     * 网络层拦截证据：子资源、302、页面内 fetch 被拒绝时落一条 DENY。
     *
     * <p>这类拒绝没有"调用中的工具"，因此工具名固定为 {@code pw/bridge/outbound}，
     * 靠 {@code blockedOn=network} 与入口拒绝（{@code entry}）和落点拒绝（{@code landing}）区分。
     * 高频重试走同一只限流窗口，抑制量由结转线程按类汇总，不会丢。</p>
     */
    void auditOutboundBlocked(String url, String reason) {
        if (governance == null || context == null) {
            return;
        }
        McpProtocol.AuditLimiter.Acquisition acquisition = limiters.outbound().acquire(OUTBOUND_BLOCKED_CATEGORY);
        if (acquisition.summary()) {
            auditOutboundBlockedSummary(acquisition.suppressed());
        }
        if (!acquisition.audited()) {
            return;
        }
        Map<String, String> metadata = new LinkedHashMap<>();
        metadata.put("outboundBlocked", "true");
        metadata.put("blockedOn", "network");
        metadata.put("reason", reason);
        metadata.put("target", redactUrl(url));
        if (acquisition.truncated()) {
            metadata.put("outboundAuditTruncated", "true");
        }
        //  这里没有调用票据（拦截发生在工具调用之外），callId 留空，目标地址只走 metadata.target。
        McpStdioServer.auditRejected(governance, context, OUTBOUND_BLOCKED_TOOL,
                "outbound request blocked: " + reason, metadata, "");
    }

    /** 抑制期汇总：审计仍能回答"这个窗口到底拦了多少次"。 */
    private void auditOutboundBlockedSummary(long suppressed) {
        Map<String, String> metadata = new LinkedHashMap<>();
        metadata.put("outboundBlocked", "true");
        metadata.put("blockedOn", "network");
        metadata.put("outboundBlockedSummary", "true");
        metadata.put("suppressed", Long.toString(suppressed));
        McpStdioServer.auditRejected(governance, context, OUTBOUND_BLOCKED_TOOL,
                "outbound requests blocked: " + suppressed + " suppressed in this window", metadata, "");
    }

    /** 结转窗口已关闭或进程关闭前的尾部计数。 */
    private void drainOutboundBlockedSuppressions(boolean expiredOnly) {
        if (governance == null || context == null) {
            return;
        }
        List<McpProtocol.AuditLimiter.Suppression> drained = expiredOnly
                ? limiters.outbound().drainExpired()
                : limiters.outbound().drainAll();
        for (McpProtocol.AuditLimiter.Suppression suppression : drained) {
            auditOutboundBlockedSummary(suppression.count());
        }
    }

    /**
     * 证据里保留"连了哪里"，但去掉 userinfo 与查询串：审计文件是全量留存的，
     * 不能因为一次被拦的跳转把 token 抄一份进来。
     */
    static String redactUrl(String url) {
        if (url == null || url.isBlank()) {
            return "";
        }
        try {
            java.net.URI uri = java.net.URI.create(url.trim());
            String scheme = uri.getScheme();
            String host = uri.getHost();
            String path = uri.getRawPath() == null ? "" : uri.getRawPath();
            if (scheme == null || host == null) {
                return scheme == null ? "" : scheme + "://";
            }
            int port = uri.getPort();
            return scheme + "://" + host + (port > 0 ? ":" + port : "") + path;
        } catch (IllegalArgumentException e) {
            return "";
        }
    }

    /** 仅供测试：进程级线程的归属断面（关闭后 {@code ownedAlive()} 应为 0）。 */
    RuntimeLifecycle processLifecycle() {
        return processLifecycle;
    }

    /**
     * 建好进程级资源，并登记 SIGTERM 兜底。
     *
     * <p>审批存储按“有没有签名密钥”选型：ASK 档才真的消费审批文件，没有密钥却硬建
     * {@link FileApprovalStore} 会让桥起不来。</p>
     */
    static McpServerRuntime bootstrap(ApiToolAdapter api, BrowserToolAdapter browser, PrintStream err) {
        return bootstrap(McpGovernanceConfig.fromEnvironment(), api, browser, err);
    }

    /** 可测装配：配置显式注入，不读进程环境（生产入口用上面那个重载）。 */
    static McpServerRuntime bootstrap(McpGovernanceConfig governanceConfig, ApiToolAdapter api,
                                      BrowserToolAdapter browser, PrintStream err) {
        McpMetrics metrics = new McpMetrics();
        ThreadGroup group = McpThreads.newRuntimeThreadGroup();
        ThreadGroup previous = McpThreads.enterGroup(group);
        AsyncAuditSink auditSink = null;
        try {
            ApprovalStore approvals;
            if (governanceConfig.approvalFile() == null || governanceConfig.approvalSigningKey() == null) {
                if (governanceConfig.approvalFile() != null) {
                    McpProtocol.diagInfo(err, "[mcp][info] approval file is configured but browserWrite="
                            + governanceConfig.browserWritePolicy()
                            + ": approvals are not used, keeping the in-process store");
                }
                approvals = new InMemoryApprovalStore();
            } else {
                approvals = new FileApprovalStore(governanceConfig.approvalFile(),
                        governanceConfig.approvalSigningKey());
            }
            AuditSink rawAuditSink = governanceConfig.auditFile() == null
                    ? new StderrAuditSink(err)
                    : new JsonlAuditSink(governanceConfig.auditFile());
            //  审计落盘从 worker / 读线程挪到唯一写线程：文件锁与 force() 不再计入工具预算，
            //  关闭时也有明确排空点（见 AsyncAuditSink.close）。
            auditSink = new AsyncAuditSink(rawAuditSink, McpStdioServer.AUDIT_QUEUE_CAPACITY,
                    err, metrics);
            DefaultAgentGovernanceHarness governance = new DefaultAgentGovernanceHarness(
                    governanceConfig, new DefaultGovernancePolicy(governanceConfig, approvals),
                    approvals, auditSink);
            if (McpConfig.outboundTestAllowLoopback()) {
                McpProtocol.diagWarn(err, "-D"
                        + McpConfig.OUTBOUND_TEST_ALLOW_LOOPBACK_PROPERTY
                        + "=true: loopback targets are allowed for local tests ONLY."
                        + " Never set this in a production MCP config; non-loopback IPs remain"
                        + " blocked and file targets still need explicit scheme/roots.");
            }
            auditPolicyState(governanceConfig, governance, err);
            GovernanceContext context = new GovernanceContext(
                    governanceConfig.sessionId(), governanceConfig.principal());
            McpProtocol.diagInfo(err, "[mcp][info] governance enabled: principal=" + governanceConfig.principal()
                    + ", browserWrite=" + governanceConfig.browserWritePolicy());
            McpServerRuntime runtime = new McpServerRuntime(governanceConfig, api, browser, governance,
                    context, auditSink, metrics, err, group);
            runtime.startAuditLimiterFlusher();
            runtime.installShutdownHook();
            return runtime;
        } catch (RuntimeException | Error e) {
            //  审计写线程已经起来了：后续构造失败必须把它收掉，否则启动失败的进程里
            //  还留着一条只会占内存的 daemon 线程与半开的审计文件。
            if (auditSink != null) {
                McpStdioServer.closeQuietly("audit sink", auditSink, err);
            }
            throw e;
        } finally {
            McpThreads.exitGroup(previous);
        }
    }

    /**
     * 记录治理配置变更。
     *
     * <p>ALLOW 是“放行所有高风险写动作”的配置，不能只在启动日志里一闪而过；principal、审批文件、
     * 审计文件、预算与 WebMCP 工具面同样决定“谁能批、批了算谁、能查到哪、能被调用多少”。
     * 启动时比较一份非凭据快照，变了才写一条控制面事件；审计写失败直接让启动失败（fail-closed）。</p>
     */
    private static void auditPolicyState(McpGovernanceConfig config,
                                         DefaultAgentGovernanceHarness governance,
                                         PrintStream err) {
        String currentSnapshot = config.governanceSnapshot();
        //  启动只读小型治理快照：全量审计链重放留给 pw audit，不能让 60 MB 审计拖慢 initialize。
        GovernanceState.State previous = config.auditFile() == null
                ? null : readPreviousState(config.auditFile(), err);
        String previousSnapshot = previous == null ? null : previous.configSnapshot();
        String previousPolicy = previousSnapshot == null
                ? null : snapshotValue(previousSnapshot, "browserWrite");
        String current = config.browserWritePolicy().name();
        if (current.equals(previousPolicy) && currentSnapshot.equals(previousSnapshot)) {
            return;
        }
        String from = previousPolicy == null || previousPolicy.isEmpty() ? "<unset>" : previousPolicy;
        StringBuilder reason = new StringBuilder("browserWrite policy changed from ")
                .append(from).append(" to ").append(current);
        if (config.browserWritePolicy() == McpGovernanceConfig.BrowserWritePolicy.ALLOW) {
            reason.append("; high-risk browser writes now run without per-call approval");
        }
        if (McpConfig.outboundTestAllowLoopback()) {
            reason.append("; TEST-ONLY loopback allowance is ENABLED - never use in production");
        }
        String changes = describeConfigChanges(previousSnapshot, currentSnapshot);
        if (!changes.isEmpty()) {
            reason.append("; governance config changed: ").append(changes);
        }
        Map<String, String> metadata = new LinkedHashMap<>();
        metadata.put("browserWritePolicy", current);
        metadata.put("previousBrowserWritePolicy", from);
        metadata.put("configSnapshot", currentSnapshot);
        metadata.put("previousConfigSnapshot", previousSnapshot == null ? "<unset>" : previousSnapshot);
        metadata.put("configChanges", changes.isEmpty() ? "<none>" : changes);
        //  把"上一份治理快照落在链上哪个位置"写进事件：auditSeq 以前只写不读，
        //  有了这一列，审阅者不必重放整条链就能知道该从哪条事件开始比对治理状态。
        metadata.put("previousAuditSeq", previous == null ? "0" : Long.toString(previous.auditSeq()));
        metadata.put("policySource", "server-config");
        metadata.put("outboundTestAllowLoopback",
                String.valueOf(McpConfig.outboundTestAllowLoopback()));
        String text = reason.toString();
        ToolCallAuditEvent event = new ToolCallAuditEvent(
                UUID.randomUUID().toString(), System.currentTimeMillis(),
                config.sessionId(), config.principal(), POLICY_TOOL, "server-config",
                ToolRisk.MEDIUM, GovernanceAction.POLICY_CHANGE, text, null,
                true, "", 0, text.getBytes(StandardCharsets.UTF_8).length, 0L,
                sha256(text), "", metadata);
        governance.auditSync(event);
        //  审计与快照必须成对成功：只写审计会让每次启动重复变更事件，只写快照会丢证据。
        if (config.auditFile() != null) {
            if (governance.lostOrRejectedAudits() > 0L) {
                throw new IllegalStateException("governance audit has lost or rejected events;"
                        + " refusing to write the state snapshot");
            }
            try {
                GovernanceState.write(config.auditFile(), currentSnapshot, text);
            } catch (IOException e) {
                throw new IllegalStateException("governance state write failed; fail-closed", e);
            }
        }
        McpProtocol.diagInfo(err, "[mcp][info] governance policy audit recorded: " + text);
    }

    /**
     * 启动只读 HMAC 保护的小型治理快照。快照存在却读不出/验不过时 fail-closed：
     * 不能让"删掉或改坏快照"把配置回退伪装成首次启动。
     */
    private static GovernanceState.State readPreviousState(Path auditFile, PrintStream err) {
        try {
            return GovernanceState.read(auditFile);
        } catch (IOException | RuntimeException e) {
            if (!McpConfig.governanceAcceptNewState()) {
                McpProtocol.diagError(err, "[mcp][error] governance state is unreadable; refusing to start: " + e);
                //  没有恢复入口时，现场只能靠"手工删文件"绕过去——那等于把 fail-closed 变成默认可跳。
                err.println("[mcp][hint] if this file is known-bad, keep it and restart once with -D"
                        + McpConfig.GOVERNANCE_ACCEPT_NEW_STATE_PROPERTY
                        + "=true; the bad file is renamed, not deleted");
                throw new IllegalStateException("governance state is unreadable; fail-closed", e);
            }
            //  人工放行：改名留证后按"首次启动"重建，下一次配置变更会重新写出快照。
            try {
                Path aside = GovernanceState.moveAside(auditFile);
                McpProtocol.diagWarn(err, "[mcp][warn] governance state moved aside to " + aside.getFileName()
                        + "; rebuilding from the current config: " + e);
            } catch (IOException moveFailure) {
                McpProtocol.diagError(err, "[mcp][error] cannot move the unreadable governance state aside: " + moveFailure);
                throw new IllegalStateException("governance state is unreadable; fail-closed", e);
            }
            return null;
        }
    }

    private static String snapshotValue(String snapshot, String key) {
        for (String part : snapshot.split(";")) {
            int eq = part.indexOf('=');
            if (eq > 0 && part.substring(0, eq).equals(key)) {
                return part.substring(eq + 1);
            }
        }
        return null;
    }

    private static Map<String, String> parseSnapshot(String snapshot) {
        Map<String, String> values = new LinkedHashMap<>();
        if (snapshot == null) {
            return values;
        }
        for (String part : snapshot.split(";")) {
            int eq = part.indexOf('=');
            if (eq > 0) {
                values.put(part.substring(0, eq), part.substring(eq + 1));
            }
        }
        return values;
    }

    /** 只列差异；首次启动时没有旧快照，browserWrite 文案已说明从 unset 变更。 */
    private static String describeConfigChanges(String previousSnapshot, String currentSnapshot) {
        if (previousSnapshot == null) {
            return "";
        }
        Map<String, String> before = parseSnapshot(previousSnapshot);
        Map<String, String> after = parseSnapshot(currentSnapshot);
        List<String> keys = new ArrayList<>(after.keySet());
        keys.sort(String::compareTo);
        StringBuilder changes = new StringBuilder();
        for (String key : keys) {
            String oldValue = before.get(key);
            String newValue = after.get(key);
            if (Objects.equals(oldValue, newValue)) {
                continue;
            }
            if (!changes.isEmpty()) {
                changes.append("; ");
            }
            changes.append(key).append(": ")
                    .append(oldValue == null ? "<unset>" : oldValue)
                    .append(" -> ").append(newValue);
        }
        return changes.toString();
    }

    private static String sha256(String value) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required by the governance boundary", e);
        }
    }

    /** 分发入口：返回处理的帧数；不关闭任何进程级资源（由 {@link #close()} 负责）。 */
    int run(InputStream in, PrintStream out) throws java.io.IOException {
        ThreadGroup previous = McpThreads.enterGroup(threadGroup);
        try {
            return McpStdioServer.runWithMetrics(in, out, err, new SkeletonToolAdapter(), browser, api,
                    governance, context, governanceConfig.budget().maxExecutionMillis(), metrics, true,
                    limiters);
        } finally {
            McpThreads.exitGroup(previous);
        }
    }

    McpMetrics metrics() {
        return metrics;
    }

    /** 仅供测试：验证线程收尾只作用于本实例的线程组。 */
    ThreadGroup threadGroup() {
        return threadGroup;
    }

    /** 仅供测试：验证 SIGTERM 钩子的线程体确实指向本对象的幂等 close（OS 信号本机不可造）。 */
    Thread shutdownHookThread() {
        return shutdownHook;
    }

    /** 仅供测试：把交付证据审计接到本实例的治理器，验证关闭时的尾部结转。 */
    AgentGovernanceHarness governance() {
        return governance;
    }

    /** 仅供测试：与 {@link #governance()} 配套的会话上下文。 */
    GovernanceContext context() {
        return context;
    }

    /** 仅供测试：本实例的审计限流窗口（校验拒绝 / 交付证据 / 网络层拦截各一只）。 */
    ProtocolLimiters limiters() {
        return limiters;
    }

    private void startAuditLimiterFlusher() {
        limiterFlushThread.start();
    }

    /** 窗口到期后结转抑制数：不依赖同类事件再次出现，也不与下一次审计共用写锁。 */
    private void flushExpiredAuditLimiters() {
        while (!limiterFlushStopping.get()) {
            try {
                McpProtocol.drainExpiredValidationAuditSuppressions(governance, context, limiters);
                drainOutboundBlockedSuppressions(true);
                McpStdioServer.drainExpiredOutputFailureAuditSuppressions(governance, context,
                        limiters);
            } catch (RuntimeException e) {
                //  汇总失败不能打断守护线程；工具路径仍按原有 fail-closed 语义处理审计失败。
                McpProtocol.diagWarn(err, "[mcp][warn] audit limiter flush failed: " + e);
            }
            synchronized (flushMonitor) {
                if (limiterFlushStopping.get()) {
                    return;
                }
                try {
                    flushMonitor.wait(McpProtocol.AuditLimiter.FLUSH_INTERVAL_MILLIS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    /** 关闭审计 sink 之前必须收口结转线程，否则它会向已关闭的 sink 写汇总。 */
    private void stopAuditLimiterFlusher() {
        synchronized (flushMonitor) {
            //  状态位与唤醒必须在同一段同步块里：否则等待方可能"读到旧标志→再进入 wait"，
            //  这一觉睡满一个 flush 周期，关闭预算就白等了。
            limiterFlushStopping.set(true);
            flushMonitor.notifyAll();
        }        try {
            limiterFlushThread.join(CLOSE_BUDGET_MILLIS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (limiterFlushThread.isAlive()) {
            McpProtocol.diagWarn(err, "[mcp][warn] audit limiter flusher still alive after "
                    + CLOSE_BUDGET_MILLIS + "ms; tail suppression counts may be incomplete");
        }
    }

    private void flushAllAuditLimiters() {
        McpProtocol.drainAllValidationAuditSuppressions(governance, context, limiters);
        drainOutboundBlockedSuppressions(false);
        McpStdioServer.drainAllOutputFailureAuditSuppressions(governance, context, limiters);
    }

    private void installShutdownHook() {
        Thread hook = new Thread(threadGroup, this::close, "pw-mcp-shutdown");
        hook.setDaemon(false);
        try {
            Runtime.getRuntime().addShutdownHook(hook);
            this.shutdownHook = hook;
        } catch (IllegalStateException e) {
            //  已经在关进程：不再登记，close 仍由调用方执行。
            McpProtocol.diagWarn(err, "[mcp][warn] shutdown hook not registered (JVM already shutting down): " + e.getMessage());
        }
    }

    /**
     * 幂等关闭：等 worker 有界收尾 → 审计排空 → 浏览器 → 治理 → 扩展类加载器。
     *
     * <p>审计必须早于浏览器：浏览器 close 可能阻塞甚至永久不返回，不能让审计 durability 等它。
     * 浏览器必须早于类加载器：{@link BrowserToolAdapter} 的关闭路径可能反射加载类。
     * worker 必须早于审计：慢调用的“迟到完成”审计要赶在 sink 关闭前入队。</p>
     */
    /** 关桥前等 worker 收尾的预算：只为了让“迟到审计”赶在审计 sink 关闭之前入队。 */
    /**
     * 关桥时给在途 worker 的收尾预算：必须覆盖一次普通工具调用的尾部（含 Playwright 收口与审计），
     * 又不能让 IDE 重启时无限期等待。可用 {@code -Dpw.mcp.shutdown.drainMillis} 覆盖，硬上限 30s。
     */
    /**
     * 关桥时给在途 worker 的收尾预算：必须覆盖一次普通工具调用的尾部（含 Playwright 收口与审计），
     * 又不能让 IDE 重启时无限期等待。可用 {@code -Dpw.mcp.shutdown.drainMillis} 覆盖，硬上限 30s。
     *
     * <p>不在类初始化时读取：{@code static final} 会让"进程启动后再设置该属性"静默失效，
     * 也让按用例调预算变得不可能。关闭是一次性动作，每次现读没有成本。</p>
     */
    private static long workerDrainMillis() {
        return shutdownDrainMillis();
    }

    /** 单个关闭动作（浏览器 / 治理 / 审计 / 类加载器）的上界：整条 hook 必须能返回。 */
    private static final long CLOSE_BUDGET_MILLIS = 5_000L;

    /** cancel cleanup daemon 的收尾预算：worker 内部只 join 2s，关桥时再给一段，等它退出原生关闭。 */
    private static final long CANCEL_CLEANUP_DRAIN_MILLIS = 2_000L;

    private static long shutdownDrainMillis() {
        String raw = System.getProperty("pw.mcp.shutdown.drainMillis");
        long value = 10_000L;
        if (raw != null) {
            try {
                value = Long.parseLong(raw.trim());
            } catch (NumberFormatException e) {
                McpProtocol.diagWarn("invalid pw.mcp.shutdown.drainMillis='" + raw
                        + "', using " + value + "ms");
            }
        }
        return Math.max(1_000L, Math.min(30_000L, value));
    }

    @Override
    public void close() {
        closeLock.lock();
        ThreadGroup previous = null;
        try {
            //  绑定线程组也放进 try：enterGroup 异常时同样必须释放 closeLock。
            previous = McpThreads.enterGroup(threadGroup);
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            doClose();
        } finally {
            //  exitGroup 自身异常也不能挡住 unlock，否则后续 close / 钩子会永久阻塞。
            try {
                McpThreads.exitGroup(previous);
            } finally {
                closeLock.unlock();
            }
        }
    }

    private void doClose() {
        removeShutdownHook();
        //  先等 worker：runWithMetrics 只等 500ms 宽限，慢调用可能还在跑；它完成时要写审计，
        //  审计 sink 若已关闭，这条“结果未知/迟到完成”的记录就丢了。等待有界，等不到就留证。
        int aliveWorkers = McpThreads.joinThreadsWithPrefix(McpThreads.WORKER_PREFIX, workerDrainMillis());
        if (aliveWorkers > 0) {
            McpProtocol.diagWarn(err, "[mcp][warn] " + aliveWorkers + " tool worker(s) still alive after "
                    + workerDrainMillis() + "ms; closing audit sink anyway (their late audit may be lost)");
            McpThreads.dumpThreads(McpThreads.WORKER_PREFIX, err);
        }
        //  收口链的最后一环：worker 可能已经把 cleanup daemon 放飞并返回。此时 aliveWorkers=0，
        //  但 cleanup 仍可能卡在 cancelCurrentSession 里；必须先等它，否则下面的 browser.closeAll
        //  会和它并发驱动同一个 Playwright 会话（违反“同一 page 单线程驱动”）。
        int aliveCleanup = McpThreads.joinThreadsWithPrefix(
                McpThreads.CANCEL_CLEANUP, CANCEL_CLEANUP_DRAIN_MILLIS);
        if (aliveCleanup > 0) {
            McpProtocol.diagWarn(err, "[mcp][warn] cancel cleanup still alive after " + CANCEL_CLEANUP_DRAIN_MILLIS
                    + "ms; browser will be left open instead of being closed concurrently");
            McpThreads.dumpThreads(McpThreads.CANCEL_CLEANUP, err);
            browser.poison("cancel cleanup did not finish within " + CANCEL_CLEANUP_DRAIN_MILLIS
                    + "ms during shutdown; browser tools are disabled");
        }
        stopAuditLimiterFlusher();
        McpThreads.runBounded("pw-mcp-close-audit", CLOSE_BUDGET_MILLIS, () -> {
            //  先结转窗口尾部的抑制计数，再关 sink；顺序反了就会把最后一批汇总永久留在内存里。
            flushAllAuditLimiters();
            if (aliveWorkers > 0) {
                //  worker 返回时还要写“迟到完成/取消”审计：只停异步写线程，底层文件保持可写。
                auditSink.quiesce();
            } else {
                McpStdioServer.closeQuietly("audit sink", auditSink, err);
            }
        }, err);
        if (aliveWorkers > 0 || aliveCleanup > 0) {
            //  还有 worker/cleanup 在驱动 page：另一个线程同时 Browser.close 会随机触发驱动异常/半关状态。
            McpProtocol.diagWarn(err, "[mcp][warn] browser left open: " + aliveWorkers + " tool worker(s), "
                    + aliveCleanup + " cancel cleanup thread(s) still alive;"
                    + " not closing Playwright concurrently"
                    + " (OS reaps the driver when this process exits)");
        } else {
            //  关闭链里的 Playwright.close 可能挂死：给有界预算，超时就让它成为 daemon 残留，
            //  非 daemon shutdown hook 必须能返回，否则 JVM 永远退不出去。
            McpThreads.runBounded("pw-mcp-close-browser", CLOSE_BUDGET_MILLIS,
                    browser::closeAll, err);
        }
        McpThreads.runBounded("pw-mcp-close-governance", CLOSE_BUDGET_MILLIS, () -> {
            try {
                governance.close();
            } catch (RuntimeException e) {
                McpProtocol.diagError(err, "[mcp][error] governance close failed: " + e);
            }
        }, err);
        //  类加载器关闭同样不能挂在 hook 线程上：URLClassLoader.close 会等所有已加载类收尾。
        McpThreads.runBounded("pw-mcp-close-classloader", CLOSE_BUDGET_MILLIS,
                () -> McpStdioServer.closeExtensionClassLoader(err), err);
        //  进程级线程结算：limiter flush 已经在上面的 stopAuditLimiterFlusher 里 join 过，
        //  这里只负责把"归属"关掉并核对是否真的都退了，而不是再等一遍。
        int processLeftovers = processLifecycle.shutdown();
        if (processLeftovers > 0) {
            McpProtocol.diagWarn(err, "[mcp][warn] " + processLeftovers
                    + " runtime thread(s) still alive after close (" + processLifecycle.summary() + ")");
        }
        //  线程汇总由 runWithMetrics 在跑完分发循环后打印一次（那里才是“这一轮 run 的收尾”）；
        //  关闭钩子可能在 run 进行中触发，这里再打一行只会得到半截数字。
    }

    private void removeShutdownHook() {
        Thread hook = shutdownHook;
        if (hook == null) {
            return;
        }
        shutdownHook = null;
        try {
            Runtime.getRuntime().removeShutdownHook(hook);
        } catch (IllegalStateException e) {
            //  JVM 正在关机：钩子已经在跑，remove 会拒绝，这不是错误。
            McpProtocol.diagWarn(err, "[mcp][warn] shutdown hook already running");
        }
    }
}
