package com.hsbc.cmb.hk.dbb.automation.framework.web.agent;

import com.microsoft.playwright.BrowserType;
import org.junit.Test;

import static org.junit.Assume.assumeTrue;

/** legacy 开关不能只验证解析：真实浏览器也必须能启动、建 context、挂通道并关闭。 */
public class RouteTestBedHarnessLegacyBrowserTest {

    private static String resolveFixtureUrl() {
        return TestBedFixtureSupport.url(RouteTestBedHarnessLegacyBrowserTest.class,
                "/com/hsbc/cmb/hk/dbb/automation/framework/web/agent/popup-harness.html");
    }

    @Test
    public void legacyPlanStillStartsAndClosesRealBrowserSession() {
        BrowserType.LaunchOptions options = TestBedFixtureSupport.localBrowserOptions();
        assumeTrue("需要本机 Chrome/Edge", options != null);
        String previous = System.getProperty(RouteTestBedHarness.BROWSER_PLAN_PROPERTY);
        System.setProperty(RouteTestBedHarness.BROWSER_PLAN_PROPERTY, "legacy");
        RouteTestBedHarness harness = new RouteTestBedHarness(null, options);
        try {
            harness.acquire(resolveFixtureUrl());
        } finally {
            harness.closeAll();
            if (previous == null) {
                System.clearProperty(RouteTestBedHarness.BROWSER_PLAN_PROPERTY);
            } else {
                System.setProperty(RouteTestBedHarness.BROWSER_PLAN_PROPERTY, previous);
            }
        }
    }
}
