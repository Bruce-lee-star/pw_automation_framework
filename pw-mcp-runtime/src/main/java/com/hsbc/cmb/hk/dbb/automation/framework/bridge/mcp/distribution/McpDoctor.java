package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.McpConfig;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.McpProtocol;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.McpGovernanceConfig;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Stream;

/** MCP 接入诊断：配置、版本、校验值、IDE 合并、环境与一次 stdio 握手。 */
public final class McpDoctor {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String DEFAULT_CONFIG = ".pw-mcp/config.json";

    /** stdio 握手默认超时；setup 冷启动也以此为下限，避免两处口径漂移。 */
    public static final int DEFAULT_TIMEOUT_MS = 60_000;

    /** 超时来源：诊断结果必须能区分内部默认、命令行显式值和 setup 的最低值。 */
    public enum TimeoutSource {
        DEFAULT("default"),
        CLI_OPTION("--timeout"),
        SETUP_MINIMUM("setup-minimum"),
        EXPLICIT("explicit");

        private final String label;

        TimeoutSource(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }
    }

    /** 诊断级别。 */
    public enum Level {
        OK, WARN, ERROR
    }

    /** 单条检查。 */
    public record Check(Level level, String name, String message) {
    }

    /** 诊断报告。 */
    public record Report(List<Check> checks) {
        public Report {
            checks = checks == null ? List.of() : List.copyOf(checks);
        }

        public boolean hasError() {
            return checks.stream().anyMatch(check -> check.level == Level.ERROR);
        }

        /** 按级别打印到 stderr，不污染任何协议输出。 */
        public void print(PrintStream err) {
            for (Check check : checks) {
                err.println(check.level + "  " + check.name + " — " + check.message);
            }
        }
    }

    private McpDoctor() {
    }

    /** 使用默认配置路径与超时执行诊断。 */
    public static Report check(Path projectRoot) {
        return check(projectRoot, McpProjectHome.configFile(projectRoot), DEFAULT_TIMEOUT_MS,
                TimeoutSource.DEFAULT);
    }

    /** 使用显式超时执行诊断。 */
    public static Report check(Path projectRoot, Path configPath, int timeoutMs) {
        return check(projectRoot, configPath, timeoutMs, TimeoutSource.EXPLICIT);
    }

    /** 执行诊断，并记录超时值来源。 */
    public static Report check(Path projectRoot, Path configPath, int timeoutMs,
                               TimeoutSource timeoutSource) {
        Builder builder = new Builder();
        TimeoutSource source = timeoutSource == null ? TimeoutSource.EXPLICIT : timeoutSource;
        builder.ok("Timeout", "effective " + timeoutMs + "ms (source=" + source.label() + ")");
        //  诊断入口绝不能因为一条检查里的意外异常而整体崩掉：那样前面所有 OK/ERROR 一条都看不到,
        //  排障现场只剩一段栈。兜底成一条 ERROR 检查，保证"永远能出报告"。
        try {
            checkAll(builder, projectRoot, configPath, timeoutMs, source);
        } catch (RuntimeException e) {
            builder.error("Doctor", "unexpected failure while diagnosing: " + e);
        }
        return builder.build();
    }

    private static void checkAll(Builder builder, Path projectRoot, Path configPath, int timeoutMs,
                                 TimeoutSource source) {
        if (!Files.isRegularFile(configPath)) {
            builder.error("Config", "missing " + configPath
                    + ": run pw mcp init --ide vscode, or start the server from your IDE (the first start writes safe defaults)");
            return;
        }
        McpProjectConfig config;
        try {
            config = McpProjectConfig.parse(configPath);
            builder.ok("Config", "schema=" + config.schemaVersion() + ", version=" + config.version());
        } catch (IOException | RuntimeException e) {
            builder.error("Config", e.getMessage());
            return;
        }

        McpDistributionPaths paths = McpDistributionPaths.defaultPaths();
        Path stateRoot = configPath.toAbsolutePath().normalize().getParent();
        McpExposurePolicy.Policy exposure = loadExposurePolicy(builder, stateRoot);
        checkVersion(builder, paths, config);
        checkChecksum(builder, paths, config);
        checkSignature(builder, paths, config);
        checkManifest(builder, paths, config);
        checkLauncher(builder, paths);
        checkRuntime(builder, config, projectRoot, stateRoot, paths);
        checkAuditChainKeyMigration(builder, stateRoot, config);
        checkOutboundTestSwitch(builder, projectRoot);
        checkIdeConfig(builder, projectRoot, configPath);
        smokeTest(builder, paths, config, configPath, timeoutMs, exposure);
    }

