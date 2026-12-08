package com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.bootstrap;

import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.Playwright;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 启动计划只做配置投影：引擎归一化必须覆盖 chrome/edge，且显式参数保持原样。 */
public class PlaywrightLaunchPlanTest {

    @Test
    public void normalizeEngine_mapsChromeAndEdgeToChromium() {
        assertEquals("chromium", PlaywrightLaunchPlan.normalizeEngine("chrome"));
        assertEquals("chromium", PlaywrightLaunchPlan.normalizeEngine("EDGE"));
        assertEquals("chromium", PlaywrightLaunchPlan.normalizeEngine("msedge"));
        assertEquals("chromium", PlaywrightLaunchPlan.normalizeEngine("chromium"));
        assertEquals("firefox", PlaywrightLaunchPlan.normalizeEngine("firefox"));
        assertEquals("webkit", PlaywrightLaunchPlan.normalizeEngine("webkit"));
        assertEquals("chromium", PlaywrightLaunchPlan.normalizeEngine(null));
    }

    @Test(expected = IllegalArgumentException.class)
    public void normalizeEngine_unknownFailsClosed() {
        PlaywrightLaunchPlan.normalizeEngine("opera");
    }

    @Test
    public void resolve_usesChromiumEngineForChromeConfig() {
        Playwright playwright = mock(Playwright.class);
        BrowserType chromium = mock(BrowserType.class);
        when(playwright.chromium()).thenReturn(chromium);
        BrowserType.LaunchOptions explicit = new BrowserType.LaunchOptions();

        PlaywrightLaunchPlan.Plan plan = PlaywrightLaunchPlan.resolve(playwright, explicit, "chrome");

        assertSame(chromium, plan.browserType());
        assertSame(explicit, plan.options());
        assertEquals("chromium", plan.effectiveBrowserType());
    }

    @Test
    public void resolve_usesFirefoxEngineForFirefoxConfig() {
        Playwright playwright = mock(Playwright.class);
        BrowserType firefox = mock(BrowserType.class);
        when(playwright.firefox()).thenReturn(firefox);

        PlaywrightLaunchPlan.Plan plan = PlaywrightLaunchPlan.resolve(
                playwright, new BrowserType.LaunchOptions(), "firefox");

        assertSame(firefox, plan.browserType());
        assertEquals("firefox", plan.effectiveBrowserType());
    }

    @Test
    public void resolveOptions_keepsExplicitValuesAndOnlyFillsMissingDefaults() {
        BrowserType.LaunchOptions explicit = new BrowserType.LaunchOptions()
                .setHeadless(true)
                .setSlowMo(50)
                .setTimeout(123);

        assertSame(explicit, PlaywrightLaunchPlan.resolveOptions(explicit));
        assertEquals(Boolean.TRUE, explicit.headless);
        assertEquals(50, explicit.slowMo.intValue());
        assertEquals(123, explicit.timeout.intValue());
    }
}
