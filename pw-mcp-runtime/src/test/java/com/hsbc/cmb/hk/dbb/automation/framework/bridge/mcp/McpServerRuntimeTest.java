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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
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
    public void capabilityRequestsBeforeInitializeAreRejected() throws Exception {
        CountingHost host = new CountingHost();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        McpServerRuntime runtime = McpServerRuntime.bootstrap(McpGovernanceConfig.testDefaults(),
                ApiToolAdapter.unavailable(), new BrowserToolAdapter(host), utf8(err));
        String input = String.join("\n",
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}",
                "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"initialize\",\"params\":"
                        + "{\"protocolVersion\":\"2024-11-05\",\"capabilities\":{},"
                        + "\"clientInfo\":{\"name\":\"runtime-test\",\"version\":\"1\"}}}",
                "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/list\"}") + "\n";
        try {
            int handled = runtime.run(new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)),
                    utf8(out));
            assertEquals("三帧请求都应得到响应", 3, handled);
        } finally {
            runtime.close();
        }
        String[] frames = out.toString(StandardCharsets.UTF_8).trim().split("\\R");
        assertEquals(3, frames.length);
        assertTrue("initialize 之前的能力面请求必须是 -32002", frames[0].contains("\"code\":-32002"));
        assertFalse("initialize 本身不得被闸门拒绝", frames[1].contains("\"code\":-32002"));
        assertFalse("initialize 之后 tools/list 应正常返回", frames[2].contains("\"code\":-32002"));
    }

    @Test
    public void concurrentCloseWaitsForTheFirstCloseToFinish() throws Exception {
        CountDownLatch closing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountingHost host = new CountingHost() {
            @Override
            public void closeAll() {
                closing.countDown();
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                super.closeAll();
            }
        };
        McpServerRuntime runtime = McpServerRuntime.bootstrap(McpGovernanceConfig.testDefaults(),
                ApiToolAdapter.unavailable(), new BrowserToolAdapter(host),
                utf8(new ByteArrayOutputStream()));
        Thread first = new Thread(runtime::close, "runtime-close-first");
        Thread second = new Thread(runtime::close, "runtime-close-second");
        try {
            first.start();
            assertTrue("第一个 close 必须进入浏览器收口", closing.await(5, TimeUnit.SECONDS));
            second.start();
            second.join(300L);
            assertTrue("后到的 close 必须等待第一个真正收口，而不是立即返回", second.isAlive());
        } finally {
            release.countDown();
            first.join(5_000L);
            second.join(5_000L);
        }
        assertEquals("并发 close 只能释放一次浏览器", 1, host.closeAlls.get());
    }

    @Test
    public void closeDoesNotJoinWorkersOwnedByAnotherRuntime() throws Exception {
        McpServerRuntime runtimeA = McpServerRuntime.bootstrap(McpGovernanceConfig.testDefaults(),
                ApiToolAdapter.unavailable(), new BrowserToolAdapter(new CountingHost()),
                utf8(new ByteArrayOutputStream()));
        McpServerRuntime runtimeB = McpServerRuntime.bootstrap(McpGovernanceConfig.testDefaults(),
                ApiToolAdapter.unavailable(), new BrowserToolAdapter(new CountingHost()),
                utf8(new ByteArrayOutputStream()));
        CountDownLatch hold = new CountDownLatch(1);
        ThreadGroup previous = McpThreads.enterGroup(runtimeB.threadGroup());
        Thread foreign;
        try {
            foreign = McpThreads.newDaemon(McpThreads.WORKER_PREFIX + "foreign-1", () -> {
                try {
                    hold.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }, null, runtimeB.metrics());
            foreign.start();
        } finally {
            McpThreads.exitGroup(previous);
        }
        try {
            long start = System.nanoTime();
            runtimeA.close();
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertTrue("关闭 A 不得等待 B 的 worker（旧全局前缀会等满 drain），实测 " + elapsedMs + "ms",
                    elapsedMs < 2_000L);
            assertTrue("关闭 A 后 B 的 worker 必须仍然存活", foreign.isAlive());
        } finally {
            hold.countDown();
            foreign.join(2_000L);
            runtimeB.close();
        }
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

    @Test
    public void shutdownHookBodyClosesRuntimeAndIsUnregisteredOnClose() throws Exception {
        CountingHost host = new CountingHost();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        McpServerRuntime runtime = McpServerRuntime.bootstrap(McpGovernanceConfig.testDefaults(),
                ApiToolAdapter.unavailable(), new BrowserToolAdapter(host), utf8(err));
        Thread hook = runtime.shutdownHookThread();
        assertNotNull("组合根必须登记 SIGTERM 钩子", hook);
        assertEquals("钩子线程不能是 daemon（JVM 关机时要保证它执行）", false, hook.isDaemon());
        hook.start();
        hook.join(5_000L);
        assertFalse("钩子线程体必须在预算内跑完", hook.isAlive());
        assertEquals("钩子线程体等价于一次 close：只释放一次浏览器", 1, host.closeAlls.get());
        assertNull("close 后必须注销钩子并清空引用", runtime.shutdownHookThread());
    }

    /** 只关心“被释放了几次”的宿主；页面通道不会被这些用例打开。 */
    private static class CountingHost implements BrowserToolHost {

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
