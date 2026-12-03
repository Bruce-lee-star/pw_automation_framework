package com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.codegen.binding;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.PrintStream;
import java.nio.file.Path;

/**
 * 需求文本 → 脚本 CLI：供 IDE 助手 / MCP 编排层在生成阶段调用。
 *
 * <p>只调用可测服务，输出结构化 JSON；参数错误走退出码 1，文件冲突/验证失败走 2。</p>
 */
public final class RequirementToScriptCli {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private RequirementToScriptCli() {
    }

    public static void main(String[] args) {
        System.exit(run(args, System.out, System.err));
    }

    /** 可测入口：不调用 System.exit。 */
    public static int run(String[] args, PrintStream out, PrintStream err) {
        try {
            Options options = Options.parse(args);
            RequirementScriptService.Result result = RequirementScriptService.generate(
                    options.requirementText, options.featureDir, options.glueDir, options.packageName);
            out.println(MAPPER.writeValueAsString(toJson(result)));
            return result.exitCode();
        } catch (IllegalArgumentException e) {
            err.println("invalid arguments: " + e.getMessage());
            err.println("usage: RequirementToScriptCli --text <需求文本> --feature-dir <dir> "
                    + "--glue-dir <dir> [--package <pkg>]");
            return RequirementScriptService.EXIT_INPUT_ERROR;
        } catch (Exception e) {
            err.println("generation failed: " + e.getMessage());
            return RequirementScriptService.EXIT_CONFLICT;
        }
    }

    private static ObjectNode toJson(RequirementScriptService.Result result) {
        ObjectNode root = MAPPER.createObjectNode();
        root.put("exitCode", result.exitCode());
        root.put("message", result.message());
        root.put("planJson", result.planJson());
        ArrayNode files = MAPPER.createArrayNode();
        result.writtenFiles().forEach(path -> files.add(path.toString()));
        root.set("files", files);
        ObjectNode verification = MAPPER.createObjectNode();
        verification.put("status", result.verification().status());
        verification.put("compilerOutput", result.verification().compilerOutput());
        ArrayNode issues = MAPPER.createArrayNode();
        result.verification().issues().forEach(issues::add);
        verification.set("issues", issues);
        root.set("verification", verification);
        return root;
    }

    private record Options(String requirementText, Path featureDir, Path glueDir, String packageName) {
        static Options parse(String[] args) {
            String text = null;
            Path featureDir = null;
            Path glueDir = null;
            String packageName = null;
            for (int i = 0; i < args.length; i++) {
                switch (args[i]) {
                    case "--text" -> text = value(args, ++i, "--text");
                    case "--feature-dir" -> featureDir = Path.of(value(args, ++i, "--feature-dir"));
                    case "--glue-dir" -> glueDir = Path.of(value(args, ++i, "--glue-dir"));
                    case "--package" -> packageName = value(args, ++i, "--package");
                    default -> throw new IllegalArgumentException("unknown argument: " + args[i]);
                }
            }
            if (text == null || featureDir == null || glueDir == null) {
                throw new IllegalArgumentException("--text, --feature-dir and --glue-dir are required");
            }
            return new Options(text, featureDir, glueDir, packageName);
        }

        private static String value(String[] args, int index, String name) {
            if (index >= args.length) {
                throw new IllegalArgumentException("missing value for " + name);
            }
            return args[index];
        }
    }
}
