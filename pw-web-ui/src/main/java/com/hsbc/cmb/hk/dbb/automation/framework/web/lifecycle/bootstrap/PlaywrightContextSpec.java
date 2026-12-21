package com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.bootstrap;

import com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.config.PlaywrightConfigManager;
import com.microsoft.playwright.Browser;
import com.microsoft.playwright.options.ColorScheme;
import com.microsoft.playwright.options.ServiceWorkerPolicy;

import java.awt.Dimension;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;

/**
 * MCP 靶场 context 的显式参数面。
 *
 * <p>这里不复制业务 {@code PlaywrightContextManager#configureDefaultContextOptions} 的
 * 副作用，而是把 MCP 需要的每个字段写死成可审查的值：不继承 storageState、不录屏、
 * 不允许下载、不挂业务监控器；只保留隔离靶场必须的 Service Worker 阻断。</p>
 *
 * <p>字段为空表示“不设置该选项”，与 Playwright 默认值保持一致；{@code mcpDefault()}
 * 明确设置 {@code serviceWorkers=BLOCK} 与 {@code acceptDownloads=false}，避免依赖
 * 不同版本的默认值。</p>
 *
 * <p><b>媒体特性</b>：{@code forcedColors} / {@code contrast} 以字符串承载（只接受
 * Playwright 1.65 支持的枚举名，非法值 fail-fast），空白即不设置。MCP 的两个 profile
 * 都保持留空，不继承业务的媒体模拟配置。</p>
 *
 * <p><b>敏感配置不继承</b>：MCP profile 一律不携带 clientCertificates / WebAuthn 凭据 / passphrase，
 * 即使业务侧已配置也不投影到靶场 Context（业务 Context 的接入见 PlaywrightContextManager）。</p>
 */
