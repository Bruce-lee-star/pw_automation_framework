package com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.bootstrap;
import com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.PlaywrightManager;
import com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.config.ProxyConfigResolver;

import com.hsbc.cmb.hk.dbb.automation.framework.core.time.FrameworkClock;
import com.hsbc.cmb.hk.dbb.automation.framework.web.config.WebFrameworkConfig;
import com.hsbc.cmb.hk.dbb.automation.framework.web.config.FrameworkConfigManager;
import com.hsbc.cmb.hk.dbb.automation.framework.web.exceptions.InitializationException;
import com.microsoft.playwright.Playwright;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import java.util.concurrent.TimeUnit;

/**
 * Playwright 初始化器 - 负责初始化相关逻辑
 * <p>
 * 职责：
 * - Playwright 实例初始化
 * - 浏览器安装和下载
 * - 临时目录清理
 * - Playwright 路径配置
 */
public class PlaywrightInitializer {
    
    private static final Logger logger = LoggerFactory.getLogger(PlaywrightInitializer.class);
    
    // Playwright 浏览器缓存路径（项目根目录下的 .playwright 目录）
    private static final String DEFAULT_PLAYWRIGHT_BROWSER_PATH = ".playwright/browsers";
    private static final String DEFAULT_PLAYWRIGHT_DRIVER_PATH = ".playwright/driver";
    static final String DEFAULT_PLAYWRIGHT_TEMP_PATH = ".playwright/temp";

    /** 驱动隐式安装开关：置 1 后 {@code Playwright.create()} 不再同步执行 {@code cli.js install}。 */
    private static final String SKIP_BROWSER_DOWNLOAD_ENV = "PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD";

    /**
     * 只清理超过该年龄的驱动临时目录：同一 JVM 内可能已有其它测试先创建了 Playwright，
     * 静态初始化若把刚解压的 {@code package/cli.js} 一并删掉，后续 create 会直接 pipe closed。
     */
    private static final long STALE_DRIVER_TEMP_AGE_MS = 5L * 60L * 1000L;
    
    // 下载进程列表
    private static final List<Process> downloadProcesses = new ArrayList<>();
    
    /**
     *  修复问题2：创建目录并显式限制为仅所有者可读写执行（等效 Unix 0700）。
     * Files.createDirectories 依赖进程 umask，在共享/CI 环境下可能创建出 0755/0775，
     * 而 Playwright 缓存/临时目录可能含浏览器二进制或 Firefox profile（含 cookie），权限过宽有泄露风险。
     * 优先用 POSIX 精确权限；非 POSIX 系统回退到 ownerOnly 的 setReadable/Writable/Executable。
     */
    private static void createRestrictedDir(Path dir) throws IOException {
        Files.createDirectories(dir);
        try {
            Set<PosixFilePermission> perms = EnumSet.of(
                    PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE,
                    PosixFilePermission.OWNER_EXECUTE);
            Files.setPosixFilePermissions(dir, perms);
        } catch (UnsupportedOperationException | IOException e) {
            // 非 POSIX（如 Windows）：依赖 ACL，退化为仅所有者可读写执行
            File f = dir.toFile();
            f.setReadable(true, true);
            f.setWritable(true, true);
            f.setExecutable(true, true);
        }
    }

