package com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.bootstrap;

import com.hsbc.cmb.hk.dbb.automation.framework.common.config.ConfigRegistry;
import com.hsbc.cmb.hk.dbb.automation.framework.common.reporting.ReportingBridge;
import com.hsbc.cmb.hk.dbb.automation.framework.common.reporting.ReportingBridgeRegistry;
import com.hsbc.cmb.hk.dbb.automation.framework.web.config.FrameworkConfigManager;
import com.microsoft.playwright.Browser;
import com.microsoft.playwright.options.HarContentPolicy;
import com.microsoft.playwright.options.HarMode;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;

/** Playwright 1.65 recordHar* 选项接线（mock，无浏览器）。 */
public class ScenarioHarOptionsTest {

    private static final String ENABLED = ConfigRegistry.WEB_PLAYWRIGHT_CONTEXT_RECORD_HAR_ENABLED.key();
    private static final String DIR = ConfigRegistry.WEB_PLAYWRIGHT_CONTEXT_RECORD_HAR_DIR.key();
    private static final String CONTENT = ConfigRegistry.WEB_PLAYWRIGHT_CONTEXT_RECORD_HAR_CONTENT.key();
    private static final String MODE = ConfigRegistry.WEB_PLAYWRIGHT_CONTEXT_RECORD_HAR_MODE.key();
    private static final String FILTER = ConfigRegistry.WEB_PLAYWRIGHT_CONTEXT_RECORD_HAR_URL_FILTER.key();

    private final Map<String, String> original = new HashMap<>();
    private ReportingBridge previousBridge;

    @Before
    public void setUp() {
        for (String key : new String[]{ENABLED, DIR, CONTENT, MODE, FILTER}) {
            original.put(key, System.getProperty(key));
        }
        previousBridge = ReportingBridgeRegistry.get();
        ReportingBridgeRegistry.install(mock(ReportingBridge.class));
        FrameworkConfigManager.clearCache();
    }

    @After
    public void tearDown() {
        for (Map.Entry<String, String> e : original.entrySet()) {
            if (e.getValue() == null) {
                System.clearProperty(e.getKey());
            } else {
                System.setProperty(e.getKey(), e.getValue());
            }
        }
        ReportingBridgeRegistry.install(previousBridge);
        FrameworkConfigManager.clearCache();
    }

    @Test
    public void disabledByDefaultDoesNotSetHarOptions() {
        Browser.NewContextOptions options = new Browser.NewContextOptions();

        PlaywrightContextManager.prepareHarTarget();
        PlaywrightContextManager.configureDefaultContextOptions(options);

        assertNull("默认关闭：不得给 Browser 下发 recordHarPath", options.recordHarPath);
        assertNull("默认关闭：不得下发内容策略", options.recordHarContent);
        assertNull("默认关闭：不得下发录制模式", options.recordHarMode);
    }

    @Test
    public void configuredOptionsArePassedToPlaywright() {
        System.setProperty(ENABLED, "true");
        System.setProperty(DIR, "target/test-hars");
        System.setProperty(CONTENT, "EMBED");
        System.setProperty(MODE, "FULL");
        System.setProperty(FILTER, "**/api/**");
        FrameworkConfigManager.clearCache();
        Browser.NewContextOptions options = new Browser.NewContextOptions();

        PlaywrightContextManager.prepareHarTarget();
        PlaywrightContextManager.configureDefaultContextOptions(options);

        assertNotNull(options.recordHarPath);
        assertEquals(Path.of("target", "test-hars"), options.recordHarPath.getParent());
        assertEquals(HarContentPolicy.EMBED, options.recordHarContent);
        assertEquals(HarMode.FULL, options.recordHarMode);
        assertEquals(Boolean.FALSE, options.recordHarOmitContent);
        assertEquals("**/api/**", options.recordHarUrlFilter);
    }

    @Test
    public void invalidEnumValuesFailClosedToSafeDefaults() {
        System.setProperty(ENABLED, "true");
        System.setProperty(DIR, "target/test-hars");
        System.setProperty(CONTENT, "bogus");
        System.setProperty(MODE, "bogus");
        System.clearProperty(FILTER);
        FrameworkConfigManager.clearCache();
        Browser.NewContextOptions options = new Browser.NewContextOptions();

        PlaywrightContextManager.prepareHarTarget();
        PlaywrightContextManager.configureDefaultContextOptions(options);

        assertEquals("配置写错必须回落 OMIT", HarContentPolicy.OMIT, options.recordHarContent);
        assertEquals("配置写错必须回落 MINIMAL", HarMode.MINIMAL, options.recordHarMode);
        assertEquals(Boolean.TRUE, options.recordHarOmitContent);
        assertNull("空过滤不得下发", options.recordHarUrlFilter);
        assertTrue(options.recordHarOmitContent);
        assertFalse(options.recordHarContent == HarContentPolicy.EMBED);
    }
}
