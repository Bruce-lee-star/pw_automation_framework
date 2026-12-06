package com.hsbc.cmb.hk.dbb.automation.framework.web.agent;

import com.hsbc.cmb.hk.dbb.automation.framework.web.config.FrameworkConfigManager;
import com.hsbc.cmb.hk.dbb.automation.framework.web.config.WebFrameworkConfig;
import org.junit.After;
import org.junit.Test;

import static org.junit.Assert.assertEquals;

public class RouteTestBedHarnessLaunchOptionsTest {

    private static final String HEADLESS_PROPERTY = "playwright.browser.headless";
    private final String previousHeadless = System.getProperty(HEADLESS_PROPERTY);

    @After
    public void restoreHeadlessProperty() {
        if (previousHeadless == null) {
            System.clearProperty(HEADLESS_PROPERTY);
        } else {
            System.setProperty(HEADLESS_PROPERTY, previousHeadless);
        }
        FrameworkConfigManager.clearCache();
    }

    @Test
    public void launchOptionsRespectConfiguredHeadlessMode() {
        RouteTestBedHarness harness = new RouteTestBedHarness();
        try {
            System.setProperty(HEADLESS_PROPERTY, "false");
            FrameworkConfigManager.clearCache();
            assertEquals(Boolean.FALSE, harness.resolveLaunchOptions().headless);

            System.setProperty(HEADLESS_PROPERTY, "true");
            FrameworkConfigManager.clearCache();
            assertEquals(Boolean.TRUE, harness.resolveLaunchOptions().headless);
        } finally {
            harness.closeAll();
        }
    }
}