    /**
     * 初始化 Playwright 路径配置
     */
    public static void initializePlaywrightPaths() {
        String browserPath = FrameworkConfigManager.getString(WebFrameworkConfig.PLAYWRIGHT_BROWSERS_PATH);
        if (browserPath == null || browserPath.trim().isEmpty()) {
            browserPath = DEFAULT_PLAYWRIGHT_BROWSER_PATH;
        }
        System.setProperty("PLAYWRIGHT_BROWSERS_PATH", browserPath);
        logger.debug("[static init], PLAYWRIGHT_BROWSERS_PATH set to: {}", browserPath);

        String driverTmp = FrameworkConfigManager.getString(WebFrameworkConfig.PLAYWRIGHT_DRIVER_TMPDIR);
        if (driverTmp == null || driverTmp.trim().isEmpty()) {
            driverTmp = DEFAULT_PLAYWRIGHT_DRIVER_PATH;
        }
        System.setProperty("playwright.driver.tmpdir", driverTmp);
        logger.debug("[static init], playwright.driver.tmpdir set to: {}", driverTmp);

        Path cachePath = null;
        try {
            cachePath = Paths.get(browserPath).toAbsolutePath();
            if (!Files.exists(cachePath)) {
                createRestrictedDir(cachePath);
            }

            cachePath = Paths.get(driverTmp).toAbsolutePath();
            if (!Files.exists(cachePath)) {
                createRestrictedDir(cachePath);
            }

            // 创建浏览器临时目录（Firefox profile 等临时文件）
            Path tempPath = Paths.get(DEFAULT_PLAYWRIGHT_TEMP_PATH).toAbsolutePath();
            if (!Files.exists(tempPath)) {
                createRestrictedDir(tempPath);
            }

        } catch (Exception e) {
            throw new InitializationException("init playwright cache directory failed! cachePath is : " + cachePath, e);
        }
    }

    /**
     * 构造「不触发浏览器隐式安装」的 Playwright 创建选项。
     *
     * <p>Java 侧 {@code PlaywrightImpl.createImpl} 固定以 {@code installBrowsers=true} 初始化驱动，
     * 因此每个 JVM 首次创建实例都会同步跑一次 {@code cli.js install}：校验本地浏览器、缺失则从
     * {@code cdn.playwright.dev} 下载、并清理版本不匹配的缓存。这与框架口径冲突 —— 浏览器安装归
     * {@link #ensureBrowsersInstalled()} 统一管理，channel 场景直接用本机 Chrome/Edge，本不需要联网；
     * 无外网环境下该步骤会卡满 10 分钟才判定失败，最终 {@code Playwright.create()} 抛
     * {@code Failed to create driver}。</p>
     *
     * <p>故所有创建 {@link Playwright} 的入口都应经由此方法，而不是裸调 {@code Playwright.create()}。</p>
     *
     * @param env 调用方已有的驱动环境变量；{@code null} 表示无额外变量
     * @return 带 {@code PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD=1} 的创建选项
     */
    public static Playwright.CreateOptions createOptionsWithoutBrowserInstall(Map<String, String> env) {
        Map<String, String> merged = new HashMap<>();
        if (env != null) {
            merged.putAll(env);
        }
        merged.put(SKIP_BROWSER_DOWNLOAD_ENV, "1");
        Playwright.CreateOptions options = new Playwright.CreateOptions();
        options.setEnv(merged);
        return options;
    }

    /**
     * 创建不触发隐式浏览器安装的 {@link Playwright} 实例（驱动仍从 jar 内解压，只是不联网装浏览器）。
     */
    public static Playwright createPlaywrightWithoutBrowserInstall() {
        return Playwright.create(createOptionsWithoutBrowserInstall(null));
    }

    /**
     * 清理旧的 playwright 临时目录
     */
    public static void cleanupPlaywrightTempDirs() {
        // 清理项目目录中的临时目录
        cleanupPlaywrightTempDirs(DEFAULT_PLAYWRIGHT_BROWSER_PATH);
        cleanupPlaywrightTempDirs(DEFAULT_PLAYWRIGHT_DRIVER_PATH);
        cleanupPlaywrightTempDirs(DEFAULT_PLAYWRIGHT_TEMP_PATH);

        // 清理系统临时目录中的 playwright 临时目录
        cleanupPlaywrightTempDirs(System.getProperty("java.io.tmpdir"));
    }

