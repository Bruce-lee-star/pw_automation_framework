package com.hsbc.cmb.hk.dbb.automation.framework.web.agent;

import com.hsbc.cmb.hk.dbb.automation.framework.agent.browser.OutboundEgressProxy;
import com.microsoft.playwright.Browser;
import com.microsoft.playwright.options.Proxy;
import org.junit.After;
import org.junit.Test;

import java.util.LinkedHashSet;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * 接线不变量：守卫在位时，每个会话的 context options 都必须挂上出站代理。
 *
 * <p>出站代理是子资源与 302 第二跳的唯一网络层收口点，生效前提是"每个 context 都 setProxy"；
 * 这条不变量靠 harness 每处创建 context 前都调用 {@code attachEgressProxy} 维持。这里直接验证
 * 该配置函数在三种模式下对 options 与 registry 的结果，不依赖浏览器。</p>
 */
public class EgressProxyWiringContractTest {

    @After
    public void resetPolicy() {
        System.setProperty(RedirectValidationPolicy.REDIRECT_GUARD_KEY, "");
        System.setProperty(RouteTestBedHarness.ALLOWED_ORIGINS_KEY, "");
    }

    @Test
    public void guardInWarnModeAlwaysAttachesProxyToContextOptions() {
        System.setProperty(RedirectValidationPolicy.REDIRECT_GUARD_KEY, "warn");
        RouteTestBedHarness harness = new RouteTestBedHarness();
        harness.installOutboundGuard(url -> url.startsWith("http://127.0.0.1:") ? null : "blocked");
        Set<OutboundEgressProxy> registry = new LinkedHashSet<>();
        try {
            Browser.NewContextOptions options = new Browser.NewContextOptions();
            harness.attachEgressProxy(options, registry);

            Proxy proxy = options.proxy;
            assertNotNull("装了守卫的 context options 必须挂上代理", proxy);
            assertEquals("一个 context 对应一个出站代理", 1, registry.size());
            OutboundEgressProxy started = registry.iterator().next();
            assertEquals("options 指向的必须就是本次启动的代理", started.url(), proxy.server);
            assertEquals("回环流量也必须走代理，不能留 Chromium 隐式直连", "<-loopback>", proxy.bypass);
        } finally {
            closeAll(registry);
        }
    }

    @Test
    public void noGuardInWarnModeLeavesContextOptionsWithoutProxy() {
        System.setProperty(RedirectValidationPolicy.REDIRECT_GUARD_KEY, "warn");
        RouteTestBedHarness harness = new RouteTestBedHarness();
        Set<OutboundEgressProxy> registry = new LinkedHashSet<>();
        Browser.NewContextOptions options = new Browser.NewContextOptions();
        harness.attachEgressProxy(options, registry);

        assertNull("没有守卫时不应给 context 挂代理", options.proxy);
        assertTrue("没有守卫时不应启动代理线程", registry.isEmpty());
    }

    @Test
    public void strictModeAttachesProxyEvenWithoutInstalledGuard() {
        System.setProperty(RedirectValidationPolicy.REDIRECT_GUARD_KEY, "strict");
        RouteTestBedHarness harness = new RouteTestBedHarness();
        Set<OutboundEgressProxy> registry = new LinkedHashSet<>();
        try {
            Browser.NewContextOptions options = new Browser.NewContextOptions();
            harness.attachEgressProxy(options, registry);

            assertNotNull("STRICT 模式的判据在 harness 内部，未调 installOutboundGuard 也必须挂代理", options.proxy);
            assertEquals(1, registry.size());
        } finally {
            closeAll(registry);
        }
    }

    private static void closeAll(Set<OutboundEgressProxy> registry) {
        for (OutboundEgressProxy proxy : registry) {
            proxy.close();
        }
        registry.clear();
    }
}