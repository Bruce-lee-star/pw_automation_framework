package com.hsbc.cmb.hk.dbb.automation.framework.cli;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.codegen.binding.RequirementScriptService;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.regex.Pattern;

/**
 * {@code pw gen}：需求文本 → 用例脚本。
 *
 * <p><b>两种落点，由 {@code --function} 决定</b>：
 * <ul>
 *   <li>给了 {@code --function}：产物落<b>用例工程的源码树</b>（路径由 {@code pw.artifacts.*} 配置，
 *       见 {@link ArtifactLayout}），需求文本默认取 {@code requirements/<function>/<version>/requirement.md}。
 *       这是正常路径——生成物要能编译、能 review、能提交，才谈得上"生成完就能跑"。</li>
 *   <li>没给 {@code --function}：产物落 {@code target/pw-run/<runId>/gen}，只作<b>预览草稿</b>。
 *       该目录不在任何编译路径上，{@code pw run} 看不到它。</li>
 * </ul>
 *
 * <p>能力本身仍全部来自 pw-codegen（{@link RequirementScriptService}）；本命令只做三件事：
 * 确定文本来源、按功能推导落点与包名、把「从哪段需求、哪个版本生成的」记进台账。</p>
 *
 * <p>编码提醒：{@code --text} 走命令行，Windows 下中文可能被控制台代码页破坏；
 * 用例文本请优先用 {@code --text-file} 或需求树。</p>
 */
final class GenCommand implements PwCommand {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 草稿模式的默认包名（与 pw-codegen 的默认值一致）。 */
    static final String DEFAULT_PACKAGE = "com.hsbc.cmb.hk.dbb.automation.generated.agent";

    private static final Pattern PACKAGE =
            Pattern.compile("[A-Za-z_$][A-Za-z0-9_$]*(\\.[A-Za-z_$][A-Za-z0-9_$]*)*");

    @Override
    public String name() {
        return "gen";
    }

    @Override
    public String summary() {
        return "需求文本 → 用例脚本（按功能落源码树；草稿落 target）";
    }

    @Override
    public String usage() {
        return """
                用法：pw gen (--function <name> [--version vN] | --text <文本> | --text-file <path>) [options]

                按功能生成（推荐）：产物落用例工程源码树，目录由 pw.artifacts.* 配置；
                需求默认读 <用例工程>/requirements/<function>/<version>/requirement.md。
                  --function <name>    功能名（小写包段，如 login）；同时决定目录、类名与标签
                  --version <vN>       需求版本，缺省 v1（需求树里的目录名）
                  --module <dir>       用例工程根（需求树与产物都相对它）；缺省是当前工作目录
                  --draft              只预览：仍按功能取需求，但产物落 target/pw-run/<runId>/gen

                草稿模式（不给 --function）：产物落 target/pw-run/<runId>/gen，不在编译路径上。

                  --text <text>        内联需求文本（中文建议改用 --text-file，避免控制台编码问题）
                  --text-file <path>   从 UTF-8 文件读取需求文本（相对路径按仓库根目录展开）
                  --package <pkg>      草稿模式的包名，默认 com...generated.agent（按功能生成时包名由配置推导）
                  --run-dir <dir>      复用既有 run 目录（pw flow 用；缺省则新建 runId）
                  --json               输出机器可读结果

                退出码：0 通过；1 参数非法；2 需求不可读 / 落点不可写；3 生成或校验失败
                """;
    }