    private static void cleanupPlaywrightTempDirs(String tempDir) {
        try {
            Path tempPath = Paths.get(tempDir);
            logger.debug("[Static Init] Starting cleanup of old playwright temp directories in projector system temp directories: {}", tempPath);

            // 查找所有 playwright-java-* 目录
            List<Path> playwrightTempDirs = new ArrayList<>();
            try (Stream<Path> stream = Files.list(tempPath)) {
                stream.filter(path -> {
                            String fileName = path.getFileName().toString();
                            return fileName.startsWith("playwright")
                                    && Files.isDirectory(path)
                                    && isStaleDriverTemp(path);
                        })
                        .forEach(playwrightTempDirs::add);
            }

            if (playwrightTempDirs.isEmpty()) {
                logger.debug("[Static Init] Found 0 playwright-java temp directories in project");
                return;
            }

            logger.debug("[Static Init] Found {} playwright-java temp directories in project", playwrightTempDirs.size());

            int cleanedCount = 0;
            int failedCount = 0;
            long totalSize = 0;
            for (Path dir : playwrightTempDirs) {
                try {
                    long size = calculateDirectorySize(dir);
                    totalSize += size;

                    deleteDirectoryRecursively(dir);
                    cleanedCount++;
                } catch (Exception e) {
                    failedCount++;
                    logger.debug("Failed to cleanup playwright temp dir: {} - {}", dir.getFileName(), e.getMessage());
                }
            }

            // 只在有成功清理的目录时才输出详细信息
            if (cleanedCount > 0) {
                long sizeMB = totalSize / (1024 * 1024);
                logger.debug("[Static Init] Project cleanup completed: {} directories removed ({} failed), total {} MB freed",
                        cleanedCount, failedCount, sizeMB);
            } else  {if (failedCount > 0) {
                logger.debug("[Static Init] All project directories locked or inaccessible ({} failed), skipping cleanup", failedCount);
            }} 

        } catch (Exception e) {
            logger.warn("[Static Init] Failed to cleanup playwright temp directories in project: {}", e.getMessage());
        }
    }

    private static boolean isStaleDriverTemp(Path path) {
        try {
            long lastModified = Files.getLastModifiedTime(path).toMillis();
            return lastModified < FrameworkClock.currentTimeMillis() - STALE_DRIVER_TEMP_AGE_MS;
        } catch (IOException e) {
            logger.debug("Failed to read driver temp mtime, skip cleanup: {} - {}", path.getFileName(), e.getMessage());
            return false;
        }
    }

    /**
     * 递归删除目录（增强版：处理文件锁定问题）
     */
    private static void deleteDirectoryRecursively(Path path) throws IOException {
        if (!Files.exists(path)) {
            return;
        }

        if (Files.isDirectory(path)) {
            try (Stream<Path> stream = Files.list(path)) {
                stream.forEach(child -> {
                    try {
                        deleteDirectoryRecursively(child);
                    } catch (IOException e) {
                        // 只记录简短信息，避免堆栈追踪造成日志噪音
                        String errorMsg = e.getMessage();
                        if (errorMsg != null && errorMsg.contains("AccessDeniedException")) {
                            // 对于文件锁定问题，使用DEBUG级别而不是WARN
                            logger.debug("File locked, skipping deletion: {}", child.getFileName());
                        } else {
                            logger.warn("Failed to delete child path: {} - {}", child.getFileName(), errorMsg);
                        }
                    }
                });
            }
        }

        // 尝试删除文件或空目录，忽略失败
        try {
            Files.deleteIfExists(path);
        } catch (AccessDeniedException e) {
            // 文件被锁定，这是预期行为（例如node.exe仍在运行）
            logger.debug("File locked, cannot delete: {}", path.getFileName());
        } catch (IOException e) {
            logger.debug("Failed to delete path: {} - {}", path.getFileName(), e.getMessage());
        }
    }

    /**
     * 计算目录大小
     */
    private static long calculateDirectorySize(Path path) throws IOException {
        if (!Files.exists(path)) {
            return 0;
        }

        if (Files.isRegularFile(path)) {
            return Files.size(path);
        }

        long size = 0;
        try (Stream<Path> stream = Files.walk(path)) {
            size = stream
                    .filter(Files::isRegularFile)
                    .mapToLong(p -> {
                        try {
                            return Files.size(p);
                        } catch (IOException e) {
                            return 0;
                        }
                    })
                    .sum();
        }

        return size;
    }

