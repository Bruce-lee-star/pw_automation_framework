package com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.awt.geom.AffineTransform;

import com.hsbc.cmb.hk.dbb.automation.framework.web.config.AutoBrowserProcessor;
import com.hsbc.cmb.hk.dbb.automation.framework.web.config.BrowserOverrideManager;
import com.hsbc.cmb.hk.dbb.automation.framework.web.config.WebFrameworkConfig;
import com.hsbc.cmb.hk.dbb.automation.framework.web.config.FrameworkConfigManager;
import com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.context.SecretValue;

import java.awt.*;

/**
 * Playwright 配置管理器 - 负责配置相关逻辑
 * <p>
 * 职责：
 * - 浏览器类型配置
 * - Viewport 配置
 * - 设备缩放因子配置
 * - 屏幕尺寸检测
 *
 * @apiNote <b>框架内部能力</b>：仅供 {@code framework.web.lifecycle} 包树协作者使用；业务代码不得依赖。
 */
public class PlaywrightConfigManager {

    private static final PlaywrightConfigManager INSTANCE = new PlaywrightConfigManager();

    private static final Logger logger = LoggerFactory.getLogger(PlaywrightConfigManager.class);

    /**
     * 获取配置管理器实例（提供单例模式）
     * 使用方式：PlaywrightManager.config().getXXX() 或 PlaywrightConfigManager.config().getXXX()
     */
    public static PlaywrightConfigManager config() {
        return INSTANCE;
    }
    
    /**
     * 获取逻辑屏幕分辨率（用于 viewport 和窗口大小）
     */
    public Dimension getAvailableScreenSize() {
        try {
            GraphicsConfiguration gc = GraphicsEnvironment
                    .getLocalGraphicsEnvironment()
                    .getDefaultScreenDevice()
                    .getDefaultConfiguration();

            Rectangle bounds = gc.getBounds();
            int logicalWidth = bounds.width;
            int logicalHeight = bounds.height;

            logger.debug("Using logical screen size: {}x{}", logicalWidth, logicalHeight);

            return new Dimension(logicalWidth, logicalHeight);
        } catch (Exception e) {
            logger.warn("Failed to get screen size, using default: {}", e.getMessage());
            return new Dimension(1920, 1080);
        }
    }

    /**
     * 获取系统 DPI 缩放因子
     */
    public double getSystemDpiScaleFactor() {
        try {
            GraphicsConfiguration gc = GraphicsEnvironment
                    .getLocalGraphicsEnvironment()
                    .getDefaultScreenDevice()
                    .getDefaultConfiguration();

            AffineTransform transform = gc.getDefaultTransform();
            double scaleX = transform.getScaleX();
            double scaleY = transform.getScaleY();

            // 使用水平和垂直缩放因子的平均值
            double avgScale = (scaleX + scaleY) / 2.0;

            logger.debug("System DPI scale factors: X={}, Y={}, Average: {}", scaleX, scaleY, avgScale);

            return avgScale;
        } catch (Exception e) {
            logger.warn("Failed to get system DPI scale factor, using default 1.0: {}", e.getMessage());
            return 1.0;
        }
    }

    /**
     * 获取浏览器类型
     * 优先使用测试用例级别的覆盖配置（如果存在）
     */
    public String getBrowserType() {
        //  兜底再读 tags（2026-09-26）：这是"决定浏览器类型"的最后时刻。实测 scenario 开始时
        //  TestOutcome.getTags() 仍为空（见 AutoBrowserProcessor.processAutoBrowserAnnotation 注释），
        //  若到此刻才可用而不再读一次，@firefox/@edge 覆盖就永久失效。
        AutoBrowserProcessor.processAutoBrowserAnnotation();
        // 优先级1: 检查是否有测试用例级别的浏览器覆盖
        if (BrowserOverrideManager.hasOverride()) {
            String overrideBrowser = BrowserOverrideManager.getEffectiveBrowserType();
            logger.debug("Using override browser type: {}", overrideBrowser);
            return overrideBrowser;
        }
        // 优先级2: 使用配置文件中的默认值
        return FrameworkConfigManager.getString(WebFrameworkConfig.PLAYWRIGHT_BROWSER_TYPE);
    }

    /**
     * 是否为 headless 模式
     */
    public boolean isHeadless() {
        return FrameworkConfigManager.getBoolean(WebFrameworkConfig.PLAYWRIGHT_BROWSER_HEADLESS);
    }

