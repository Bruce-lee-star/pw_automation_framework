package com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.bootstrap;

import com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.browser.BrowserStartupImpl;
import com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.config.PlaywrightConfigManager;
import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.Playwright;

import java.util.Locale;
import java.util.Objects;

/**
 * 浏览器启动参数的唯一投影：只读取配置并生成 Playwright 对象，不创建、不持有浏览器。
 *
 * <p>与 {@code BrowserStartupImpl#configureBrowserLaunchOptions} 的分工：后者负责
 * args / channel / executablePath，本类补齐 {@code headless / slowMo / launchTimeout}，
 * 并把配置中的 {@code chrome / edge} 归一化为 Chromium 引擎。这样 MCP 靶场与真实回归
 * 读到的是同一组启动参数，而不是各自再解析一份。</p>
 *
 * <p>本类不注册浏览器、不进入 {@code PlaywrightManager} 的浏览器注册表；浏览器生命周期
 * 仍由调用方（MCP 的 {@code RouteTestBedHarness}）独占。</p>
 */
public final class PlaywrightLaunchPlan {

    private static final String DEFAULT_ENGINE = "chromium";

    private PlaywrightLaunchPlan() {
    }

    /**
     * 一次启动所需的完整计划。
     *
     * @param browserType        实际用于 launch 的引擎
     * @param options            launch 参数
     * @param effectiveBrowserType 归一化后的引擎名（chromium / firefox / webkit）
     */
    public record Plan(BrowserType browserType, BrowserType.LaunchOptions options,
                       String effectiveBrowserType) {
        public Plan {
            Objects.requireNonNull(browserType, "browserType");
            Objects.requireNonNull(options, "options");
            Objects.requireNonNull(effectiveBrowserType, "effectiveBrowserType");
        }
    }

    /** 按框架配置解析引擎与启动参数；{@code explicit} 非空时保持原有“显式参数优先”语义。 */
    public static Plan resolve(Playwright playwright, BrowserType.LaunchOptions explicit) {
        PlaywrightConfigManager config = PlaywrightConfigManager.config();
        return resolve(playwright, explicit, config == null ? null : config.getBrowserType());
    }

    /** 测试缝合点：配置类型由调用方给出，避免测试依赖当前 JVM 的真实配置。 */
    static Plan resolve(Playwright playwright, BrowserType.LaunchOptions explicit, String configuredType) {
        Objects.requireNonNull(playwright, "playwright");
        String effective = normalizeEngine(configuredType);
        return new Plan(engineFor(playwright, effective), options(explicit), effective);
    }

    /** 兼容 MCP 现有调用点：只取启动参数，不创建浏览器。 */
    public static BrowserType.LaunchOptions resolveOptions(BrowserType.LaunchOptions explicit) {
        return options(explicit);
    }

    private static BrowserType.LaunchOptions options(BrowserType.LaunchOptions explicit) {
        PlaywrightConfigManager config = PlaywrightConfigManager.config();
        if (explicit != null) {
            //  显式参数保持优先，只补调用方未设置的默认；避免测试/桥接显式 options 丢掉超时。
            if (config != null) {
                if (explicit.headless == null) {
                    explicit.setHeadless(config.isHeadless());
                }
                if (explicit.slowMo == null) {
                    explicit.setSlowMo(config.getBrowserSlowMo());
                }
                if (explicit.timeout == null) {
                    explicit.setTimeout(config.getBrowserTimeout());
                }
            }
            return explicit;
        }
        BrowserType.LaunchOptions options = new BrowserType.LaunchOptions()
                .setHeadless(config == null || config.isHeadless());
        if (config == null) {
            return options;
        }
        // args / channel / executablePath 仍由现有生产实现投影，避免第二份解析。
        BrowserStartupImpl.INSTANCE.configureBrowserLaunchOptions(options);
        options.setSlowMo(config.getBrowserSlowMo());
        options.setTimeout(config.getBrowserTimeout());
        return options;
    }

    /** 配置中的浏览器类型归一化；unknown 直接失败，不静默回退到 Chromium。 */
    static String normalizeEngine(String configuredType) {
        if (configuredType == null || configuredType.isBlank()) {
            return DEFAULT_ENGINE;
        }
        String normalized = configuredType.trim().toLowerCase(Locale.ROOT);
        return switch (normalized) {
            case "chrome", "edge", "msedge", "chromium" -> "chromium";
            case "firefox" -> "firefox";
            case "webkit" -> "webkit";
            default -> throw new IllegalArgumentException(
                    "Unsupported browser type: " + configuredType
                            + " (expected chromium/chrome/edge/firefox/webkit)");
        };
    }

    private static BrowserType engineFor(Playwright playwright, String engine) {
        return switch (engine) {
            case "chromium" -> playwright.chromium();
            case "firefox" -> playwright.firefox();
            case "webkit" -> playwright.webkit();
            default -> throw new IllegalArgumentException("Unsupported engine: " + engine);
        };
    }
}
