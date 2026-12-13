package com.hsbc.cmb.hk.dbb.automation.framework.cli.mcp;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpDistributionPaths;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpIdeConfigEditor;
import com.hsbc.cmb.hk.dbb.automation.framework.cli.PwCli;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

/**
 * {@code pw mcp print}：输出与客户端无关的 stdio 定义，由使用者自己贴进 Cursor /
 * Claude Desktop / VS Code / IntelliJ IDEA 等任意 MCP 客户端。
 *
 * <p>框架不再替某个 IDE 写配置文件——{@code .vscode/mcp.json} 只对 VS Code 生效，
 * 写它等于把接入方式绑死在一个客户端上。这里只给标准三要素：command、args、config。</p>
 *
 * <p>两种形态：</p>
 * <ul>
 *   <li>默认 {@code shim}：command 指向 {@code ~/.pw/mcp/bin/pw-mcp.cmd}，切版本自动生效；
 *       Windows 上如果客户端本身是 Java 进程（如 IntelliJ），它无法直接 spawn {@code .cmd}，
 *       会报「不是有效的 Win32 应用程序」。</li>
 *   <li>{@code --format java}：command 直接是绝对路径的 {@code java}，args 用
 *       {@code @launcher.args} 传 classpath。不依赖 PATH、不依赖 cmd 引号规则，路径带空格也成立。</li>
 * </ul>
 *
 * <p>浏览器档（{@code .pw-mcp/config.browser.json}）存在时自动追加第二条 server，
 * 使用者一次拷走，不用为「再开一个 server」回到框架仓。</p>
 */
public final class McpPrintOperation {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String CONFIG_RELATIVE = ".pw-mcp/config.json";
    private static final String BROWSER_CONFIG_RELATIVE = ".pw-mcp/config.browser.json";
    private static final String FORMAT_SHIM = "shim";
    private static final String FORMAT_JAVA = "java";

    private McpPrintOperation() {
    }

    /** 打印可直接粘贴的 JSON（stdout 只有 JSON，说明走 stderr，便于重定向）。 */
    public static int print(McpRequest request, PrintStream out, PrintStream err) throws IOException {
        McpDistributionPaths paths = McpDistributionPaths.defaultPaths();
        Path config = request.repoRoot().resolve(CONFIG_RELATIVE).toAbsolutePath().normalize();
        Path browserConfig = request.repoRoot().resolve(BROWSER_CONFIG_RELATIVE).toAbsolutePath().normalize();
        Path argFile = FORMAT_JAVA.equalsIgnoreCase(request.format()) ? currentArgFile(paths) : null;

        ObjectNode root = MAPPER.createObjectNode();
        ObjectNode servers = root.putObject("mcpServers");
        if (argFile != null) {
            putJavaServer(servers, McpIdeConfigEditor.SERVER_KEY, argFile, config);
        } else {
            putShimServer(servers, McpIdeConfigEditor.SERVER_KEY, paths, config);
        }

        boolean hasBrowser = Files.isRegularFile(browserConfig);
        if (hasBrowser) {
            if (argFile != null) {
                putJavaServer(servers, McpBrowserOperation.BROWSER_SERVER_KEY, argFile, browserConfig);
            } else {
                putShimServer(servers, McpBrowserOperation.BROWSER_SERVER_KEY, paths, browserConfig);
            }
        }

        out.println(MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(root));
        out.flush();

        err.println("[pw-mcp] This is the transport-neutral stdio definition: Cursor / Claude Desktop / IntelliJ IDEA use mcpServers.");
        err.println("[pw-mcp] --config is an absolute path, so the server starts regardless of the client working directory.");
        if (argFile != null) {
            err.println("[pw-mcp] java form: command is an absolute java path, no PATH lookup; re-run this command after a version change.");
        } else if (FORMAT_JAVA.equalsIgnoreCase(request.format())) {
            err.println("[pw-mcp] cannot read " + describeArgFile(paths) + ", fell back to the shim form; make sure a version is selected via pw mcp use.");
        } else {
            err.println("[pw-mcp] If the client itself runs on the JVM (IntelliJ IDEA / Junie), use --format java: it cannot spawn a .cmd.");
        }
        if (Files.notExists(config)) {
            err.println("[pw-mcp] note: " + config + " does not exist yet; run pw mcp setup (or init --ide none) first.");
        }
        if (hasBrowser) {
            err.println("[pw-mcp] pw-browser (browser profile) is included; it is an independent chain with its own allowlist.");
        }
        return PwCli.EXIT_OK;
    }

    private static void putShimServer(ObjectNode servers, String key, McpDistributionPaths paths, Path config) {
        Path shim = (java.io.File.separatorChar == '\\' ? paths.shimWindows() : paths.shimPosix())
                .toAbsolutePath().normalize();
        ObjectNode server = servers.putObject(key);
        server.put("command", shim.toString());
        ArrayNode args = server.putArray("args");
        args.add("serve");
        args.add("--config");
        args.add(config.toString());
    }

    private static void putJavaServer(ObjectNode servers, String key, Path argFile, Path config) {
        ObjectNode server = servers.putObject(key);
        server.put("command", javaExecutable().toString());
        ArrayNode args = server.putArray("args");
        args.add("@" + argFile.toString());
        args.add("serve");
        args.add("--config");
        args.add(config.toString());
    }

    /** 当前 JVM 的 java 可执行文件：绝对路径，不依赖 PATH。 */
    private static Path javaExecutable() {
        String home = System.getProperty("java.home");
        String exe = java.io.File.separatorChar == '\\' ? "java.exe" : "java";
        return Path.of(home, "bin", exe).toAbsolutePath().normalize();
    }

    /** 当前版本的 {@code launcher.args}；没有当前版本时返回 null，由调用方退回 shim。 */
    private static Path currentArgFile(McpDistributionPaths paths) {
        try {
            Path marker = paths.currentVersionFile();
            if (!Files.isRegularFile(marker)) {
                return null;
            }
            String version = Files.readString(marker).trim();
            if (version.isEmpty()) {
                return null;
            }
            Path argFile = paths.versionDir(version).resolve("launcher.args");
            return Files.isRegularFile(argFile) ? argFile.toAbsolutePath().normalize() : null;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private static String describeArgFile(McpDistributionPaths paths) {
        return paths.currentVersionFile().toAbsolutePath().normalize().toString();
    }

    /** 供 usage 文本复用，避免两处写法漂移。 */
    static String supportedFormats() {
        return FORMAT_SHIM + "|" + FORMAT_JAVA;
    }

    public static String normalizeFormat(String raw) {
        String value = raw == null ? FORMAT_SHIM : raw.trim().toLowerCase(Locale.ROOT);
        return FORMAT_JAVA.equals(value) ? FORMAT_JAVA : FORMAT_SHIM;
    }
}