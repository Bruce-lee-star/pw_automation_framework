package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.McpConfig;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.McpProtocol;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.McpGovernanceConfig;

import java.io.BufferedReader;
import java.io.IOException;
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
    private static final String IDE_CONFIG = ".vscode/mcp.json";
    private static final String DEFAULT_CONFIG = ".pw-mcp/config.json";
    private static final int DEFAULT_TIMEOUT_MS = 10_000;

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
        return check(projectRoot, projectRoot.resolve(DEFAULT_CONFIG), DEFAULT_TIMEOUT_MS);
    }

    /** 执行诊断。 */
    public static Report check(Path projectRoot, Path configPath, int timeoutMs) {
        Builder builder = new Builder();
        if (!Files.isRegularFile(configPath)) {
            builder.error("配置", "缺少 " + configPath + "，先执行 pw mcp init --ide vscode");
            return builder.build();
        }
        McpProjectConfig config;
        try {
            config = McpProjectConfig.parse(configPath);
            builder.ok("配置", "schema=" + config.schemaVersion() + ", version=" + config.version());
        } catch (IOException | RuntimeException e) {
            builder.error("配置", e.getMessage());
            return builder.build();
        }

        McpDistributionPaths paths = McpDistributionPaths.defaultPaths();
        checkVersion(builder, paths, config);
        checkChecksum(builder, paths, config);
        checkSignature(builder, paths, config);
        checkManifest(builder, paths, config);
        checkLauncher(builder, paths);
        checkRuntime(builder, config, projectRoot, paths);
        checkAuditChainKeyMigration(builder, projectRoot, config);
        checkOutboundTestSwitch(builder, projectRoot);
        checkIdeConfig(builder, projectRoot);
        smokeTest(builder, paths, config, configPath, timeoutMs);
        return builder.build();
    }

    private static void checkVersion(Builder builder, McpDistributionPaths paths, McpProjectConfig config) {
        try {
            McpLocalState.ensureInstalled(paths, config.version());
            String current = McpLocalState.currentVersion(paths);
            if (!config.version().equals(current)) {
                builder.error("版本", "当前版本 " + current + " 与 config.version " + config.version()
                        + " 不一致；执行 pw mcp use " + config.version());
                return;
            }
            builder.ok("版本", config.version() + " 已安装且为当前版本");
        } catch (IOException | RuntimeException e) {
            builder.error("版本", e.getMessage());
        }
    }

    private static void checkChecksum(Builder builder, McpDistributionPaths paths, McpProjectConfig config) {
        if (!config.hasChecksum()) {
            builder.error("校验值", "config.checksum 缺失或仍是模板占位符；必须写入外部提供的 sha256");
            return;
        }
        try {
            McpInstallReceipt receipt = McpInstallReceipt.read(paths.receiptFile(config.version()));
            if (!McpChecksums.same(config.checksum(), receipt.archiveSha256())) {
                builder.error("校验值", "config.checksum 与安装回执不一致");
            } else {
                builder.ok("校验值", "sha256 一致");
            }
        } catch (IOException | RuntimeException e) {
            builder.error("校验值", e.getMessage());
        }
    }

    private static void checkSignature(Builder builder, McpDistributionPaths paths, McpProjectConfig config) {
        try {
            McpManifestSignatures.verify(paths.versionDir(config.version()));
            builder.ok("清单签名", "manifest 签名与配置公钥一致");
        } catch (IOException | RuntimeException e) {
            builder.error("清单签名", e.getMessage());
        }
    }

    private static void checkManifest(Builder builder, McpDistributionPaths paths, McpProjectConfig config) {
        Path manifest = paths.versionDir(config.version()).resolve("manifest.json");
        if (!Files.isRegularFile(manifest)) {
            builder.error("清单", "缺少 " + manifest);
            return;
        }
        try {
            McpArtifactManifest parsed = McpArtifactManifest.parse(manifest);
            McpClasspath.validate(paths.versionDir(config.version()), parsed);
            McpLauncherArgs.validate(paths.versionDir(config.version()));
            builder.ok("清单", "manifest/classpath/launcher.args 与 "
                    + parsed.classpath().size() + " 个 jar 就绪");
        } catch (IOException | RuntimeException e) {
            builder.error("清单", e.getMessage());
        }
    }

    private static void checkLauncher(Builder builder, McpDistributionPaths paths) {
        if (!Files.isRegularFile(paths.shimPosix()) && !Files.isRegularFile(paths.shimWindows())) {
            builder.error("启动器", "pw-mcp shim 不存在");
            return;
        }
        String path = System.getenv("PATH");
        boolean onPath = path != null
                && java.util.Arrays.stream(path.split(java.io.File.pathSeparator, -1))
                .anyMatch(part -> Path.of(part).toAbsolutePath().normalize().equals(paths.bin()));
        if (onPath) {
            builder.ok("启动器", "pw-mcp 已就绪且在 PATH");
        } else {
            builder.warn("启动器", "shim 已安装，但 " + paths.bin() + " 不在 PATH");
        }
    }

    private static void checkRuntime(Builder builder, McpProjectConfig config, Path projectRoot,
                                     McpDistributionPaths paths) {
        if (Runtime.version().feature() < 17) {
            builder.error("Java", "需要 Java 17+，实际 " + Runtime.version());
        } else {
            builder.ok("Java", Runtime.version().toString());
        }
        if (config.origins().isEmpty()) {
            builder.warn("来源白名单", "origins 为空，check 工具会 fail-closed 拒绝执行");
        } else {
            builder.ok("来源白名单", String.join(",", config.origins()));
        }
        checkAliases(builder, config);
        if (config.browser().enabled()) {
            Path libDir = paths.libDir(config.version());
            try (Stream<Path> jars = Files.list(libDir)) {
                boolean hostJar = jars.anyMatch(path -> path.getFileName().toString()
                        .startsWith("pw-web-ui-") && path.getFileName().toString().endsWith(".jar"));
                if (hostJar) {
                    builder.ok("浏览器", "已安装版本包含框架封装的浏览器宿主 jar");
                } else {
                    builder.error("浏览器", "已安装版本缺少 pw-web-ui jar：" + libDir);
                }
            } catch (IOException e) {
                builder.error("浏览器", "无法读取已安装版本的 lib 目录：" + libDir);
            }
        } else {
            builder.ok("浏览器", "已禁用，MCP 不暴露浏览器工具");
        }
        checkDir(builder, projectRoot, config.audit().dir(), "审计目录",
                McpGovernanceConfig.DEFAULT_AUDIT_FILE_NAME);
        checkDir(builder, projectRoot, config.approval().dir(), "审批目录",
                McpGovernanceConfig.DEFAULT_APPROVAL_FILE_NAME);
        Path key = McpGovernanceConfig.defaultSigningKeyFile().toAbsolutePath().normalize();
        Path root = projectRoot.toAbsolutePath().normalize();
        if (key.startsWith(root)) {
            builder.error("密钥", "签名密钥不得放在业务仓库内：" + key);
        } else if (!Files.isRegularFile(key)) {
            builder.error("密钥", "签名密钥缺失：" + key + "；先执行 pw mcp init");
        } else {
            builder.ok("密钥", "签名密钥位于业务仓库外：" + key);
        }
    }

    private static void checkAliases(Builder builder, McpProjectConfig config) {
        var aliases = config.aliases();
        boolean hasEnv = !aliases.envProfiles().isEmpty();
        boolean hasUsers = !aliases.usersByEnv().isEmpty();
        if (!hasEnv && !hasUsers) {
            builder.warn("别名白名单", "未配置 aliases；env/user 将按框架既有规则出参，建议补充非秘密别名");
        } else if (!hasEnv && hasUsers) {
            builder.error("别名白名单", "usersByEnv 已配置但 envProfiles 为空");
        } else {
            boolean unknownEnv = aliases.usersByEnv().keySet().stream()
                    .anyMatch(env -> !aliases.envProfiles().contains(env));
            if (unknownEnv) {
                builder.error("别名白名单", "usersByEnv 含 envProfiles 之外的环境别名");
            } else {
                builder.ok("别名白名单", "env=" + aliases.envProfiles().size()
                        + ", userGroups=" + aliases.usersByEnv().size());
            }
        }
        if (config.redaction().internalHostSuffixes().isEmpty()) {
            builder.warn("域名遮蔽", "未配置 redaction.internalHostSuffixes；MCP 出参不会遮蔽内部域名 host");
        } else {
            builder.ok("域名遮蔽", "已配置 " + config.redaction().internalHostSuffixes().size() + " 个内部域名后缀");
        }
    }

    private static void checkDir(Builder builder, Path root, String dir, String label, String fileName) {
        if (dir == null || dir.isBlank() || Path.of(dir).isAbsolute() || dir.contains("..")) {
            builder.error(label, "必须是相对业务仓库的安全路径：" + dir);
            return;
        }
        Path file = root.resolve(dir).resolve(fileName).normalize();
        Path parent = file.getParent();
        if (parent == null || (!Files.isDirectory(parent) && !parent.toFile().mkdirs())) {
            builder.error(label, "无法创建目录：" + parent);
            return;
        }
        if (!Files.isWritable(parent)) {
            builder.error(label, "目录不可写：" + parent);
        } else {
            builder.ok(label, parent.toString());
        }
    }

    /** 升级现场更可能先跑 doctor：把审计链密钥位置迁移提示接到同一个入口。 */
    private static void checkAuditChainKeyMigration(Builder builder, Path projectRoot,
                                                   McpProjectConfig config) {
        Path auditFile = projectRoot.resolve(config.audit().dir())
                .resolve(McpGovernanceConfig.DEFAULT_AUDIT_FILE_NAME).normalize();
        String hint = McpGovernanceConfig.auditChainKeyMigrationHint(auditFile);
        if (hint != null) {
            builder.warn("审计链密钥", hint);
        }
    }

    /** 测试用回环放行开关不能在审计链里隐身；doctor 从 IDE 启动参数与当前进程双重判定。 */
    private static void checkOutboundTestSwitch(Builder builder, Path projectRoot) {
        Map<String, String> properties = new HashMap<>();
        Path ide = projectRoot.resolve(IDE_CONFIG);
        if (Files.isRegularFile(ide)) {
            try {
                JsonNode node = MAPPER.readTree(Files.readString(ide, StandardCharsets.UTF_8));
                JsonNode pw = node == null ? null : node.path("mcpServers").get(McpIdeConfigEditor.SERVER_KEY);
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
                McpProtocol.diagWarn("IDE config unreadable while checking outbound switch: " + e);
            }
        }
        boolean enabled = McpConfig.outboundTestAllowLoopback(properties);
        if (enabled) {
            builder.warn("出站回环开关", "-D" + McpConfig.OUTBOUND_TEST_ALLOW_LOOPBACK_PROPERTY
                    + "=true 仅供本机测试；生产 MCP 配置严禁设置，否则回环目标不再被拦截");
        } else {
            builder.ok("出站回环开关", "未开启（生产默认）");
        }
    }

    private static void checkIdeConfig(Builder builder, Path projectRoot) {
        Path ide = projectRoot.resolve(IDE_CONFIG);
        if (!Files.isRegularFile(ide)) {
            builder.warn("IDE 配置", "缺少 " + IDE_CONFIG + "，先执行 pw mcp init --ide vscode");
            return;
        }
        try {
            JsonNode node = MAPPER.readTree(Files.readString(ide, StandardCharsets.UTF_8));
            JsonNode pw = node == null ? null : node.path("mcpServers").get(McpIdeConfigEditor.SERVER_KEY);
            if (McpIdeConfigEditor.isStable(pw, DEFAULT_CONFIG)
                    || McpIdeConfigEditor.isStable(pw, McpIdeConfigEditor.WORKSPACE_PREFIX + DEFAULT_CONFIG)) {
                builder.ok("IDE 配置", "mcpServers.pw 使用稳定入口");
            } else {
                builder.error("IDE 配置", "mcpServers.pw 不是稳定入口，需 pw mcp init --ide vscode --force");
            }
        } catch (IOException | RuntimeException e) {
            builder.error("IDE 配置", e.getMessage());
        }
    }

    private static void smokeTest(Builder builder, McpDistributionPaths paths, McpProjectConfig config,
                                  Path configPath, int timeoutMs) {
        Path versionDir = paths.versionDir(config.version());
        if (!Files.isDirectory(versionDir)) {
            builder.warn("stdio 握手", "版本未安装，跳过");
            return;
        }
        List<String> command = launcherCommand(paths, configPath);
        ExecutorService executor = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "pw-mcp-doctor-smoke");
            thread.setDaemon(true);
            return thread;
        });
        Process process = null;
        try {
            process = new ProcessBuilder(command).start();
            writeHandshake(process.getOutputStream());
            Future<Map<Integer, JsonNode>> future = executor.submit(readResponses(process.getInputStream()));
            Map<Integer, JsonNode> responses = future.get(timeoutMs, TimeUnit.MILLISECONDS);
            JsonNode initialize = responses.get(1);
            JsonNode tools = responses.get(2);
            if (initialize == null || !initialize.path("result").has("protocolVersion")) {
                builder.error("stdio 握手", "initialize 未返回 protocolVersion");
            } else if (tools == null || !tools.path("result").path("tools").isArray()) {
                builder.error("stdio 握手", "tools/list 未返回工具数组");
            } else {
                builder.ok("stdio 握手", mappedProtocolVersion(initialize)
                        + ", tools=" + tools.path("result").path("tools").size());
            }
        } catch (TimeoutException e) {
            builder.error("stdio 握手", "超时 " + timeoutMs + "ms");
        } catch (ExecutionException e) {
            builder.error("stdio 握手", "读取响应失败：" + e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            builder.error("stdio 握手", "被中断");
        } catch (IOException | RuntimeException e) {
            builder.error("stdio 握手", e.getMessage());
        } finally {
            executor.shutdownNow();
            if (process != null && process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }

    /** 冒烟必须走 IDE 实际使用的稳定 shim，绕过 shim 会漏掉启动入口故障。 */
    private static List<String> launcherCommand(McpDistributionPaths paths, Path configPath) {
        String config = configPath.toAbsolutePath().normalize().toString();
        if (java.io.File.separatorChar == '\\') {
            return List.of("cmd.exe", "/c", paths.shimWindows().toString(),
                    "serve", "--config", config);
        }
        return List.of(paths.shimPosix().toString(), "serve", "--config", config);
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
