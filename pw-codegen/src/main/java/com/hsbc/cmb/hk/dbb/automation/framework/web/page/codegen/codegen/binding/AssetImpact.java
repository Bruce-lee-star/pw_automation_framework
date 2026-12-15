package com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.codegen.binding;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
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
            out.append("- feature: ").append(cell(featureRole)).append('\n');
            out.append("- new (needs code): ").append(count(Action.NEW)).append('\n');
            out.append("- keep (untouched): ").append(count(Action.KEEP)).append('\n');
            out.append("- delete candidates: ").append(count(Action.DELETE)).append('\n');
            out.append("\n| role | file | symbol | action | why |\n");
            out.append("| --- | --- | --- | --- | --- |\n");
            for (Item item : items) {
                out.append("| ").append(cell(item.role()))
                        .append(" | ").append(cell(item.file()))
                        .append(" | ").append(cell(item.symbol()))
                        .append(" | ").append(cell(item.action().name()))
                        .append(" | ").append(cell(item.reason()))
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

    /**
     * 步骤行关键字：英文与常见本地化写法都认。Gherkin 支持多语言，只认英文时
     * 中文 feature 的 referenced 会是空的，进而把本功能所有定义误判成孤儿。
     */
    private static final Pattern STEP_LINE = Pattern.compile(
            "^\\s*(?:Given|When|Then|And|But|假如|假设|假定|前提|当|那么|则|并且|而且|同时|但是|但|\\*)"
                    + "\\**\\s+(.+?)\\s*$");
    /** 与删除端同源：inline 注解不算定义，避免出现判得出却删不掉的永久 skip。 */
    private static final Pattern ANNOTATION = JavaSource.STEP_ANNOTATION;
    private static final Pattern PLACEHOLDER = Pattern.compile("\\{\\s*([a-zA-Z_][a-zA-Z0-9_]*)\\s*}");
    private static final Pattern ROLE_FIELD = Pattern.compile(
            "@RoleElement[^\\n]*\\n\\s*(?:private|protected|public)?\\s*[\\w.<>\\[\\]]+\\s+(\\w+)\\s*[;=]");

    /** 注解之后的方法声明：类型与修饰符允许常见形态，取最后一个标识符作为方法名。 */
    private static final Pattern METHOD_DECLARATION = Pattern.compile(
            "\\b(?:[\\w.$<>\\[\\],?]+\\s+)+([A-Za-z_$][\\w$]*)\\s*\\(");
    /** 调用点：一次扫过全文收集名字，后面按定义查表，不再每条定义 walk 一遍源码根。 */
    private static final Pattern CALL = Pattern.compile("\\b([A-Za-z_$][\\w$]*)\\s*\\(");
    /** 字段声明形态：同名声明不能算"被引用"，否则两个分区的 submit 会互相保活。 */
    private static final Pattern FIELD_DECLARATION = Pattern.compile(
            "(?:^|\\n)\\s*(?:@[^\\n]*\\n\\s*)*"
                    + "(?:(?:private|protected|public|static|final|transient|volatile)\\s+)*"
                    + "[\\w.<>\\[\\],?]+\\s+%s\\s*[;=]");

    private AssetImpact() {}

    /**
     * 一次遍历源码根建好的查询表。
     *
     * <p>企业仓的定义数是千级、文件数是百级；原先"每条定义 walk 一次全仓"会放大成百万次读+遮罩，
     * 单次 gen 就是分钟级。这里把 IO 与词法处理各做一次，后面全是内存查表。</p>
     */
    private record CodeIndex(Map<Path, String> strippedByFile,
                             Map<Path, Set<String>> callsByFile,
                             Map<Path, Set<String>> declaredByFile) {

        static CodeIndex of(Path javaRoot) throws IOException {
            Map<Path, String> stripped = new LinkedHashMap<>();
            Map<Path, Set<String>> calls = new LinkedHashMap<>();
            Map<Path, Set<String>> declared = new LinkedHashMap<>();
            if (javaRoot == null || !Files.isDirectory(javaRoot)) {
                return new CodeIndex(stripped, calls, declared);
            }
            try (Stream<Path> files = Files.walk(javaRoot)) {
                for (Path file : files.filter(Files::isRegularFile)
                        .filter(p -> p.toString().endsWith(".java"))
                        .filter(p -> !isBuildOutput(p))
                        .toList()) {
                    Path key = file.toAbsolutePath().normalize();
                    String raw = Files.readString(file, StandardCharsets.UTF_8);
                    String text = JavaSource.stripComments(raw);
                    stripped.put(key, text);
                    //  调用/声明只认结构文本：文本块里的 "count("、SQL 片段不能算跨类调用
                    String structural = JavaSource.maskNonCode(raw);
                    Set<String> called = new LinkedHashSet<>();
                    Matcher callMatcher = CALL.matcher(structural);
                    while (callMatcher.find()) {
                        called.add(callMatcher.group(1));
                    }
                    calls.put(key, called);
                    Set<String> declares = new LinkedHashSet<>();
                    Matcher declarationMatcher = METHOD_DECLARATION.matcher(structural);
                    while (declarationMatcher.find()) {
                        declares.add(declarationMatcher.group(1));
                    }
                    declared.put(key, declares);
                }
            }
            return new CodeIndex(stripped, calls, declared);
        }

        String textOf(Path file) throws IOException {
            String cached = strippedByFile.get(file.toAbsolutePath().normalize());
            return cached == null
                    ? JavaSource.stripComments(Files.readString(file, StandardCharsets.UTF_8))
                    : cached;
        }

        /** 方法名是否在别的文件里被调用；声明同名方法只算定义，不算跨类引用。 */
        boolean calledElsewhere(Path self, String method) {
            Path skip = self.toAbsolutePath().normalize();
            for (Map.Entry<Path, Set<String>> entry : callsByFile.entrySet()) {
                Path file = entry.getKey();
                if (file.equals(skip)) {
                    continue;
                }
                if (entry.getValue().contains(method)
                        && !declaredByFile.getOrDefault(file, Set.of()).contains(method)) {
                    return true;
                }
            }
            return false;
        }
    }

    /**
     * 判定四类资产各自的动作。
     *
     * @param featureRole  feature 层的动作（NEW / UPDATE），由调用方在生成器写盘之前给出
     * @param featureBase  全部 feature 的根目录（引用关系的来源）
     * @param javaRoot     源码根（判断页面字段有没有被代码引用）
     * @param glueFile     本功能的 Glue（可为 {@code null} 或不存在）
     * @param stepsFile    本功能的 Steps
     * @param pageFile     本功能的 Page
     * @throws IOException 目录不可读
     */
    public static Report assess(String featureRole, Path featureBase, Path featureFile, Path javaRoot,
                                Path glueFile, Path stepsFile, Path pageFile) throws IOException {
        //  一次 walk 建索引：短语收集、跨类调用、字段引用全部查表
        CodeIndex index = CodeIndex.of(javaRoot);
        //  two different reference sets, deliberately:
        //  - referenced: every feature in the repo (decides KEEP vs DELETE)
        //  - functionSteps: this requirement's own scenarios (decides NEW)
        List<String> referenced = featureStepTexts(featureBase);
        List<String> functionSteps = featureStepTexts(featureFile);
        List<Item> items = new ArrayList<>();
        List<String> notes = new ArrayList<>();

        boolean hasFeatureFiles = hasFeatureFilesUnder(featureBase);
        boolean suppressDeletion = referenced.isEmpty() && hasFeatureFiles;
        if (suppressDeletion) {
            //  有 feature 却一行步骤都读不到：多半是语言/格式没认出来。此时禁出删除候选，
            //  否则会把本功能所有定义一次性误删。
            notes.add("feature files exist but no steps could be read (unsupported keywords or format);"
                    + " deletion candidates are suppressed until the step language is recognized");
        }

        Set<String> definedAnywhere = new LinkedHashSet<>();
        collectPhrases(index, definedAnywhere);
        Set<String> missingSteps = new LinkedHashSet<>();
        for (String text : functionSteps) {
            if (!matchesAny(definedAnywhere, text)) {
                missingSteps.add(text);
            }
        }
        String stepsLanding = display(stepsFile);
        for (String text : missingSteps) {
            items.add(new Item("steps", stepsLanding, text, Action.NEW,
                    "no step definition matches this phrase"));
        }

        Set<Path> judgedDirs = new LinkedHashSet<>();
        addDefinitions(items, definedAnywhere, "glue", scopeOf(glueFile), referenced, index,
                suppressDeletion, judgedDirs);
        addDefinitions(items, definedAnywhere, "steps", scopeOf(stepsFile), referenced, index,
                suppressDeletion, judgedDirs);
        //  老布局的步骤类不在本功能目录下：不额外扫一遍，报告就是 0/0/0 的"全盲"
        int legacy = addLegacyDefinitions(items, referenced, index, suppressDeletion, judgedDirs, javaRoot);
        if (legacy > 0) {
            notes.add(legacy + " step definition(s) outside the configured function layout"
                    + " were judged as legacy");
        }

        List<Path> pageScopes = javaFilesOf(scopeOf(pageFile));
        if (pageScopes.isEmpty() && pageFile != null) {
            notes.add("page object for this function is not under the configured layout; "
                    + "run --inventory to see where it actually lives");
        }
        for (Path page : pageScopes) {
            Matcher matcher = ROLE_FIELD.matcher(index.textOf(page));
            while (matcher.find()) {
                String field = matcher.group(1);
                boolean used = referencedByCode(index, field);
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
                    .filter(p -> !isBuildOutput(p))
                    .toList();
        }
    }

    private static void collectPhrases(CodeIndex index, Set<String> sink) {
        for (String source : index.strippedByFile().values()) {
            Matcher matcher = ANNOTATION.matcher(source);
            while (matcher.find()) {
                sink.add(unescape(matcher.group(1)));
            }
        }
    }

    private static void addDefinitions(List<Item> items, Set<String> defined, String role, Path dir,
                                       List<String> stepTexts, CodeIndex index, boolean suppressDeletion,
                                       Set<Path> judgedDirs)
            throws IOException {
        if (dir == null || !judgedDirs.add(dir.toAbsolutePath().normalize())) {
            return;
        }
        for (Path file : javaFilesOf(dir)) {
            String source = index.textOf(file);
            Matcher matcher = ANNOTATION.matcher(source);
            while (matcher.find()) {
                String phrase = unescape(matcher.group(1));
                defined.add(phrase);
                String method = methodAfter(source, matcher.end());
                boolean usedByFeature = stepTexts.stream()
                        .anyMatch(step -> toMatcher(phrase).matcher(step).matches());
                boolean usedByCode = method != null && index.calledElsewhere(file, method);
                Action action = (usedByFeature || usedByCode || suppressDeletion)
                        ? Action.KEEP : Action.DELETE;
                String reason = usedByFeature ? "used by a feature step"
                        : usedByCode ? "called by other java code (" + method + ")"
                                : suppressDeletion ? "deletion suppressed: step language not recognized"
                                        : "no feature step uses this definition";
                items.add(new Item(role, display(file), phrase, action, reason));
            }
        }
    }

    /** 布局外的步骤定义也要进判定，否则 legacy 仓的影响报告永远 0/0/0。 */
    private static int addLegacyDefinitions(List<Item> items, List<String> stepTexts,
                                            CodeIndex index, boolean suppressDeletion,
                                            Set<Path> judgedDirs, Path javaRoot) throws IOException {
        if (javaRoot == null || !Files.isDirectory(javaRoot)) {
            return 0;
        }
        int added = 0;
        for (Path file : javaFilesOf(javaRoot)) {
            Path absolute = file.toAbsolutePath().normalize();
            boolean alreadyJudged = judgedDirs.stream().anyMatch(absolute::startsWith);
            if (alreadyJudged) {
                continue;
            }
            String source = index.textOf(file);
            Matcher matcher = ANNOTATION.matcher(source);
            while (matcher.find()) {
                String phrase = unescape(matcher.group(1));
                String method = methodAfter(source, matcher.end());
                boolean usedByFeature = stepTexts.stream()
                        .anyMatch(step -> toMatcher(phrase).matcher(step).matches());
                boolean usedByCode = method != null && index.calledElsewhere(file, method);
                Action action = (usedByFeature || usedByCode || suppressDeletion)
                        ? Action.KEEP : Action.DELETE;
                String reason = usedByFeature ? "used by a feature step"
                        : usedByCode ? "called by other java code (" + method + ")"
                        : suppressDeletion ? "deletion suppressed: step language not recognized"
                        : "no feature step uses this definition";
                items.add(new Item("legacy", display(file), phrase, action, reason));
                added++;
            }
        }
        return added;
    }

    /** 从注解结束处向后找最近的方法声明名；找不到返回 {@code null}（不据此判 KEEP）。 */
    private static String methodAfter(String source, int from) {
        Matcher matcher = METHOD_DECLARATION.matcher(source.substring(Math.min(from, source.length())));
        return matcher.find() ? matcher.group(1) : null;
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
            //  Gherkin docstring 里的 "Then ..." 是文案，不是步骤；必须与围栏一起跳过
            boolean docstring = false;
            for (String line : Files.readString(file, StandardCharsets.UTF_8).split("\\R", -1)) {
                if (line.strip().startsWith("\"\"\"")) {
                    docstring = !docstring;
                    continue;
                }
                if (docstring) {
                    continue;
                }
                Matcher matcher = STEP_LINE.matcher(line);
                if (matcher.matches()) {
                    texts.add(matcher.group(1));
                }
            }
        }
        return texts;
    }

    /**
     * feature 文件集合：草稿（agent-cases）明确不是资产，不能让录制草稿阻止删除。
     */
    private static List<Path> filesUnder(Path dir, String suffix) throws IOException {
        if (dir == null || !Files.isDirectory(dir)) {
            return List.of();
        }
        try (Stream<Path> files = Files.walk(dir)) {
            return files.filter(Files::isRegularFile)
                    .filter(p -> p.toString().endsWith(suffix))
                    .filter(p -> !isBuildOutput(p))
                    .filter(p -> !isDraft(p))
                    .toList();
        }
    }

    /** 仓里是否存在可识别的 feature 文件（用于决定"读不到步骤"时是否禁删）。 */
    private static boolean hasFeatureFilesUnder(Path dir) throws IOException {
        return dir != null && Files.isDirectory(dir) && !filesUnder(dir, ".feature").isEmpty();
    }

    /** 录制草稿目录名，与资产盘点口径一致：不算正式 feature。 */
    private static boolean isDraft(Path path) {
        for (Path segment : path) {
            if ("agent-cases".equals(segment.toString())) {
                return true;
            }
        }
        return false;
    }

    /**
     * 字段是否在代码里被引用：词边界匹配，避免 {@code userInput} 命中 {@code userInputLabel}；
     * 声明形态（含前置注解）不算引用，但<b>声明文件自身的其它代码算</b>——页面对象本类方法
     * {@code return submit;} 是真实使用，删掉字段会直接编译不过。
     */
    private static boolean referencedByCode(CodeIndex index, String field) {
        Pattern declaration = Pattern.compile(String.format(Locale.ROOT,
                FIELD_DECLARATION.pattern(), Pattern.quote(field)));
        Pattern usage = Pattern.compile("\\b" + Pattern.quote(field) + "\\b");
        for (String code : index.strippedByFile().values()) {
            String withoutDeclaration = declaration.matcher(code).replaceAll(" ");
            if (usage.matcher(withoutDeclaration).find()) {
                return true;
            }
        }
        return false;
    }

    /** Markdown 表格单元格：不转义会把符号里的 {@code |} 当成新列，整张表错位。 */
    private static String cell(String value) {
        return value == null ? "" : value.replace("|", "\\|").replace('\n', ' ').replace('\r', ' ');
    }

    /**
     * 构建产物判断：只有路径段恰好等于 {@code target} 才跳过。
     * 子串匹配会把 {@code targetlocator} / {@code targetmanagement} 这类业务包一起误杀。
     */
    private static boolean isBuildOutput(Path path) {
        for (Path segment : path) {
            if ("target".equals(segment.toString())) {
                return true;
            }
        }
        return false;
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
