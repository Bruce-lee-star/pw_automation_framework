package com.hsbc.cmb.hk.dbb.automation.framework.cli;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.PageNls;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.FileApprovalStore;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance.McpGovernanceConfig;

import java.io.File;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;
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
    private static final Logger LOG = Logger.getLogger(SetupCommand.class.getName());

    /** 生成的启动脚本名（与文档 §15.3 约定一致）。 */
    static final String SCRIPT_NAME = "mcp-server.cmd";

    /** POSIX 启动脚本名：与 {@link #SCRIPT_NAME} 同语义，只是不能再叫 {@code .cmd}。 */
    static final String POSIX_SCRIPT_NAME = "mcp-server.sh";

    /** 启动脚本形态：批处理与 POSIX sh 的 classpath 分隔符、引号规则都不同。 */
    enum Shell {
        /** Windows {@code .cmd}（CRLF）。 */
        CMD,
        /** POSIX {@code .sh}（LF）。 */
        SH
    }

    /** 默认浏览器宿主：与文档 §15.10 一致。 */
    static final String DEFAULT_BROWSER_HOST =
            "com.hsbc.cmb.hk.dbb.automation.framework.web.agent.PlaywrightBrowserToolHost";

    /** MCP 桥主类（唯一入口）。 */
    static final String MCP_MAIN_CLASS =
            "com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.McpStdioServer";

    private static final Pattern ORIGIN_ITEM = Pattern.compile("[A-Za-z0-9._-]{1,64}");
    private static final Pattern CLASS_NAME = Pattern.compile("[A-Za-z_$][A-Za-z0-9_$.]*");
    private static final Pattern SAFE_PATH = Pattern.compile("[^\"%&|<>^\\r\\n]+");
    /** 治理主体：桥启动时必填，写进脚本后由服务端读取；取值按 origin 同一档白名单。 */
    static final String PRINCIPAL_PROPERTY = "pw.mcp.governance.principal";
    static final String PRINCIPAL_ENV = "PW_MCP_GOVERNANCE_PRINCIPAL";

    /**
     * 业务页面文案目录（{@code ;} 分隔，前者优先；目录内按文件名排序）。
     *
     * <p>默认写<b>两个</b>而不是一个：{@code requirements/nls} 是用户新约定（只放当前功能涉及的文案），
     * {@code src/test/resources/nls} 是既有资产。只写前者会让没建新目录的机器瞬间"查不到任何 key"，
     * 只写后者又逼人手工加参数——这正是本次要去掉的那步。两者并存时同键同语言冲突由
     * {@code PageNls} 记进 {@code conflicts}，按目录参数顺序优先。</p>
     */
    static final String PAGE_NLS_DIR_PROPERTY = PageNls.DIR_PROPERTY;
    static final String PAGE_NLS_LOCALE_PROPERTY = PageNls.LOCALE_PROPERTY;
    private static final List<String> DEFAULT_PAGE_NLS_DIRS =
            List.of("requirements/nls", "src/test/resources/nls");
    /** 密钥生成用共享实例：每次新建 SecureRandom 会被 SpotBugs 判成 one-shot RNG。 */
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Pattern PRINCIPAL = Pattern.compile("[A-Za-z0-9._-]{1,64}");
    private static final Pattern LOCALE = Pattern.compile("[A-Za-z]{2,3}([-_][A-Za-z0-9]{2,8})?");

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

                生成根目录下的 mcp-server.cmd（classpath 指向 ~/.pw/lib，由 install 安装），
                并打印可直接粘贴的 IDE mcpServers 片段。不改写任何 IDE 配置文件。

                  --origin <a,b>        已批准来源白名单，默认 codegen（逗号分隔）
                  --principal <name>    治理主体（谁批准这次会话）：写入 -Dpw.mcp.governance.principal；
                                        缺省取 PW_MCP_GOVERNANCE_PRINCIPAL / -Dpw.mcp.governance.principal，
                                        最后回退到当前系统用户名
                  --audit-file <path>   审计 JSONL 路径，默认 logs\\mcp-audit.jsonl（相对根目录）
                  --approval-file <path>
                                        审批文件路径，默认 logs\\mcp-approvals.json（相对根目录）；
                                        写进脚本后桥的 ASK 档才有可签核的持久化目的地
                  --browser-host <cls>  浏览器工具宿主实现类，默认 PlaywrightBrowserToolHost
                  --module <dir>        用例工程目录；相对路径按框架根解析，用于定位页面文案
                  --page-nls-dir <a;b>  业务页面文案目录（分号分隔，前者优先），相对路径必须同时
                                        指定 --module，并按该工程根解析；--module 下默认
                                        requirements/nls;src/test/resources/nls
                  --page-nls-filter <x> 只加载文件名含指定片段的文案表（逗号/分号分隔）
                  --page-nls-locale <l> 写死页面文案语言（如 zh-HK）；缺省跟随桥文案语言
                  --no-page-nls         不写 pageNls.dir（桥按启动工作目录寻找默认目录）
                  --shell <cmd|sh>      启动脚本形态，缺省跟随当前操作系统（Windows 用 cmd）
                  --webmcp              追加 -Dpw.agent.webmcp.enabled=true
                  --force               目标脚本已存在且内容不同时允许覆盖
                  --json                输出机器可读结果

                 退出码：0 生成或已是最新；1 参数非法；2 目标冲突（需 --force）

                签名密钥：复用或生成 ~/.pw/approval.key（PW_HOME 可覆盖），只把路径写进脚本，
                桥与 pw approve 共读同一份；密钥本身不进命令行、不进仓库。
                """;
    }

    @Override
    public int run(CliOptions options, PrintStream out, PrintStream err) {
        options.requireOnly("origin", "principal", "audit-file", "approval-file", "browser-host",
                "module", "page-nls-dir", "page-nls-filter", "page-nls-locale", "no-page-nls",
                "shell", "webmcp", "force", "json");

        Path root = ProjectRoot.locate();
        List<String> origins = parseOrigins(options.getOr("origin", "codegen"));
        String principal = resolvePrincipal(options.get("principal"));
        if (principalFromAccount(options)) {
            err.println("[warn] 未显式指定 --principal，使用本机账户名：" + principal
                    + "（审计里它是“本机账户”标注，不是身份认证；企业场景请显式传 --principal）");
        }
        String browserHost = parseClassName(options.getOr("browser-host", DEFAULT_BROWSER_HOST));
        Path auditFile = resolveSafePath(root, "--audit-file",
                options.getOr("audit-file", "logs/mcp-audit.jsonl"));
        Path approvalFile = resolveSafePath(root, "--approval-file",
                options.getOr("approval-file", "logs/mcp-approvals.json"));
        Shell shell = parseShell(options.get("shell"));
        boolean webMcp = options.flag("webmcp");
        boolean force = options.flag("force");
        Path pageNlsRoot = root;
        if (options.has("module")) {
            pageNlsRoot = ProjectRoot.resolve(root, options.require("module", "用例工程目录"));
            if (!Files.isDirectory(pageNlsRoot)) {
                err.println("--module 不是目录：" + pageNlsRoot);
                return PwCli.EXIT_INPUT;
            }
        }
        List<Path> pageNlsDirs = resolvePageNlsDirs(root, pageNlsRoot, options);
        String pageNlsFilter = parsePageNlsFilter(options.get("page-nls-filter"));
        String pageNlsLocale = parseLocale(options.get("page-nls-locale"));

        String[] auditVerdict = PathProbe.auditWritability(auditFile);
        if (auditVerdict[0] != null) {
            err.println("审计路径不可用：" + auditVerdict[0]);
            return PwCli.EXIT_INPUT;
        }
        String[] approvalVerdict = PathProbe.auditWritability(approvalFile);
        if (approvalVerdict[0] != null) {
            err.println("审批路径不可用：" + approvalVerdict[0]);
            return PwCli.EXIT_INPUT;
        }
        Path signingKeyFile = McpGovernanceConfig.defaultSigningKeyFile();
        String keyState;
        try {
            keyState = ensureSigningKey(signingKeyFile);
        } catch (IOException e) {
            err.println("签名密钥不可用：" + signingKeyFile + "（" + e.getMessage() + "）");
            return PwCli.EXIT_INPUT;
        }

        Path script = root.resolve(scriptName(shell));
        String content = renderScript(shell, ProjectRoot.libDir(), principal, browserHost, origins,
                auditFile, approvalFile, signingKeyFile, pageNlsDirs, pageNlsFilter, pageNlsLocale, webMcp);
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
            out.println(toJson(script, updates, origins, principal, browserHost, auditFile, approvalFile,
                    signingKeyFile, keyState, pageNlsDirs, pageNlsFilter, pageNlsLocale,
                    pageNlsResolution(pageNlsDirs), options.flag("no-page-nls"), webMcp, ideConfig));
        } else {
            printText(script, !updates, origins, principal, browserHost, auditFile, approvalFile,
                    signingKeyFile, keyState, pageNlsDirs, pageNlsFilter, pageNlsLocale,
                    options.flag("no-page-nls"), webMcp, ideConfig, out);
        }
        return PwCli.EXIT_OK;
    }

    /** 主体是否来自"本机账户名"回退（用于打 WARN；显式配置不打扰）。 */
    private static boolean principalFromAccount(CliOptions options) {
        if (options.has("principal")) {
            return false;
        }
        String property = System.getProperty(PRINCIPAL_PROPERTY);
        if (property != null && !property.isBlank()) {
            return false;
        }
        String environment = System.getenv(PRINCIPAL_ENV);
        return environment == null || environment.isBlank();
    }

    // ------------------------------------------------------------------
    // 参数校验（写进脚本的值必须过白名单）
    // ------------------------------------------------------------------

    /** {@code --shell}：缺省跟随操作系统，显式给了就按给的来（便于在 Windows 上产出给 CI 用的 .sh）。 */
    static Shell parseShell(String raw) {
        String value = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        switch (value) {
            case "":
                return defaultShell();
            case "cmd":
            case "bat":
                return Shell.CMD;
            case "sh":
            case "posix":
            case "bash":
                return Shell.SH;
            default:
                throw new IllegalArgumentException("--shell 只支持 cmd 或 sh，实际：" + raw);
        }
    }

    static Shell defaultShell() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        return os.contains("win") ? Shell.CMD : Shell.SH;
    }

    static String scriptName(Shell shell) {
        return shell == Shell.CMD ? SCRIPT_NAME : POSIX_SCRIPT_NAME;
    }

    /**
     * 当前平台优先的桥脚本路径：本平台那份不存在时退回另一份。
     *
     * <p>同一台机器上可能同时存在两份（例如在 Windows 上给 CI 产出了 {@code .sh}），
     * 但 IDE 实际启动的是本平台那份，因此判断顺序不能反过来。</p>
     */
    static Path scriptPath(Path root) {
        Shell here = defaultShell();
        Path preferred = root.resolve(scriptName(here));
        if (Files.isRegularFile(preferred)) {
            return preferred;
        }
        Path other = root.resolve(scriptName(here == Shell.CMD ? Shell.SH : Shell.CMD));
        return Files.isRegularFile(other) ? other : preferred;
    }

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

    /**
     * 解析治理主体：{@code --principal} &gt; 系统属性 &gt; 环境变量 &gt; 当前系统用户。
     *
     * <p>桥在 principal 缺失时<b>拒绝启动</b>（高风险动作无法归因，等于写动作全废），
     * 所以 {@code pw setup} 必须产出一份能启动的脚本：前三处是显式配置，最后回退到系统用户，
     * 保证“生成即能起”。系统用户名可能带域、空格或反斜杠，回退时归一成白名单字符而不是拒绝。
     * 显式给的值不做归一——配错了要当场报错，而不是被悄悄改成另一个主体。</p>
     */
    static String resolvePrincipal(String raw) {
        String explicit = raw == null ? "" : raw.trim();
        if (!explicit.isEmpty()) {
            return requireValidPrincipal(explicit, "--principal");
        }
        String property = System.getProperty(PRINCIPAL_PROPERTY);
        if (property != null && !property.isBlank()) {
            return requireValidPrincipal(property.trim(), "-D" + PRINCIPAL_PROPERTY);
        }
        String environment = System.getenv(PRINCIPAL_ENV);
        if (environment != null && !environment.isBlank()) {
            return requireValidPrincipal(environment.trim(), PRINCIPAL_ENV);
        }
        String user = System.getProperty("user.name", "");
        String normalized = user.trim().replaceAll("[^A-Za-z0-9._-]", "-");
        if (normalized.isEmpty() || normalized.chars().allMatch(ch -> ch == '-')) {
            normalized = "pw-user";
        }
        return normalized.length() <= 64 ? normalized : normalized.substring(0, 64);
    }

    private static String requireValidPrincipal(String value, String source) {
        if (!PRINCIPAL.matcher(value).matches()) {
            throw new IllegalArgumentException(source + " 只允许字母数字与 . _ -（1–64 字符），实际：" + value
                    + "。它会写进 .cmd 命令行并进入审计，含空格/引号/中文都不安全");
        }
        return value;
    }

    static Path resolveAuditFile(Path root, String raw) {
        return resolveSafePath(root, "--audit-file", raw);
    }

    /**
     * 解析业务页面文案目录：指定 {@code --module} 时默认用该工程下两个目录，
     * 也可用 {@code --page-nls-dir} 覆盖；未指定业务工程时不猜目录。
     *
     * <p>目录现在不存在也照写：脚本是给未来用的，用户今天没建目录，明天建了不必重跑 setup。
     * 桥侧对这种情况会降级并显示 problem。</p>
     */
    static List<Path> resolvePageNlsDirs(Path root, CliOptions options) {
        return resolvePageNlsDirs(root, root, options);
    }

    static List<Path> resolvePageNlsDirs(Path root, Path pageNlsRoot, CliOptions options) {
        if (options.flag("no-page-nls")) {
            return List.of();
        }
        if (!options.has("page-nls-dir") && !options.has("module")) {
            return List.of();
        }
        String raw = options.getOr("page-nls-dir", String.join(";", DEFAULT_PAGE_NLS_DIRS));
        List<Path> dirs = new ArrayList<>();
        for (String part : raw.split(";")) {
            if (part.isBlank()) {
                continue;
            }
            Path requested = Path.of(part.trim());
            if (!options.has("module") && !requested.isAbsolute()) {
                throw new IllegalArgumentException(
                        "--page-nls-dir 使用相对路径时必须同时指定 --module；否则请传绝对路径");
            }
            Path dir = resolveSafePath(pageNlsRoot, "--page-nls-dir", part);
            if (!dirs.contains(dir)) {
                dirs.add(dir);
            }
        }
        if (dirs.isEmpty()) {
            throw new IllegalArgumentException("--page-nls-dir 至少要有一个目录（不要写文案就传 --no-page-nls）");
        }
        return List.copyOf(dirs);
    }

    static String parsePageNlsFilter(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String value = raw.trim();
        if (!value.matches("[A-Za-z0-9._-]+(?:[,;][A-Za-z0-9._-]+)*")) {
            throw new IllegalArgumentException("--page-nls-filter 只允许文件名片段，以逗号或分号分隔");
        }
        return value;
    }

    private static String pageNlsResolution(List<Path> dirs) {
        return dirs.isEmpty() ? "working-directory-default" : "configured";
    }

    /** {@code --page-nls-locale}：只接受语言标签，其它值会被写进命令行，必须当场拒绝。 */
    static String parseLocale(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String value = raw.trim();
        if (!LOCALE.matcher(value).matches()) {
            throw new IllegalArgumentException("--page-nls-locale 只接受语言标签（如 zh-HK / en-US），实际：" + raw);
        }
        return value;
    }

    /** 写进启动脚本的路径：先拒绝批处理元字符，再按工程根展开（脚本与产物同根，与从哪一层启动无关）。 */
    static Path resolveSafePath(Path root, String flag, String raw) {
        String value = raw == null ? "" : raw.trim();
        if (value.isEmpty() || !SAFE_PATH.matcher(value).matches()) {
            throw new IllegalArgumentException(flag + " 含批处理不安全字符（\" % & | < > ^ 或换行）：" + raw);
        }
        Path path = Path.of(value);
        return (path.isAbsolute() ? path : root.resolve(path)).normalize().toAbsolutePath();
    }

    /**
     * 确保本机审批签名密钥存在：存在且长度足够就复用，缺失才生成 32 字节随机十六进制。
     *
     * <p><b>不轮换已有密钥</b>：换密钥会让已签发的 grant 全部验签失败，表现为"人明明批了却被拒"。
     * 需要轮换时应显式删文件再执行（脚本里只写路径，不写内容）。
     *
     * @return {@code created} / {@code reused}，用于输出说明
     */
    static String ensureSigningKey(Path keyFile) throws IOException {
        if (Files.isRegularFile(keyFile)) {
            String existing = readSilently(keyFile).trim();
            if (existing.length() >= 32) {
                return "reused";
            }
        }
        Path parent = keyFile.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        byte[] raw = new byte[32];
        RANDOM.nextBytes(raw);
        Files.writeString(keyFile, HexFormat.of().formatHex(raw) + System.lineSeparator(),
                StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
        tightenKeyFilePermissions(keyFile);
        return "created";
    }

    /**
     * 尽力收紧签名密钥权限：POSIX 平台设置 0600；Windows/非 POSIX 无等价语义，
     * 只按 FINE 级别记录平台诊断，不打扰用户，也不把平台差异当作失败。
     * 真正的访问控制由文件系统 ACL 决定；实际收紧失败仍显式告警。
     */
    private static void tightenKeyFilePermissions(Path keyFile) {
        try {
            Files.setPosixFilePermissions(keyFile,
                    java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException e) {
            LOG.log(Level.FINE, "POSIX permissions unavailable for {0}; relying on filesystem ACL: {1}",
                    new Object[]{keyFile, e.getMessage()});
        } catch (IOException e) {
            System.err.println("[pw] cannot tighten key file permissions: " + e.getMessage());
        }
    }

    // ------------------------------------------------------------------
    // 渲染
    // ------------------------------------------------------------------

    /**
     * 生成启动脚本内容。
     *
     * <p>两种形态的行尾都是<b>钉死</b>的：{@code .cmd} 用 CRLF（cmd.exe 解析标签与续行时对行尾敏感），
     * {@code .sh} 用 LF（多一个 {@code \r} 会让 {@code #!/usr/bin/env sh} 找不到解释器）。</p>
     */
    static String renderScript(Shell shell, Path libDir, String principal, String browserHost,
                               List<String> origins, Path auditFile, Path approvalFile,
                               Path signingKeyFile, List<Path> pageNlsDirs, String pageNlsLocale,
                               boolean webMcp) {
        return renderScript(shell, libDir, principal, browserHost, origins, auditFile, approvalFile,
                signingKeyFile, pageNlsDirs, null, pageNlsLocale, webMcp);
    }

    static String renderScript(Shell shell, Path libDir, String principal, String browserHost,
                               List<String> origins, Path auditFile, Path approvalFile,
                               Path signingKeyFile, List<Path> pageNlsDirs, String pageNlsFilter,
                               String pageNlsLocale, boolean webMcp) {
        return shell == Shell.CMD
                ? renderCmdScript(libDir, principal, browserHost, origins, auditFile, approvalFile,
                        signingKeyFile, pageNlsDirs, pageNlsFilter, pageNlsLocale, webMcp)
                : renderPosixScript(libDir, principal, browserHost, origins, auditFile, approvalFile,
                        signingKeyFile, pageNlsDirs, pageNlsFilter, pageNlsLocale, webMcp);
    }

    private static String renderCmdScript(Path libDir, String principal, String browserHost,
                                          List<String> origins, Path auditFile, Path approvalFile,
                                          Path signingKeyFile, List<Path> pageNlsDirs,
                                          String pageNlsFilter, String pageNlsLocale, boolean webMcp) {
        StringBuilder sb = new StringBuilder();
        sb.append("@echo off\r\n")
                .append("rem generated by pw setup - edit the framework, not this file\r\n")
                .append("setlocal\r\n")
                .append("java -cp \"").append(classpathOf(libDir)).append('"');
        appendProperty(sb, PRINCIPAL_PROPERTY, principal);
        appendProperty(sb, "pw.mcp.approved.origins", String.join(",", origins));
        appendProperty(sb, "pw.mcp.browser", browserHost);
        appendProperty(sb, "pw.mcp.governance.auditFile", auditFile.toString());
        appendProperty(sb, "pw.mcp.governance.approvalFile", approvalFile.toString());
        appendProperty(sb, FileApprovalStore.SIGNING_KEY_FILE_PROPERTY, signingKeyFile.toString());
        appendPageNls(sb, pageNlsDirs, pageNlsFilter, pageNlsLocale, SetupCommand::appendProperty);
        if (webMcp) {
            appendProperty(sb, "pw.agent.webmcp.enabled", "true");
        }
        sb.append(' ').append(MCP_MAIN_CLASS).append("\r\n");
        sb.append("exit /b %ERRORLEVEL%\r\n");
        return sb.toString();
    }

    /**
     * 页面文案目录与语言：默认就写进脚本，不再靠人手补 {@code -D}。
     *
     * <p>多个目录用 {@code ;} 连接——Windows 绝对路径里分号不是合法字符，cmd 与 sh 里也都只是普通字符，
     * 不会成为分隔符歧义。</p>
     */
    private static void appendPageNls(StringBuilder sb, List<Path> dirs, String filter, String locale,
                                      PropertyAppender appender) {
        if (!dirs.isEmpty()) {
            List<String> texts = new ArrayList<>(dirs.size());
            for (Path dir : dirs) {
                texts.add(dir.toString());
            }
            appender.append(sb, PAGE_NLS_DIR_PROPERTY, String.join(";", texts));
        }
        if (filter != null) {
            appender.append(sb, PageNls.FILTER_PROPERTY, filter);
        }
        if (locale != null) {
            appender.append(sb, PAGE_NLS_LOCALE_PROPERTY, locale);
        }
    }

    /** 两种脚本的属性追加方式不同（引号规则），用同一个函数式口子复用上面那段。 */
    private interface PropertyAppender {
        void append(StringBuilder sb, String key, String value);
    }

    private static String renderPosixScript(Path libDir, String principal, String browserHost,
                                            List<String> origins, Path auditFile, Path approvalFile,
                                            Path signingKeyFile, List<Path> pageNlsDirs,
                                            String pageNlsFilter, String pageNlsLocale, boolean webMcp) {
        StringBuilder sb = new StringBuilder();
        sb.append("#!/usr/bin/env sh\n")
                .append("# generated by pw setup - edit the framework, not this file\n")
                .append("set -u\n")
                .append("LIB=").append(posixQuote(posixPath(libDir))).append("\n")
                .append("if [ ! -d \"$LIB\" ]; then\n")
                .append("    echo \"[pw] runtime is not installed: $LIB (run install.sh)\" 1>&2\n")
                .append("    exit 4\n")
                .append("fi\n")
                .append("exec java -cp \"$LIB/*\"");
        appendPosixProperty(sb, PRINCIPAL_PROPERTY, principal);
        appendPosixProperty(sb, "pw.mcp.approved.origins", String.join(",", origins));
        appendPosixProperty(sb, "pw.mcp.browser", browserHost);
        appendPosixProperty(sb, "pw.mcp.governance.auditFile", auditFile.toString());
        appendPosixProperty(sb, "pw.mcp.governance.approvalFile", approvalFile.toString());
        appendPosixProperty(sb, FileApprovalStore.SIGNING_KEY_FILE_PROPERTY, signingKeyFile.toString());
        appendPageNls(sb, pageNlsDirs, pageNlsFilter, pageNlsLocale, SetupCommand::appendPosixProperty);
        if (webMcp) {
            appendPosixProperty(sb, "pw.agent.webmcp.enabled", "true");
        }
        sb.append(' ').append(MCP_MAIN_CLASS).append(" \"$@\"\n");
        return sb.toString();
    }

    private static void appendPosixProperty(StringBuilder sb, String key, String value) {
        sb.append(' ').append(posixQuote("-D" + key + '=' + value));
    }

    /** POSIX single-quote escaping; double quotes still expand command substitutions. */
    static String posixQuote(String value) {
        return "'" + value.replace("'", "'\"'\"'") + "'";
    }

    private static void appendProperty(StringBuilder sb, String key, String value) {
        sb.append(" \"-D").append(key).append('=').append(value).append('"');
    }

    /** 生成物里的 POSIX 路径：Windows 反斜杠在 sh 里是转义符，必须换成斜杠。 */
    private static String posixPath(Path path) {
        return path.toString().replace('\\', '/');
    }

    /**
     * {@code .cmd} 的通配 classpath：{@code <lib>\*}。
     *
     * <p>不能用 {@code Path.resolve("*")}——Windows 的路径语法不允许 {@code *}，
     * 会抛 {@link java.nio.file.InvalidPathException}（它是 {@code IllegalArgumentException}，
     * 会被 {@code pw setup} 当成参数错误吞成退出码 1）。</p>
     */
    private static String classpathOf(Path libDir) {
        return libDir + File.separator + "*";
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

    /** 输出用的一行：写明目录（标出还不存在的）与语言，避免"以为写进去了其实没有"。 */
    static String pageNlsSummary(List<Path> dirs, String filter, String locale, boolean noPageNls) {
        if (dirs.isEmpty()) {
            return "未写入（" + (noPageNls ? "--no-page-nls；" : "未指定 --module；")
                    + "桥按启动工作目录寻找默认目录）";
        }
        List<String> parts = new ArrayList<>(dirs.size());
        for (Path dir : dirs) {
            parts.add(Files.isDirectory(dir) ? dir.toString() : dir + "（尚未创建，桥会降级）");
        }
        return String.join(" ; ", parts)
                + (filter == null ? "" : "，筛选：" + filter)
                + "，语言：" + (locale == null ? "跟随桥文案" : locale);
    }

    private static void printText(Path script, boolean unchanged, List<String> origins, String principal,
                                  String browserHost, Path auditFile, Path approvalFile,
                                  Path signingKeyFile, String keyState, List<Path> pageNlsDirs,
                                  String pageNlsFilter, String pageNlsLocale, boolean noPageNls,
                                  boolean webMcp,
                                  Map<String, Object> ideConfig, PrintStream out) {
        out.println("pw setup —— 生成 IDE 桥启动脚本");
        out.println("  脚本   ：" + script + (unchanged ? "（内容未变，无需重写）" : "（已写入）"));
        out.println("  origin ：" + String.join(",", origins));
        out.println("  主体   ：" + principal);
        out.println("  宿主   ：" + browserHost);
        out.println("  审计   ：" + auditFile);
        out.println("  审批   ：" + approvalFile);
        out.println("  密钥   ：" + signingKeyFile + "（"
                + ("created".equals(keyState) ? "已生成" : "已存在，复用") + "，内容不打印）");
        out.println("  页面文案：" + pageNlsSummary(pageNlsDirs, pageNlsFilter, pageNlsLocale, noPageNls));
        out.println("  WebMCP ：" + (webMcp ? "开启" : "关闭（默认）"));
        out.println();
        out.println("  IDE 配置（Cursor / Claude Desktop 用 mcpServers，VS Code 用 mcp.servers）：");
        out.println(prettyJson(ideConfig));
        out.println();
        Path fileName = script.getFileName();
        if (fileName != null && POSIX_SCRIPT_NAME.equals(fileName.toString())) {
            out.println("  注意：POSIX 脚本需要执行位 —— chmod +x " + script);
            out.println();
        }
        out.println("  下一步：重启 IDE 的 MCP 服务，然后运行 pw doctor 确认「IDE 桥脚本」不再提示。");
    }

    private static String toJson(Path script, boolean written, List<String> origins, String principal,
                                 String browserHost, Path auditFile, Path approvalFile,
                                 Path signingKeyFile, String keyState, List<Path> pageNlsDirs,
                                 String pageNlsFilter, String pageNlsLocale, String pageNlsResolution,
                                 boolean noPageNls,
                                 boolean webMcp,
                                 Map<String, Object> ideConfig) {
        ObjectNode root = MAPPER.createObjectNode();
        root.put("written", written);
        root.put("script", script.toString());
        ArrayNode originArray = root.putArray("origins");
        origins.forEach(originArray::add);
        root.put("principal", principal);
        root.put("browserHost", browserHost);
        root.put("auditFile", auditFile.toString());
        root.put("approvalFile", approvalFile.toString());
        root.put("signingKeyFile", signingKeyFile.toString());
        root.put("signingKey", keyState);
        ArrayNode pageNls = root.putArray("pageNlsDirs");
        pageNlsDirs.forEach(dir -> pageNls.add(dir.toString()));
        if (pageNlsFilter == null) {
            root.putNull("pageNlsFilter");
        } else {
            root.put("pageNlsFilter", pageNlsFilter);
        }
        if (pageNlsLocale == null) {
            root.putNull("pageNlsLocale");
        } else {
            root.put("pageNlsLocale", pageNlsLocale);
        }
        root.put("pageNlsResolution", pageNlsResolution);
        root.put("noPageNls", noPageNls);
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