    /**
     * 获取浏览器慢动作延迟（毫秒）
     */
    public int getBrowserSlowMo() {
        return FrameworkConfigManager.getInt(WebFrameworkConfig.PLAYWRIGHT_BROWSER_SLOWMO);
    }

    /**
     * 获取浏览器超时（毫秒）
     */
    public int getBrowserTimeout() {
        return FrameworkConfigManager.getInt(WebFrameworkConfig.PLAYWRIGHT_BROWSER_TIMEOUT);
    }

    /** 是否在 Browser 创建后自动暴露 MCP 端点（默认 false）。 */
    public boolean isBrowserMcpAttachEnabled() {
        return FrameworkConfigManager.getBoolean(WebFrameworkConfig.PLAYWRIGHT_BROWSER_MCP_ATTACH_ENABLED);
    }

    /** Browser MCP attach 显示名；空串表示由生命周期层生成线程唯一名称。 */
    public String getBrowserMcpAttachTitle() {
        return FrameworkConfigManager.getString(WebFrameworkConfig.PLAYWRIGHT_BROWSER_MCP_ATTACH_TITLE);
    }

    /** Browser MCP attach 监听 host；空串表示命名管道。 */
    public String getBrowserMcpAttachHost() {
        return FrameworkConfigManager.getString(WebFrameworkConfig.PLAYWRIGHT_BROWSER_MCP_ATTACH_HOST);
    }

    /** Browser MCP attach 监听端口配置文本；空串表示命名管道。 */
    public String getBrowserMcpAttachPort() {
        return FrameworkConfigManager.getString(WebFrameworkConfig.PLAYWRIGHT_BROWSER_MCP_ATTACH_PORT);
    }

    /** Browser MCP attach 工作目录；空串表示 Playwright 默认。 */
    public String getBrowserMcpAttachWorkspaceDir() {
        return FrameworkConfigManager.getString(WebFrameworkConfig.PLAYWRIGHT_BROWSER_MCP_ATTACH_WORKSPACE_DIR);
    }

    /**
     * 获取下载保存超时（分钟）—— 复用既有键 {@code playwright.browser.download.timeout.minutes}（无新增配置键）。
     *
     * <p>该键原用于控制「浏览器自动保存下载文件」的任务超时上限；框架已不再自动保存下载，业务经
     * {@code Download.saveAs} 自行落盘，此 getter 保留作为历史配置键的读取入口。</p>
     */
    public int getBrowserDownloadTimeoutMinutes() {
        return FrameworkConfigManager.getInt(WebFrameworkConfig.PLAYWRIGHT_BROWSER_DOWNLOAD_TIMEOUT_MINUTES);
    }

    /**
     * 获取下载文件保存目录（业务自行 {@code Download.saveAs} 的推荐根目录）。
     *
     * <p>并发执行下的实际落盘位置为 {@code <downloadsPath>/thread-<线程序号>}
     * （见 {@code PlaywrightManager.downloadDirectoryForCurrentThread()}），每个用例结束时框架只清理
     * 本线程子目录。</p>
     */
    public String getBrowserDownloadsPath() {
        return FrameworkConfigManager.getString(WebFrameworkConfig.PLAYWRIGHT_BROWSER_DOWNLOADS_PATH);
    }

    /**
     * 获取浏览器 channel
     */
    public String getBrowserChannel() {
        return FrameworkConfigManager.getString(WebFrameworkConfig.PLAYWRIGHT_BROWSER_CHANNEL);
    }

    /**
     * 判断浏览器类型是否是 Chromium 系列
     */
    public boolean isChromiumBased(String browserType) {
        if (browserType == null) {
            return false;
        }
        return browserType.equalsIgnoreCase("chromium") ||
               browserType.equalsIgnoreCase("chrome") ||
               browserType.equalsIgnoreCase("edge");
    }

    /**
     * 是否最大化窗口
     */
    public boolean isWindowMaximize() {
        return FrameworkConfigManager.getBoolean(WebFrameworkConfig.PLAYWRIGHT_WINDOW_MAXIMIZE);
    }

    /**
     * 获取窗口最大化参数
     */
    public String getWindowMaximizeArgs() {
        return FrameworkConfigManager.getString(WebFrameworkConfig.PLAYWRIGHT_WINDOW_MAXIMIZE_ARGS);
    }

    /**
     * 是否启用触摸
     */
    public boolean hasTouch() {
        return FrameworkConfigManager.getBoolean(WebFrameworkConfig.PLAYWRIGHT_CONTEXT_HAS_TOUCH);
    }

