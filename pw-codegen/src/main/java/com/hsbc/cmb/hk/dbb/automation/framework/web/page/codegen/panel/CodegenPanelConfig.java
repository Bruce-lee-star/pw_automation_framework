package com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.panel;

import com.hsbc.cmb.hk.dbb.automation.framework.common.config.ConfigReader;
import com.hsbc.cmb.hk.dbb.automation.framework.common.config.ConfigRegistry;
import java.nio.file.Path;

/**
 * 面板常驻服务的运行配置（B 轨道 2.1：{@code CodegenPanelManager} 的构造入参）。
 *
 * <p>所有超时/目录均允许 {@code -D} 覆盖（金融级可运维：CI 或本地临时调参无需改代码）：
 * <ul>
 *   <li>{@code codegen.panel.profile.dir} —— 浏览器 profile 目录（默认系统临时目录下固定目录，暖 profile）；</li>
 *   <li>{@code codegen.panel.idle.timeout.minutes} —— idle 回收分钟数，{@code 0} = 常驻不回收（默认 5）。</li>
 * </ul>
 *
 * <p>浏览器二进制下载/校验归框架（面板 driver 复用框架下载目录，经 {@code PLAYWRIGHT_BROWSERS_PATH} /
 * {@code PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD=1} 环境约定），并<b>复用框架主浏览器的 channel</b>
 * （{@code playwright.browser.channel}，如 {@code chrome}/{@code msedge}）：面板直接用系统已安装浏览器，
 * 不再单独下载 Chromium，避免与框架主浏览器路径/版本不一致。channel 为空时回退 Playwright Chromium。
 */
