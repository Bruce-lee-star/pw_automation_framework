package com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle;

import com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.config.PlaywrightConfigManager;
import com.microsoft.playwright.Browser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Objects;

/**
 * {@link BrowserMcpAttachLifecycle} 默认实现：配置驱动、失败降级、生命周期收口。
 *
 * <p>配置读取经 {@link PlaywrightManager#config()} 的统一入口；默认关闭，开启后每次 Browser 创建都会
 * 走一次 bind，Browser 关闭前走 unbind。绑定失败只记 WARN 并继续测试，避免把旁路控制面故障升级为
 * 用例失败。显示名留空时按 {@code threadId + configId} 生成，保证并行 Worker 不抢占同一管道名。</p>
 */
public final class BrowserMcpAttachLifecycleImpl implements BrowserMcpAttachLifecycle {

    /** 生产单例（无状态，线程安全）。 */
    public static final BrowserMcpAttachLifecycleImpl INSTANCE = new BrowserMcpAttachLifecycleImpl();

    private static final Logger LOGGER = LoggerFactory.getLogger(BrowserMcpAttachLifecycleImpl.class);
    private static final String DEFAULT_TITLE_PREFIX = "pw-browser";

    private final BrowserMcpBinder binder;
    private final PlaywrightConfigManager config;

    /** 生产构造：使用门面绑定通道与统一配置入口。 */
    public BrowserMcpAttachLifecycleImpl() {
        this(BrowserMcpAttach.BINDER, PlaywrightManager.config());
    }

    /** 可测构造：注入绑定替身与配置替身，验证时机与降级行为。 */
    BrowserMcpAttachLifecycleImpl(BrowserMcpBinder binder, PlaywrightConfigManager config) {
        this.binder = Objects.requireNonNull(binder, "binder");
        this.config = Objects.requireNonNull(config, "config");
    }

    @Override
    public void attachIfEnabled(Browser browser, String configId) {
        if (browser == null || !config.isBrowserMcpAttachEnabled()) {
            return;
        }
        try {
            String title = resolveTitle(configId);
            Browser.BindOptions options = buildOptions();
            BrowserMcpAttach.BrowserMcpBinding binding = binder.bind(browser, title, options);
            LOGGER.info("[Browser MCP] attached: title={}, endpoint={}, thread={}",
                    title, binding == null ? null : binding.endpoint(), Thread.currentThread().threadId());
        } catch (RuntimeException e) {
            LOGGER.warn("[Browser MCP] attach skipped; browser continues without MCP endpoint: {}", e.getMessage());
            LOGGER.debug("[Browser MCP] attach failure details", e);
        }
    }

    @Override
    public void detach(Browser browser) {
        if (browser == null) {
            return;
        }
        try {
            binder.unbind(browser);
        } catch (RuntimeException e) {
            LOGGER.warn("[Browser MCP] unbind failed during browser close: {}", e.getMessage());
            LOGGER.debug("[Browser MCP] unbind failure details", e);
        }
    }

    private String resolveTitle(String configId) {
        String configured = config.getBrowserMcpAttachTitle();
        if (configured != null && !configured.isBlank()) {
            return configured.trim();
        }
        String safeConfigId = configId == null || configId.isBlank()
                ? "default"
                : configId.replaceAll("[^A-Za-z0-9._-]", "-");
        return DEFAULT_TITLE_PREFIX + "-" + Thread.currentThread().threadId() + "-" + safeConfigId;
    }

    private Browser.BindOptions buildOptions() {
        String host = trimToNull(config.getBrowserMcpAttachHost());
        String portText = trimToNull(config.getBrowserMcpAttachPort());
        String workspaceDir = trimToNull(config.getBrowserMcpAttachWorkspaceDir());

        if (host == null && portText == null && workspaceDir == null) {
            return null; // 命名管道：与 BrowserMcpAttach.bind(title) 的默认语义一致
        }
        Browser.BindOptions options = new Browser.BindOptions();
        if (host != null) {
            options.setHost(host);
        }
        if (portText != null) {
            int port;
            try {
                port = Integer.parseInt(portText);
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("Invalid Browser MCP attach port: " + portText, e);
            }
            if (port < 0 || port > 65535) {
                throw new IllegalArgumentException("Browser MCP attach port out of range: " + port);
            }
            options.setPort(port);
        }
        if (workspaceDir != null) {
            options.setWorkspaceDir(workspaceDir);
        }
        return options;
    }

    private static String trimToNull(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.trim();
    }
}
