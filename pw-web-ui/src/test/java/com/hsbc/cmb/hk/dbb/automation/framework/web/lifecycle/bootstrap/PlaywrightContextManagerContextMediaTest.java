package com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.bootstrap;

import com.hsbc.cmb.hk.dbb.automation.framework.common.config.ConfigRegistry;
import com.hsbc.cmb.hk.dbb.automation.framework.web.config.FrameworkConfigManager;
import com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.PlaywrightManager;
import com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.context.CustomOptionsManager;
import com.microsoft.playwright.Browser;
import com.microsoft.playwright.options.Contrast;
import com.microsoft.playwright.options.ForcedColors;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.fail;

/**
 * Playwright 1.65 {@code forcedColors} / {@code contrast} 的接线契约。
 *
 * <p>覆盖：配置默认留空 = 不下发；默认配置生效；custom 覆盖默认；非法值 fail-fast；
 * MCP context spec 不继承业务媒体模拟（见 {@link PlaywrightContextSpecTest}）。</p>
 */
public class PlaywrightContextManagerContextMediaTest {

    private static final String FORCED_COLORS_KEY = ConfigRegistry.WEB_PLAYWRIGHT_CONTEXT_FORCED_COLORS.key();
    private static final String CONTRAST_KEY = ConfigRegistry.WEB_PLAYWRIGHT_CONTEXT_CONTRAST.key();
    private static final String COLOR_SCHEME_KEY = ConfigRegistry.WEB_PLAYWRIGHT_CONTEXT_COLOR_SCHEME.key();

    private String originalForcedColors;
    private String originalContrast;
    private String originalColorScheme;

    @Before
    public void resetConfigAndCustomOptions() {
        originalForcedColors = System.getProperty(FORCED_COLORS_KEY);
        originalContrast = System.getProperty(CONTRAST_KEY);
        originalColorScheme = System.getProperty(COLOR_SCHEME_KEY);
        System.setProperty(FORCED_COLORS_KEY, "");
        System.setProperty(CONTRAST_KEY, "");
        System.setProperty(COLOR_SCHEME_KEY, "light");
        FrameworkConfigManager.clearCache();
        CustomOptionsManager.removeAllThreadLocals();
    }

    @After
    public void restoreConfigAndCustomOptions() {
        restore(FORCED_COLORS_KEY, originalForcedColors);
        restore(CONTRAST_KEY, originalContrast);
        restore(COLOR_SCHEME_KEY, originalColorScheme);
        FrameworkConfigManager.clearCache();
        CustomOptionsManager.removeAllThreadLocals();
    }

    private static void restore(String key, String original) {
        if (original == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, original);
        }
    }

    @Test
    public void blankDefaultsLeaveMediaOptionsUnset() {
        Browser.NewContextOptions options = new Browser.NewContextOptions();

        PlaywrightContextManager.configureDefaultContextOptions(options);

        assertNull("空配置必须保持 Playwright 默认语义（forced-colors=none）", options.forcedColors);
        assertNull("空配置必须保持 Playwright 默认语义（prefers-contrast=no-preference）", options.contrast);
    }

    @Test
    public void defaultConfigIsAppliedToContextOptions() {
        System.setProperty(FORCED_COLORS_KEY, "active");
        System.setProperty(CONTRAST_KEY, "more");
        Browser.NewContextOptions options = new Browser.NewContextOptions();

        PlaywrightContextManager.configureDefaultContextOptions(options);

        assertEquals(ForcedColors.ACTIVE, options.forcedColors.get());
        assertEquals(Contrast.MORE, options.contrast.get());
    }

    @Test
    public void customOptionsOverrideDefaultConfig() {
        System.setProperty(FORCED_COLORS_KEY, "none");
        System.setProperty(CONTRAST_KEY, "no-preference");
        PlaywrightManager.customOptions().setForcedColors("active").setContrast("more");
        Browser.NewContextOptions options = new Browser.NewContextOptions();

        PlaywrightContextManager.configureDefaultContextOptions(options);
        PlaywrightContextManager.configureCustomContextOptions(options);

        assertEquals("custom 值必须覆盖框架默认配置", ForcedColors.ACTIVE, options.forcedColors.get());
        assertEquals("custom 值必须覆盖框架默认配置", Contrast.MORE, options.contrast.get());
    }

    @Test
    public void invalidDefaultConfigFailsFast() {
        System.setProperty(FORCED_COLORS_KEY, "bogus");
        try {
            PlaywrightContextManager.configureDefaultContextOptions(new Browser.NewContextOptions());
            fail("非法 forcedColors 配置必须 fail-fast");
        } catch (IllegalArgumentException expected) {
            // 与 colorScheme 口径一致：配置写错直接暴露，不静默降级
        }
    }

    @Test
    public void invalidCustomValueFailsFast() {
        PlaywrightManager.customOptions().setContrast("bogus");
        try {
            PlaywrightContextManager.configureCustomContextOptions(new Browser.NewContextOptions());
            fail("非法 custom contrast 必须 fail-fast");
        } catch (IllegalArgumentException expected) {
            // 同上
        }
    }
}
