package com.hsbc.cmb.hk.dbb.automation.framework.web.agent;

import com.microsoft.playwright.BrowserType;
import org.junit.After;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * WebMCP 启动开关测试：默认关闭（fail-closed），开启时只追加一次 feature flag。
 */
public class WebMcpLaunchOptionsTest {

    private final String previous = System.getProperty(WebMcpLaunchOptions.ENABLED_PROPERTY);

    @After
    public void restoreProperty() {
        if (previous == null) {
            System.clearProperty(WebMcpLaunchOptions.ENABLED_PROPERTY);
        } else {
            System.setProperty(WebMcpLaunchOptions.ENABLED_PROPERTY, previous);
        }
    }

    @Test
    public void disabledByDefaultAndWhenValueIsNotTrue() {
        System.clearProperty(WebMcpLaunchOptions.ENABLED_PROPERTY);
        BrowserType.LaunchOptions options = new BrowserType.LaunchOptions().setHeadless(true);

        if (System.getenv(WebMcpLaunchOptions.ENABLED_ENV) == null) {
            assertFalse("默认必须关闭 WebMCP", WebMcpLaunchOptions.enabled());
            assertTrue("关闭时不得注入任何启动参数",
                    WebMcpLaunchOptions.apply(options).args == null
                            || WebMcpLaunchOptions.apply(options).args.isEmpty());
        }

        System.setProperty(WebMcpLaunchOptions.ENABLED_PROPERTY, "yes");
        assertFalse("只认 true，其他取值一律不开启", WebMcpLaunchOptions.enabled());
    }

    @Test
    public void enabledFlagIsMergedIntoExistingEnableFeatures() {
        System.setProperty(WebMcpLaunchOptions.ENABLED_PROPERTY, "true");
        BrowserType.LaunchOptions options = new BrowserType.LaunchOptions().setHeadless(true)
                .setArgs(new ArrayList<>(List.of("--no-sandbox", "--enable-features=Foo")));

        List<String> args = WebMcpLaunchOptions.apply(options).args;
        assertEquals(2, args.size());
        assertEquals("--no-sandbox", args.get(0));
        assertEquals("--enable-features=Foo,WebMCP", args.get(1));
    }

    @Test
    public void featureFlagIsAddedOnceAndNeverDuplicated() {
        System.setProperty(WebMcpLaunchOptions.ENABLED_PROPERTY, "true");
        BrowserType.LaunchOptions options = new BrowserType.LaunchOptions().setHeadless(true);

        List<String> first = WebMcpLaunchOptions.apply(options).args;
        List<String> second = WebMcpLaunchOptions.apply(options).args;
        assertEquals(List.of("--enable-features=WebMCP"), first);
        assertEquals(first, second);
    }

    @Test
    public void multipleEnableFeaturesFlagsAreMergedIntoOneAndNeverOverrideWebMcp() {
        System.setProperty(WebMcpLaunchOptions.ENABLED_PROPERTY, "true");
        BrowserType.LaunchOptions options = new BrowserType.LaunchOptions().setHeadless(true)
                .setArgs(new ArrayList<>(List.of("--enable-features=Foo,Bar", "--no-sandbox",
                        "--enable-features=Baz")));

        List<String> args = WebMcpLaunchOptions.apply(options).args;
        long flags = args.stream().filter(arg -> arg.startsWith("--enable-features=")).count();
        assertEquals("多条 --enable-features 必须归并成一条", 1, flags);
        String merged = args.stream().filter(arg -> arg.startsWith("--enable-features="))
                .findFirst().orElseThrow();
        assertTrue(merged, merged.contains("Foo") && merged.contains("Bar") && merged.contains("Baz"));
        assertTrue(merged, merged.contains("WebMCP"));
        assertEquals("WebMCP 只能出现一次", 1,
                merged.toLowerCase(java.util.Locale.ROOT).split("webmcp", -1).length - 1);
    }

    @Test
    public void webMcpIsNotDuplicatedWhenAlreadyPresentInLaterEnableFeaturesFlag() {
        System.setProperty(WebMcpLaunchOptions.ENABLED_PROPERTY, "true");
        BrowserType.LaunchOptions options = new BrowserType.LaunchOptions().setHeadless(true)
                .setArgs(new ArrayList<>(List.of("--enable-features=Foo",
                        "--enable-features=webmcp,Bar")));

        List<String> args = WebMcpLaunchOptions.apply(options).args;
        assertEquals(List.of("--enable-features=Foo,WebMCP,Bar"), args);
    }

    @Test
    public void nullOptionsArePassedThrough() {
        System.setProperty(WebMcpLaunchOptions.ENABLED_PROPERTY, "true");
        assertNull(WebMcpLaunchOptions.apply(null));
    }
}
