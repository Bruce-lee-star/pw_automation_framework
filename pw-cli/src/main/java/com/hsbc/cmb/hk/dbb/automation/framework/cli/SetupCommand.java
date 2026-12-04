package com.hsbc.cmb.hk.dbb.automation.framework.cli;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * {@code pw setup}：生成 IDE 桥的启动脚本与注册片段，替代文档里手抄 command / args / classpath 的做法。
 *
 * <h2>为什么只是"生成脚本"而不是"改 IDE 配置"</h2>
 * <p>各 IDE 的 MCP 配置路径不在本仓库可控范围内（还存在用户级 / 项目级之分），自动改写等于替用户
 * 改别人的配置文件。这里只产出两样东西：一个可以双击运行的 {@code mcp-server.cmd}，和一段可直接粘贴的
 * {@code mcpServers} 片段。</p>
 *
 * <h2>安全：写入 .cmd 的值必须过白名单</h2>
 * <p>{@code --origin} / {@code --audit-file} / {@code --browser-host} 会被拼进批处理命令行。
 * 若原样拼接，一个 {@code &} 或 {@code "} 就能在用户机器上执行任意命令。因此这三项按各自语法做
 * <b>白名单校验</b>（不是转义），不合规直接拒绝。</p>
 *
 * <h2>不覆盖原则</h2>
 * <p>目标已存在且内容不同 → 默认拒绝（退出码 2）。脚本可能被用户改过，静默覆盖等于吞掉本地调整；
 * 要覆盖必须显式 {@code --force}。</p>
 */
final class SetupCommand implements PwCommand {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 生成的启动脚本名（与文档 §15.3 约定一致）。 */
    static final String SCRIPT_NAME = "mcp-server.cmd";

    /** 默认浏览器宿主：与文档 §15.10 一致。 */
    static final String DEFAULT_BROWSER_HOST =
            "com.hsbc.cmb.hk.dbb.automation.framework.web.agent.PlaywrightBrowserToolHost";

    /** MCP 桥主类（唯一入口）。 */
    static final String MCP_MAIN_CLASS =
            "com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.McpStdioServer";

    private static final Pattern ORIGIN_ITEM = Pattern.compile("[A-Za-z0-9._-]{1,64}");
    private static final Pattern CLASS_NAME = Pattern.compile("[A-Za-z_$][A-Za-z0-9_$.]*");
    private static final Pattern SAFE_PATH = Pattern.compile("[^\"%&|<>^\\r\\n]+");

    @Override
    public String name() {
        return "setup";
    }

    @Override
    public String summary() {
        return "生成 IDE 桥启动脚本与 mcpServers 配置片段";
    }

    @Override
    public String usage() {
        return """
                用法：pw setup [options]

                生成根目录下的 mcp-server.cmd（classpath 指向 pw-cli/target/lib），
                并打印可直接粘贴的 IDE mcpServers 片段。不改写任何 IDE 配置文件。

                  --origin <a,b>        已批准来源白名单，默认 codegen（逗号分隔）
                  --audit-file <path>   审计 JSONL 路径，默认 logs\\mcp-audit.jsonl（相对根目录）
                  --browser-host <cls>  浏览器工具宿主实现类，默认 PlaywrightBrowserToolHost
                  --webmcp              追加 -Dpw.agent.webmcp.enabled=true
                  --force               目标脚本已存在且内容不同时允许覆盖
                  --json                输出机器可读结果

                退出码：0 生成或已是最新；1 参数非法；2 目标冲突（需 --force）
                """;
    }

    @Override
    public int run(CliOptions options, PrintStream out, PrintStream err) {
        options.requireOnly("origin", "audit-file", "browser-host", "webmcp", "force", "json");

        Path root = ProjectRoot.locate();
        List<String> origins = parseOrigins(options.getOr("origin", "codegen"));
        String browserHost = parseClassName(options.getOr("browser-host", DEFAULT_BROWSER_HOST));
        Path auditFile = resolveAuditFile(root, options.getOr("audit-file", "logs/mcp-audit.jsonl"));
        boolean webMcp = options.flag("webmcp");
        boolean force = options.flag("force");

        String[] auditVerdict = PathProbe.auditWritability(auditFile);
        if (auditVerdict[0] != null) {
            err.println("审计路径不可用：" + auditVerdict[0]);
            return PwCli.EXIT_INPUT;
        }

        Path script = root.resolve(SCRIPT_NAME);
        String content = renderScript(browserHost, origins, auditFile, webMcp);
        boolean existed = Files.isRegularFile(script);
        boolean updates = !existed || !content.equals(readSilently(script));
        if (existed && updates && !force) {
            err.println("目标脚本已存在且内容不同：" + script);
            err.println("确认覆盖请加 --force（脚本可能被本地改过，默认不覆盖）。");
            return PwCli.EXIT_INPUT;
        }
        if (updates) {
            writeSilently(script, content);
        }

        Map<String, Object> ideConfig = ideConfig(script);
        if (options.flag("json")) {
            out.println(toJson(script, updates, origins, browserHost, auditFile, webMcp, ideConfig));
        } else {
            printText(script, !updates, origins, browserHost, auditFile, webMcp, ideConfig, out);
        }
        return PwCli.EXIT_OK;
    }

    // ------------------------------------------------------------------
    // 参数校验（写进 .cmd 的值必须过白名单）
    // ------------------------------------------------------------------

    static List<String> parseOrigins(String raw) {
        String[] parts = raw.split(",");
        LinkedHashSet<String> origins = new LinkedHashSet<>();
        for (String part : parts) {
            String item = part.trim();
            if (item.isEmpty()) {
                continue;
            }
            if (!ORIGIN_ITEM.matcher(item).matches()) {
                throw new IllegalArgumentException("--origin 只允许字母数字与 . _ -（每项 ≤64 字符），实际：" + item);
            }
            origins.add(item);
        }
        if (origins.isEmpty()) {
            throw new IllegalArgumentException("--origin 至少要有一个来源（例如 codegen）");
        }
        return List.copyOf(origins);
    }

    static String parseClassName(String raw) {
        String value = raw == null ? "" : raw.trim();
        if (!CLASS_NAME.matcher(value).matches()) {
            throw new IllegalArgumentException("--browser-host 必须是合法的 Java 类全名，实际：" + raw);
        }
        return value;
    }

    static Path resolveAuditFile(Path root, String raw) {
        String value = raw == null ? "" : raw.trim();
        if (value.isEmpty() || !SAFE_PATH.matcher(value).matches()) {
            throw new IllegalArgumentException("--audit-file 含批处理不安全字符（\" % & | < > ^ 或换行）：" + raw);
        }
        Path path = Path.of(value);
        return (path.isAbsolute() ? path : root.resolve(path)).normalize().toAbsolutePath();
    }

    // ------------------------------------------------------------------
    // 渲染
    // ------------------------------------------------------------------

    /** 生成 .cmd 内容；使用 CRLF——批处理对行尾敏感，且不要指望 git 的 eol 设置。 */
    static String renderScript(String browserHost, List<String> origins, Path auditFile, boolean webMcp) {
        StringBuilder sb = new StringBuilder();
        sb.append("@echo off\r\n")
                .append("rem generated by pw setup - edit the framework, not this file\r\n")
                .append("setlocal\r\n")
                .append("set \"ROOT=%~dp0\"\r\n")
                .append("java -cp \"%ROOT%pw-cli\\target\\classes;%ROOT%pw-cli\\target\\lib\\*\"");
        appendProperty(sb, "pw.mcp.approved.origins", String.join(",", origins));
        appendProperty(sb, "pw.mcp.browser", browserHost);
        appendProperty(sb, "pw.mcp.governance.auditFile", auditFile.toString());
        if (webMcp) {
            appendProperty(sb, "pw.agent.webmcp.enabled", "true");
        }
        sb.append(' ').append(MCP_MAIN_CLASS).append("\r\n");
        sb.append("exit /b %ERRORLEVEL%\r\n");
        return sb.toString();
    }

    private static void appendProperty(StringBuilder sb, String key, String value) {
        sb.append(" \"-D").append(key).append('=').append(value).append('"');
    }

    private static Map<String, Object> ideConfig(Path script) {
        Map<String, Object> server = new LinkedHashMap<>();
        server.put("command", script.toString());
        server.put("args", List.of());
        Map<String, Object> servers = new LinkedHashMap<>();
        servers.put("pw-agent", server);
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("mcpServers", servers);
        return root;
    }

    private static void printText(Path script, boolean unchanged, List<String> origins, String browserHost,
                                  Path auditFile, boolean webMcp, Map<String, Object> ideConfig,
                                  PrintStream out) {
        out.println("pw setup —— 生成 IDE 桥启动脚本");
        out.println("  脚本   ：" + script + (unchanged ? "（内容未变，无需重写）" : "（已写入）"));
        out.println("  origin ：" + String.join(",", origins));
        out.println("  宿主   ：" + browserHost);
        out.println("  审计   ：" + auditFile);
        out.println("  WebMCP ：" + (webMcp ? "开启" : "关闭（默认）"));
        out.println();
        out.println("  IDE 配置（Cursor / Claude Desktop 用 mcpServers，VS Code 用 mcp.servers）：");
        out.println(prettyJson(ideConfig));
        out.println();
        out.println("  下一步：重启 IDE 的 MCP 服务，然后运行 pw doctor 确认「IDE 桥脚本」不再提示。");
    }

    private static String toJson(Path script, boolean written, List<String> origins, String browserHost,
                                 Path auditFile, boolean webMcp, Map<String, Object> ideConfig) {
        ObjectNode root = MAPPER.createObjectNode();
        root.put("written", written);
        root.put("script", script.toString());
        ArrayNode originArray = root.putArray("origins");
        origins.forEach(originArray::add);
        root.put("browserHost", browserHost);
        root.put("auditFile", auditFile.toString());
        root.put("webMcp", webMcp);
        try {
            root.set("ideConfig", MAPPER.valueToTree(ideConfig));
            return MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(root);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("failed to render setup result", e);
        }
    }

    private static String prettyJson(Map<String, Object> value) {
        try {
            return MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("failed to render IDE config", e);
        }
    }

    private static String readSilently(Path file) {
        try {
            return Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "";
        }
    }

    private static void writeSilently(Path file, String content) {
        try {
            Files.writeString(file, content, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("写入 " + file + " 失败：" + e.getMessage(), e);
        }
    }
}