    /**
     * 载入暴露面策略：文件写错是 ERROR（否则等于没检查），但仍用内置基线继续跑完其余项，
     * 让用户一次看到全部问题。
     */
    private static McpExposurePolicy.Policy loadExposurePolicy(Builder builder, Path stateRoot) {
        try {
            return McpExposurePolicy.load(stateRoot);
        } catch (IOException | RuntimeException e) {
            builder.error("Exposure policy", e.getMessage());
            return McpExposurePolicy.builtIn();
        }
    }

    private static void checkVersion(Builder builder, McpDistributionPaths paths, McpProjectConfig config) {
        try {
            McpLocalState.ensureInstalled(paths, config.version());
            String current = McpLocalState.currentVersion(paths);
            if (!config.version().equals(current)) {
                builder.error("Version", "current version " + current + " does not match config.version " + config.version()
                        + "; run pw mcp use " + config.version());
                return;
            }
            builder.ok("Version", config.version() + " is installed and current");
        } catch (IOException | RuntimeException e) {
            builder.error("Version", e.getMessage());
        }
    }

    private static void checkChecksum(Builder builder, McpDistributionPaths paths, McpProjectConfig config) {
        if (!config.hasChecksum()) {
            builder.error("Checksum", "config.checksum is missing or still the template placeholder; write the externally supplied sha256");
            return;
        }
        try {
            McpInstallReceipt receipt = McpInstallReceipt.read(paths.receiptFile(config.version()));
            if (!McpChecksums.same(config.checksum(), receipt.archiveSha256())) {
                builder.error("Checksum", "config.checksum does not match the install receipt");
            } else {
                builder.ok("Checksum", "sha256 matches");
            }
        } catch (IOException | RuntimeException e) {
            builder.error("Checksum", e.getMessage());
        }
    }

    private static void checkSignature(Builder builder, McpDistributionPaths paths, McpProjectConfig config) {
        try {
            McpManifestSignatures.verify(paths.versionDir(config.version()));
            builder.ok("Manifest signature", "manifest signature matches the configured public key");
        } catch (IOException | RuntimeException e) {
            builder.error("Manifest signature", e.getMessage());
        }
    }

    private static void checkManifest(Builder builder, McpDistributionPaths paths, McpProjectConfig config) {
        Path manifest = paths.versionDir(config.version()).resolve("manifest.json");
        if (!Files.isRegularFile(manifest)) {
            builder.error("Manifest", "missing " + manifest);
            return;
        }
        try {
            McpArtifactManifest parsed = McpArtifactManifest.parse(manifest);
            McpClasspath.validate(paths.versionDir(config.version()), parsed);
            McpLauncherArgs.validate(paths.versionDir(config.version()));
            builder.ok("Manifest", "manifest/classpath/launcher.args and "
                    + parsed.classpath().size() + " jars are in place");
        } catch (IOException | RuntimeException e) {
            builder.error("Manifest", e.getMessage());
        }
    }

