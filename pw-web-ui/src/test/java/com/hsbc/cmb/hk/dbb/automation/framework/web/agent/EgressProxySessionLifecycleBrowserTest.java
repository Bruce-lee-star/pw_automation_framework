package com.hsbc.cmb.hk.dbb.automation.framework.web.agent;

import com.hsbc.cmb.hk.dbb.automation.framework.agent.browser.OutboundRequestGuard;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.BrowserCommandChannel;
import com.microsoft.playwright.BrowserType;
import org.junit.After;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.junit.Assume.assumeTrue;

/**
 * 会话代理生命周期：每个通道只持有自己的出站代理，失败或释放时只回收自己的那份。
 *
 * <p>覆盖三条路径：<br>
 * 1. {@code acquire} 在登记前失败（LaunchGate 抛错）——本次启动的代理必须就地关闭，不能留在 harness 里；<br>
 * 2. {@code release} 一个通道——不得连带关掉其它会话的代理；<br>
 * 3. {@code closeCurrentSession}——当前会话的代理随通道一起回收。</p>
 */
public class EgressProxySessionLifecycleBrowserTest {

    private static final OutboundRequestGuard FILE_ONLY_LOOPBACK = url ->
            url != null && (url.startsWith("http://127.0.0.1:") || url.startsWith("file:"))
                    ? null : "not a sandbox origin";

    private RouteTestBedHarness harness;

    @After
    public void tearDown() {
        if (harness != null) {
            harness.closeAll();
            harness = null;
        }
        System.setProperty(RouteTestBedHarness.ALLOWED_ORIGINS_KEY, "");
        System.setProperty(RedirectValidationPolicy.FILE_ROOT_KEY, "");
        System.setProperty(RedirectValidationPolicy.REDIRECT_GUARD_KEY, "");
    }

    private static String fixtureUrl() {
        return TestBedFixtureSupport.url(EgressProxySessionLifecycleBrowserTest.class,
                "/com/hsbc/cmb/hk/dbb/automation/framework/web/agent/popup-harness.html");
    }

    private static BrowserType.LaunchOptions browserOptionsOrSkip() {
        BrowserType.LaunchOptions options = TestBedFixtureSupport.localBrowserOptions();
        assumeTrue("需要本机 Chrome/Edge 才能跑真实会话生命周期", options != null);
        return options;
    }

    @Test
    public void failedAcquireReleasesItsEgressProxy() {
        String url = fixtureUrl();
        BrowserType.LaunchOptions options = browserOptionsOrSkip();
        System.setProperty(RedirectValidationPolicy.REDIRECT_GUARD_KEY, "warn");
        RouteTestBedHarness failing = new RouteTestBedHarness(null, options, () -> {
            throw new IllegalStateException("launch gate rejected the session");
        });
        harness = failing;
        failing.installOutboundGuard(FILE_ONLY_LOOPBACK);
        try {
            failing.acquire(url);
            fail("闸门抛错时 acquire 必须失败");
        } catch (IllegalStateException expected) {
            assertTrue("必须原样抛出闸门的错误，实际: " + expected.getMessage(),
                    expected.getMessage().contains("launch gate rejected the session"));
        }
        assertEquals("acquire 失败路径必须就地回收本次启动的代理", 0, failing.egressProxyCount());
        assertFalse("失败会话不得留下 Playwright 实例", failing.hasPlaywrightInstance());
    }

    @Test
    public void releasingOneSessionKeepsOtherSessionsProxyAlive() {
        String url = fixtureUrl();
        BrowserType.LaunchOptions options = browserOptionsOrSkip();
        System.setProperty(RedirectValidationPolicy.REDIRECT_GUARD_KEY, "warn");
        RouteTestBedHarness live = new RouteTestBedHarness(null, options);
        harness = live;
        live.installOutboundGuard(FILE_ONLY_LOOPBACK);

        BrowserCommandChannel first = live.acquire(url);
        BrowserCommandChannel second = live.acquire(url);
        assertEquals("两个会话各持一个出站代理", 2, live.egressProxyCount());
        assertTrue(live.hasEgressProxy((PlaywrightChannel) first));
        assertTrue(live.hasEgressProxy((PlaywrightChannel) second));

        live.release(first);

        assertEquals("释放一个会话不能关掉另一个会话的代理", 1, live.egressProxyCount());
        assertFalse("已释放通道的代理必须摘除", live.hasEgressProxy((PlaywrightChannel) first));
        assertTrue("仍在开的会话必须继续持有自己的代理", live.hasEgressProxy((PlaywrightChannel) second));
    }

    @Test
    public void closeCurrentSessionReleasesItsEgressProxy() {
        String url = fixtureUrl();
        BrowserType.LaunchOptions options = browserOptionsOrSkip();
        System.setProperty(RedirectValidationPolicy.REDIRECT_GUARD_KEY, "warn");
        RouteTestBedHarness live = new RouteTestBedHarness(null, options);
        harness = live;
        live.installOutboundGuard(FILE_ONLY_LOOPBACK);

        BrowserCommandChannel channel = live.acquire(url);
        assertTrue(live.hasEgressProxy((PlaywrightChannel) channel));
        live.closeCurrentSession();

        assertEquals("取消当前会话必须同时回收它的出站代理", 0, live.egressProxyCount());
    }
}