    /**
     * 是否移动设备模式
     */
    public boolean isMobile() {
        return FrameworkConfigManager.getBoolean(WebFrameworkConfig.PLAYWRIGHT_CONTEXT_IS_MOBILE);
    }

    /**
     * 获取 Context locale
     */
    public String getContextLocale() {
        return FrameworkConfigManager.getString(WebFrameworkConfig.PLAYWRIGHT_CONTEXT_LOCALE);
    }

    /**
     * 获取 Context timezone
     */
    public String getContextTimezone() {
        return FrameworkConfigManager.getString(WebFrameworkConfig.PLAYWRIGHT_CONTEXT_TIMEZONE_ID);
    }

    /**
     * 获取 Context User-Agent
     */
    public String getContextUserAgent() {
        return FrameworkConfigManager.getString(WebFrameworkConfig.PLAYWRIGHT_CONTEXT_USER_AGENT);
    }

    /**
     * 获取 Context 权限
     */
    public String getContextPermissions() {
        return FrameworkConfigManager.getString(WebFrameworkConfig.PLAYWRIGHT_CONTEXT_PERMISSIONS);
    }

    /**
     * 获取 Context 代理服务器
     */
    public String getContextProxy() {
        return FrameworkConfigManager.getString(WebFrameworkConfig.PLAYWRIGHT_CONTEXT_PROXY);
    }

    /**
     * 获取 Context 代理启用开关
     * true=启用代理，false=禁用
     */
    public boolean getContextProxyEnabled() {
        return FrameworkConfigManager.getBoolean(WebFrameworkConfig.PLAYWRIGHT_CONTEXT_PROXY_ENABLED);
    }

    /**
     * 获取 ColorScheme
     */
    public String getColorScheme() {
        return FrameworkConfigManager.getString(WebFrameworkConfig.PLAYWRIGHT_CONTEXT_COLOR_SCHEME);
    }

    /**
     * 获取 Context 强制颜色模式（空串表示不设置，保持 Playwright 默认语义）。
     */
    public String getForcedColors() {
        return FrameworkConfigManager.getString(WebFrameworkConfig.PLAYWRIGHT_CONTEXT_FORCED_COLORS);
    }

    /**
     * 获取 Context 对比度模式（空串表示不设置，保持 Playwright 默认语义）。
     */
    public String getContrast() {
        return FrameworkConfigManager.getString(WebFrameworkConfig.PLAYWRIGHT_CONTEXT_CONTRAST);
    }

    /** WebAuthn 虚拟凭据总开关（默认 false）。 */
    public boolean isWebAuthnEnabled() {
        return FrameworkConfigManager.getBoolean(WebFrameworkConfig.PLAYWRIGHT_CONTEXT_WEBAUTHN_ENABLED);
    }

    /** WebAuthn 默认凭据的 RP ID；空串表示不生成默认凭据。 */
    public String getWebAuthnRpId() {
        return FrameworkConfigManager.getString(WebFrameworkConfig.PLAYWRIGHT_CONTEXT_WEBAUTHN_RP_ID);
    }

    /** TLS 客户端证书总开关（默认 false）。 */
    public boolean isClientCertificateEnabled() {
        return FrameworkConfigManager.getBoolean(WebFrameworkConfig.PLAYWRIGHT_CONTEXT_CLIENT_CERTIFICATE_ENABLED);
    }

    /** 客户端证书适用的精确 origin。 */
    public String getClientCertificateOrigin() {
        return FrameworkConfigManager.getString(WebFrameworkConfig.PLAYWRIGHT_CONTEXT_CLIENT_CERTIFICATE_ORIGIN);
    }

    /** 客户端 PEM 证书路径配置文本（空串表示未配置）。 */
    public String getClientCertificateCertPath() {
        return FrameworkConfigManager.getString(WebFrameworkConfig.PLAYWRIGHT_CONTEXT_CLIENT_CERTIFICATE_CERT_PATH);
    }

    /** 客户端 PEM 私钥路径配置文本（空串表示未配置）。 */
    public String getClientCertificateKeyPath() {
        return FrameworkConfigManager.getString(WebFrameworkConfig.PLAYWRIGHT_CONTEXT_CLIENT_CERTIFICATE_KEY_PATH);
    }

    /** 客户端 PFX/PKCS12 路径配置文本（空串表示未配置）。 */
    public String getClientCertificatePfxPath() {
        return FrameworkConfigManager.getString(WebFrameworkConfig.PLAYWRIGHT_CONTEXT_CLIENT_CERTIFICATE_PFX_PATH);
    }

