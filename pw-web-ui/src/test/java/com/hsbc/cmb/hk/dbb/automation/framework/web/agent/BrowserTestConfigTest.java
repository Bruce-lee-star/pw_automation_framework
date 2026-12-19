package com.hsbc.cmb.hk.dbb.automation.framework.web.agent;

import com.microsoft.playwright.BrowserType;
import org.junit.After;
import org.junit.Test;

import java.util.Map;
import java.util.function.Function;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class BrowserTestConfigTest {

    private final String previousChannel = System.getProperty(BrowserTestConfig.CHANNEL_KEY);
    private final String previousHeadless = System.getProperty(BrowserTestConfig.HEADLESS_KEY);

    @After
    public void restoreSystemProperties() {
        restore(BrowserTestConfig.CHANNEL_KEY, previousChannel);
        restore(BrowserTestConfig.HEADLESS_KEY, previousHeadless);
    }

    private static void restore(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }

    private static BrowserTestConfig resolve(Map<String, String> sys,
                                             Map<String, String> env,
                                             Map<String, String> file) {
        Function<String, String> sysLookup = sys::get;
        Function<String, String> envLookup = env::get;
        Function<String, String> fileLookup = file::get;
        return BrowserTestConfig.from(sysLookup, envLookup, fileLookup);
    }

    @Test
    public void systemPropertyWinsOverEnvAndConfigFile() {
        BrowserTestConfig config = resolve(
                Map.of(BrowserTestConfig.CHANNEL_KEY, "chrome",
                        BrowserTestConfig.HEADLESS_KEY, "false"),
                Map.of(BrowserTestConfig.CHANNEL_ENV, "msedge",
                        BrowserTestConfig.HEADLESS_ENV, "true"),
                Map.of(BrowserTestConfig.CHANNEL_KEY, "file-channel",
                        BrowserTestConfig.HEADLESS_KEY, "true"));

        assertEquals("chrome", config.channel());
        assertFalse(config.headless());
    }

    @Test
    public void envWinsOverConfigFile() {
        BrowserTestConfig config = resolve(
                Map.of(),
                Map.of(BrowserTestConfig.CHANNEL_ENV, "msedge"),
                Map.of(BrowserTestConfig.CHANNEL_KEY, "chrome"));

        assertEquals("msedge", config.channel());
    }

    @Test
    public void configFileIsUsedWhenHigherLayersAreBlank() {
        BrowserTestConfig config = resolve(
                Map.of(BrowserTestConfig.CHANNEL_KEY, "  "),
                Map.of(BrowserTestConfig.CHANNEL_ENV, "\t"),
                Map.of(BrowserTestConfig.CHANNEL_KEY, " chrome "));

        assertEquals("chrome", config.channel());
    }

    @Test
    public void headlessDefaultsToTrueAndOnlyExplicitFalseDisablesIt() {
        assertTrue(resolve(Map.of(), Map.of(), Map.of()).headless());
        assertFalse(resolve(Map.of(), Map.of(),
                Map.of(BrowserTestConfig.HEADLESS_KEY, "FALSE")).headless());
        assertFalse(resolve(Map.of(),
                Map.of(BrowserTestConfig.HEADLESS_ENV, " false "), Map.of()).headless());
        assertTrue(resolve(Map.of(), Map.of(),
                Map.of(BrowserTestConfig.HEADLESS_KEY, "yes")).headless());
    }

    @Test
    public void launchOptionsReturnsNullWhenChannelIsNotConfigured() {
        assertNull(resolve(Map.of(), Map.of(), Map.of()).launchOptions());
    }

    @Test
    public void launchOptionsCarriesConfiguredChannelAndHeadless() {
        BrowserTestConfig config = resolve(
                Map.of(BrowserTestConfig.CHANNEL_KEY, "chrome",
                        BrowserTestConfig.HEADLESS_KEY, "false"),
                Map.of(), Map.of());

        BrowserType.LaunchOptions options = config.launchOptions();
        assertEquals("chrome", String.valueOf(options.channel));
        assertEquals(Boolean.FALSE, options.headless);
        assertNull(options.executablePath);
    }

    @Test
    public void fixtureSupportUsesConfiguredChannelWithoutLocalProbe() {
        System.setProperty(BrowserTestConfig.CHANNEL_KEY, "msedge");
        System.setProperty(BrowserTestConfig.HEADLESS_KEY, "false");

        BrowserType.LaunchOptions options = TestBedFixtureSupport.localBrowserOptions();

        assertEquals("msedge", String.valueOf(options.channel));
        assertEquals(Boolean.FALSE, options.headless);
        assertNull(options.executablePath);
    }
}
