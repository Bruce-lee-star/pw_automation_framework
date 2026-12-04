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
import java.util.regex.Pattern;

/**
 * {@code pw gen}：需求文本 → 草稿脚本，产物落在 {@code target/pw-run/<runId>/gen/}。
 *
 * <p>只是装配 {@link RequirementScriptService}，不重写解析/生成/校验：能力的唯一来源仍是 pw-codegen。
 * 本命令额外提供两件事——<b>固定产物位置</b>（便于与 {@code pw run}、{@code pw audit} 串成一轮）
 * 和<b>需求摘要</b>（回答"这份脚本是从哪段需求生成的"）。</p>
 *
 * <p>编码提醒：{@code --text} 走命令行，Windows 下中文可能被控制台代码页破坏；
 * 用例文本请优先用 {@code --text-file}。</p>
 */
final class GenCommand implements PwCommand {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 生成脚本的默认包名（与 pw-codegen 的默认值一致）。 */
    static final String DEFAULT_PACKAGE = "com.hsbc.cmb.hk.dbb.automation.generated.agent";

    private static final Pattern PACKAGE =
            Pattern.compile("[A-Za-z_$][A-Za-z0-9_$]*(\\.[A-Za-z_$][A-Za-z0-9_$]*)*");

    @Override
    public String name() {
        return "gen";
    }

    @Override
    public String summary() {
        return "需求文本 → 草稿脚本（落 target/pw-run/<runId>/gen）";
    }

    @Override
    public String usage() {
        return """
                用法：pw gen (--text <需求文本> | --text-file <path>) [options]

                生成 Gherkin + Glue + Steps 三个文件，并做确定性校验（不启动浏览器、不联网）。
                产物目录：target/pw-run/<runId>/gen，同时写出 gen.json 台账。

                  --text <text>        内联需求文本（中文建议改用 --text-file，避免控制台编码问题）
                  --text-file <path>   从 UTF-8 文件读取需求文本（相对路径按仓库根目录展开）
                  --package <pkg>      生成代码的包名，默认 com...generated.agent
                  --run-dir <dir>      复用既有 run 目录（pw flow 用；缺省则新建 runId）
                  --json               输出机器可读结果

                退出码：0 通过；1 参数非法；2 需求不可读 / 产物目录不可写；3 生成或校验失败
                """;
    }

    @Override
    public int run(CliOptions options, PrintStream out, PrintStream err) {
        options.requireOnly("text", "text-file", "package", "run-dir", "json");
        boolean json = options.flag("json");
        Path root = ProjectRoot.locate();

        if (options.has("text") && options.has("text-file")) {
            err.println("参数错误：--text 与 --text-file 只能给一个");
            return PwCli.EXIT_USAGE;
        }

        String text;
        Path textFile = null;
        try {
            if (options.has("text-file")) {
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

        String packageName = options.getOr("package", DEFAULT_PACKAGE);
        if (!PACKAGE.matcher(packageName).matches()) {
            err.println("参数错误：--package 必须是合法的 Java 包名，实际：" + packageName);
            return PwCli.EXIT_USAGE;
        }

        RunContext context;
        try {
            context = options.has("run-dir")
                    ? RunContext.at(ProjectRoot.resolve(root, options.require("run-dir", "run 目录")))
                    : RunContext.create(ProjectRoot.runRoot(root));
            Files.createDirectories(context.featuresDir());
            Files.createDirectories(context.glueDir());
        } catch (IOException e) {
            err.println("无法创建产物目录：" + e.getMessage());
            return PwCli.EXIT_INPUT;
        }

        RequirementScriptService.Result result =
                RequirementScriptService.generate(text, context.featuresDir(), context.glueDir(), packageName);
        int exit = switch (result.exitCode()) {
            case RequirementScriptService.EXIT_OK -> PwCli.EXIT_OK;
            case RequirementScriptService.EXIT_INPUT_ERROR -> PwCli.EXIT_INPUT;
            default -> PwCli.EXIT_FAILED;
        };

        String digest = sha256(text);
        String report = pretty(toJson(context, packageName, digest, text.length(), result, exit));
        try {
            Files.writeString(context.genReport(), report, StandardCharsets.UTF_8);
        } catch (IOException e) {
            err.println("无法写入生成台账 " + context.genReport() + "：" + e.getMessage());
            return PwCli.EXIT_INPUT;
        }

        if (json) {
            out.println(report);
        } else {
            printText(context, digest, result, exit, err, out);
        }
        return exit;
    }

    private static void printText(RunContext context, String digest, RequirementScriptService.Result result,
                                  int exit, PrintStream err, PrintStream out) {
        out.println("pw gen —— 需求 → 草稿脚本");
        out.println("  运行目录：" + context.dir());
        out.println("  需求摘要：sha256:" + digest + "（" + result.writtenFiles().size() + " 个产物）");
        for (Path file : result.writtenFiles()) {
            out.println("    - " + file);
        }
        out.println("  校验    ：" + result.verification().status());
        if (exit == PwCli.EXIT_OK) {
            out.println("  台账    ：" + context.genReport());
            out.println("  下一步  ：pw run --run-dir " + context.dir() + "（或 pw flow 一次跑完）");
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

    private static ObjectNode toJson(RunContext context, String packageName, String digest, int chars,
                                     RequirementScriptService.Result result, int exit) {
        ObjectNode root = MAPPER.createObjectNode();
        root.put("exitCode", exit);
        root.put("runId", context.id());
        root.put("runDir", context.dir().toString());
        root.put("package", packageName);
        root.put("requirementSha256", digest);
        root.put("requirementChars", chars);
        root.put("message", result.message());
        ArrayNode files = root.putArray("files");
        result.writtenFiles().forEach(file -> files.add(file.toString()));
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