    /**
     * 客户端私钥口令；以 {@link SecretValue} 承载，调用方须在日志/报告中只登记是否配置，不得回显明文。
     */
    public SecretValue getClientCertificatePassphrase() {
        return SecretValue.of(FrameworkConfigManager.getString(
                WebFrameworkConfig.PLAYWRIGHT_CONTEXT_CLIENT_CERTIFICATE_PASSPHRASE));
    }

    /**
     * 获取地理纬度
     */
    public String getGeolocationLatitude() {
        return FrameworkConfigManager.getString(WebFrameworkConfig.PLAYWRIGHT_CONTEXT_GEOLOCATION_LATITUDE);
    }

    /**
     * 获取地理经度
     */
    public String getGeolocationLongitude() {
        return FrameworkConfigManager.getString(WebFrameworkConfig.PLAYWRIGHT_CONTEXT_GEOLOCATION_LONGITUDE);
    }

    /**
     * 获取设备缩放因子
     */
    public String getDeviceScaleFactor() {
        return FrameworkConfigManager.getString(WebFrameworkConfig.PLAYWRIGHT_CONTEXT_DEVICE_SCALE_FACTOR);
    }

    /**
     * 是否启用录屏
     */
    public boolean isRecordVideoEnabled() {
        return FrameworkConfigManager.getBoolean(WebFrameworkConfig.PLAYWRIGHT_CONTEXT_RECORD_VIDEO_ENABLED);
    }

    /**
     * 获取录屏目录
     */
    public String getRecordVideoDir() {
        return FrameworkConfigManager.getString(WebFrameworkConfig.PLAYWRIGHT_CONTEXT_RECORD_VIDEO_DIR);
    }

    /** 是否启用 HAR 录制（默认 false）。 */
    public boolean isRecordHarEnabled() {
        return FrameworkConfigManager.getBoolean(WebFrameworkConfig.PLAYWRIGHT_CONTEXT_RECORD_HAR_ENABLED);
    }

    /** HAR 原始文件目录（报告未指导落点时的兜底）。 */
    public String getRecordHarDir() {
        return FrameworkConfigManager.getString(WebFrameworkConfig.PLAYWRIGHT_CONTEXT_RECORD_HAR_DIR);
    }

    /** HAR 内容策略文本（OMIT / EMBED / ATTACH；非法值由门面回落到 OMIT）。 */
    public String getRecordHarContent() {
        return FrameworkConfigManager.getString(WebFrameworkConfig.PLAYWRIGHT_CONTEXT_RECORD_HAR_CONTENT);
    }

    /** HAR 录制模式文本（MINIMAL / FULL；非法值由门面回落到 MINIMAL）。 */
    public String getRecordHarMode() {
        return FrameworkConfigManager.getString(WebFrameworkConfig.PLAYWRIGHT_CONTEXT_RECORD_HAR_MODE);
    }

    /** HAR 录制 URL 过滤（glob 或正则；空串表示全部）。 */
    public String getRecordHarUrlFilter() {
        return FrameworkConfigManager.getString(WebFrameworkConfig.PLAYWRIGHT_CONTEXT_RECORD_HAR_URL_FILTER);
    }

    /** HAR 目录保留天数。 */
    public int getRecordHarRetentionDays() {
        return FrameworkConfigManager.getInt(WebFrameworkConfig.PLAYWRIGHT_CONTEXT_RECORD_HAR_RETENTION_DAYS, 7);
    }

    /** HAR 目录保留文件数上限。 */
    public int getRecordHarRetentionMaxFiles() {
        return FrameworkConfigManager.getInt(WebFrameworkConfig.PLAYWRIGHT_CONTEXT_RECORD_HAR_RETENTION_MAX_FILES, 200);
    }

    /** HAR close 后等待原始文件落盘的预算（秒；独立于 trace 超时）。 */
    public int getRecordHarCloseWaitTimeoutSeconds() {
        return FrameworkConfigManager.getInt(
                WebFrameworkConfig.PLAYWRIGHT_CONTEXT_RECORD_HAR_CLOSE_WAIT_TIMEOUT_SECONDS, 10);
    }

    /**
     * 是否启用 Trace
     */
    public boolean isTraceEnabled() {
        return FrameworkConfigManager.getBoolean(WebFrameworkConfig.PLAYWRIGHT_CONTEXT_TRACE_ENABLED);
    }

