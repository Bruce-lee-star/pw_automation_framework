package com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.codegen.binding;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 一条需求对一个功能的四类资产各是什么动作：<b>新增 / 保持 / 删除</b>。
 *
 * <p>为什么不能按"新需求"和"旧用例"两分：同一条需求可能只是改了一句 When，也可能把某个场景整条废掉，
 * 还可能让某个 steps 方法、某个页面字段再没人用。只按 feature 比场景，代码就会留下没人引用的
 * step 定义与页面字段——它们照样注册、照样能被 Cucumber 匹配，于是"删掉的东西又活过来"。
 * 所以这里按<b>引用关系</b>判定，不看文件新旧：</p>
 * <ul>
 *   <li>feature 里有步骤、但本功能 glue/steps 没有对应定义 → {@link Action#NEW}（要补代码）；</li>
 *   <li>glue/steps 有定义、但仓里任何 feature 都不再出现这句话 → {@link Action#DELETE}（孤儿）；</li>
 *   <li>pageObject 的 {@code @RoleElement} 字段在源码里没有任何引用 → {@link Action#DELETE}；</li>
 *   <li>两者都在 → {@link Action#KEEP}，不用动。</li>
 * </ul>
 *
 * <p>只读判定；删除动作由调用方在显式开关下执行，并且先归档原文件。</p>
 */
public final class AssetImpact {

    /** 一个资产的动作。 */
    public enum Action { NEW, KEEP, DELETE }

    /** 一条判定：角色、文件、符号、动作与理由。 */
    public record Item(String role, String file, String symbol, Action action, String reason) {}

    /** 一条需求的资产动作清单。 */
    public record Report(String featureRole, List<Item> items, List<String> notes) {
        public Report {
            items = List.copyOf(items);
            notes = List.copyOf(notes);
        }

        public List<Item> by(Action action) {
            return items.stream().filter(i -> i.action() == action).toList();
        }

        public long count(Action action) {
            return by(action).size();
        }

        /** Markdown：先给结论，再逐条给证据，最后给"要人做什么"。 */
        public String markdown() {
            StringBuilder out = new StringBuilder();
            out.append("# Asset impact\n\n");
            out.append("- feature: ").append(featureRole).append('\n');
            out.append("- new (needs code): ").append(count(Action.NEW)).append('\n');
            out.append("- keep (untouched): ").append(count(Action.KEEP)).append('\n');
            out.append("- delete candidates: ").append(count(Action.DELETE)).append('\n');
            out.append("\n| role | file | symbol | action | why |\n");
            out.append("| --- | --- | --- | --- | --- |\n");
            for (Item item : items) {
                out.append("| ").append(item.role())
                        .append(" | ").append(item.file())
                        .append(" | ").append(item.symbol())
                        .append(" | ").append(item.action())
                        .append(" | ").append(item.reason())
                        .append(" |\n");
            }
            out.append("\n## What to do\n\n");
            if (!notes.isEmpty()) {
                out.append("> ");
                out.append(String.join("\n> ", notes));
                out.append("\n\n");
            }
            out.append("1. `NEW` 是需求带来的代码任务：步骤定义、页面字段要补在标准落点，**工具不伪造方法体**。\n");
            out.append("2. `DELETE` 是孤儿：没有任何 feature 再引用它。确认后可用 `--prune-orphans` 删除，")
                    .append("原文件会先归档到 `~/.pw/.../changes/previous/`，随时能翻出来对照。\n");
            out.append("3. `KEEP` 不用动。情景级动作（追加 / 改写 / 失效）看 `*.change-report.md`，两份一起读才是完整判断。\n");
            return out.toString();
        }
    }

    private static final Pattern STEP_LINE = Pattern.compile("^\\s*(?:Given|When|Then|And|But)\\**\\s+(.+?)\\s*$");
    private static final Pattern ANNOTATION = Pattern.compile(
            "@(?:Given|When|Then|And|But)\\s*\\(\\s*\"((?:[^\"\\\\]|\\\\.)*)\"");
    private static final Pattern PLACEHOLDER = Pattern.compile("\\{\\s*([a-zA-Z_][a-zA-Z0-9_]*)\\s*}");
    private static final Pattern ROLE_FIELD = Pattern.compile(
            "@RoleElement[^\\n]*\\n\\s*(?:private|protected|public)?\\s*[\\w.<>\\[\\]]+\\s+(\\w+)\\s*[;=]");

    private AssetImpact() {}

    /**
     * 判定四类资产各自的动作。
     *
     * @param featureRole  feature 层的动作（NEW / UPDATE），由调用方按"目标文件是否已存在"给出
     * @param featureBase  全部 feature 的根目录（引用关系的来源）
     * @param javaRoot     源码根（判断页面字段有没有被代码引用）
     * @param glueFile     本功能的 Glue（可为 {@code null} 或不存在）
     * @param stepsFile    本功能的 Steps
     * @param pageFile     本功能的 Page
     * @throws IOException 目录不可读
     */
    public static Report assess(String featureRole, Path featureBase, Path featureFile, Path javaRoot,
                                Path glueFile, Path stepsFile, Path pageFile) throws IOException {
        //  two different reference sets, deliberately:
        //  - referenced: every feature in the repo (decides KEEP vs DELETE)
        //  - functionSteps: this requirement's own scenarios (decides NEW)
        List<String> referenced = featureStepTexts(featureBase);
        List<String> functionSteps = featureStepTexts(featureFile);
        List<Item> items = new ArrayList<>();
        List<String> notes = new ArrayList<>();

        Set<String> definedAnywhere = new LinkedHashSet<>();
        collectPhrases(javaRoot, definedAnywhere);
        for (String text : functionSteps) {
            if (!matchesAny(definedAnywhere, text)) {
                items.add(new Item("steps", "", text, Action.NEW,
                        "no step definition matches this phrase"));
            }
        }

        addDefinitions(items, definedAnywhere, "glue", scopeOf(glueFile), referenced);
        addDefinitions(items, definedAnywhere, "steps", scopeOf(stepsFile), referenced);

        List<Path> pageScopes = javaFilesOf(scopeOf(pageFile));
        if (pageScopes.isEmpty() && pageFile != null) {
            notes.add("page object for this function is not under the configured layout; "
                    + "run --inventory to see where it actually lives");
        }
        for (Path page : pageScopes) {
            String code = allJavaText(javaRoot, page);
            String pageText = Files.readString(page, StandardCharsets.UTF_8);
            Matcher matcher = ROLE_FIELD.matcher(JavaSource.stripComments(pageText));
            while (matcher.find()) {
                String field = matcher.group(1);
                boolean used = code.contains(field);
                items.add(new Item("pageObject", display(page), field,
                        used ? Action.KEEP : Action.DELETE,
                        used ? "referenced by code" : "no code references this field"));
            }
        }
        if (items.stream().noneMatch(i -> "glue".equals(i.role()) || "steps".equals(i.role()))
                && (glueFile != null || stepsFile != null)) {
            notes.add("glue/steps for this function are not under the configured layout; "
                    + "nothing was judged as orphan, run --inventory first");
        }
        return new Report(featureRole, items, notes);
    }

    /** 本功能的代码范围：目标文件所在目录；没有目标文件时为空。 */
    private static Path scopeOf(Path file) {
        return file == null ? null : file.getParent();
    }

    private static List<Path> javaFilesOf(Path dir) throws IOException {
        if (dir == null || !Files.isDirectory(dir)) {
            return List.of();
        }
        try (Stream<Path> files = Files.walk(dir)) {
            return files.filter(Files::isRegularFile)
                    .filter(p -> p.toString().endsWith(".java"))
                    .filter(p -> !p.toString().contains("target"))
                    .toList();
        }
    }

    private static void collectPhrases(Path dir, Set<String> sink) throws IOException {
        for (Path file : javaFilesOf(dir)) {
            Matcher matcher = ANNOTATION.matcher(
                    JavaSource.stripComments(Files.readString(file, StandardCharsets.UTF_8)));
            while (matcher.find()) {
                sink.add(unescape(matcher.group(1)));
            }
        }
    }

    private static void addDefinitions(List<Item> items, Set<String> defined,
                                       String role, Path dir, List<String> stepTexts)
            throws IOException {
        for (Path file : javaFilesOf(dir)) {
            Matcher matcher = ANNOTATION.matcher(
                    JavaSource.stripComments(Files.readString(file, StandardCharsets.UTF_8)));
            while (matcher.find()) {
                String phrase = unescape(matcher.group(1));
                defined.add(phrase);
                boolean used = stepTexts.stream().anyMatch(step -> toMatcher(phrase).matcher(step).matches());
                items.add(new Item(role, display(file), phrase,
                        used ? Action.KEEP : Action.DELETE,
                        used ? "used by a feature step" : "no feature step uses this definition"));
            }
        }
    }

    private static boolean matchesAny(List<String> phrases, String text) {
        for (String phrase : phrases) {
            if (toMatcher(phrase).matcher(text).matches()) {
                return true;
            }
        }
        return false;
    }

    private static boolean matchesAny(Set<String> phrases, String text) {
        return matchesAny(List.copyOf(phrases), text);
    }

    /** 步骤表达式 → 正则：{@code {string}} 收引号里的字面值，{@code {int}} 收数字。 */
    static Pattern toMatcher(String phrase) {
        StringBuilder regex = new StringBuilder();
        Matcher matcher = PLACEHOLDER.matcher(phrase);
        int last = 0;
        while (matcher.find()) {
            regex.append(Pattern.quote(phrase.substring(last, matcher.start())));
            String type = matcher.group(1).toLowerCase(Locale.ROOT);
            switch (type) {
                case "string" -> regex.append("\"?[^\"]*\"?");
                case "int", "long", "short", "byte", "float", "double", "bigdecimal" ->
                        regex.append("-?\\d+(?:\\.\\d+)?");
                case "word" -> regex.append("\\S+");
                default -> regex.append(".*?");
            }
            last = matcher.end();
        }
        regex.append(Pattern.quote(phrase.substring(last)));
        return Pattern.compile(regex.toString());
    }

    private static List<String> featureStepTexts(Path target) throws IOException {
        if (target == null) {
            return List.of();
        }
        List<Path> files = Files.isRegularFile(target)
                ? List.of(target)
                : filesUnder(target, ".feature");
        if (files.isEmpty()) {
            return List.of();
        }
        List<String> texts = new ArrayList<>();
        for (Path file : files) {
            for (String line : Files.readString(file, StandardCharsets.UTF_8).split("\\R", -1)) {
                Matcher matcher = STEP_LINE.matcher(line);
                if (matcher.matches()) {
                    texts.add(matcher.group(1));
                }
            }
        }
        return texts;
    }

    private static List<Path> filesUnder(Path dir, String suffix) throws IOException {
        if (dir == null || !Files.isDirectory(dir)) {
            return List.of();
        }
        try (Stream<Path> files = Files.walk(dir)) {
            return files.filter(Files::isRegularFile)
                    .filter(p -> p.toString().endsWith(suffix))
                    .filter(p -> !p.toString().contains("target"))
                    .toList();
        }
    }

    /** 全部源码文本：{@code exclude} 是"声明这个字段的文件"——它自己当然含有字段名，不能算引用。 */
    private static String allJavaText(Path javaRoot, Path exclude) throws IOException {
        if (javaRoot == null || !Files.isDirectory(javaRoot)) {
            return "";
        }
        Path skip = exclude == null ? null : exclude.toAbsolutePath().normalize();
        StringBuilder all = new StringBuilder();
        try (Stream<Path> files = Files.walk(javaRoot)) {
            for (Path file : files.filter(Files::isRegularFile)
                    .filter(p -> p.toString().endsWith(".java"))
                    .filter(p -> !p.toString().contains("target"))
                    .filter(p -> skip == null || !p.toAbsolutePath().normalize().equals(skip))
                    .toList()) {
                all.append(JavaSource.stripComments(Files.readString(file, StandardCharsets.UTF_8)));
            }
        }
        return all.toString();
    }

    /** 报告里的路径必须是<b>可直接删的绝对路径</b>：删除那一步不接受"相对哪个根"。 */
    private static String display(Path file) {
        if (file == null) {
            return "";
        }
        return file.toAbsolutePath().normalize().toString().replace('\\', '/');
    }

    private static String unescape(String raw) {
        return raw.replace("\\\"", "\"").replace("\\\\", "\\");
    }
}
