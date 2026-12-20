package com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.bootstrap;

import com.microsoft.playwright.Browser;
import com.microsoft.playwright.options.ColorScheme;
import com.microsoft.playwright.options.Contrast;
import com.microsoft.playwright.options.ForcedColors;
import com.microsoft.playwright.options.ServiceWorkerPolicy;
import org.junit.Test;

import java.nio.file.Path;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** MCP context 默认必须显式拒绝业务会话、录屏与业务监控，下载只允许落盘到通道目录。 */
public class PlaywrightContextSpecTest {

    @Test
    public void mcpDefault_isExplicitAndDoesNotInheritBusinessContext() {
        Browser.NewContextOptions options = PlaywrightContextSpec.mcpDefault().toOptions();

        assertEquals(ServiceWorkerPolicy.BLOCK, options.serviceWorkers);
        assertTrue(options.acceptDownloads);
        assertNull(options.storageState);
        assertNull(options.storageStatePath);
        assertNull(options.recordVideoDir);
        assertNull(options.locale);
        assertNull(options.timezoneId);
        assertNull(options.userAgent);
        assertNull(options.permissions);
        assertNull(options.proxy);
        assertNull(options.deviceScaleFactor);
        assertNull(options.viewportSize);
        assertNull(options.hasTouch);
        assertNull(options.isMobile);
        assertNull(options.colorScheme);
        assertNull("MCP 靶场不继承 forcedColors", options.forcedColors);
        assertNull("MCP 靶场不继承 contrast", options.contrast);
    }

    @Test
    public void toOptions_projectsEveryConfiguredField() {
        Browser.NewContextOptions options = new PlaywrightContextSpec(
                ServiceWorkerPolicy.ALLOW,
                true,
                null,
                Path.of("storage.json"),
                "en-US",
                "Asia/Shanghai",
                "mcp-ua",
                List.of("geolocation"),
                "http://proxy.example:8080",
                1.5,
                1280,
                720,
                true,
                false,
                ColorScheme.DARK,
                Path.of("videos"),
                800,
                600).toOptions();

        assertEquals(ServiceWorkerPolicy.ALLOW, options.serviceWorkers);
        assertTrue(options.acceptDownloads);
        assertEquals(Path.of("storage.json"), options.storageStatePath);
        assertEquals("en-US", options.locale);
        assertEquals("Asia/Shanghai", options.timezoneId);
        assertEquals("mcp-ua", options.userAgent);
        assertEquals(List.of("geolocation"), options.permissions);
        assertEquals("http://proxy.example:8080", options.proxy.server);
        assertEquals(1.5, options.deviceScaleFactor, 0.0001);
        assertEquals(1280, options.viewportSize.get().width);
        assertEquals(720, options.viewportSize.get().height);
        assertTrue(options.hasTouch);
        assertFalse(options.isMobile);
        assertEquals(ColorScheme.DARK, options.colorScheme.get());
        // 18 参兼容构造器：新增媒体字段留空，不被下发
        assertNull(options.forcedColors);
        assertNull(options.contrast);
        assertEquals(Path.of("videos"), options.recordVideoDir);
        assertEquals(800, options.recordVideoSize.width);
        assertEquals(600, options.recordVideoSize.height);
    }

    @Test
    public void businessAlignedKeepsSessionIsolation() {
        Browser.NewContextOptions options = PlaywrightContextSpec.mcpBusinessAligned().toOptions();

        assertEquals(ServiceWorkerPolicy.BLOCK, options.serviceWorkers);
        assertTrue(options.acceptDownloads);
        assertNull(options.storageState);
        assertNull(options.storageStatePath);
        assertNull(options.recordVideoDir);
        assertNull(options.proxy);
        assertNull(options.permissions);
        assertNull("业务对齐 profile 仍不继承 forcedColors", options.forcedColors);
        assertNull("业务对齐 profile 仍不继承 contrast", options.contrast);
        assertNotNull(options.locale);
        assertNotNull(options.viewportSize);
    }

    @Test
    public void toOptions_projectsForcedColorsAndContrast() {
        Browser.NewContextOptions options = new PlaywrightContextSpec(
                ServiceWorkerPolicy.BLOCK, true, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null,
                "active", "no-preference").toOptions();

        assertEquals(ForcedColors.ACTIVE, options.forcedColors.get());
        assertEquals(Contrast.NO_PREFERENCE, options.contrast.get());
    }

    @Test(expected = IllegalArgumentException.class)
    public void invalidForcedColorsFailsFast() {
        new PlaywrightContextSpec(
                ServiceWorkerPolicy.BLOCK, true, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null,
                "bogus", null).toOptions();
    }

    @Test(expected = IllegalArgumentException.class)
    public void invalidContrastFailsFast() {
        new PlaywrightContextSpec(
                ServiceWorkerPolicy.BLOCK, true, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null,
                null, "bogus").toOptions();
    }

    @Test(expected = IllegalArgumentException.class)
    public void viewportRequiresBothDimensions() {
        new PlaywrightContextSpec(
                ServiceWorkerPolicy.BLOCK, false, null, null, null, null, null, null, null, null,
                1280, null, null, null, null, null, null, null);
    }

    @Test(expected = IllegalArgumentException.class)
    public void recordVideoSizeRequiresBothDimensions() {
        new PlaywrightContextSpec(
                ServiceWorkerPolicy.BLOCK, false, null, null, null, null, null, null, null, null,
                null, null, null, null, null, Path.of("videos"), 800, null);
    }
}
