package com.hsbc.cmb.hk.dbb.automation.framework.cli;

import com.hsbc.cmb.hk.dbb.automation.framework.agent.browser.BrowserToolHost;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.McpConfig;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.McpStdioServer;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.PageNls;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.McpGovernanceConfig;
import com.hsbc.cmb.hk.dbb.automation.framework.common.config.ConfigReader;
import com.hsbc.cmb.hk.dbb.automation.framework.common.config.ConfigRegistry;
import com.hsbc.cmb.hk.dbb.automation.framework.web.agent.WebMcpLaunchOptions;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;

/**
 * {@code pw doctor} 观测到的原始事实（不做判断）。
 *
 * <p>分为"观测"（{@link #inspect}）与"判定"（{@link DoctorCommand}）两步：判定逻辑只吃本记录，
 * 因此可以用构造数据覆盖"缺依赖 / 缺白名单 / 审计目录不可写"等分支，不必在测试里伪造真实环境。</p>
 *
 * <p>取值一律复用既有唯一来源：浏览器渠道走 {@link ConfigReader}（含来源层），
 * MCP 白名单走 {@link McpConfig}，治理配置走 {@link McpGovernanceConfig#fromEnvironment()}，
 * WebMCP 开关走 {@link WebMcpLaunchOptions}——预检不能自己再解释一遍配置，否则"预检通过、运行失败"
 * 会变成常态。</p>
 */
