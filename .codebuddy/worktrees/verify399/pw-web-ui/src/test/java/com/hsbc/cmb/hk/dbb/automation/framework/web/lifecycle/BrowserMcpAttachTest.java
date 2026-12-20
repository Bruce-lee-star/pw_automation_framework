package com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle;

import com.microsoft.playwright.Browser;
import com.microsoft.playwright.options.BindResult;
import org.junit.Test;
import org.mockito.ArgumentCaptor;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class BrowserMcpAttachTest {

    @Test
    public void bindCopiesOptionsAndExposesEndpoint() {
        Browser browser = connectedBrowser();
        BindResult result = bindResult("ws://127.0.0.1:9322/mcp");
        when(browser.bind(eq("pw-framework"), any(Browser.BindOptions.class))).thenReturn(result);
        Browser.BindOptions options = new Browser.BindOptions()
                .setHost(" 127.0.0.1 ")
                .setPort(9322)
                .setWorkspaceDir(" D:\\mcp-workspace ");

        BrowserMcpAttach.BrowserMcpBinding binding =
                BrowserMcpAttach.bind(browser, "  pw-framework  ", options);

        assertEquals("pw-framework", binding.title());
        assertEquals("ws://127.0.0.1:9322/mcp", binding.endpoint());
        ArgumentCaptor<Browser.BindOptions> captor = ArgumentCaptor.forClass(Browser.BindOptions.class);
        verify(browser).bind(eq("pw-framework"), captor.capture());
        assertEquals("127.0.0.1", captor.getValue().host);
        assertEquals(Integer.valueOf(9322), captor.getValue().port);
        assertEquals("D:\\mcp-workspace", captor.getValue().workspaceDir);
        assertSame(binding, BrowserMcpAttach.currentBinding(browser));
        assertTrue(BrowserMcpAttach.isBound(browser));

        // 调用方事后改入参不得影响已传入 Playwright 的 options
        options.setPort(9999);
        assertEquals(Integer.valueOf(9322), captor.getValue().port);
    }

    @Test
    public void bindWithoutOptionsUsesNamedPipe() {
        Browser browser = connectedBrowser();
        BindResult result = bindResult("\\\\.\\pipe\\pw-framework");
        when(browser.bind(eq("pw-framework"), isNull())).thenReturn(result);

        BrowserMcpAttach.BrowserMcpBinding binding = BrowserMcpAttach.bind(browser, "pw-framework", null);

        assertEquals("\\\\.\\pipe\\pw-framework", binding.endpoint());
        verify(browser).bind("pw-framework", null);
    }

    @Test
    public void bindRejectsBlankTitleAndDisconnectedBrowser() {
        Browser browser = connectedBrowser();
        assertThrows(IllegalArgumentException.class, () -> BrowserMcpAttach.bind(browser, "  ", null));

        Browser disconnected = mock(Browser.class);
        when(disconnected.isConnected()).thenReturn(false);
        assertThrows(IllegalStateException.class, () -> BrowserMcpAttach.bind(disconnected, "pw", null));
        verify(browser, never()).bind(any(), any());
    }

    @Test
    public void bindRejectsSecondBindingUntilUnbind() {
        Browser browser = connectedBrowser();
        when(browser.bind(eq("pw-framework"), isNull())).thenReturn(bindResult("pipe-1"));
        BrowserMcpAttach.bind(browser, "pw-framework", null);

        assertThrows(IllegalStateException.class,
                () -> BrowserMcpAttach.bind(browser, "pw-framework", null));
        verify(browser, times(1)).bind(eq("pw-framework"), isNull());

        BrowserMcpAttach.unbind(browser);
        verify(browser).unbind();
        assertFalse(BrowserMcpAttach.isBound(browser));
        assertNull(BrowserMcpAttach.currentBinding(browser));

        when(browser.bind(eq("pw-framework"), isNull())).thenReturn(bindResult("pipe-2"));
        assertEquals("pipe-2", BrowserMcpAttach.bind(browser, "pw-framework", null).endpoint());
    }

    /**
     * L1：bind 原生调用失败时，期间登记的 unbind 意图必须一并清掉。
     *
     * <p>失败路径只移除 BINDING_IN_PROGRESS 时，UNBIND_REQUESTED 会残留；下一次正常 bind
     * 在提交段读到它就会把自己判成 aborted，撤销刚建立的绑定并抛错。</p>
     */
    @Test
    public void failedBindDoesNotLeaveAnUnbindIntentForTheNextBind() throws Exception {
        Browser browser = connectedBrowser();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(browser.bind(eq("pw-framework"), isNull())).thenAnswer(invocation -> {
            entered.countDown();
            assertTrue("释放信号必须在 10 秒内到达", release.await(10, TimeUnit.SECONDS));
            throw new IllegalStateException("native bind failed");
        });

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<?> failed = pool.submit(() -> BrowserMcpAttach.bind(browser, "pw-framework", null));
            assertTrue("原生 bind 必须已经开始", entered.await(5, TimeUnit.SECONDS));
            BrowserMcpAttach.unbind(browser);
            release.countDown();
            assertThrows("原生 bind 失败必须原样抛出", java.util.concurrent.ExecutionException.class,
                    failed::get);
        } finally {
            release.countDown();
            pool.shutdownNow();
        }

        when(browser.bind(eq("pw-framework"), isNull())).thenReturn(bindResult("pipe-retry"));
        assertEquals("失败 bind 之后的下一次正常 bind 不得被残留的 unbind 意图撤销",
                "pipe-retry", BrowserMcpAttach.bind(browser, "pw-framework", null).endpoint());
    }

    @Test
    public void bindDoesNotHoldGlobalLockDuringNativeCall() throws Exception {
        Browser browser = connectedBrowser();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(browser.bind(eq("pw-framework"), isNull())).thenAnswer(invocation -> {
            entered.countDown();
            assertTrue("释放信号必须在 10 秒内到达", release.await(10, TimeUnit.SECONDS));
            return bindResult("pipe-slow");
        });

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<BrowserMcpAttach.BrowserMcpBinding> binding =
                    pool.submit(() -> BrowserMcpAttach.bind(browser, "pw-framework", null));
            assertTrue("原生 bind 必须已经开始", entered.await(5, TimeUnit.SECONDS));

            long start = System.nanoTime();
            assertFalse("绑定未提交时 isBound 必须是 false", BrowserMcpAttach.isBound(browser));
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertTrue("查询绑定状态不得被阻塞中的原生 bind 挡住，实测 " + elapsedMs + "ms",
                    elapsedMs < 1_000L);
            assertThrows("同一 Browser 的并发 bind 必须被占位挡住", IllegalStateException.class,
                    () -> BrowserMcpAttach.bind(browser, "pw-framework", null));

            release.countDown();
            assertSame("pipe-slow", binding.get(5, TimeUnit.SECONDS).endpoint());
            assertTrue(BrowserMcpAttach.isBound(browser));
        } finally {
            release.countDown();
            pool.shutdownNow();
            BrowserMcpAttach.unbind(browser);
        }
    }

    @Test
    public void unbindDuringBindAbortsAndCleansUpNativeBinding() throws Exception {
        Browser browser = connectedBrowser();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(browser.bind(eq("pw-framework"), isNull())).thenAnswer(invocation -> {
            entered.countDown();
            assertTrue("释放信号必须在 10 秒内到达", release.await(10, TimeUnit.SECONDS));
            return bindResult("pipe-ghost");
        });

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<BrowserMcpAttach.BrowserMcpBinding> binding =
                    pool.submit(() -> BrowserMcpAttach.bind(browser, "pw-framework", null));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            BrowserMcpAttach.unbind(browser);
            release.countDown();
            try {
                binding.get(5, TimeUnit.SECONDS);
                throw new AssertionError("并发 unbind 必须让本次 bind 明确失败");
            } catch (java.util.concurrent.ExecutionException e) {
                assertTrue("失败原因必须是并发解绑，实际: " + e.getCause(),
                        e.getCause() instanceof IllegalStateException
                                && e.getCause().getMessage().contains("unbind"));
            }
            verify(browser).unbind();
            assertFalse("撤销后不得残留绑定", BrowserMcpAttach.isBound(browser));
        } finally {
            release.countDown();
            pool.shutdownNow();
            BrowserMcpAttach.unbind(browser);
        }
    }

    @Test
    public void unbindIsIdempotentAndSkipsDisconnectedBrowser() {
        Browser browser = connectedBrowser();
        BrowserMcpAttach.unbind(browser);
        verify(browser, never()).unbind();

        when(browser.bind(eq("pw"), isNull())).thenReturn(bindResult("pipe"));
        BrowserMcpAttach.bind(browser, "pw", null);
        when(browser.isConnected()).thenReturn(false);
        BrowserMcpAttach.unbind(browser);
        BrowserMcpAttach.unbind(browser);
        verify(browser, never()).unbind();
        assertFalse(BrowserMcpAttach.isBound(browser));
    }

    private static Browser connectedBrowser() {
        Browser browser = mock(Browser.class);
        when(browser.isConnected()).thenReturn(true);
        return browser;
    }

    private static BindResult bindResult(String endpoint) {
        BindResult result = new BindResult();
        result.endpoint = endpoint;
        return result;
    }
}