    /**
     * 确保浏览器已安装。
     * <p>根据 browserType + channel 判断：
     * <ul>
     *   <li>channel 场景（chrome/msedge）→ 使用系统本地浏览器，跳过下载</li>
     *   <li>纯浏览器类型（chromium/firefox/webkit）→ 检查缓存，必要时下载</li>
     * </ul>
     */
    public static boolean ensureBrowsersInstalled() {
        try {
            String browserType = PlaywrightManager.config().getBrowserType();
            String channel = PlaywrightManager.config().getBrowserChannel();

            String configuredPath = FrameworkConfigManager.getString(WebFrameworkConfig.PLAYWRIGHT_BROWSERS_PATH);
            if (configuredPath == null || configuredPath.trim().isEmpty()) {
                configuredPath = DEFAULT_PLAYWRIGHT_BROWSER_PATH;
            }
            Path cachePath = Paths.get(configuredPath).toAbsolutePath();

            // 视频录制依赖 Playwright 自带 ffmpeg（即便走系统浏览器 channel 也需此二进制）
            boolean videoEnabled = FrameworkConfigManager.getBoolean(
                    WebFrameworkConfig.PLAYWRIGHT_CONTEXT_RECORD_VIDEO_ENABLED);

            // channel 场景仅对 chromium 有效：使用系统本地 Chrome/Edge
            if (isChannelBased(channel) && "chromium".equalsIgnoreCase(browserType)) {
                logger.debug("[Static Init] Channel={} configured for chromium, using system browser (no browser download needed)",
                        channel);
                // 系统浏览器不下载，但录视频仍需 Playwright ffmpeg
                if (videoEnabled) {
                    ensureFfmpegInstalled(cachePath);
                }
                return false;
            }

            boolean browsersInstalled = checkBrowsersInstalled(cachePath);
            if (!browsersInstalled) {
                logger.debug("[Static Init] {} browser not found in cache, downloading...", browserType);
                installBrowsers(cachePath);   // 内含 ffmpeg
                // 下载后验证二进制文件确实存在且可执行
                if (!checkBrowsersInstalled(cachePath)) {
                    logger.warn("[Static Init] Browser download completed but verification failed for {} at {}", browserType, cachePath);
                    return false;
                }
                logger.debug("[Static Init] Browser {} downloaded and verified successfully", browserType);
                if (videoEnabled) {
                    ensureFfmpegInstalled(cachePath);
                }
                return true;
            } else {
                logger.debug("[Static Init] Playwright {} browser already installed in: {}", browserType, cachePath);
                // 浏览器在，但 ffmpeg 可能缺失（旧缓存 / channel 历史），视频开启时补校验
                if (videoEnabled) {
                    ensureFfmpegInstalled(cachePath);
                }
                return false;
            }
        } catch (Exception e) {
            logger.warn("[Static Init] Failed to check browsers installation", e);
            return false;
        }
    }