record DoctorFacts(
        Path root,
        int jdkFeature,
        String jdkVersion,
        boolean libPresent,
        int dependencyCount,
        List<String> missingModuleJars,
        String libBuiltAt,
        String channel,
        String channelSource,
        String channelWarning,
        String channelProblem,
        List<String> approvedOrigins,
        boolean browserHostConfigured,
        String browserHostClass,
        String browserHostProblem,
        String governanceProblem,
        String browserWritePolicy,
        Path auditFile,
        String auditProblem,
        String auditNote,
        boolean webMcpEnabled,
        boolean outboundTestAllowLoopback,
        Path mcpScript,
        boolean mcpScriptPresent,
        String bridgeSource,
        PageNlsFacts pageNls) {

    /**
     * 业务页面文案的观测结果（{@code nls} 工具真正能查到的范围）。
     *
     * <p>单独成记录而不是往 {@link DoctorFacts} 里再摊七个字段：这段是"可选数据源"，
     * 判定层要么整段报一行，要么不报，不需要与其它字段交叉。</p>
     *
     * @param source   这份观测来自桥脚本还是当前进程
     * @param problem  加载期的问题（目录不存在 / JSON 损坏），{@code null} 表示没发现问题
     */
    record PageNlsFacts(String source, List<Path> dirs, String language, List<String> languages,
                        List<String> files, int keys, int conflicts, String problem, String filter) {

        boolean available() {
            return keys > 0;
        }

        String summary() {
            if (!available()) {
                return "无数据（" + source + "）";
            }
            return language + " · " + files.size() + " 文件 · " + keys + " 键"
                    + (conflicts == 0 ? "" : " · " + conflicts + " 处冲突")
                    + (filter == null || filter.isBlank() ? "" : " · 文件筛选=" + filter)
                    + "（" + source + "）";
        }
    }

    private static final List<String> MODULES =
            List.of("pw-core", "pw-web-ui", "pw-agent-analysis", "pw-codegen");

    private static final DateTimeFormatter TS = DateTimeFormatter
            .ofPattern("yyyy-MM-dd HH:mm:ss")
            .withZone(ZoneId.systemDefault());

    /** 读取真实环境。任何单项失败都不抛异常，而是记进对应字段由判定层报告。 */
    static DoctorFacts inspect(Path root) {
        int jdkFeature = Runtime.version().feature();
        String jdkVersion = Runtime.version().toString();

        Path lib = ProjectRoot.libDir();
        List<Path> jars = listJars(lib);
        boolean libPresent = Files.isDirectory(lib) && !jars.isEmpty();
        List<String> missingModules = missingModuleJars(jars);
        String builtAt = jars.isEmpty() ? "未构建"
                : TS.format(Instant.ofEpochMilli(newestMtime(jars)));

        ConfigReader.Resolved channelResolved = ConfigReader.resolveWithLayer(
                ConfigRegistry.WEB_PLAYWRIGHT_BROWSER_CHANNEL.key(),
                ConfigRegistry.WEB_PLAYWRIGHT_BROWSER_CHANNEL.defaultValue());
        String channel = channelResolved.value() == null ? "" : channelResolved.value().trim();
        String channelSource = layerLabel(channelResolved.layer());
        String channelWarning = null;
        String channelProblem = null;
        if (channel.isEmpty()) {
            channelWarning = "将使用 Playwright 自带 Chromium（首次需下载；离线环境请在 pw.conf 配 chrome / msedge）";
        } else if ("chrome".equalsIgnoreCase(channel) || "msedge".equalsIgnoreCase(channel)) {
            String key = "chrome".equalsIgnoreCase(channel)
                    ? ConfigRegistry.WEB_PLAYWRIGHT_BROWSER_CHROME_EXECUTABLE_PATH.key()
                    : ConfigRegistry.WEB_PLAYWRIGHT_BROWSER_EDGE_EXECUTABLE_PATH.key();
            String configured = ConfigReader.resolve(key, "");
            if (configured == null || configured.isBlank()) {
                channelWarning = "已指定 channel=" + channel + "，但未配置可执行路径；将依赖系统安装位置";
            } else {
                channelProblem = missingExecutable(key, configured.trim());
            }
        } else {
            channelWarning = "未识别的 channel：" + channel + "（预期 chrome / msedge；留空则用自带 Chromium）";
        }

        // IDE 桥的配置以本平台的 mcp-server（.cmd / .sh）为准（那是 IDE 真正启动的进程）；没有脚本才看当前进程。
        Path mcpScript = SetupCommand.scriptPath(root);
        Map<String, String> bridge = BridgeScript.read(mcpScript);
        String bridgeSource = bridge == null ? "当前进程" : String.valueOf(mcpScript.getFileName());

        String policy = "ASK";
        Path processAuditFile = null;
        String governanceProblem = null;
        //  主体优先取桥脚本里的值：那才是 IDE 真正启动的进程拿到的配置。
        String bridgePrincipal = bridge == null ? null : bridge.get(SetupCommand.PRINCIPAL_PROPERTY);
        try {
            if (bridge == null) {
                McpGovernanceConfig governance = McpGovernanceConfig.fromEnvironment(bridgePrincipal);
                policy = governance.browserWritePolicy().name();
                processAuditFile = governance.auditFile();
            } else {
                //  只校验脚本里这份配置：拿 doctor 自己的进程环境去判脚本，会得出"绿但起不来"。
                McpGovernanceConfig.validateBridgeScript(bridge);
                String scripted = bridge.get("pw.mcp.governance.browserWrite");
                policy = scripted == null || scripted.isBlank()
                        ? "ASK" : scripted.trim().toUpperCase(java.util.Locale.ROOT);
            }
        } catch (RuntimeException e) {
            governanceProblem = "治理配置不可用：" + firstLine(e);
        }

        List<String> approvedOrigins = origins(bridge);
        String hostClass = bridge == null
                ? System.getProperty(McpStdioServer.BROWSER_HOST_PROPERTY)
                : bridge.get(McpStdioServer.BROWSER_HOST_PROPERTY);
        boolean hostConfigured = hostClass != null && !hostClass.isBlank();
        String hostProblem = hostConfigured ? browserHostProblem(hostClass.trim()) : null;

        Path auditFile = auditFile(bridge, processAuditFile);
        String auditProblem = null;
        String auditNote = null;
        if (auditFile != null) {
            String[] verdict = PathProbe.auditWritability(auditFile);
            auditProblem = verdict[0];
            auditNote = verdict[1];
        }

        boolean webMcpEnabled = bridge == null
                ? WebMcpLaunchOptions.enabled()
                : "true".equalsIgnoreCase(bridge.get(WebMcpLaunchOptions.ENABLED_PROPERTY));
        boolean outboundTestAllowLoopback = outboundTestAllowLoopback(bridge);

        PageNlsFacts pageNls = inspectPageNls(root, bridge, bridgeSource);

        return new DoctorFacts(root, jdkFeature, jdkVersion, libPresent, jars.size(), missingModules,
                builtAt, channel, channelSource, channelWarning, channelProblem,
                approvedOrigins, hostConfigured, hostClass == null ? "" : hostClass.trim(),
                hostProblem, governanceProblem, policy, auditFile, auditProblem, auditNote,
                webMcpEnabled, outboundTestAllowLoopback, mcpScript,
                Files.isRegularFile(mcpScript), bridgeSource, pageNls);
    }

    /** 与 MCP doctor 共用的回环开关口径：进程属性和桥脚本配置任一开启即视为开启。 */
    static boolean outboundTestAllowLoopback(Map<String, String> bridge) {
        return McpConfig.outboundTestAllowLoopback(bridge);
    }

    /**
     * 业务页面文案：读桥脚本实际会用的 {@code dir/file/locale}，再走一遍运行时的解析。
     *
     * <p>只读、不改进程属性、不抛异常——预检的本分是"看到什么报什么"。这里必须复用
     * {@link PageNls#inspect} 而不是自己数 JSON：两份逻辑一旦分叉，doctor 说"355 键"、
     * 桥说"查不到"，排查就变成了猜。</p>
     */
    private static PageNlsFacts inspectPageNls(Path root, Map<String, String> bridge, String source) {
        String dirs = property(bridge, PageNls.DIR_PROPERTY);
        String files = property(bridge, PageNls.FILE_PROPERTY);
        String filter = property(bridge, PageNls.FILTER_PROPERTY);
        String locale = property(bridge, PageNls.LOCALE_PROPERTY);
        List<Path> dirsForReport = new ArrayList<>();
        String[] parts = dirs == null ? new String[0] : dirs.split(";");
        for (String part : parts) {
            if (!part.isBlank()) {
                Path path = Path.of(part.trim());
                dirsForReport.add(path.isAbsolute() ? path.normalize()
                        : root.resolve(path).normalize().toAbsolutePath());
            }
        }
        try {
            PageNls.Bundle bundle = PageNls.inspect(root, dirs, files, filter, locale);
            List<String> names = new ArrayList<>();
            for (Path file : bundle.files()) {
                Path name = file.getFileName();
                names.add(name == null ? file.toString() : name.toString());
            }
            return new PageNlsFacts(source, dirsForReport, bundle.language(),
                    bundle.languages(), List.copyOf(names), bundle.entries().size(),
                    bundle.conflicts().size(), bundle.problem(), filter);
        } catch (RuntimeException e) {
            //  预检不能因为"文案表读不了"整条挂掉：那是可选数据源，报一行带原因的降级即可
            return new PageNlsFacts(source, dirsForReport, "", List.of(), List.of(), 0, 0,
                    firstLine(e), filter);
        }
    }

    /** 桥脚本优先，其次是当前进程的系统属性；都没有返回 {@code null}（让运行时走默认目录）。 */
    private static String property(Map<String, String> bridge, String key) {
        String value = bridge == null ? System.getProperty(key) : bridge.get(key);
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static List<String> origins(Map<String, String> bridge) {
        if (bridge == null) {
            return McpConfig.approvedOrigins();
        }
        String raw = bridge.get(McpConfig.ORIGINS_PROPERTY);
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        List<String> origins = new ArrayList<>();
        for (String part : raw.split(",")) {
            String item = part.trim();
            if (!item.isEmpty()) {
                origins.add(item);
            }
        }
        return List.copyOf(origins);
    }

    /** 桥脚本里的审计路径优先（IDE 真正写入的那个文件），其次当前进程配置。 */
    private static Path auditFile(Map<String, String> bridge, Path processAuditFile) {
        if (bridge == null) {
            return processAuditFile;
        }
        String raw = bridge.get("pw.mcp.governance.auditFile");
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Path.of(raw.trim());
        } catch (RuntimeException e) {
            return null;
        }
    }

    // ------------------------------------------------------------------
    // 观测小工具（不改变环境：不建目录、不启动浏览器、不实例化宿主）
    // ------------------------------------------------------------------

    private static List<Path> listJars(Path lib) {
        if (!Files.isDirectory(lib)) {
            return List.of();
        }
        try (Stream<Path> stream = Files.list(lib)) {
            return stream.filter(p -> p.getFileName().toString().endsWith(".jar")).toList();
        } catch (IOException e) {
            return List.of();
        }
    }

    private static List<String> missingModuleJars(List<Path> jars) {
        List<String> missing = new ArrayList<>();
        for (String module : MODULES) {
            boolean found = jars.stream().anyMatch(p -> {
                String name = p.getFileName().toString();
                return name.startsWith(module + "-") && name.endsWith(".jar");
            });
            if (!found) {
                missing.add(module);
            }
        }
        return List.copyOf(missing);
    }

    private static long newestMtime(List<Path> jars) {
        long newest = 0L;
        for (Path jar : jars) {
            try {
                newest = Math.max(newest, Files.getLastModifiedTime(jar).toMillis());
            } catch (IOException ignored) {
                // 单个 jar 取不到时间不影响整体预检
                continue;
            }
        }
        return newest;
    }

    private static String missingExecutable(String key, String configured) {
        try {
            Path executable = Path.of(configured);
            return Files.isRegularFile(executable)
                    ? null
                    : key + " 指向的可执行文件不存在：" + executable;
        } catch (RuntimeException e) {
            return key + " 不是合法路径：" + configured;
        }
    }

    private static String browserHostProblem(String className) {
        try {
            Class<?> type = Class.forName(className, false, DoctorFacts.class.getClassLoader());
            return BrowserToolHost.class.isAssignableFrom(type)
                    ? null
                    : className + " 未实现 " + BrowserToolHost.class.getName();
        } catch (ClassNotFoundException | LinkageError e) {
            return "无法加载 " + className + "（检查 -D" + McpStdioServer.BROWSER_HOST_PROPERTY
                    + " 与 " + ProjectRoot.libDir() + "）";
        }
    }

    private static String layerLabel(ConfigReader.Layer layer) {
        return switch (layer) {
            case SYSTEM_PROPERTY -> "系统属性";
            case ENVIRONMENT -> "环境变量";
            case CONFIG_FILE -> "配置文件";
            case DEFAULT -> "默认值";
        };
    }

    private static String firstLine(Throwable e) {
        String message = e.getMessage();
        if (message == null || message.isBlank()) {
            return e.getClass().getSimpleName();
        }
        int newline = message.indexOf('\n');
        return newline < 0 ? message : message.substring(0, newline);
    }

    /** 测试用构造器：默认值代表"健康环境"，各用例只覆盖关心的字段。 */
    static Builder builder() {
        return new Builder();
    }

    static final class Builder {
        private Path root = Path.of(".").toAbsolutePath().normalize();
        private int jdkFeature = 21;
        private String jdkVersion = "21.0.5";
        private boolean libPresent = true;
        private int dependencyCount = 48;
        private List<String> missingModuleJars = List.of();
        private String libBuiltAt = "2026-12-04 09:00:00";
        private String channel = "chrome";
        private String channelSource = "配置文件";
        private String channelWarning;
        private String channelProblem;
        private List<String> approvedOrigins = List.of("codegen");
        private boolean browserHostConfigured = true;
        private String browserHostClass =
                "com.hsbc.cmb.hk.dbb.automation.framework.web.agent.PlaywrightBrowserToolHost";
        private String browserHostProblem;
        private String governanceProblem;
        private String browserWritePolicy = "ASK";
        private Path auditFile = Path.of("logs", McpConfig.DEFAULT_AUDIT_FILE_NAME).toAbsolutePath();
        private String auditProblem;
        private String auditNote;
        private boolean webMcpEnabled;
        private boolean outboundTestAllowLoopback;
        private Path mcpScript = Path.of("mcp-server.cmd").toAbsolutePath();
        private boolean mcpScriptPresent = true;
        private String bridgeSource = "当前进程";
        private PageNlsFacts pageNls = new PageNlsFacts("当前进程",
                List.of(Path.of("requirements/nls").toAbsolutePath()),
                "zh-HK", List.of("en-US", "zh-CN", "zh-HK"), List.of("reset.json"),
                355, 0, null, null);

        Builder root(Path value) {
            this.root = value;
            return this;
        }

        Builder jdk(int feature, String version) {
            this.jdkFeature = feature;
            this.jdkVersion = version;
            return this;
        }

        Builder lib(boolean present, int count, List<String> missing) {
            this.libPresent = present;
            this.dependencyCount = count;
            this.missingModuleJars = missing;
            return this;
        }

        Builder channel(String value, String source, String warning, String problem) {
            this.channel = value;
            this.channelSource = source;
            this.channelWarning = warning;
            this.channelProblem = problem;
            return this;
        }

        Builder origins(List<String> value) {
            this.approvedOrigins = value;
            return this;
        }

        Builder browserHost(boolean configured, String className, String problem) {
            this.browserHostConfigured = configured;
            this.browserHostClass = className;
            this.browserHostProblem = problem;
            return this;
        }

        Builder governance(String problem, String policy, Path audit, String auditProblemValue, String note) {
            this.governanceProblem = problem;
            this.browserWritePolicy = policy;
            this.auditFile = audit;
            this.auditProblem = auditProblemValue;
            this.auditNote = note;
            return this;
        }

        Builder webMcp(boolean enabled) {
            this.webMcpEnabled = enabled;
            return this;
        }

        Builder outboundTestAllowLoopback(boolean enabled) {
            this.outboundTestAllowLoopback = enabled;
            return this;
        }

        Builder mcpScript(Path path, boolean present) {
            this.mcpScript = path;
            this.mcpScriptPresent = present;
            return this;
        }

        Builder bridgeSource(String value) {
            this.bridgeSource = value;
            return this;
        }

        Builder pageNls(PageNlsFacts value) {
            this.pageNls = value;
            return this;
        }

        DoctorFacts build() {
            return new DoctorFacts(root, jdkFeature, jdkVersion, libPresent, dependencyCount,
                    missingModuleJars, libBuiltAt, channel, channelSource, channelWarning, channelProblem,
                    approvedOrigins, browserHostConfigured, browserHostClass, browserHostProblem,
                    governanceProblem, browserWritePolicy, auditFile, auditProblem, auditNote,
                    webMcpEnabled, outboundTestAllowLoopback, mcpScript, mcpScriptPresent,
                    bridgeSource, pageNls);
        }
    }

    /** 供渲染层使用的一行摘要（不含判断）。 */
    String channelSummary() {
        return channel.isEmpty() ? "未指定" : channel + "（" + channelSource + "）";
    }

    /** 审计路径的一行描述。 */
    String auditSummary() {
        return auditFile == null ? "未配置（审计只写 stderr）" : auditFile.toString();
    }

    static String format(Path path) {
        return path == null ? "-" : path.toString();
    }

    static String lower(String value) {
        return value == null ? "" : value.toLowerCase(Locale.ROOT);
    }
}
