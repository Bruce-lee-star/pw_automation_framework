package com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.codegen.binding;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 本仓已注册的步骤句式（只读事实，不参与生成决策之外的任何事）。
 *
 * <h2>为什么生成前必须先扫一遍</h2>
 * <p>同一个句式被注册两次，Cucumber 在<b>注册阶段</b>就抛 {@code DuplicateStepDefinition}：
 * 不是这一条用例失败，而是整个套件起不来。所以"这句本仓有没有"必须是生成前的输入，
 * 而不是生成后祈祷没有。业务仓往往已经有 {@code logon DBB {string} environment as user {string}}
 * 这种核心句式，新功能的场景十有八九会用到它。</p>
 *
 * <h2>为什么这里用正则，而不是接 Cucumber 的注册表</h2>
 * <p>生成发生在<b>编译之前</b>：那时步骤类还没编译好，拿不到运行时注册表。正则扫源码是这一层唯一
 * 可用的信息来源；它的已知误差是"被注释掉的注解也会被算作已定义"，后果是少生成一个方法而不是重复注册
 * ——偏保守的一侧，可以接受。真正需要零误差的地方（业务仓自己的索引、CI 门禁）另有实现。</p>
 */
public final class StepRegistry {

    /** 带注解的步骤方法：{@code @Given("...")} / {@code @When("...")} … */
    private static final Pattern ANNOTATION = Pattern.compile(
            "@(?:Given|When|Then|And|But)\\s*\\(\\s*\"((?:[^\"\\\\]|\\\\.)*)\"");

    private static final Pattern METHOD = Pattern.compile(
            "\\bpublic\\s+void\\s+(\\w+)\\s*\\(");

    private final Map<String, String> definedBy;

    private StepRegistry(Map<String, String> definedBy) {
        this.definedBy = Map.copyOf(definedBy);
    }

    /** 空表：调用方拿不到源码根时使用（等价于"假设本仓没有已注册句式"）。 */
    public static StepRegistry empty() {
        return new StepRegistry(Map.of());
    }

    /**
     * 扫一个源码根下所有 {@code *.java}，收集句式 → 定义位置（{@code 相对路径:行号}）。
     *
     * @param javaRoot 源码根（如 {@code src/test/java}）；不存在时返回空表而不是失败——
     *                 新建工程第一次生成时本来就没有源码
     */
    public static StepRegistry scan(Path javaRoot) throws IOException {
        if (javaRoot == null || !Files.isDirectory(javaRoot)) {
            return empty();
        }
        Map<String, String> found = new TreeMap<>();
        try (Stream<Path> files = Files.walk(javaRoot)) {
            for (Path file : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                String relative = javaRoot.relativize(file).toString().replace('\\', '/');
                String text = Files.readString(file, StandardCharsets.UTF_8);
                collect(text, relative, found);
            }
        }
        return new StepRegistry(found);
    }

    private static void collect(String text, String relative, Map<String, String> found) {
        //  注释里的用法示例不是"已注册的步骤"：先剥注释，行号仍对得上
        String[] lines = JavaSource.stripComments(text).split("\\R", -1);
        for (int i = 0; i < lines.length; i++) {
            Matcher matcher = ANNOTATION.matcher(lines[i]);
            while (matcher.find()) {
                String pattern = unescape(matcher.group(1));
                //  同一句式写两遍本身是错误，但这里只记录不报错：报错属于业务仓的门禁，
                //  生成器只需要知道"有"，多记一次不影响它跳过
                found.putIfAbsent(pattern, relative + ":" + (i + 1));
            }
        }
    }

    private static String unescape(String raw) {
        return raw.replace("\\\"", "\"").replace("\\\\", "\\");
    }

    /** 句式的定义位置；未定义返回 {@code null}。 */
    public String definedBy(String phrase) {
        return definedBy.get(phrase);
    }

    /** 该句式是否已在本仓注册。 */
    public boolean contains(String phrase) {
        return definedBy.containsKey(phrase);
    }

    /** 全部已注册句式（只读视图）。 */
    public Set<String> patterns() {
        return definedBy.keySet();
    }

    public int size() {
        return definedBy.size();
    }

    public boolean isEmpty() {
        return definedBy.isEmpty();
    }

    /** 与另一张表合并（同一句式以先出现者为准）。 */
    public StepRegistry plus(StepRegistry other) {
        Map<String, String> merged = new LinkedHashMap<>(definedBy);
        other.definedBy.forEach(merged::putIfAbsent);
        return new StepRegistry(merged);
    }

    /**
     * 从一组 Java 源文件内容里抽方法名（Steps/Page 类增量更新时用：
     * 已有同名方法就不再追加，避免"一个类里两个 fillWith"）。
     */
    public static Set<String> methodNames(String source) {
        java.util.Set<String> names = new java.util.LinkedHashSet<>();
        Matcher matcher = METHOD.matcher(source == null ? "" : source);
        while (matcher.find()) {
            names.add(matcher.group(1));
        }
        return names;
    }
}