    /**
     * Trace 时是否截图
     */
    public boolean isTraceScreenshots() {
        return FrameworkConfigManager.getBoolean(WebFrameworkConfig.PLAYWRIGHT_CONTEXT_TRACE_SCREENSHOTS);
    }

    /**
     * Trace 时是否快照
     */
    public boolean isTraceSnapshots() {
        return FrameworkConfigManager.getBoolean(WebFrameworkConfig.PLAYWRIGHT_CONTEXT_TRACE_SNAPSHOTS);
    }

    /**
     * Trace 时是否记录源码
     */
    public boolean isTraceSources() {
        return FrameworkConfigManager.getBoolean(WebFrameworkConfig.PLAYWRIGHT_CONTEXT_TRACE_SOURCES);
    }

    /** Trace 时是否记录每次操作的 ARIA 快照（Playwright 1.63+）。 */
    public boolean isTraceAriaSnapshots() {
        return FrameworkConfigManager.getBoolean(WebFrameworkConfig.PLAYWRIGHT_CONTEXT_TRACE_ARIA_SNAPSHOTS);
    }

    /** Trace 时是否记录每次操作的整页截图（Playwright 1.63+）。 */
    public boolean isTraceScreenSnapshots() {
        return FrameworkConfigManager.getBoolean(WebFrameworkConfig.PLAYWRIGHT_CONTEXT_TRACE_SCREEN_SNAPSHOTS);
    }

    /**
     * 获取页面超时（毫秒）
     */
    public int getPageTimeout() {
        return FrameworkConfigManager.getInt(WebFrameworkConfig.PLAYWRIGHT_PAGE_TIMEOUT);
    }

    /**
     * 获取页面导航超时（毫秒）
     */
    public int getNavigationTimeout() {
        return FrameworkConfigManager.getInt(WebFrameworkConfig.PLAYWRIGHT_PAGE_NAVIGATION_TIMEOUT);
    }



    /**
     * 是否全页截图
     */
    public boolean isFullPageScreenshot() {
        return FrameworkConfigManager.getBoolean(WebFrameworkConfig.PLAYWRIGHT_SCREENSHOT_FULLPAGE);
    }

    /**
     * 获取项目名称
     */
    public String getProjectName() {
        return FrameworkConfigManager.getString(WebFrameworkConfig.FRAMEWORK_PROJECT_NAME);
    }

    // ==================== 浏览器启动参数和路径 ====================

    /**
     * 硬编码的反后台节流 flags，防止 IDEA 断点 Suspend All 时 Chrome 冻结页面
     * 这些 flags 对所有 Chromium 系浏览器（Chrome/Edge/Chromium）强制生效，不受配置文件控制
     */
    private static final String HARD_CODED_THROTTLING_ARGS =
        "--disable-background-timer-throttling,--disable-backgrounding-occluded-windows," +
        "--disable-renderer-backgrounding,--disable-features=CalculateNativeWinOcclusion";

    /**
     * 获取浏览器启动参数
     * 根据浏览器类型和 channel 返回对应的启动参数
     * Chromium 系浏览器会自动追加硬编码的反节流 flags
     */
    public String getBrowserArgs() {
        String browserType = getBrowserType();
        String channel = getBrowserChannel();

        String configArgs;
        switch (browserType.toLowerCase()) {
            case "firefox":
                return FrameworkConfigManager.getString(WebFrameworkConfig.PLAYWRIGHT_BROWSER_FIREFOX_ARGS);
            case "webkit":
                return FrameworkConfigManager.getString(WebFrameworkConfig.PLAYWRIGHT_BROWSER_WEBKIT_ARGS);
            case "chromium":
            case "chrome":
            case "edge":
                if ("msedge".equalsIgnoreCase(channel) || "edge".equalsIgnoreCase(channel)) {
                    configArgs = FrameworkConfigManager.getString(WebFrameworkConfig.PLAYWRIGHT_BROWSER_EDGE_ARGS);
                } else  {if ("chrome".equalsIgnoreCase(channel)) {
                    configArgs = FrameworkConfigManager.getString(WebFrameworkConfig.PLAYWRIGHT_BROWSER_CHROME_ARGS);
                } else {
                    configArgs = FrameworkConfigManager.getString(WebFrameworkConfig.PLAYWRIGHT_BROWSER_CHROMIUM_ARGS);
                }} 
                // 硬编码追加反节流 flags，确保配置文件无法遗漏
                return mergeArgs(configArgs, HARD_CODED_THROTTLING_ARGS);
            default:
                return "";
        }
    }

