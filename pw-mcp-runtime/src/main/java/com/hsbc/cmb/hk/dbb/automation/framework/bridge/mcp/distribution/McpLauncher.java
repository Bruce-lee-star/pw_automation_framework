package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution;

import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.McpConfig;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.McpProtocol;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.McpStdioServer;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.McpGovernanceConfig;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * 稳定入口 {@code pw-mcp serve --config ...} 的配置解析层。
 *
 * <p>它只把业务配置翻译成 MCP 桥已经定义好的系统属性，然后委托 {@link McpStdioServer}；
 * 不注册工具、不调用 LLM、不执行测试。stdout 在委托前保持沉默，避免污染协议帧。</p>
 */
public final class McpLauncher {

    /** 框架封装的浏览器宿主实现（底层基于 Playwright，不对 MCP 暴露原生 API）。 */
    public static final String DEFAULT_BROWSER_HOST =
            "com.hsbc.cmb.hk.dbb.automation.framework.web.agent.PlaywrightBrowserToolHost";
    /** 浏览器靶场来源白名单，与 MCP 校验来源保持同一份配置。 */
    public static final String TESTBED_ORIGINS_PROPERTY = "pw.agent.testbed.allowedOrigins";
    /** 审计文件（相对业务仓库）。 */
    public static final String AUDIT_FILE_PROPERTY = "pw.mcp.governance.auditFile";
    /** 审批文件（相对业务仓库）。 */
    public static final String APPROVAL_FILE_PROPERTY = "pw.mcp.governance.approvalFile";
    /** 治理主体。 */
    public static final String PRINCIPAL_PROPERTY = "pw.mcp.governance.principal";

    private McpLauncher() {
    }

    /** CLI 入口；仅接受 {@code serve --config <path>}。 */
    public static void serve(String[] args) throws IOException {
        String configArg = parseConfigArgument(args);
        Path configPath = Path.of(configArg);
        if (!configPath.isAbsolute()) {
            configPath = Path.of(System.getProperty("user.dir", ".")).resolve(configPath);
        }
        configPath = configPath.toAbsolutePath().normalize();
        McpDistributionPaths paths = McpDistributionPaths.defaultPaths();
        McpProjectConfig config;
        if (Files.isRegularFile(configPath)) {
            config = McpProjectConfig.parse(configPath);
        } else {
            config = bootstrapConfig(configPath, paths);
        }
        verifyDistribution(paths, config);

        Path stateRoot = stateRootOf(configPath);
        applyProperties(config, stateRoot);
        McpProtocol.diagInfo("version=" + config.version() + " config=" + configPath);
        McpStdioServer.main(new String[0]);
    }

    /**
     * 首次启动时按「已安装版本 + 安装回执」生成安全默认配置，让人不必先跑 init。
     *
     * <p>默认值刻意收紧：浏览器关闭、来源白名单只有 {@code codegen}、审计与审批落在默认目录。
     * 需要真实页面时由 {@code pw mcp browser on --origin ...} 显式打开，不允许靠改默认值"顺手"开。</p>
     */
    private static McpProjectConfig bootstrapConfig(Path configPath, McpDistributionPaths paths)
            throws IOException {
        String version;
        McpInstallReceipt receipt;
        try {
            version = McpLocalState.currentVersion(paths);
            receipt = McpInstallReceipt.read(paths.receiptFile(version));
        } catch (IOException | RuntimeException e) {
            throw McpDistributionException.input("MCP config is missing and no version is installed: "
                    + configPath + "; run pw mcp install <version> --from <zip> first");
        }
        McpProjectConfig generated = new McpProjectConfig(McpProjectConfig.CURRENT_SCHEMA,
                version, receipt.archiveSha256(), new McpProjectConfig.Browser(false),
                List.of("codegen"), new McpProjectConfig.Governance(defaultPrincipal()),
                new McpProjectConfig.Audit("audit"),
                new McpProjectConfig.Approval("approvals", List.of("write"), "ide-runtime"),
                new McpProjectConfig.Aliases(List.of(), Map.of()),
                new McpProjectConfig.Redaction(List.of()));
        generated.write(configPath);
        McpProtocol.diagWarn("generated default MCP config: " + configPath
                + " (browser=off, origins=codegen, principal=" + generated.governance().principal()
                + "); for a real page run pw mcp browser on --origin https://<host>[:port]");
        return generated;
    }

