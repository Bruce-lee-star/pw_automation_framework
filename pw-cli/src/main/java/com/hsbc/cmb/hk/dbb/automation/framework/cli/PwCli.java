package com.hsbc.cmb.hk.dbb.automation.framework.cli;

import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.io.Reader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Properties;

/**
 * 框架单入口（编排层）：{@code pw <command> [options]}。
 *
 * <h2>它解决什么</h2>
 * <p>能力早就有，但散在 8 个 {@code main}、5 个模块、4 套退出码里：使用者要先知道"这件事属于哪个模块"，
 * 再手拼 classpath，最后自己判断"这次到底算不算过"。本类只做三件事：</p>
 * <ol>
 *   <li><b>统一入口与退出码</b>：CI 只看一个数；</li>
 *   <li><b>预检与产物台账</b>：失败时能回答"哪个环节、缺什么、用哪份产物"；</li>
 *   <li><b>装配</b>：把既有 CLI 与服务组合起来，不重写任何能力。</li>
 * </ol>
 *
 * <h2>退出码（对外契约，改它就是破坏性变更）</h2>
 * <pre>
 *   0  通过
 *   1  用法错误（未知命令 / 未知选项 / 参数缺失或非法）
 *   2  输入不可读或目标冲突（文件不存在 / 无权限 / 生成物已存在且内容不同，需 --force）
 *   3  校验或执行失败（门禁拒绝、生成验证失败、用例失败、审计含畸形行）
 *   4  环境不就绪（预检未通过：缺依赖、缺必填开关、浏览器/审计路径不可用）
 * </pre>
 *
 * <h2>非目标</h2>
 * <p>不做隐式重试、不做用例间依赖编排、不代替 CI 做并行分片：把"失败的用例自动再跑一遍"藏在编排层，
 * 会让治理审计里的 {@code succeeded/failed} 失真。要并行或重试，交给 CI 显式配置。</p>
 */
public final class PwCli {

    /** 通过。 */
    public static final int EXIT_OK = 0;
    /** 用法错误。 */
    public static final int EXIT_USAGE = 1;
    /** 输入不可读。 */
    public static final int EXIT_INPUT = 2;
    /** 校验或执行失败。 */
    public static final int EXIT_FAILED = 3;
    /** 环境不就绪。 */
    public static final int EXIT_ENVIRONMENT = 4;

    private static final String PROPERTIES_RESOURCE = "/pw-cli.properties";

    /** 已注册子命令；顺序即 {@code pw help} 的展示顺序。 */
    private static final List<PwCommand> COMMANDS = List.of(
            new DoctorCommand(),
            new SetupCommand(),
            new ApproveCommand(),
            new InitCommand(),
            new GenCommand(),
            new RunCommand(),
            new AuditCommand(),
            new FlowCommand(),
            new CheckCommand(),
            new CasesCommand(),
            new PromptCommand(),
            new SkillCommand(),
            new McpCommand());

    private PwCli() {
    }

    public static void main(String[] args) {
        //  编码要分两种情况，钉死一种必然坏掉另一种：
        //  - 交互终端：控制台按本地代码页（Windows 常见 cp936）渲染，必须跟随 stdout.encoding，
        //    否则 pw 的用法/报错在默认 cmd 里就是乱码；
        //  - 重定向/管道：读方（脚本、Jenkins）需要稳定编码，钉 UTF-8。
        Charset charset = consoleCharset();
        PrintStream out = new PrintStream(new FileOutputStream(FileDescriptor.out), true, charset);
        PrintStream err = new PrintStream(new FileOutputStream(FileDescriptor.err), true, charset);
        System.exit(run(args, out, err));
    }

    /** 交互终端跟随控制台编码；非终端（重定向/管道）固定 UTF-8。 */
    static Charset consoleCharset() {
        return outputCharset(System.console() != null);
    }

    /** 可测入口：显式告知是否连着控制台，避免测试依赖真实终端。 */
    static Charset outputCharset(boolean interactiveConsole) {
        if (interactiveConsole) {
            Charset console = charsetOrNull(System.getProperty("stdout.encoding"));
            if (console == null) {
                console = charsetOrNull(System.getProperty("native.encoding"));
            }
            if (console != null) {
                return console;
            }
        }
        return StandardCharsets.UTF_8;
    }