    private static void checkLauncher(Builder builder, McpDistributionPaths paths) {
        if (!Files.isRegularFile(paths.shimPosix()) && !Files.isRegularFile(paths.shimWindows())) {
            builder.error("Launcher", "the pw-mcp shim is missing");
            return;
        }
        String path = System.getenv("PATH");
        Path bin = paths.bin().toAbsolutePath().normalize();
        boolean onPath = false;
        int unresolvable = 0;
        if (path != null) {
            for (String part : path.split(java.io.File.pathSeparator, -1)) {
                //  Windows 的 PATH 常见带引号的条目（"C:\Program Files\..."）；Path.of 遇到引号会抛
                //  InvalidPathException，而它是 RuntimeException——一条坏条目就会把整个 doctor 掀翻。
                String candidate = part.trim();
                if (candidate.length() >= 2 && candidate.startsWith("\"") && candidate.endsWith("\"")) {
                    candidate = candidate.substring(1, candidate.length() - 1);
                }
                if (candidate.isEmpty()) {
                    continue;
                }
                try {
                    if (Path.of(candidate).toAbsolutePath().normalize().equals(bin)) {
                        onPath = true;
                        break;
                    }
                } catch (RuntimeException ignored) {
                    //  非法条目（引号/非法字符）等价于这条没有指向任何目录；但要能解释结论，得留个计数。
                    unresolvable++;
                }
            }
        }
        if (onPath) {
            builder.ok("Launcher", "pw-mcp is installed and on PATH");
        } else {
            builder.warn("Launcher", "shim installed, but " + paths.bin() + " is not on PATH"
                    + (unresolvable > 0 ? " (" + unresolvable + " PATH entries are not valid paths)" : ""));
        }
    }

    private static void checkRuntime(Builder builder, McpProjectConfig config, Path projectRoot,
                                     Path stateRoot, McpDistributionPaths paths) {
        if (Runtime.version().feature() < 17) {
            builder.error("Java", "Java 17+ required, found " + Runtime.version());
        } else {
            builder.ok("Java", Runtime.version().toString());
        }
        if (config.origins().isEmpty()) {
            String env = System.getenv(McpConfig.ORIGINS_ENV);
            String detail = env == null || env.isBlank()
                    ? "origins is empty; effective source=config (none); the check tool fails closed"
                    : "origins is empty; effective source=config (none); inherited "
                            + McpConfig.ORIGINS_ENV + " is ignored";
            builder.warn("Origin allowlist", detail);
        } else {
            builder.ok("Origin allowlist",
                    "effective source=config; " + String.join(",", config.origins()));
        }
        checkAliases(builder, config);
        if (config.browser().enabled()) {
            Path libDir = paths.libDir(config.version());
            try (Stream<Path> jars = Files.list(libDir)) {
                boolean hostJar = jars.anyMatch(path -> path.getFileName().toString()
                        .startsWith("pw-web-ui-") && path.getFileName().toString().endsWith(".jar"));
                if (hostJar) {
                    builder.ok("Browser", "the installed version contains the framework browser host jar");
                } else {
                    builder.error("Browser", "installed version is missing the pw-web-ui jar: " + libDir);
                }
            } catch (IOException e) {
                builder.error("Browser", "cannot read the installed lib directory: " + libDir);
            }
        } else {
            builder.ok("Browser", "disabled; browser tools are not exposed");
        }
        checkDir(builder, stateRoot, config.audit().dir(), "Audit dir",
                McpGovernanceConfig.DEFAULT_AUDIT_FILE_NAME);
        checkDir(builder, stateRoot, config.approval().dir(), "Approval dir",
                McpGovernanceConfig.DEFAULT_APPROVAL_FILE_NAME);
        Path key = McpGovernanceConfig.defaultSigningKeyFile().toAbsolutePath().normalize();
        Path root = projectRoot.toAbsolutePath().normalize();
        if (key.startsWith(root)) {
            builder.error("Signing key", "signing key must not live inside the repo: " + key);
        } else if (!Files.isRegularFile(key)) {
            builder.error("Signing key", "signing key missing: " + key + "; run pw mcp init first");
        } else {
            builder.ok("Signing key", "signing key is outside the repo: " + key);
        }
    }