    /** 主体优先级：git 提交人 → 系统用户名 → 固定占位；绝不写空，审计要能指到人。 */
    static String defaultPrincipal() {
        String fromGit = runGitUserName();
        if (!fromGit.isBlank()) {
            return fromGit;
        }
        String user = System.getProperty("user.name", "").trim();
        return user.isEmpty() ? "unknown" : user;
    }

    private static String runGitUserName() {
        try {
            Process process = new ProcessBuilder("git", "config", "user.name")
                    .redirectErrorStream(true)
                    .start();
            boolean finished = process.waitFor(3, java.util.concurrent.TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
                return "";
            }
            if (process.exitValue() != 0) {
                return "";
            }
            String value = new String(process.getInputStream().readAllBytes(),
                    java.nio.charset.StandardCharsets.UTF_8).trim();
            return sanitizePrincipal(value);
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            return "";
        }
    }

    /** 主体只保留可安全写进审计的字符，避免把带引号/换行的名字塞进配置。 */
    static String sanitizePrincipal(String raw) {
        String trimmed = raw == null ? "" : raw.trim();
        StringBuilder builder = new StringBuilder();
        for (int i = 0; i < trimmed.length() && builder.length() < 64; i++) {
            char c = trimmed.charAt(i);
            if (Character.isLetterOrDigit(c) || c == '.' || c == '_' || c == '-' || c == '@') {
                builder.append(c);
            } else if (c == ' ' && builder.length() > 0 && builder.charAt(builder.length() - 1) != '.') {
                builder.append('.');
            }
        }
        return builder.toString();
    }

    /** 解析并校验 launcher 参数。 */
    static String parseConfigArgument(String[] args) {
        if (args == null || args.length == 0 || !"serve".equals(args[0])) {
            throw McpDistributionException.usage("usage: pw-mcp serve --config <path>");
        }
        String config = null;
        for (int i = 1; i < args.length; i++) {
            if ("--config".equals(args[i])) {
                if (i + 1 >= args.length || args[i + 1].startsWith("--")) {
                    throw McpDistributionException.usage("--config requires a path");
                }
                config = args[++i];
                continue;
            }
            throw McpDistributionException.usage("unknown argument: " + args[i]);
        }
        if (config == null || config.isBlank()) {
            throw McpDistributionException.usage("missing --config <path>");
        }
        return config;
    }

    /** 把配置翻译为桥系统属性；配置优先于继承环境，占位符则保留环境既有值。 */
    static void applyProperties(McpProjectConfig config, Path projectRoot) throws IOException {
        String origins = String.join(",", config.origins());
        if (!origins.isBlank()) {
            System.setProperty(McpConfig.ORIGINS_PROPERTY, origins);
            System.setProperty(TESTBED_ORIGINS_PROPERTY, origins);
        }
        if (config.browser().enabled()) {
            System.setProperty(McpStdioServer.BROWSER_HOST_PROPERTY, DEFAULT_BROWSER_HOST);
        } else {
            System.clearProperty(McpStdioServer.BROWSER_HOST_PROPERTY);
        }
        if (config.hasPrincipal()) {
            System.setProperty(PRINCIPAL_PROPERTY, config.governance().principal());
        }
        String envProfiles = String.join(",", config.aliases().envProfiles());
        if (!envProfiles.isBlank()) {
            System.setProperty(McpConfig.ENV_PROFILES_PROPERTY, envProfiles);
        }
        String userAliases = encodeUserAliases(config.aliases().usersByEnv());
        if (!userAliases.isBlank()) {
            System.setProperty(McpConfig.USER_ALIASES_PROPERTY, userAliases);
        }
        String hostSuffixes = String.join(",", config.redaction().internalHostSuffixes());
        if (!hostSuffixes.isBlank()) {
            System.setProperty(McpConfig.INTERNAL_HOST_SUFFIXES_PROPERTY, hostSuffixes);
        }
        Path auditFile = resolveUnder(projectRoot, config.audit().dir(),
                McpGovernanceConfig.DEFAULT_AUDIT_FILE_NAME);
        Path approvalFile = resolveUnder(projectRoot, config.approval().dir(),
                McpGovernanceConfig.DEFAULT_APPROVAL_FILE_NAME);
        System.setProperty(AUDIT_FILE_PROPERTY, auditFile.toString());
        System.setProperty(APPROVAL_FILE_PROPERTY, approvalFile.toString());
    }