    /**
     * 检查浏览器是否已安装。
     * <p>根据 browserType + channel 综合判断缓存目录中是否有对应的浏览器：
     * <ul>
     *   <li>纯 chromium → 匹配 chromium-* / ms-playwright-chromium-*</li>
     *   <li>chromium + channel=chrome → 匹配 chrome-* / ms-playwright-chrome-*（本地 Chrome 不在此处管理，直接返回 true）</li>
     *   <li>chromium + channel=msedge → 匹配 msedge-* / ms-playwright-msedge-*（本地 Edge 不在此处管理，直接返回 true）</li>
     *   <li>firefox → 匹配 firefox-*</li>
     *   <li>webkit → 匹配 webkit-*</li>
     * </ul>
     */
    private static boolean checkBrowsersInstalled(Path cachePath) {
        try {
            String browserType = PlaywrightManager.config().getBrowserType();
            String channel = PlaywrightManager.config().getBrowserChannel();

            // channel 仅对 chromium 有效，使用系统本地浏览器
            if (isChannelBased(channel) && "chromium".equalsIgnoreCase(browserType)) {
                logger.debug("[Static Init] Channel={} configured for chromium, using system browser (not managed by Playwright cache)", channel);
                return true;
            }

            logger.debug("[Static Init] Checking if {} browser is installed...", browserType);

            if (!Files.exists(cachePath)) {
                logger.debug("[Static Init] Cache path does not exist: {}", cachePath);
                return false;
            }

            // 根据 browserType 构建匹配关键词列表
            List<String> matchKeywords = buildBrowserMatchKeywords(browserType);

            boolean browserInstalled = false;
            try (Stream<Path> stream = Files.list(cachePath)) {
                browserInstalled = stream
                        .filter(Files::isDirectory)
                        .anyMatch(p -> {
                            String dirName = p.getFileName().toString();
                            boolean isMatch = matchKeywords.stream()
                                    .anyMatch(keyword -> dirName.contains(keyword));
                            logger.debug("[Static Init] Checking directory: {} -> match: {}", dirName, isMatch);
                            return isMatch;
                        });
            }

            logger.debug("[Static Init] Browser {} installed: {}", browserType, browserInstalled);
            return browserInstalled;
        } catch (Exception e) {
            logger.warn("[Static Init] Failed to check browsers installation", e);
            return false;
        }
    }

    /**
     * channel 场景（chrome / msedge / chrome-beta 等）使用系统本地浏览器，
     * 不依赖 Playwright 缓存目录，直接返回已安装。
     */
    private static boolean isChannelBased(String channel) {
        return channel != null && !channel.trim().isEmpty();
    }

    /**
     * 根据 browserType + channel 构建浏览器缓存目录匹配关键词。
     * <p>Playwright 缓存目录典型命名：
     * <ul>
     *   <li>chromium → chromium-1150 / ms-playwright-chromium-1150</li>
     *   <li>chrome → chrome-126 / ms-playwright-chrome-126（CLI install chrome）</li>
     *   <li>msedge → msedge-126 / ms-playwright-msedge-126（CLI install msedge）</li>
     *   <li>firefox → firefox-1450 / ms-playwright-firefox-1450</li>
     *   <li>webkit → webkit-2100 / ms-playwright-webkit-2100</li>
     * </ul>
     */
    private static List<String> buildBrowserMatchKeywords(String browserType) {
        List<String> keywords = new ArrayList<>();
        String bt = browserType.trim().toLowerCase();
        keywords.add("ms-playwright-" + bt + "-");
        keywords.add(bt + "-");
        keywords.add(bt);
        return keywords;
    }

    /**
     * 下载 Playwright 浏览器到指定路径（同时附带 ffmpeg，供视频录制使用）。
     * <p>实际安装逻辑委托给 {@link #runPlaywrightCliInstall(Path, String...)}。
     */
    private static void installBrowsers(Path cachePath) {
        String browserType = PlaywrightManager.config().getBrowserType();
        logger.debug("[Static Init] Downloading Playwright {} browser (with ffmpeg) to: {}", browserType, cachePath);
        runPlaywrightCliInstall(cachePath, browserType, "ffmpeg");
    }

    /**
     * 确保视频录制所需的 Playwright ffmpeg 已安装。
     * <p>channel 模式（系统浏览器）下 {@link #ensureBrowsersInstalled()} 会跳过整个浏览器包下载，
     * 但 ffmpeg 仍由 Playwright 缓存目录提供，故需单独补装，否则录视频时报
     * {@code Executable doesn't exist at .../ffmpeg-XXXX/ffmpeg-win64.exe}。</p>
     */
    private static void ensureFfmpegInstalled(Path cachePath) {
        if (isFfmpegInstalled(cachePath)) {
            logger.debug("[Static Init] ffmpeg already installed in: {}", cachePath);
            return;
        }
        logger.debug("[Static Init] ffmpeg not found (required for video recording), downloading to: {}", cachePath);
        int exit = runPlaywrightCliInstall(cachePath, "ffmpeg");
        if (exit == 0 && isFfmpegInstalled(cachePath)) {
            logger.debug("[Static Init] ffmpeg installed and verified successfully");
        } else {
            logger.warn("[Static Init] ffmpeg installation/verification failed at {}. Video recording will fail with "
                            + "'Executable doesn't exist'. Pre-install once via: "
                            + "mvn exec:java -Dexec.mainClass=com.microsoft.playwright.CLI -Dexec.args=\"install ffmpeg\"",
                    cachePath);
        }
    }