    private static void checkAliases(Builder builder, McpProjectConfig config) {
        var aliases = config.aliases();
        boolean hasEnv = !aliases.envProfiles().isEmpty();
        boolean hasUsers = !aliases.usersByEnv().isEmpty();
        if (!hasEnv && !hasUsers) {
            builder.warn("Alias allowlist", "aliases not configured; env/user output falls back to framework defaults, consider adding non-secret aliases");
        } else if (!hasEnv && hasUsers) {
            builder.error("Alias allowlist", "usersByEnv is set but envProfiles is empty");
        } else {
            boolean unknownEnv = aliases.usersByEnv().keySet().stream()
                    .anyMatch(env -> !aliases.envProfiles().contains(env));
            if (unknownEnv) {
                builder.error("Alias allowlist", "usersByEnv contains env aliases outside envProfiles");
            } else {
                builder.ok("Alias allowlist", "env=" + aliases.envProfiles().size()
                        + ", userGroups=" + aliases.usersByEnv().size());
            }
        }
        if (config.redaction().internalHostSuffixes().isEmpty()) {
            builder.warn("Domain redaction", "redaction.internalHostSuffixes not configured; internal host names are not masked in MCP output");
        } else {
            builder.ok("Domain redaction", config.redaction().internalHostSuffixes().size() + " internal host suffixes configured");
        }
    }

    private static void checkDir(Builder builder, Path root, String dir, String label, String fileName) {
        if (dir == null || dir.isBlank() || dir.contains("..")) {
            builder.error(label, "must be a safe path relative to the repo: " + dir);
            return;
        }
        Path relative;
        try {
            relative = Path.of(dir);
        } catch (RuntimeException e) {
            builder.error(label, "must be a safe path relative to the repo: " + dir);
            return;
        }
        //  盘符相对路径（Windows 的 "C:pw"）isAbsolute() 为 false 却会落到盘符当前目录，
        //  与 launch 期的同名校验保持同一口径。
        if (relative.isAbsolute() || relative.getRoot() != null) {
            builder.error(label, "must be a safe path relative to the repo: " + dir);
            return;
        }
        Path file = root.resolve(dir).resolve(fileName).normalize();
        Path parent = file.getParent();
        if (parent == null) {
            builder.error(label, "cannot resolve directory: " + dir);
            return;
        }
        //  doctor 只做诊断，不建目录：一次"检查"顺手改磁盘，会让排障结果依赖执行顺序，
        //  也让只读现场（镜像、审计快照）跑不动。缺目录就照实说，首次写入时自然会建。
        if (!Files.isDirectory(parent)) {
            Path existing = parent;
            while (existing != null && !Files.exists(existing)) {
                existing = existing.getParent();
            }
            if (existing == null || !Files.isWritable(existing)) {
                builder.error(label, "directory does not exist and cannot be created: " + parent);
            } else {
                builder.warn(label, "directory does not exist yet, created on first write: " + parent);
            }
            return;
        }
        if (!Files.isWritable(parent)) {
            builder.error(label, "directory is not writable: " + parent);
        } else {
            builder.ok(label, parent.toString());
        }
    }

    /** 升级现场更可能先跑 doctor：把审计链密钥位置迁移提示接到同一个入口。 */
    private static void checkAuditChainKeyMigration(Builder builder, Path stateRoot,
                                                   McpProjectConfig config) {
        Path auditFile = stateRoot.resolve(config.audit().dir())
                .resolve(McpGovernanceConfig.DEFAULT_AUDIT_FILE_NAME).normalize();
        String hint = McpGovernanceConfig.auditChainKeyMigrationHint(auditFile);
        if (hint != null) {
            builder.warn("Audit chain key", hint);
        }
    }