public record CodegenPanelConfig(
        /** 面板资源目录（serveDir：HTTP 服务托管根；由 {@link PanelResource} 固定导出，跨会话稳定）。 */
        Path panelResourceDir,
        /** 面板浏览器 profile 目录（跨会话复用 = 暖 profile）。 */
        Path profileDir,
        /** idle 回收阈值（毫秒）；{@code 0} = 常驻，watchdog 不启动。默认 5 分钟。 */
        long idleTimeoutMillis,
        /** 浏览器进程启动上限（毫秒）。 */
        double launchTimeoutMs,
        /** 面板页导航上限（毫秒）。 */
        double navigateTimeoutMs,
        /** 面板可交互（命令桥就绪）等待上限（毫秒）。 */
        double readyTimeoutMs,
        /** 命令 outbox 轮询间隔（毫秒）。 */
        long commandPollIntervalMs,
        /** 命令处理线程的 NLS 语言（ThreadLocal 传递，见 {@code LanguageState}）。 */
        String nlsLang,
        /** 框架主浏览器 channel（{@code playwright.browser.channel}）；空 = 用 Playwright Chromium。 */
        String browserChannel,
        /** 框架主浏览器可执行文件路径（chrome/edge 专用配置）；空 = 用 channel / Playwright Chromium。 */
        String browserExecutablePath,
        /**
         * 生效主浏览器类型（由上层传入，可能由 TestContext 覆盖，不等于配置文件里的
         * {@code playwright.browser.type}）；firefox/webkit 时面板必须拒绝启动 CDP 面板。
         */
        String browserType) {

    /** 面板浏览器 profile 目录的系统属性覆盖项。 */
    public static final String PROFILE_DIR_PROPERTY = "codegen.panel.profile.dir";
    /** 框架主浏览器 channel 配置键（与主浏览器同源，避免面板另下 Chromium）。 */
    public static final String BROWSER_CHANNEL_KEY = ConfigRegistry.WEB_PLAYWRIGHT_BROWSER_CHANNEL.key();
    /** 框架主浏览器 Chrome 可执行文件路径配置键（channel=chrome 时生效）。 */
    public static final String BROWSER_CHROME_EXECUTABLE_PATH_KEY =
            ConfigRegistry.WEB_PLAYWRIGHT_BROWSER_CHROME_EXECUTABLE_PATH.key();
    /** 框架主浏览器 Edge 可执行文件路径配置键（channel=msedge 时生效）。 */
    public static final String BROWSER_EDGE_EXECUTABLE_PATH_KEY =
            ConfigRegistry.WEB_PLAYWRIGHT_BROWSER_EDGE_EXECUTABLE_PATH.key();
    /** 框架主浏览器类型配置键；firefox/webkit 不支持 CDP，面板必须回退 Chromium。 */
    public static final String BROWSER_TYPE_KEY = ConfigRegistry.WEB_PLAYWRIGHT_BROWSER_TYPE.key();
    /** idle 回收分钟数的系统属性；{@code 0} = 常驻不回收。 */
    public static final String IDLE_TIMEOUT_MINUTES_PROPERTY = "codegen.panel.idle.timeout.minutes";

    /** 默认 idle 回收：5 分钟（B 轨道 2.5）。 */
    public static final long DEFAULT_IDLE_TIMEOUT_MINUTES = 5;

    /** 浏览器进程启动上限：profile 被占用/驱动异常时快速失败并降级，绝不让面板无限等待。 */
    public static final double DEFAULT_LAUNCH_TIMEOUT_MS = 60_000;
    /** 面板页导航上限（本地 http，正常毫秒级；有界以防代理/驱动异常时卡满默认 30s）。 */
    public static final double DEFAULT_NAVIGATE_TIMEOUT_MS = 20_000;
    /** 面板可交互等待上限：判据是命令桥就绪（{@code window.__codegenOutbox}），不是 load 事件。 */
    public static final double DEFAULT_READY_TIMEOUT_MS = 5_000;
    /** 命令 outbox 轮询间隔：面板按钮反馈的延迟上限（本地 evaluate，开销极低）。 */
    /** 兜底轮询间隔：命令已改为面板 JS 通过 __codegenCmdWake 主动唤醒，轮询仅防绑定失效。 */
    public static final long DEFAULT_COMMAND_POLL_INTERVAL_MS = 1000;

    /** 从系统属性解析配置文件里的原始浏览器类型（仅供兼容调用方；真实生效值由上层注入）。 */
    public static String configuredBrowserType() {
        return ConfigReader.getProperty(BROWSER_TYPE_KEY);
    }

    /** 从系统属性解析全套配置（默认值 = 既有 {@code CodegenPanel} 行为，无回归）。 */
    public static CodegenPanelConfig fromSystem() {
        return fromEffectiveBrowser(configuredBrowserType());
    }

    /**
     * 以生效浏览器类型解析全套配置。
     *
     * <p>真实主浏览器由上层 {@code PlaywrightConfigManager.getBrowserType()} 结合 TestContext
     * 覆盖决定，配置文件里的 {@code playwright.browser.type} 只是默认值。面板是 Chromium/CDP
     * 专属工具，effective type 若为 firefox/webkit 必须拒绝启动，且绝不能套用 Chromium 的
     * channel / executablePath（避免把 Chrome 路径传给别的引擎）。
     *
     * @param effectiveBrowserType 上层计算出的生效浏览器类型；null 按 Chromium 家族处理
     */
    public static CodegenPanelConfig fromEffectiveBrowser(String effectiveBrowserType) {
        long idleMinutes = Long.getLong(IDLE_TIMEOUT_MINUTES_PROPERTY, DEFAULT_IDLE_TIMEOUT_MINUTES);
        long idleMillis = idleMinutes <= 0 ? 0 : idleMinutes * 60_000L;
        String browserType = effectiveBrowserType;
        boolean chromiumFamily = isChromiumFamily(browserType);
        String channel = chromiumFamily ? ConfigReader.getProperty(BROWSER_CHANNEL_KEY) : null;
        return new CodegenPanelConfig(
                null,                                   // panelResourceDir 由 PanelResource 固定解析（open 时注入）
                panelProfileDir(PROFILE_DIR_PROPERTY),
                idleMillis,
                DEFAULT_LAUNCH_TIMEOUT_MS,
                DEFAULT_NAVIGATE_TIMEOUT_MS,
                DEFAULT_READY_TIMEOUT_MS,
                DEFAULT_COMMAND_POLL_INTERVAL_MS,
                null,                                   // nlsLang 由 open 调用方注入（会话级）
                channel,
                chromiumFamily ? executablePath(channel) : null,
                browserType);
    }

    /** 面板浏览器 profile 目录：默认系统临时目录下固定目录；可用 {@code -Dcodegen.panel.profile.dir} 或
     * 环境变量 {@code CODEGEN_PANEL_PROFILE_DIR} 指定。 */
    private static Path panelProfileDir(String property) {
        String configured = ConfigReader.getProperty(property);
        Path dir = (configured == null || configured.trim().isEmpty())
                ? Path.of(System.getProperty("java.io.tmpdir"), "codegen-panel-profile")
                : Path.of(configured.trim());
        return dir.toAbsolutePath().normalize();
    }

    /** 按 channel 解析框架主浏览器的自定义可执行路径（与 PlaywrightConfigManager 同规则）。 */
    private static String executablePath(String channel) {
        if (channel == null || channel.isBlank()) {
            return null;
        }
        String c = channel.trim();
        if ("chrome".equalsIgnoreCase(c)) {
            return ConfigReader.getProperty(BROWSER_CHROME_EXECUTABLE_PATH_KEY);
        }
        if ("msedge".equalsIgnoreCase(c) || "edge".equalsIgnoreCase(c)) {
            return ConfigReader.getProperty(BROWSER_EDGE_EXECUTABLE_PATH_KEY);
        }
        return null;
    }

    /** 是否 Chromium 系（CDP 可用）；firefox/webkit 不支持 CDP，面板必须回退 Chromium。 */
    public static boolean isChromiumFamily(String browserType) {
        if (browserType == null || browserType.isBlank()) {
            return true;
        }
        String t = browserType.trim().toLowerCase(java.util.Locale.ROOT);
        return "chromium".equals(t) || "chrome".equals(t) || "edge".equals(t) || "msedge".equals(t);
    }
}
