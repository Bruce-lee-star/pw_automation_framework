package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp;

import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.AgentGovernanceHarness;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.GovernanceDecision;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolCallAuditEvent;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.governance.ToolCallRequest;

import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

/**
 * 进程级 stdout 背压夹具：不碰浏览器，只把一条工具调用卡在 governance 里。
 *
 * <p>父进程故意不读 stdout，先灌入足够多的 {@code tools/list} 响应把 OS 管道写满，
 * 再发 {@code pw/inflight/reset}。如果 stdout 是同步写，分发线程会停在 println/flush，
 * stderr 上不会出现复位日志；异步写则能在管道仍满时完成复位。</p>
 */
public final class McpStdioBackpressureHarness {

    private McpStdioBackpressureHarness() {
    }

    public static void main(String[] args) throws Exception {
        PrintStream protocolOut = new PrintStream(
                new FileOutputStream(FileDescriptor.out), true, StandardCharsets.UTF_8);
        PrintStream diagnostics = new PrintStream(
                new FileOutputStream(FileDescriptor.err), true, StandardCharsets.UTF_8);
        AgentGovernanceHarness slow = new AgentGovernanceHarness() {
            @Override
            public GovernanceDecision decide(ToolCallRequest request) {
                try {
                    TimeUnit.SECONDS.sleep(3L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return GovernanceDecision.deny("denied by backpressure harness");
            }

            @Override
            public void audit(ToolCallAuditEvent event) {
            }
        };
        int code = McpStdioServer.runWithMetrics(System.in, protocolOut, diagnostics,
                new SkeletonToolAdapter(), BrowserToolAdapter.unavailable(),
                ApiToolAdapter.unavailable(), slow, GovernanceTestSupport.context(),
                500L, new McpMetrics(), false, new ProtocolLimiters());
        //  父进程可能一直不读 stdout；System.exit 保证夹具不会因为写线程阻塞而挂住。
        System.exit(code >= 0 ? 0 : code);
    }
}