    /** 测试用回环放行开关不能在审计链里隐身；doctor 从 IDE 启动参数与当前进程双重判定。 */
    private static void checkOutboundTestSwitch(Builder builder, Path projectRoot) {
        Map<String, String> properties = new HashMap<>();
        Path ide = McpProjectHome.clientConfigFile(projectRoot).toAbsolutePath().normalize();
        if (Files.isRegularFile(ide)) {
            try {
                JsonNode node = MAPPER.readTree(Files.readString(ide, StandardCharsets.UTF_8));
                JsonNode pw = McpIdeConfigEditor.serverOf(node, McpIdeConfigEditor.SERVER_KEY);
                if (pw != null) {
                    for (JsonNode arg : pw.path("args")) {
                        String text = arg.asText("");
                        int separator = text.indexOf('=');
                        if (text.startsWith("-D") && separator > 2) {
                            properties.put(text.substring(2, separator),
                                    text.substring(separator + 1).trim());
                        }
                    }
                }
            } catch (IOException | RuntimeException e) {
                //  容器畸形不是"没配开关"：降级成 WARN 会让人以为生产态仍然安全。
                builder.error("Outbound loopback",
                        "cannot verify the outbound loopback switch: " + e.getMessage());
            }
        }
        boolean enabled = McpConfig.outboundTestAllowLoopback(properties);
        if (enabled) {
            builder.warn("Outbound loopback", "-D" + McpConfig.OUTBOUND_TEST_ALLOW_LOOPBACK_PROPERTY
                    + "=true is for local testing only; never set it in production MCP config, otherwise loopback targets are no longer blocked");
        } else {
            builder.ok("Outbound loopback", "not enabled (production default)");
        }
    }

    private static void checkIdeConfig(Builder builder, Path projectRoot, Path configPath) {
        Path ide = McpProjectHome.clientConfigFile(projectRoot).toAbsolutePath().normalize();
        if (!Files.isRegularFile(ide)) {
            builder.warn("Client config", "not generated yet; run pw mcp print --repo . (it stays under "
                    + McpProjectHome.describe(projectRoot) + ", out of the repo)");
            return;
        }
        try {
            JsonNode node = MAPPER.readTree(Files.readString(ide, StandardCharsets.UTF_8));
            JsonNode pw = McpIdeConfigEditor.serverOf(node, McpIdeConfigEditor.SERVER_KEY);
            //  诊断的是本次 --config 指向的文件：拿默认路径比较会把正确的自定义入口误报为 stale。
            String expected = configPath.toAbsolutePath().normalize().toString();
            if (McpIdeConfigEditor.isStable(pw, expected)) {
                builder.ok("Client config", "pw points at this repo: " + ide);
            } else if (McpIdeConfigEditor.isStable(pw, DEFAULT_CONFIG)
                    || McpIdeConfigEditor.isStable(pw, McpIdeConfigEditor.WORKSPACE_PREFIX + DEFAULT_CONFIG)) {
                builder.warn("Client config", "pw still points at the retired in-repo config; re-run pw mcp print --repo .");
            } else {
                builder.warn("Client config", ide + " is stale; re-run pw mcp print --repo .");
            }
        } catch (IOException | RuntimeException e) {
            builder.error("Client config", e.getMessage());
        }
    }