    /**
     * 检查 Playwright 自带 ffmpeg 是否已安装（视频录制依赖）。
     * <p>目录命名形如 {@code ffmpeg-1011}，二进制随平台不同：
     * Windows → {@code ffmpeg-win64.exe}；Linux → {@code ffmpeg-linux}；macOS → {@code ffmpeg-macos}。</p>
     */
    private static boolean isFfmpegInstalled(Path cachePath) {
        if (!Files.exists(cachePath)) {
            return false;
        }
        String os = System.getProperty("os.name", "").toLowerCase();
        String exeName = os.contains("win") ? "ffmpeg-win64.exe"
                : os.contains("mac") ? "ffmpeg-macos"
                : "ffmpeg-linux";
        try (Stream<Path> stream = Files.list(cachePath)) {
            return stream
                    .filter(Files::isDirectory)
                    .filter(p -> p.getFileName().toString().startsWith("ffmpeg-"))
                    .anyMatch(p -> Files.exists(p.resolve(exeName)));
        } catch (IOException e) {
            logger.warn("[Static Init] Failed to check ffmpeg installation", e);
            return false;
        }
    }

    /**
     * 启动 Playwright CLI 安装指定目标（浏览器类型 / ffmpeg 等），返回退出码。
     * <p>统一处理：Node.js 临时目录、PLAYWRIGHT_BROWSERS_PATH、下载代理注入、有界等待与进程清理。
     *
     * @param cachePath 浏览器缓存目录（绝对路径）
     * @param targets   install 目标，例如 {@code "chromium", "ffmpeg"} 或 {@code "ffmpeg"}
     * @return CLI 退出码；超时 / 异常返回 -1
     */
    private static int runPlaywrightCliInstall(Path cachePath, String... targets) {
        try {
            List<String> cmd = new ArrayList<>();
            cmd.add("java");
            cmd.add("-cp");
            cmd.add(System.getProperty("java.class.path"));
            cmd.add("com.microsoft.playwright.CLI");
            cmd.add("install");
            for (String t : targets) {
                cmd.add(t);
            }

            ProcessBuilder pb = new ProcessBuilder(cmd);
            Map<String, String> env = pb.environment();
            env.put("PLAYWRIGHT_BROWSERS_PATH", cachePath.toString());
            env.put("PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD", "0");

            // ── 1. 设置 Node.js 临时目录到工程 .playwright/driver（跨平台）──
            Path driverTmpPath = Paths.get(DEFAULT_PLAYWRIGHT_DRIVER_PATH).toAbsolutePath();
            try {
                if (!Files.exists(driverTmpPath)) {
                    createRestrictedDir(driverTmpPath);
                }
            } catch (IOException e) {
                logger.warn("[Static Init] Failed to create driver tmp dir: {}", driverTmpPath);
            }
            String os = System.getProperty("os.name", "").toLowerCase();
            if (os.contains("win")) {
                env.put("TMP", driverTmpPath.toString());
                env.put("TEMP", driverTmpPath.toString());
            } else {
                env.put("TMPDIR", driverTmpPath.toString());
            }
            logger.debug("[Static Init] Node.js temp directory set to: {}", driverTmpPath);

            // ── 2. 注入代理 HTTP_PROXY / HTTPS_PROXY（含 URL 编码的认证信息）──
            injectDownloadProxy(env);

            pb.redirectErrorStream(true);
            pb.redirectOutput(ProcessBuilder.Redirect.INHERIT);

            logger.debug("[Static Init] Starting Playwright CLI install {} -> {}",
                    List.of(targets), cachePath);
            Process process = pb.start();

            // 跟踪下载进程,以便在 JVM 退出时终止
            synchronized (downloadProcesses) {
                downloadProcesses.add(process);
            }

            try {
                int exitCode = waitForDownloadProcess(process, String.join(",", targets));
                if (exitCode == 0) {
                    logger.debug("[Static Init] Playwright install {} succeeded", List.of(targets));
                } else {
                    logger.warn("[Static Init] Playwright install {} failed with exit code: {}", List.of(targets), exitCode);
                }
                return exitCode;
            } finally {
                if (process.isAlive()) {
                    process.destroyForcibly();
                }
                synchronized (downloadProcesses) {
                    downloadProcesses.remove(process);
                }
            }
        } catch (Exception e) {
            logger.warn("[Static Init] Failed to run Playwright CLI install " + List.of(targets), e);
            return -1;
        }
    }