    private static Charset charsetOrNull(String name) {
        if (name == null || name.isBlank()) {
            return null;
        }
        try {
            return Charset.isSupported(name) ? Charset.forName(name) : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** 可测试入口：返回退出码而不杀进程（只有 {@link #main} 调用 {@link System#exit}）。 */
    public static int run(String[] args, PrintStream out, PrintStream err) {
        if (args == null || args.length == 0) {
            printUsage(err);
            return EXIT_USAGE;
        }
        String command = args[0].trim().toLowerCase(Locale.ROOT);
        switch (command) {
            case "help":
            case "--help":
            case "-h":
                return help(args, out, err);
            case "version":
            case "--version":
            case "-v":
                out.println("pw " + version());
                return EXIT_OK;
            default:
                break;
        }

        PwCommand target = find(command);
        if (target == null) {
            err.println("unknown command: " + args[0]);
            printUsage(err);
            return EXIT_USAGE;
        }
        CliOptions options;
        try {
            options = CliOptions.parse(args, 1);
        } catch (IllegalArgumentException e) {
            err.println("invalid arguments: " + e.getMessage());
            err.println(target.usage());
            return EXIT_USAGE;
        }
        if (options.flag("help")) {
            out.println(target.usage());
            return EXIT_OK;
        }
        try {
            return target.run(options, out, err);
        } catch (IllegalArgumentException e) {
            err.println("invalid arguments: " + e.getMessage());
            err.println(target.usage());
            return EXIT_USAGE;
        } catch (RuntimeException e) {
            err.println("execution failed: " + describe(e));
            return EXIT_FAILED;
        }
    }

    /** {@code pw help [command]}：无参数打印总览，带参数打印该命令用法。 */
    private static int help(String[] args, PrintStream out, PrintStream err) {
        if (args.length < 2) {
            printUsage(out);
            return EXIT_OK;
        }
        PwCommand target = find(args[1].trim().toLowerCase(Locale.ROOT));
        if (target == null) {
            err.println("unknown command: " + args[1]);
            printUsage(err);
            return EXIT_USAGE;
        }
        out.println(target.usage());
        return EXIT_OK;
    }

    private static PwCommand find(String name) {
        for (PwCommand command : COMMANDS) {
            if (command.name().equals(name)) {
                return command;
            }
        }
        return null;
    }

    /** 构建版本：单一来源是 pom（构建期过滤进 {@code pw-cli.properties}）。 */
    public static String version() {
        try (InputStream in = PwCli.class.getResourceAsStream(PROPERTIES_RESOURCE)) {
            if (in == null) {
                return "unknown";
            }
            Properties properties = new Properties();
            try (Reader reader = new InputStreamReader(in, StandardCharsets.UTF_8)) {
                properties.load(reader);
            }
            String value = properties.getProperty("version");
            return value == null || value.isBlank() ? "unknown" : value.trim();
        } catch (IOException e) {
            return "unknown";
        }
    }

    private static void printUsage(PrintStream out) {
        out.println("pw " + version() + " — DBB 自动化测试框架单入口（编排层）");
        out.println();
        out.println("用法：pw <command> [options]");
        out.println("      pw help <command>    查看某条命令的用法");
        out.println();
        out.println("命令：");
        if (COMMANDS.isEmpty()) {
            out.println("  （本构建未注册任何子命令）");
        }
        for (PwCommand command : COMMANDS) {
            out.println(String.format(Locale.ROOT, "  %-10s %s", command.name(), command.summary()));
        }
        out.println("  version    显示版本");
        out.println();
        out.println("退出码： 0 通过 / 1 用法错误 / 2 输入不可读 / 3 校验或执行失败 / 4 环境不就绪");
        out.println();
        out.println("非目标：不做隐式重试与用例间依赖编排——失败就该暴露，重试与并行由 CI 显式配置。");
    }

    private static String describe(Throwable e) {
        String message = e.getMessage();
        if (message == null || message.isBlank()) {
            return e.getClass().getSimpleName();
        }
        int newline = message.indexOf('\n');
        return newline < 0 ? message : message.substring(0, newline);
    }
}