    private static void smokeTest(Builder builder, McpDistributionPaths paths, McpProjectConfig config,
                                  Path configPath, int timeoutMs, McpExposurePolicy.Policy exposure) {
        Path versionDir = paths.versionDir(config.version());
        if (!Files.isDirectory(versionDir)) {
            builder.warn("stdio handshake", "version not installed, skipped");
            builder.warn("Tool exposure", "skipped: no tools/list without an installed version");
            checkSkills(builder, configPath.getParent(), List.of());
            return;
        }
        List<String> command = launcherCommand(paths, configPath);
        ExecutorService executor = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "pw-mcp-doctor-smoke");
            thread.setDaemon(true);
            return thread;
        });
        Process process = null;
        ByteArrayOutputStream childErr = new ByteArrayOutputStream();
        try {
            process = new ProcessBuilder(command).start();
            startStderrDrain(process, childErr);
            writeHandshake(process.getOutputStream());
            Future<Map<Integer, JsonNode>> future = executor.submit(readResponses(process.getInputStream()));
            Map<Integer, JsonNode> responses = future.get(timeoutMs, TimeUnit.MILLISECONDS);
            JsonNode initialize = responses.get(1);
            JsonNode tools = responses.get(2);
            if (initialize == null || !initialize.path("result").has("protocolVersion")) {
                builder.error("stdio handshake", "initialize returned no protocolVersion");
            } else if (tools == null || !tools.path("result").path("tools").isArray()) {
                builder.error("stdio handshake", "tools/list returned no tools array");
            } else {
                builder.ok("stdio handshake", mappedProtocolVersion(initialize)
                        + ", tools=" + tools.path("result").path("tools").size());
                checkExposure(builder, tools.path("result").path("tools"), exposure);
                checkSkills(builder, configPath.getParent(), toolNames(tools.path("result").path("tools")));
            }
        } catch (TimeoutException e) {
            builder.error("stdio handshake", "timed out after " + timeoutMs + "ms"
                    + stderrTail(childErr));
        } catch (ExecutionException e) {
            builder.error("stdio handshake", "failed to read the response: " + e.getCause()
                    + stderrTail(childErr));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            builder.error("stdio handshake", "interrupted");
        } catch (IOException | RuntimeException e) {
            builder.error("stdio handshake", e.getMessage());
        } finally {
            executor.shutdownNow();
            //  与取提交人同一套有界收尾：强制结束 + 等待确认 + 关管道。
            McpLauncher.stopProcessQuietly(process);
        }
    }

    /**
     * 暴露面检查：以客户端实际拿到的 {@code tools/list} 为依据，而不是再枚举一遍常量。
     *
     * <p>断言四件事：人工执行链与源码面（impact/approve/gen/...）没有上桌、没有文件系统形状的入参名、
     * 不可信输入只走两个固定身份、以及每个工具都能归入内置基线或被外部策略显式放行。摘要行给计数，
     * 明细行给原因，避免"只报一个总数，出了事还要自己猜是哪个工具"。</p>
     */
    private static void checkExposure(Builder builder, JsonNode tools, McpExposurePolicy.Policy policy) {
        McpExposurePolicy.Report report = McpExposurePolicy.evaluate(tools, policy);
        //  摘要行只报"清单与来源"，级别固定 OK：真正的问题由下面的逐条 finding 计数，
        //  否则一次违规会被算成两个 error，CI 上的 errors=N 就不准了。
        builder.ok("Tool exposure", report.summary(policy));
        for (McpExposurePolicy.Finding finding : report.findings()) {
            builder.add(finding.level(), "Tool exposure", finding.message());
        }
    }

    /**
     * Skill 检查：随包的三份能力说明书在不在、frontmatter 是否成立、是否覆盖了当前工具面。
     *
     * <p>为什么值得单列一条：Skill 坏掉是<b>零症状故障</b>——frontmatter 少一个字段客户端就不加载，
     * 新增工具没写进说明书模型就开始瞎猜入口，而服务端一切正常。这类问题只能靠显式断言发现。</p>
     *
     * @param exposedTools 当前 {@code tools/list} 的工具名；空表示没拿到列表，只做结构校验
     */
    private static void checkSkills(Builder builder, Path stateRoot, List<String> exposedTools) {
        List<SkillCatalog.Skill> skills;
        try {
            skills = SkillCatalog.all();
        } catch (IOException e) {
            builder.error("Skills", e.getMessage());
            return;
        }
        Path installed = stateRoot == null ? null : stateRoot.resolve("skills");
        List<String> problems = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        for (SkillCatalog.Skill skill : skills) {
            SkillCatalog.Verdict verdict = SkillCatalog.verify(skill, exposedTools);
            if (!verdict.ok()) {
                problems.add(verdict.error());
            }
            if (verdict.warning() != null) {
                warnings.add(verdict.warning());
            }
        }
        if (!problems.isEmpty()) {
            problems.forEach(problem -> builder.error("Skills", problem));
        } else {
            String scope = exposedTools == null || exposedTools.isEmpty()
                    ? "structure ok"
                    : exposedTools.size() + " tools documented";
            builder.ok("Skills", skills.size() + " shipped (" + scope + ")"
                    + (installed == null ? "" : ", home=" + installed));
        }
        warnings.forEach(warning -> builder.warn("Skills", warning));
        reportStaleCopies(builder, skills, installed);
    }

    /** 状态根里落过一份副本：内容跟包里不一致时提醒重跑 setup，而不是让客户端读旧说明。 */
    private static void reportStaleCopies(Builder builder, List<SkillCatalog.Skill> skills, Path installed) {
        if (installed == null || !Files.isDirectory(installed)) {
            return;
        }
        for (SkillCatalog.Skill skill : skills) {
            Path copy = installed.resolve(skill.name()).resolve(SkillCatalog.FILE_NAME);
            if (!Files.isRegularFile(copy)) {
                continue;
            }
            try {
                if (!Files.readString(copy, StandardCharsets.UTF_8).equals(skill.body())) {
                    builder.warn("Skills", "stale copy of " + skill.name() + " in " + installed
                            + "; re-run pw mcp setup to refresh it");
                }
            } catch (IOException e) {
                builder.warn("Skills", "cannot read " + copy + ": " + e.getMessage());
            }
        }
    }

    /** 从 {@code tools/list} 提取工具名，供 Skill 覆盖度校验使用。 */
    private static List<String> toolNames(JsonNode tools) {
        List<String> names = new ArrayList<>();
        if (tools != null && tools.isArray()) {
            for (JsonNode tool : tools) {
                String name = tool.path("name").asText("");
                if (!name.isBlank()) {
                    names.add(name);
                }
            }
        }
        return names;
    }

    /**
     * 冒烟必须走 IDE 实际使用的稳定 shim，绕过 shim 会漏掉启动入口故障。
     */
    private static List<String> launcherCommand(McpDistributionPaths paths, Path configPath) {
        return launcherCommand(paths, configPath, java.io.File.separatorChar == '\\');
    }

    /** 子进程 stderr 只保留尾部若干字节：够排障，又不把整段日志塞进检查项。 */
    private static final int MAX_SMOKE_STDERR_BYTES = 8192;

    /**
     * 必须持续消费子进程的 stderr。
     *
     * <p>桥的诊断与审计都写 stderr；父进程只读 stdout 时，子进程一旦写满管道缓冲（Windows 约 4KB）
     * 就阻塞在 write，而父进程正阻塞在等待 stdout 的 {@code future.get(timeout)} 上。结果是：
     * 一个"配置有问题、日志特别多"的现场被报成"握手超时"，真实原因反而被吞掉。这里起一条守护线程
     * 排空 stderr 并留尾部，超时与读失败时一并打印。</p>
     */
    private static void startStderrDrain(Process process, ByteArrayOutputStream sink) {
        Thread thread = new Thread(() -> {
            byte[] buffer = new byte[4096];
            try (InputStream stream = process.getErrorStream()) {
                int read;
                while ((read = stream.read(buffer)) != -1) {
                    synchronized (sink) {
                        int room = MAX_SMOKE_STDERR_BYTES - sink.size();
                        if (room > 0) {
                            sink.write(buffer, 0, Math.min(read, room));
                        }
                    }
                }
            } catch (IOException e) {
                //  管道中途断开：把失败本身留在尾部，否则 doctor 打出来的 stderr 尾部看起来像"一切正常"。
                synchronized (sink) {
                    if (sink.size() < MAX_SMOKE_STDERR_BYTES) {
                        sink.writeBytes(("\n[doctor][warn] stderr drain stopped: " + e + "\n")
                                .getBytes(StandardCharsets.UTF_8));
                    }
                }
            }
        }, "pw-mcp-doctor-stderr");
        thread.setDaemon(true);
        thread.start();
    }

    private static String stderrTail(ByteArrayOutputStream sink) {
        String text;
        synchronized (sink) {
            text = sink.toString(StandardCharsets.UTF_8).trim();
        }
        if (text.isEmpty()) {
            return "";
        }
        String[] lines = text.split("\\R");
        int from = Math.max(0, lines.length - 5);
        return "; stderr tail: " + String.join(" | ", List.of(lines).subList(from, lines.length));
    }

    /**
     * 冒烟启动命令：shim 与每个参数都作为独立元素交给 {@link ProcessBuilder}。
     *
     * <p>Windows 下绝不把配置路径拼进 {@code cmd.exe /c} 的字符串——路径中的 {@code "}、
     * {@code &} 等字符会变成命令分隔符，从而执行额外命令。Windows 的 {@code .cmd} 由
     * CreateProcess 自行经 cmd.exe 解析，参数数组由进程层逐元素转义，注入面随之消失。</p>
     */
    static List<String> launcherCommand(McpDistributionPaths paths, Path configPath, boolean windows) {
        String config = configPath.toAbsolutePath().normalize().toString();
        String shim = windows ? paths.shimWindows().toString() : paths.shimPosix().toString();
        return List.of(shim, "serve", "--config", config);
    }

    private static String mappedProtocolVersion(JsonNode initialize) {
        return initialize.path("result").path("protocolVersion").asText(McpProtocol.PROTOCOL_VERSION);
    }

    private static void writeHandshake(OutputStream stdin) throws IOException {
        ObjectNode initialize = MAPPER.createObjectNode();
        initialize.put("jsonrpc", "2.0");
        initialize.put("id", 1);
        initialize.put("method", "initialize");
        ObjectNode params = initialize.putObject("params");
        params.put("protocolVersion", McpProtocol.PROTOCOL_VERSION);
        params.putObject("capabilities");
        ObjectNode clientInfo = params.putObject("clientInfo");
        clientInfo.put("name", "pw-doctor");
        clientInfo.put("version", "1");

        ObjectNode tools = MAPPER.createObjectNode();
        tools.put("jsonrpc", "2.0");
        tools.put("id", 2);
        tools.put("method", "tools/list");
        tools.putObject("params");

        stdin.write((MAPPER.writeValueAsString(initialize) + "\n"
                + MAPPER.writeValueAsString(tools) + "\n").getBytes(StandardCharsets.UTF_8));
        stdin.flush();
        stdin.close();
    }

    private static Callable<Map<Integer, JsonNode>> readResponses(java.io.InputStream stdout) {
        return () -> {
            Map<Integer, JsonNode> responses = new HashMap<>();
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(stdout, StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null
                        && (!responses.containsKey(1) || !responses.containsKey(2))) {
                    JsonNode node;
                    try {
                        node = MAPPER.readTree(line);
                    } catch (IOException e) {
                        continue;
                    }
                    if (node != null && node.has("id")) {
                        responses.put(node.path("id").asInt(), node);
                    }
                }
            }
            return responses;
        };
    }

    private static final class Builder {

        private final List<Check> checks = new ArrayList<>();

        void ok(String name, String message) {
            checks.add(new Check(Level.OK, name, message));
        }

        void add(Level level, String name, String message) {
            checks.add(new Check(level, name, message));
        }

        void warn(String name, String message) {
            checks.add(new Check(Level.WARN, name, message));
        }

        void error(String name, String message) {
            checks.add(new Check(Level.ERROR, name, message));
        }

        Report build() {
            return new Report(List.copyOf(checks));
        }
    }
}