public record PlaywrightContextSpec(
        ServiceWorkerPolicy serviceWorkers,
        boolean acceptDownloads,
        String storageState,
        Path storageStatePath,
        String locale,
        String timezoneId,
        String userAgent,
        List<String> permissions,
        String proxy,
        Double deviceScaleFactor,
        Integer viewportWidth,
        Integer viewportHeight,
        Boolean hasTouch,
        Boolean isMobile,
        ColorScheme colorScheme,
        Path recordVideoDir,
        Integer recordVideoWidth,
        Integer recordVideoHeight,
        String forcedColors,
        String contrast) {

    public PlaywrightContextSpec {
        permissions = permissions == null ? null : List.copyOf(permissions);
        if ((viewportWidth == null) != (viewportHeight == null)) {
            throw new IllegalArgumentException("viewportWidth and viewportHeight must be both set or both null");
        }
        if ((recordVideoWidth == null) != (recordVideoHeight == null)) {
            throw new IllegalArgumentException("recordVideoWidth and recordVideoHeight must be both set or both null");
        }
    }

    /**
     * 兼容构造器：原有 18 参调用方（含 MCP 两个 profile）保持行为不变——新增媒体字段留空，
     * 即不设置 forcedColors / contrast，沿用 Playwright 默认语义。
     */
    public PlaywrightContextSpec(
            ServiceWorkerPolicy serviceWorkers,
            boolean acceptDownloads,
            String storageState,
            Path storageStatePath,
            String locale,
            String timezoneId,
            String userAgent,
            List<String> permissions,
            String proxy,
            Double deviceScaleFactor,
            Integer viewportWidth,
            Integer viewportHeight,
            Boolean hasTouch,
            Boolean isMobile,
            ColorScheme colorScheme,
            Path recordVideoDir,
            Integer recordVideoWidth,
            Integer recordVideoHeight) {
        this(serviceWorkers, acceptDownloads, storageState, storageStatePath, locale, timezoneId,
                userAgent, permissions, proxy, deviceScaleFactor, viewportWidth, viewportHeight,
                hasTouch, isMobile, colorScheme, recordVideoDir, recordVideoWidth, recordVideoHeight,
                null, null);
    }

    /** MCP 隔离靶场默认：阻断 Service Worker、允许受控下载、无会话、无录屏、无业务监控。 */
    public static PlaywrightContextSpec mcpDefault() {
        return new PlaywrightContextSpec(
                ServiceWorkerPolicy.BLOCK,
                true,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null);
    }

    /**
     * MCP 与业务对齐的受控 profile：只继承 locale / timezone / 屏幕与设备基础参数，
     * 仍然拒绝 storageState、录屏、代理和业务监控器；下载只允许落盘到通道自己的目录。
     */
    public static PlaywrightContextSpec mcpBusinessAligned() {
        PlaywrightConfigManager config = PlaywrightConfigManager.config();
        String locale = config == null ? null : config.getContextLocale();
        String timezone = config == null ? null : config.getContextTimezone();
        double scale = parseScale(config == null ? null : config.getDeviceScaleFactor());
        Dimension screen = config == null ? null : config.getAvailableScreenSize();
        int viewportWidth = screen == null ? 0 : (int) screen.getWidth();
        int viewportHeight = screen == null ? 0 : Math.max((int) screen.getHeight() - 100, 600);
        boolean hasTouch = config != null && config.hasTouch();
        boolean mobile = config != null && config.isMobile();
        return new PlaywrightContextSpec(
                ServiceWorkerPolicy.BLOCK,
                true,
                null,
                null,
                locale,
                timezone,
                null,
                null,
                null,
                scale,
                viewportWidth > 0 ? viewportWidth : null,
                viewportHeight > 0 ? viewportHeight : null,
                hasTouch,
                mobile,
                null,
                null,
                null,
                null);
    }

    private static double parseScale(String raw) {
        if (raw == null || raw.isBlank()) {
            return 1.0;
        }
        try {
            return Double.parseDouble(raw.trim());
        } catch (NumberFormatException e) {
            return 1.0;
        }
    }

    /** 只投影本 spec 的字段；未设置字段留给 Playwright 默认值。 */
    public Browser.NewContextOptions toOptions() {
        Browser.NewContextOptions options = new Browser.NewContextOptions()
                .setServiceWorkers(Objects.requireNonNull(serviceWorkers, "serviceWorkers"))
                .setAcceptDownloads(acceptDownloads);
        if (storageStatePath != null) {
            options.setStorageStatePath(storageStatePath);
        } else if (storageState != null && !storageState.isBlank()) {
            options.setStorageState(storageState);
        }
        if (locale != null && !locale.isBlank()) {
            options.setLocale(locale);
        }
        if (timezoneId != null && !timezoneId.isBlank()) {
            options.setTimezoneId(timezoneId);
        }
        if (userAgent != null && !userAgent.isBlank()) {
            options.setUserAgent(userAgent);
        }
        if (permissions != null) {
            options.setPermissions(permissions);
        }
        if (proxy != null && !proxy.isBlank()) {
            options.setProxy(proxy);
        }
        if (deviceScaleFactor != null) {
            options.setDeviceScaleFactor(deviceScaleFactor);
        }
        if (viewportWidth != null && viewportHeight != null) {
            options.setViewportSize(viewportWidth, viewportHeight);
        }
        if (hasTouch != null) {
            options.setHasTouch(hasTouch);
        }
        if (isMobile != null) {
            options.setIsMobile(isMobile);
        }
        if (colorScheme != null) {
            options.setColorScheme(colorScheme);
        }
        if (forcedColors != null && !forcedColors.isBlank()) {
            options.setForcedColors(PlaywrightContextManager.parseForcedColors(forcedColors));
        }
        if (contrast != null && !contrast.isBlank()) {
            options.setContrast(PlaywrightContextManager.parseContrast(contrast));
        }
        if (recordVideoDir != null) {
            options.setRecordVideoDir(recordVideoDir);
            if (recordVideoWidth != null && recordVideoHeight != null) {
                options.setRecordVideoSize(recordVideoWidth, recordVideoHeight);
            }
        }
        return options;
    }
}