    @Override
    public int run(CliOptions options, PrintStream out, PrintStream err) {
        options.requireOnly("text", "text-file", "function", "version", "draft", "module",
                "package", "run-dir", "json");
        boolean json = options.flag("json");
        Path root = ProjectRoot.locate();
        //  需求树与产物落点属于「用例工程」，而运行目录/台账属于「框架根」：两者可能不是同一个地方
        //  （命令在框架仓库里执行、却要给另一个工程生成代码）。因此这里显式区分，不靠猜。
        Path projectRoot = options.has("module")
                ? resolveAgainstCwd(options.require("module", "用例工程目录"))
                : Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();

        if (options.has("text") && options.has("text-file")) {
            err.println("参数错误：--text 与 --text-file 只能给一个");
            return PwCli.EXIT_USAGE;
        }

        String function;
        String version;
        ArtifactLayout layout = null;
        ArtifactLayout.Targets targets = null;
        try {
            function = options.has("function")
                    ? ArtifactLayout.validateFunction(options.getOr("function", ""))
                    : null;
            version = options.has("version")
                    ? ArtifactLayout.validateVersion(options.getOr("version", ""))
                    : ArtifactLayout.DEFAULT_VERSION;
        } catch (IllegalArgumentException e) {
            err.println("参数错误：" + e.getMessage());
            return PwCli.EXIT_USAGE;
        }
        if (function == null && options.has("version")) {
            err.println("参数错误：--version 必须配合 --function 使用（版本是某个功能需求树的目录）");
            return PwCli.EXIT_USAGE;
        }

        //  给了 function 就得能算出落点与需求文件位置（即使 --draft，需求也来自需求树）
        if (function != null) {
            try {
                layout = ArtifactLayout.fromConfig(projectRoot);
                targets = layout.targets(function, version);
            } catch (IllegalArgumentException e) {
                //  配置/落点问题不是用法问题：按"输入不可读 / 目标冲突"处理，避免与参数写错混淆
                err.println("生成落点不可用：" + e.getMessage());
                return PwCli.EXIT_INPUT;
            }
        }
        boolean draft = options.flag("draft") || function == null;
        if (!draft && options.has("package")) {
            err.println("参数错误：按功能生成时包名由 pw.artifacts.* 推导（目录与包名必须同构），不接受 --package");
            return PwCli.EXIT_USAGE;
        }

        String packageName = options.getOr("package", DEFAULT_PACKAGE);
        if (!PACKAGE.matcher(packageName).matches()) {
            err.println("参数错误：--package 必须是合法的 Java 包名，实际：" + packageName);
            return PwCli.EXIT_USAGE;
        }

        boolean fromTree = !options.has("text") && !options.has("text-file");
        if (fromTree && function == null) {
            err.println("参数错误：要么用 --function <name> 从需求树取文本，要么用 --text / --text-file 给文本");
            return PwCli.EXIT_USAGE;
        }

        String text;
        Path textFile = null;
        try {
            if (fromTree) {
                textFile = layout.requirementFile(function, version);
                text = Files.readString(textFile, StandardCharsets.UTF_8);
            } else if (options.has("text-file")) {
                textFile = ProjectRoot.resolve(root, options.require("text-file", "需求文本文件路径"));
                text = Files.readString(textFile, StandardCharsets.UTF_8);
            } else {
                text = options.require("text", "需求文本；中文/多行建议用 --text-file");
            }
        } catch (IOException e) {
            err.println("需求文本不可读：" + textFile + "（" + e.getClass().getSimpleName() + "）");
            return PwCli.EXIT_INPUT;
        } catch (RuntimeException e) {
            err.println("需求文本不可读：" + textFile + "（" + e.getMessage() + "）");
            return PwCli.EXIT_INPUT;
        }

        RunContext context;
        RequirementScriptService.Result result;
        try {
            context = options.has("run-dir")
                    ? RunContext.at(ProjectRoot.resolve(root, options.require("run-dir", "run 目录")))
                    : RunContext.create(ProjectRoot.runRoot(root));
            Files.createDirectories(context.genDir());
            if (draft) {
                Files.createDirectories(context.featuresDir());
                Files.createDirectories(context.glueDir());
                result = RequirementScriptService.generate(text, context.featuresDir(), context.glueDir(), packageName);
            } else {
                Files.createDirectories(parentDir(targets.featureFile()));
                Files.createDirectories(parentDir(targets.glueFile()));
                Files.createDirectories(parentDir(targets.stepsFile()));
                result = RequirementScriptService.generate(text, targetOf(targets));
            }
        } catch (IOException e) {
            err.println("无法创建产物目录：" + e.getMessage());
            return PwCli.EXIT_INPUT;
        }

        int exit = switch (result.exitCode()) {
            case RequirementScriptService.EXIT_OK -> PwCli.EXIT_OK;
            case RequirementScriptService.EXIT_INPUT_ERROR -> PwCli.EXIT_INPUT;
            default -> PwCli.EXIT_FAILED;
        };

        String digest = sha256(text);
        String report = pretty(toJson(layout, context, draft, function, version, packageName,
                digest, text.length(), textFile, result, exit));
        try {
            Files.writeString(context.genReport(), report, StandardCharsets.UTF_8);
        } catch (IOException e) {
            err.println("无法写入生成台账 " + context.genReport() + "：" + e.getMessage());
            return PwCli.EXIT_INPUT;
        }

        if (json) {
            out.println(report);
        } else {
            printText(layout, context, draft, function, version, digest, result, exit, err, out);
        }
        return exit;
    }

    /**
     * 命令行里的相对路径按<b>当前工作目录</b>展开：{@code --module ../biz} 是"我脚下往上找"的意思，
     * 不是"相对框架根"。调用者的手比工具的心智模型更可靠。
     */
    private static Path resolveAgainstCwd(String raw) {
        Path path = Path.of(raw.trim());
        Path cwd = Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();
        return (path.isAbsolute() ? path : cwd.resolve(path)).normalize().toAbsolutePath();
    }

