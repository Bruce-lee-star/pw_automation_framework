package com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.codegen.binding;

import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.StepPlan;

import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 生成脚本的确定性验证：Plan 回读、Glue/Steps 一致性、文件名与 public class 对齐、可选 javac。
 *
 * <p>严格不使用浏览器：本验证只回答「产物自洽且可编译」，不回答「业务功能正确」。</p>
 */
public final class ScriptVerifier {

    private static final Pattern GLUE_CALL = Pattern.compile("steps\\.(\\w+)\\(([^)]*)\\)");
    private static final Pattern STEPS_METHOD = Pattern.compile("public void (\\w+)\\(([^)]*)\\)");
    private static final Pattern PUBLIC_CLASS = Pattern.compile("public\\s+(?:final\\s+)?class\\s+(\\w+)");

    private ScriptVerifier() {
    }

    /** PASS / FAIL / COMPILE_SKIPPED；issues 为空表示全部检查通过。 */
    public record Verification(String status, List<String> issues, String compilerOutput) {
        public Verification {
            issues = List.copyOf(issues);
            compilerOutput = compilerOutput == null ? "" : compilerOutput;
        }
    }

    public static Verification verify(String planJson,
                                      StepPlanCodegenAdapter.StepPlanCodegenResult artifacts,
                                      List<Path> writtenFiles) {
        List<String> issues = new ArrayList<>();
        try {
            StepPlan reparsed = StepPlan.parse(planJson);
            if (!reparsed.planDigest().equals(artifacts.planDigest)) {
                issues.add("planDigest mismatch: generated artifacts do not match parsed plan");
            }
        } catch (RuntimeException e) {
            issues.add("StepPlan round-trip failed: " + e.getMessage());
        }

        checkGlueAndSteps(artifacts, issues);
        checkClassNames(writtenFiles, issues);
        String compilerOutput = compileIfAvailable(writtenFiles, issues);
        String status = issues.isEmpty() ? "PASS" : "FAIL";
        if (issues.isEmpty() && compilerOutput.contains("javac unavailable")) {
            status = "COMPILE_SKIPPED";
        }
        return new Verification(status, issues, compilerOutput);
    }

    private static void checkGlueAndSteps(StepPlanCodegenAdapter.StepPlanCodegenResult artifacts,
                                          List<String> issues) {
        Set<String> called = new HashSet<>();
        Matcher glueMatcher = GLUE_CALL.matcher(artifacts.glueContent);
        while (glueMatcher.find()) {
            called.add(glueMatcher.group(1) + arity(glueMatcher.group(2)));
        }
        Set<String> defined = new HashSet<>();
        Matcher stepsMatcher = STEPS_METHOD.matcher(artifacts.stepsContent);
        while (stepsMatcher.find()) {
            defined.add(stepsMatcher.group(1) + arity(stepsMatcher.group(2)));
        }
        for (String call : called) {
            if (!defined.contains(call)) {
                issues.add("Glue calls missing Steps method: " + call);
            }
        }
    }

    private static void checkClassNames(List<Path> files, List<String> issues) {
        for (Path file : files) {
            String fileName = fileName(file);
            if (!isJavaFile(file)) {
                continue;
            }
            try {
                String content = Files.readString(file);
                Matcher matcher = PUBLIC_CLASS.matcher(content);
                if (!matcher.find()) {
                    issues.add("No public class in " + fileName);
                    continue;
                }
                String expected = fileName.replace(".java", "");
                if (!expected.equals(matcher.group(1))) {
                    issues.add("File/class mismatch: " + fileName + " vs " + matcher.group(1));
                }
            } catch (IOException e) {
                issues.add("Cannot read " + fileName + ": " + e.getMessage());
            }
        }
    }

    private static String compileIfAvailable(List<Path> files, List<String> issues) {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) {
            return "javac unavailable (JRE only)";
        }
        Path output = null;
        try {
            output = Files.createTempDirectory("pw-generated-script-");
            DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
            try (StandardJavaFileManager manager =
                         compiler.getStandardFileManager(diagnostics, null, null)) {
                List<Path> javaFiles = files.stream()
                        .filter(ScriptVerifier::isJavaFile)
                        .toList();
                Iterable<? extends JavaFileObject> units = manager.getJavaFileObjectsFromPaths(javaFiles);
                List<String> options = List.of("-proc:none", "-d", output.toString(),
                        "-classpath", System.getProperty("java.class.path", ""));
                Boolean ok = compiler.getTask(null, manager, diagnostics, options, null, units).call();
                if (!Boolean.TRUE.equals(ok)) {
                    for (Diagnostic<? extends JavaFileObject> diagnostic : diagnostics.getDiagnostics()) {
                        issues.add("javac: " + diagnostic.toString());
                    }
                }
            }
        } catch (IOException | RuntimeException e) {
            issues.add("javac invocation failed: " + e.getMessage());
        } finally {
            if (output != null) {
                deleteRecursively(output);
            }
        }
        return "javac finished";
    }

    /** Path.getFileName() 对根路径返回 null；所有文件名判断统一走这里。 */
    private static String fileName(Path file) {
        Path name = file.getFileName();
        return name == null ? "" : name.toString();
    }

    private static boolean isJavaFile(Path file) {
        return fileName(file).endsWith(".java");
    }

    private static String arity(String args) {
        if (args == null || args.isBlank()) {
            return "()";
        }
        return "(" + args.split(",").length + ")";
    }

    private static void deleteRecursively(Path root) {
        try (Stream<Path> paths = Files.walk(root)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                    // 临时目录清理失败不影响验证结论
                }
            });
        } catch (IOException ignored) {
            // 同上
        }
    }
}
