package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp;

import com.hsbc.cmb.hk.dbb.automation.framework.agent.browser.BrowserToolHost;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.BrowserCommandChannel;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.StepPlan;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.StepVerificationResult;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.observation.PageObservation;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.observation.PageObservationProvider;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.McpGovernanceConfig;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * 组合根的进程级契约：空输入可收敛、关闭幂等、浏览器只被释放一次。
 *
 * <p>此前 {@code serve} 的关闭序列没有任何单测覆盖——顺序只活在注释里。这里至少把
 * “谁被关了几次”固定下来，避免未来加资源时又出现“某个路径少关一次/多关一次”。</p>
 */
public class McpServerRuntimeTest {

    private static PrintStream utf8(ByteArrayOutputStream buffer) {
        return new PrintStream(buffer, true, StandardCharsets.UTF_8);
    }

    @Test
    public void emptyInputRunsToCompletionAndPrintsThreadSummary() throws Exception {
        CountingHost host = new CountingHost();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        McpServerRuntime runtime = McpServerRuntime.bootstrap(McpGovernanceConfig.testDefaults(),
                ApiToolAdapter.unavailable(), new BrowserToolAdapter(host), utf8(err));
        try {
            int handled = runtime.run(new ByteArrayInputStream(new byte[0]), utf8(new ByteArrayOutputStream()));
            assertEquals("空输入不应产生任何响应帧", 0, handled);
            assertTrue("run 收尾必须留下线程汇总，否则关闭现场不可核对",
                    err.toString(StandardCharsets.UTF_8).contains("workers="));
        } finally {
            runtime.close();
        }
        assertEquals("close 必须释放浏览器", 1, host.closeAlls.get());
    }

    @Test
    public void closeIsIdempotentAndReleasesBrowserExactlyOnce() {
        CountingHost host = new CountingHost();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        McpServerRuntime runtime = McpServerRuntime.bootstrap(McpGovernanceConfig.testDefaults(),
                ApiToolAdapter.unavailable(), new BrowserToolAdapter(host), utf8(err));
        runtime.close();
        runtime.close();
        runtime.close();
        assertEquals("重复 close 只能释放一次浏览器", 1, host.closeAlls.get());
    }

    /** 只关心“被释放了几次”的宿主；页面通道不会被这些用例打开。 */
    private static final class CountingHost implements BrowserToolHost {

        private final AtomicInteger closeAlls = new AtomicInteger();

        @Override
        public BrowserCommandChannel open(String url) {
            throw new UnsupportedOperationException("runtime tests do not open pages");
        }

        @Override
        public void close(BrowserCommandChannel channel) {
            //  未打开过通道，无需处理。
        }

        @Override
        public PageObservationProvider observationProvider() {
            return url -> new PageObservation(url, url, List.of(), "stub");
        }

        @Override
        public StepVerificationResult runPlan(StepPlan plan, String targetUrl) {
            throw new UnsupportedOperationException("runtime tests do not run plans");
        }

        @Override
        public void closeAll() {
            closeAlls.incrementAndGet();
        }
    }
}