    /** 产物所在目录；没有父目录说明路径本身就不完整，直接报错而不是建出一个文件当目录。 */
    private static Path parentDir(Path file) {
        Path parent = file.getParent();
        if (parent == null) {
            throw new IllegalArgumentException("产物路径没有父目录，无法落盘：" + file);
        }
        return parent;
    }

    /**
     * 功能维度的生成目标：文件名带版本（一个功能一个版本一个 feature），
     * 标签带功能与版本，使 {@code pw run --tags "@login and @v2"} 能只跑一版。
     *
     * <p>标签名<b>不带 {@code @}</b>：生成器自己会补前缀，传 {@code @login} 会写出 {@code @@login}，
     * 那种标签既筛不出来也不像话。</p>
     */
    private static RequirementScriptService.Target targetOf(ArtifactLayout.Targets targets) {
        return new RequirementScriptService.Target(
                targets.featureFile(), targets.glueFile(), targets.stepsFile(),
                targets.featureName(),
                targets.gluePackage(), targets.glueClassName(),
                targets.stepsPackage(), targets.stepsClassName(),
                List.of(targets.function(), targets.version()));
    }

    private static void printText(ArtifactLayout layout, RunContext context, boolean draft,
                                  String function, String version, String digest,
                                  RequirementScriptService.Result result, int exit,
                                  PrintStream err, PrintStream out) {
        out.println("pw gen —— 需求 → 用例脚本");
        if (draft) {
            out.println("  模式    ：草稿（不在编译路径上，pw run 看不到）");
        } else {
            out.println("  模式    ：按功能落源码树（" + function + " / " + version + "）");
        }
        out.println("  运行目录：" + context.dir());
        out.println("  需求摘要：sha256:" + digest + "（" + result.writtenFiles().size() + " 个产物）");
        for (Path file : result.writtenFiles()) {
            out.println("    - " + (layout != null ? layout.display(file) : file.toString()));
        }
        out.println("  校验    ：" + result.verification().status());
        if (exit == PwCli.EXIT_OK) {
            out.println("  台账    ：" + context.genReport());
            if (draft) {
                out.println("  下一步  ：pw run --run-dir " + context.dir() + "（或 pw flow 一次跑完）");
            } else {
                out.println("  下一步  ：pw run --tags \"@" + function + " and @" + version + "\"");
            }
            return;
        }
        err.println("生成失败：" + result.message());
        for (String issue : result.verification().issues()) {
            err.println("  - " + issue);
        }
        String compilerOutput = result.verification().compilerOutput();
        if (compilerOutput != null && !compilerOutput.isBlank()) {
            err.println("  javac: " + firstLine(compilerOutput));
        }
    }

    private static ObjectNode toJson(ArtifactLayout layout, RunContext context, boolean draft,
                                     String function, String version, String packageName,
                                     String digest, int chars, Path textFile,
                                     RequirementScriptService.Result result, int exit) {
        ObjectNode root = MAPPER.createObjectNode();
        root.put("exitCode", exit);
        root.put("mode", draft ? "draft" : "project");
        root.put("runId", context.id());
        root.put("runDir", context.dir().toString());
        root.put("package", packageName);
        if (function != null) {
            root.put("function", function);
            root.put("version", version);
        }
        if (textFile != null) {
            root.put("requirementFile", layout != null ? layout.display(textFile) : textFile.toString());
        }
        root.put("requirementSha256", digest);
        root.put("requirementChars", chars);
        root.put("message", result.message());
        ArrayNode files = root.putArray("files");
        result.writtenFiles().forEach(file ->
                files.add(layout != null ? layout.display(file) : file.toString()));
        ObjectNode verification = root.putObject("verification");
        verification.put("status", result.verification().status());
        ArrayNode issues = verification.putArray("issues");
        result.verification().issues().forEach(issues::add);
        return root;
    }

    /** 需求文本摘要：同一段需求换行/空格不同也算不同版本，因此不做规范化，只做哈希。 */
    static String sha256(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JDK 必须提供 SHA-256", e);
        }
    }

    private static String firstLine(String text) {
        int newline = text.indexOf('\n');
        return newline < 0 ? text : text.substring(0, newline);
    }

    /** 统一 JSON 渲染：落盘与 stdout 必须是同一份字节，避免"文件里和屏幕上不一样"。 */
    static String pretty(ObjectNode node) {
        try {
            return MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(node);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("failed to render json", e);
        }
    }
}