    /**
     * 将浏览器下载代理注入到 CLI 进程的环境变量中。
     * <p>直接从统一代理配置读取，无需为下载场景单独配置。
     * <p>用户名/密码中的特殊字符（@ % $ 等）会自动进行 URL 编码。
     * <p>受 {@code playwright.download.proxy.enabled} 独立开关控制。
     */
    private static void injectDownloadProxy(Map<String, String> env) {
        boolean downloadProxyEnabled = FrameworkConfigManager.getBoolean(WebFrameworkConfig.PLAYWRIGHT_DOWNLOAD_PROXY_ENABLED);
        if (!downloadProxyEnabled) {
            logger.debug("[Static Init] Download proxy disabled (playwright.download.proxy.enabled=false)");
            return;
        }

        String httpProxy = ProxyConfigResolver.getHttpProxyUrl();
        String httpsProxy = ProxyConfigResolver.getHttpsProxyUrl();

        if (!isBlank(httpProxy)) {
            env.put("HTTP_PROXY", httpProxy);
            logger.debug("[Static Init] HTTP_PROXY set: {}", ProxyConfigResolver.sanitizeProxyUrlForLog(httpProxy));
        }

        if (!isBlank(httpsProxy)) {
            env.put("HTTPS_PROXY", httpsProxy);
            logger.debug("[Static Init] HTTPS_PROXY set: {}", ProxyConfigResolver.sanitizeProxyUrlForLog(httpsProxy));
        }

        if (isBlank(httpProxy) && isBlank(httpsProxy)) {
            logger.debug("[Static Init] No download proxy configured - direct connection will be used");
        }
    }

    /**
     * 有界等待浏览器下载 CLI 进程退出（修复 F6）。
     *
     * <p>旧实现用 {@code Thread.sleep(1000)} 固定轮询：粒度粗（进程退出后最多仍空等 ~1s）、
     * 不可被进程退出及时唤醒、且为魔法常量。现改为 {@link Process#waitFor(long, TimeUnit)}——
     * 其底层基于 {@code LockSupport.parkNanos} 做<b>有界等待</b>，进程一退出即被精确唤醒，
     * 超时或被中断均按边界返回，不再有任何固定间隔 / 无界的 {@code Thread.sleep}。</p>
     *
     * @param process     浏览器下载 CLI 子进程
     * @param browserType 浏览器类型（仅用于日志）
     * @return 进程退出码；超时 / 被中断返回 -1
     */
    private static int waitForDownloadProcess(Process process, String browserType) {
        long timeoutMs = WebFrameworkConfig.PLAYWRIGHT_BROWSER_DOWNLOAD_TIMEOUT_MINUTES.mapValue(Integer::parseInt) * 60_000L;
        try {
            if (process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                return process.exitValue();
            }
        } catch (InterruptedException e) {
            // 还原中断信号：交由上层在套件关闭路径统一处理
            Thread.currentThread().interrupt();
        }
        logger.warn("[Static Init] Playwright {} browser download timed out after {} minutes - forcibly terminating",
                browserType, timeoutMs / 60_000L);
        process.destroyForcibly();
        return -1;
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }

}