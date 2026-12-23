package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution;

import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.McpConfig;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.McpProtocol;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.McpStdioServer;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.McpGovernanceConfig;

import static com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.McpConfig.OUTBOUND_FILE_ROOTS_PROPERTY;
import static com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.McpConfig.OUTBOUND_SCHEMES_PROPERTY;
import static com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.McpConfig.OUTBOUND_TEST_ALLOW_LOOPBACK_PROPERTY;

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
    /** 浏览器写动作档位：由 {@code approval.requiredFor} 翻译，不允许客户端覆盖。 */
    public static final String BROWSER_WRITE_PROPERTY = "pw.mcp.governance.browserWrite";

    /**
     * 客户端可经 {@code -D} 注入、但只能由启动进程或受信任项目配置决定的属性。
     *
     * <p>验签公钥、出站 scheme/根目录、暴露面覆盖文件、回环测试开关都在其中：
     * 任何来自 IDE args 的残留值都会在这里被清空，随后只由 {@link #applyProperties}
     * 与系统默认值重新建立信任边界。保持单一清单，doctor/测试共用同一口径。</p>
     */
    private static final List<String> CLIENT_INJECTABLE_PROPERTIES = List.of(
            McpConfig.ORIGINS_PROPERTY, McpConfig.ORIGINS_EXPLICIT_PROPERTY,
            TESTBED_ORIGINS_PROPERTY, McpStdioServer.BROWSER_HOST_PROPERTY, PRINCIPAL_PROPERTY,
            BROWSER_WRITE_PROPERTY,
            McpConfig.ENV_PROFILES_PROPERTY, McpConfig.USER_ALIASES_PROPERTY,
            McpConfig.INTERNAL_HOST_SUFFIXES_PROPERTY, AUDIT_FILE_PROPERTY, APPROVAL_FILE_PROPERTY,
            OUTBOUND_SCHEMES_PROPERTY, OUTBOUND_FILE_ROOTS_PROPERTY,
            OUTBOUND_TEST_ALLOW_LOOPBACK_PROPERTY,
            McpManifestSignatures.PUBLIC_KEY_PROPERTY, McpExposurePolicy.FILE_PROPERTY);

    private McpLauncher() {
    }

    /** 清除客户端 args 可能注入的全部安全属性；实际配置随后由 serve 重新翻译。 */
    static void clearClientInjectableProperties() {
        for (String key : CLIENT_INJECTABLE_PROPERTIES) {
            System.clearProperty(key);
        }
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
        boolean bootstrap;
        if (Files.isRegularFile(configPath)) {
            config = McpProjectConfig.parse(configPath);
            bootstrap = false;
        } else {
            config = bootstrapConfig(configPath, paths);
            bootstrap = true;
        }
        //  客户端 args 中残留的 -D 不得参与验签/出站/暴露面判定；先清成空值，
        //  再让下面的配置翻译与系统默认值决定最终信任边界。
        clearClientInjectableProperties();
        verifyDistribution(paths, config);
        //  默认配置只在分发校验通过之后落盘：失败启动不得留下半初始化 config 把坏版本固化下来。
        if (bootstrap) {
            config.write(configPath);
            McpProtocol.diagWarn("generated default MCP config: " + configPath
                    + " (browser=off, origins=codegen, principal=" + config.governance().principal()
                    + "); for a real page run pw mcp browser on --origin https://<host>[:port]");
        }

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
        Process process = null;
        try {
            process = new ProcessBuilder("git", "config", "user.name")
                    .redirectErrorStream(true)
                    .start();
            boolean finished = process.waitFor(3, java.util.concurrent.TimeUnit.SECONDS);
            if (!finished) {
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
        } finally {
            //  正常退出与超时走同一段收尾：强制结束后还要有界等待确认它真的走了，并关掉管道。
            stopProcessQuietly(process);
        }
    }

    /**
     * 子进程的有界收尾：还活着就强制结束，再最多等 {@code 2s} 确认退出，最后关掉三条管道。
     *
     * <p>只 {@code destroyForcibly()} 不等，进程可能在后台滞留并握着句柄；只等不关流，
     * 管道对象一直留在堆上。所有异常都吞成"收尾失败"——这条路径只做清理，不该顶掉调用方结论。</p>
     */
    static void stopProcessQuietly(Process process) {
        if (process == null) {
            return;
        }
        try {
            if (process.isAlive()) {
                process.destroyForcibly();
                process.waitFor(2, java.util.concurrent.TimeUnit.SECONDS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            closeQuietly(process.getOutputStream());
            closeQuietly(process.getErrorStream());
            closeQuietly(process.getInputStream());
        }
    }

    private static void closeQuietly(java.io.Closeable stream) {
        if (stream == null) {
            return;
        }
        try {
            stream.close();
        } catch (IOException ignored) {
            //  清理阶段关流失败没有可补救的动作：管道已断时 close 抛 IOException 是常态。
            McpProtocol.diagWarn("failed to close child process stream: ignored");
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

    /** 把配置翻译为桥系统属性；origins 即使是空也显式落盘，避免继承更宽的环境白名单。 */
    static void applyProperties(McpProjectConfig config, Path projectRoot) throws IOException {
        String origins = String.join(",", config.origins());
        System.setProperty(McpConfig.ORIGINS_PROPERTY, origins);
        System.setProperty(McpConfig.ORIGINS_EXPLICIT_PROPERTY, "true");
        System.setProperty(TESTBED_ORIGINS_PROPERTY, origins);
        if (config.browser().enabled()) {
            System.setProperty(McpStdioServer.BROWSER_HOST_PROPERTY, DEFAULT_BROWSER_HOST);
        } else {
            System.clearProperty(McpStdioServer.BROWSER_HOST_PROPERTY);
        }
        if (config.hasPrincipal()) {
            System.setProperty(PRINCIPAL_PROPERTY, config.governance().principal());
        }
        //  approval.requiredFor 必须落到真实闸门上：此前它只被解析和回写，serve 路径从不读它，
        //  于是改配置对审批档位没有任何影响。写类不在清单里时取更安全的一侧（DENY），
        //  而不是默默退回框架默认的 ASK 或悄悄放开成 ALLOW。
        if (!config.approval().requiredFor().isEmpty()) {
            boolean writeNeedsApproval = config.approval().requiredFor().contains("write");
            System.setProperty(BROWSER_WRITE_PROPERTY, writeNeedsApproval ? "ASK" : "DENY");
            if (!writeNeedsApproval) {
                McpProtocol.diagWarn("browserWrite=DENY: approval.requiredFor=" + config.approval().requiredFor()
                        + " does not contain 'write'; add it to require approval instead of blocking writes");
            }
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

    /**
     * 按桥的同口径解析配置对应的审计文件，供桥外签核等 CLI 写入同一条链。
     *
     * <p>不能再让调用方自己拼 "logs/xxx"：配置里的 audit.dir 一改，桥与 CLI 就会写两条互不可见的链。</p>
     */
    public static Path auditFileFromConfig(Path configPath) throws IOException {
        McpProjectConfig config = McpProjectConfig.parse(configPath);
        return resolveUnder(stateRootOf(configPath), config.audit().dir(),
                McpGovernanceConfig.DEFAULT_AUDIT_FILE_NAME);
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
    public static void verifyDistribution(McpDistributionPaths paths, McpProjectConfig config)
            throws IOException {
        McpLocalState.ensureInstalled(paths, config.version());
        verifyChecksum(paths, config);
        verifySignature(paths, config);
        try {
            Path versionDir = paths.versionDir(config.version());
            McpArtifactManifest manifest = McpArtifactManifest.parse(
                    versionDir.resolve("manifest.json"));
            McpClasspath.validate(versionDir, manifest);
            McpLauncherArgs.validate(versionDir);
            verifyShim(paths.shimPosix(), versionDir.resolve(manifest.launchers().get("posix")));
            verifyShim(paths.shimWindows(), versionDir.resolve(manifest.launchers().get("windows")));
        } catch (IOException | RuntimeException e) {
            throw McpDistributionException.input("distribution artifact check failed,"
                    + " refusing to start: " + e.getMessage());
        }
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

    /** 已安装的 shim 必须与签名包里的原始启动器逐字节一致，避免安装后被替换。 */
    private static void verifyShim(Path installed, Path source) throws IOException {
        if (installed == null || source == null) {
            throw McpDistributionException.input("distribution launcher path is missing from manifest");
        }
        if (!Files.isRegularFile(installed)) {
            throw McpDistributionException.input("installed launcher shim is missing: " + installed);
        }
        if (!Files.isRegularFile(source)) {
            throw McpDistributionException.input("distribution launcher shim is missing: " + source);
        }
        if (Files.mismatch(installed, source) != -1L) {
            throw McpDistributionException.input("installed launcher shim does not match the signed distribution: "
                    + installed);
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
        if (dir == null || dir.isBlank() || dir.contains("..")) {
            throw McpDistributionException.usage("audit/approval directories must be relative to the config directory and must not escape it: " + dir);
        }
        Path relative;
        try {
            relative = Path.of(dir);
        } catch (RuntimeException e) {
            throw McpDistributionException.usage("audit/approval directory is not a valid path: " + dir);
        }
        //  Windows 上 "C:pw" 这类盘符相对路径 isAbsolute() 为 false，却会解析到盘符当前目录，
        //  从而逃出 state root；凡带根（盘符或 UNC）的写法一律拒绝。
        if (relative.isAbsolute() || relative.getRoot() != null) {
            throw McpDistributionException.usage("audit/approval directories must be relative to the config directory and must not escape it: " + dir);
        }
        Path file = root.resolve(dir).resolve(fileName).normalize();
        Path parent = file.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        return file;
    }

    /** 供 doctor 与测试复用的固定属性清单，避免把键名抄到诊断命令里。 */
    public static List<String> managedProperties() {
        return CLIENT_INJECTABLE_PROPERTIES;
    }
}
