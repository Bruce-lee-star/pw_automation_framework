package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp;

import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ApprovalStore;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.AuditSink;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.DefaultAgentGovernanceHarness;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.DefaultGovernancePolicy;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.FileApprovalStore;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.GovernanceContext;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.InMemoryApprovalStore;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.JsonlAuditSink;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.McpGovernanceConfig;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.StderrAuditSink;

import java.io.InputStream;
import java.io.PrintStream;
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

    private final McpGovernanceConfig governanceConfig;
    private final ApiToolAdapter api;
    private final BrowserToolAdapter browser;
    private final DefaultAgentGovernanceHarness governance;
    private final GovernanceContext context;
    private final AsyncAuditSink auditSink;
    private final McpMetrics metrics;
    private final PrintStream err;
    private final AtomicBoolean closed = new AtomicBoolean();
    private Thread shutdownHook;

    private McpServerRuntime(McpGovernanceConfig governanceConfig, ApiToolAdapter api,
                             BrowserToolAdapter browser, DefaultAgentGovernanceHarness governance,
                             GovernanceContext context, AsyncAuditSink auditSink, McpMetrics metrics,
                             PrintStream err) {
        this.governanceConfig = governanceConfig;
        this.api = api;
        this.browser = browser;
        this.governance = governance;
        this.context = context;
        this.auditSink = auditSink;
        this.metrics = metrics;
        this.err = err;
    }

    /**
     * 建好进程级资源，并登记 SIGTERM 兜底。
     *
     * <p>审批存储按“有没有签名密钥”选型：ASK 档才真的消费审批文件，没有密钥却硬建
     * {@link FileApprovalStore} 会让桥起不来。</p>
     */
    static McpServerRuntime bootstrap(ApiToolAdapter api, BrowserToolAdapter browser, PrintStream err) {
        McpMetrics metrics = new McpMetrics();
        McpGovernanceConfig governanceConfig = McpGovernanceConfig.fromEnvironment();
        ApprovalStore approvals;
        if (governanceConfig.approvalFile() == null || governanceConfig.approvalSigningKey() == null) {
            if (governanceConfig.approvalFile() != null) {
                err.println("[mcp] approval file is configured but browserWrite="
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
        AsyncAuditSink auditSink = new AsyncAuditSink(rawAuditSink, McpStdioServer.AUDIT_QUEUE_CAPACITY,
                err, metrics);
        DefaultAgentGovernanceHarness governance = new DefaultAgentGovernanceHarness(
                governanceConfig, new DefaultGovernancePolicy(governanceConfig, approvals),
                approvals, auditSink);
        GovernanceContext context = new GovernanceContext(
                governanceConfig.sessionId(), governanceConfig.principal());
        err.println("[mcp] governance enabled: principal=" + governanceConfig.principal()
                + ", browserWrite=" + governanceConfig.browserWritePolicy());
        McpServerRuntime runtime = new McpServerRuntime(governanceConfig, api, browser, governance,
                context, auditSink, metrics, err);
        runtime.installShutdownHook();
        return runtime;
    }

    /** 分发入口：返回处理的帧数；不关闭任何进程级资源（由 {@link #close()} 负责）。 */
    int run(InputStream in, PrintStream out) throws java.io.IOException {
        return McpStdioServer.runWithMetrics(in, out, err, new SkeletonToolAdapter(), browser, api,
                governance, context, governanceConfig.budget().maxExecutionMillis(), metrics);
    }

    McpMetrics metrics() {
        return metrics;
    }

    private void installShutdownHook() {
        Thread hook = new Thread(this::close, "pw-mcp-shutdown");
        hook.setDaemon(false);
        try {
            Runtime.getRuntime().addShutdownHook(hook);
            this.shutdownHook = hook;
        } catch (IllegalStateException e) {
            //  已经在关进程：不再登记，close 仍由调用方执行。
            err.println("[mcp] shutdown hook not registered (JVM already shutting down): " + e.getMessage());
        }
    }

    /**
     * 幂等关闭：审计排空 → 浏览器 → 治理 → 扩展类加载器。
     *
     * <p>审计必须早于浏览器：浏览器 close 可能阻塞甚至永久不返回，不能让审计 durability 等它。
     * 浏览器必须早于类加载器：{@link BrowserToolAdapter} 的关闭路径可能反射加载类。</p>
     */
    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        removeShutdownHook();
        McpStdioServer.closeQuietly("audit sink", auditSink, err);
        try {
            browser.closeAll();
        } catch (RuntimeException e) {
            err.println("[mcp] browser close failed: " + e);
        }
        try {
            governance.close();
        } catch (RuntimeException e) {
            err.println("[mcp] governance close failed: " + e);
        }
        McpStdioServer.closeExtensionClassLoader(err);
        err.println("[mcp] threads: " + metrics.summary());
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
            err.println("[mcp] shutdown hook already running");
        }
    }
}