    /**
     * 合并两组逗号分隔的 args，去重
     */
    private String mergeArgs(String base, String append) {
        if (base == null || base.trim().isEmpty()) {
            return append;
        }
        if (append == null || append.trim().isEmpty()) {
            return base;
        }
        String trimmedBase = base.trim();
        // 去除末尾逗号
        if (trimmedBase.endsWith(",")) {
            trimmedBase = trimmedBase.substring(0, trimmedBase.length() - 1);
        }
        return trimmedBase + "," + append;
    }

    /**
     * 获取浏览器可执行文件路径
     * 根据浏览器类型和 channel 返回对应的可执行文件路径
     * 注意：Firefox 和 WebKit 必须使用 Playwright 编译的版本，不支持 executablePath
     */
    public String getBrowserExecutablePath() {
        String browserType = getBrowserType();
        String channel = getBrowserChannel();

        switch (browserType.toLowerCase()) {
            case "firefox":
            case "webkit":
                return null;
            case "chromium":
                if ("msedge".equalsIgnoreCase(channel) || "edge".equalsIgnoreCase(channel)) {
                    return FrameworkConfigManager.getString(WebFrameworkConfig.PLAYWRIGHT_BROWSER_EDGE_EXECUTABLE_PATH);
                } else  {if ("chrome".equalsIgnoreCase(channel)) {
                    return FrameworkConfigManager.getString(WebFrameworkConfig.PLAYWRIGHT_BROWSER_CHROME_EXECUTABLE_PATH);
                } else {
                    return null;
                }} 
            default:
                return null;
        }
    }

    /**
     * 获取页面加载状态
     */
    public String getPageLoadState() {
        return FrameworkConfigManager.getString(WebFrameworkConfig.PLAYWRIGHT_PAGE_LOAD_STATE);
    }

    // ==================== Axe-core 配置 ====================

    /**
     * 是否启用 axe-core 扫描
     */
    public boolean isAxeScanEnabled() {
        return FrameworkConfigManager.getBoolean(WebFrameworkConfig.AXE_SCAN_ENABLED);
    }

    /**
     * 获取 axe-core WCAG 标签
     */
    public String getAxeScanTags() {
        return FrameworkConfigManager.getString(WebFrameworkConfig.AXE_SCAN_TAGS);
    }

    /**
     * 获取 axe-core 报告输出目录
     */
    public String getAxeScanOutputDir() {
        return FrameworkConfigManager.getString(WebFrameworkConfig.AXE_SCAN_OUTPUT_DIR);
    }

    // ==================== 元素操作配置 ====================

    /**
     * 获取元素操作后延迟时间（毫秒）
     */
    public int getElementActionPostDelay() {
        return FrameworkConfigManager.getInt(WebFrameworkConfig.PLAYWRIGHT_ELEMENT_ACTION_POST_DELAY);
    }

    /**
     * 是否收集详细诊断信息
     */
    public boolean isElementDetailedDiagnostics() {
        return FrameworkConfigManager.getBoolean(WebFrameworkConfig.PLAYWRIGHT_ELEMENT_DIAGNOSTICS_DETAILED);
    }

    /**
     * 获取元素等待/操作超时时间（毫秒）
     */
    public int getElementCheckTimeout() {
        return FrameworkConfigManager.getInt(WebFrameworkConfig.PLAYWRIGHT_ELEMENT_WAIT_TIMEOUT);
    }

    // ==================== Timeout/Polling Config ====================

    /**
     * 获取轮询间隔时间（毫秒）
     */
    public int getPollingInterval() {
        return FrameworkConfigManager.getInt(WebFrameworkConfig.PLAYWRIGHT_POLLING_INTERVAL);
    }

    /**
     * 获取页面稳定化等待超时（毫秒）
     */
    public int getStabilizeTimeout() {
        return FrameworkConfigManager.getInt(WebFrameworkConfig.PLAYWRIGHT_STABILIZE_WAIT_TIMEOUT);
    }

    /**
     * 获取截图等待超时（毫秒）
     */
    public int getScreenshotTimeout() {
        return FrameworkConfigManager.getInt(WebFrameworkConfig.PLAYWRIGHT_SCREENSHOT_WAIT_TIMEOUT);
    }

    /**
     * 全页截图允许的最大滚动高度（像素）。<=0 表示不限制。
     */
    public int getFullPageMaxHeight() {
        return FrameworkConfigManager.getInt(WebFrameworkConfig.PLAYWRIGHT_SCREENSHOT_FULLPAGE_MAX_HEIGHT);
    }
}
