package com.hsbc.cmb.hk.dbb.automation.framework.web.agent;

import com.hsbc.cmb.hk.dbb.automation.framework.common.config.ConfigReader;
import com.microsoft.playwright.BrowserType;

import java.util.function.Function;

/**
 * 浏览器测试的启动配置（评审任务 4 / TestBedFixtureSupport 去硬编码）。
 *
 * <p>只解析「channel / headless」，按 <b>系统属性 → 环境变量 → 配置文件 → 默认值</b> 的优先级。
 * 不探测本机安装路径：channel 非空时由 Playwright 自行解析已安装浏览器；未配置 channel 时
 * {@link #launchOptions()} 返回 {@code null}，保留调用方 {@code assumeTrue(options != null)}
 * 的跳过契约。</p>
 */
final class BrowserTestConfig {

    static final String CHANNEL_KEY = "playwright.browser.channel";
    static final String CHANNEL_ENV = "PLAYWRIGHT_BROWSER_CHANNEL";
    static final String HEADLESS_KEY = "playwright.browser.headless";
    static final String HEADLESS_ENV = "PLAYWRIGHT_BROWSER_HEADLESS";

    private final String channel;
    private final boolean headless;

    private BrowserTestConfig(String channel, boolean headless) {
        this.channel = channel;
        this.headless = headless;
    }

    static BrowserTestConfig fromSystem() {
        return from(System::getProperty, System::getenv, ConfigReader::getProperty);
    }

    /** 可注入的解析入口（包级可见，供单测用 map 伪造三层配置）；纯解析，无本机探测。 */
    static BrowserTestConfig from(Function<String, String> sysProps,
                                  Function<String, String> env,
                                  Function<String, String> configFile) {
        String channel = firstNonBlank(
                sysProps.apply(CHANNEL_KEY),
                env.apply(CHANNEL_ENV),
                configFile.apply(CHANNEL_KEY));
        String headlessRaw = firstNonBlank(
                sysProps.apply(HEADLESS_KEY),
                env.apply(HEADLESS_ENV),
                configFile.apply(HEADLESS_KEY));
        boolean headless = headlessRaw == null || !"false".equalsIgnoreCase(headlessRaw.trim());
        return new BrowserTestConfig(channel == null ? null : channel.trim(), headless);
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return null;
    }

    /** 未配置 channel 时返回 {@code null}，交由用例 assume 跳过。 */
    BrowserType.LaunchOptions launchOptions() {
        if (channel == null) {
            return null;
        }
        return new BrowserType.LaunchOptions().setHeadless(headless).setChannel(channel);
    }

    String channel() {
        return channel;
    }

    boolean headless() {
        return headless;
    }
}