    /** 用户别名映射编码为 {@code env=user1|user2,env2=user3}，避免引入嵌套系统属性。 */
    static String encodeUserAliases(Map<String, List<String>> usersByEnv) {
        StringBuilder encoded = new StringBuilder();
        usersByEnv.forEach((env, users) -> {
            if (encoded.length() > 0) {
                encoded.append(',');
            }
            encoded.append(env).append('=').append(String.join("|", users));
        });
        return encoded.toString();
    }

    /** 启动前的完整信任检查：安装状态、配置 checksum 与清单签名缺一不可。 */
    static void verifyDistribution(McpDistributionPaths paths, McpProjectConfig config)
            throws IOException {
        McpLocalState.ensureInstalled(paths, config.version());
        verifyChecksum(paths, config);
        verifySignature(paths, config);
    }

    private static void verifySignature(McpDistributionPaths paths, McpProjectConfig config)
            throws IOException {
        try {
            McpManifestSignatures.verify(paths.versionDir(config.version()));
        } catch (IOException | RuntimeException e) {
            throw McpDistributionException.input("distribution signature check failed, refusing to start: " + e.getMessage());
        }
    }

    private static void verifyChecksum(McpDistributionPaths paths, McpProjectConfig config)
            throws IOException {
        if (!config.hasChecksum()) {
            throw McpDistributionException.input("config.checksum is missing or still the template placeholder; refusing to start");
        }
        McpInstallReceipt receipt = McpInstallReceipt.read(paths.receiptFile(config.version()));
        if (!McpChecksums.same(config.checksum(), receipt.archiveSha256())) {
            throw McpDistributionException.input("config checksum does not match the install receipt: version=" + config.version());
        }
    }

    /**
     * State root of the config: the config file and its audit/approval directories sit side by side
     * under the per-repo state home, so the parent of the config file is the right base.
     */
    private static Path stateRootOf(Path configPath) {
        Path parent = configPath.toAbsolutePath().normalize().getParent();
        return parent == null ? Path.of(System.getProperty("user.dir", ".")).toAbsolutePath() : parent;
    }

    private static Path resolveUnder(Path root, String dir, String fileName) throws IOException {
        if (dir == null || dir.isBlank() || Path.of(dir).isAbsolute() || dir.contains("..")) {
            throw McpDistributionException.usage("audit/approval directories must be relative to the config directory and must not escape it: " + dir);
        }
        Path file = root.resolve(dir).resolve(fileName).normalize();
        Path parent = file.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        return file;
    }

    /** 供 doctor 复用的固定属性清单，避免把键名抄到诊断命令里。 */
    public static List<String> managedProperties() {
        return List.of(McpConfig.ORIGINS_PROPERTY, TESTBED_ORIGINS_PROPERTY,
                McpStdioServer.BROWSER_HOST_PROPERTY, PRINCIPAL_PROPERTY,
                McpConfig.ENV_PROFILES_PROPERTY, McpConfig.USER_ALIASES_PROPERTY,
                McpConfig.INTERNAL_HOST_SUFFIXES_PROPERTY,
                AUDIT_FILE_PROPERTY, APPROVAL_FILE_PROPERTY);
    }
}
