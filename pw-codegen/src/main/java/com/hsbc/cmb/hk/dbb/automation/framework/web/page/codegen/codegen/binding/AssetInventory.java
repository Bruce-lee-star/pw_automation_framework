package com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.codegen.binding;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 测试资产盘点：<b>一个功能资产的四类路径</b>——feature、glue、steps、pageObject。
 *
 * <p>路径本身就是资产的一部分：同一份用例放在旧目录里，生成器看不见、索引扫不到、review 找不到，
 * 于是"这套用例存在"这件事只在跑全量时才被人发现。所以盘点按四类角色各自的标准落点判定：
 * in place（在对应 base 里、命名也对）、legacy location（命名对但站错了目录），
 * 再补两类只有跨文件才能看出来的问题：<b>步骤短语重复注册</b>（Cucumber 注册期直接抛
 * {@code DuplicateStepDefinition}，整个套件起不来）与<b>feature 与 steps 对不上</b>。</p>
 *
 * <p>只读：不改文件、不搬目录。结论先落到用户目录，再由人决定采用、合并还是退役。</p>
 */
public final class AssetInventory {

    /** 四类资产角色。 */
    public enum Kind {
        FEATURE("feature", ".feature", ""),
        GLUE("glue", ".java", "Glue"),
        STEPS("steps", ".java", "Steps"),
        PAGE("pageObject", ".java", "Page");

        private final String label;
        private final String suffix;
        private final String classNameSuffix;

        Kind(String label, String suffix, String classNameSuffix) {
            this.label = label;
            this.suffix = suffix;
            this.classNameSuffix = classNameSuffix;
        }

        public String label() {
            return label;
        }

        String suffix() {
            return suffix;
        }

        String classNameSuffix() {
            return classNameSuffix;
        }
    }

    /** 一个资产文件。 */
    public record Entry(Kind kind, String relative, String owner, boolean inPlace, List<String> problems) {
        public Entry {
            problems = List.copyOf(problems);
        }
    }

    /** 同一句步骤短语被注册了多次：注册期就炸，和用例对不对无关。 */
    public record Duplicate(String phrase, List<String> files) {
        public Duplicate {
            files = List.copyOf(files);
        }
    }

    /** 整仓资产盘点结果。 */
    public record Report(List<Entry> entries, List<Duplicate> duplicatePhrases, Map<String, String> bases) {
        public Report {
            entries = List.copyOf(entries);
            duplicatePhrases = List.copyOf(duplicatePhrases);
            bases = Map.copyOf(bases);
        }

        public long count(Kind kind) {
            return entries.stream().filter(e -> e.kind() == kind).count();
        }

        public long inPlace() {
            return entries.stream().filter(Entry::inPlace).count();
        }

        public long misplaced() {
            return entries.stream().filter(e -> !e.inPlace()).count();
        }

        public long problems() {
            return entries.stream().filter(e -> !e.problems().isEmpty()).count();
        }

        /**
         * 配置的标准落点与仓里实际布局是否对不上。
         *
         * <p>一个资产都不在 base 里，通常不是"48 个文件都放错了"，而是 base 配的目录跟这个仓的历史布局
         * 不是一回事。这时逐行念 48 条 "legacy location" 只会让人关掉报告，必须先说清这一层。</p>
         */
        public boolean layoutMismatch() {
            return !entries.isEmpty() && inPlace() == 0;
        }

        /** Markdown 报告：按角色列路径与结论，供人与评审直接对照目录树。 */
        public String markdown() {
            StringBuilder out = new StringBuilder();
            out.append("# Test asset inventory\n\n");
            out.append("- assets: ").append(entries.size())
                    .append(" (in place ").append(inPlace())
                    .append(", legacy location ").append(misplaced()).append(")\n");
            out.append("- feature: ").append(count(Kind.FEATURE)).append('\n');
            out.append("- glue: ").append(count(Kind.GLUE)).append('\n');
            out.append("- steps: ").append(count(Kind.STEPS)).append('\n');
            out.append("- pageObject: ").append(count(Kind.PAGE)).append('\n');
            out.append("- files with problems: ").append(problems()).append('\n');
            out.append("- duplicate step phrases: ").append(duplicatePhrases.size()).append("\n");
            if (layoutMismatch()) {
                out.append("\n> **配置的标准落点与仓里实际布局不一致**：0/").append(entries.size())
                        .append(" 个资产落在 base 内。这通常不是「每个文件都放错了」，而是 `pw.artifacts.*`")
                        .append(" 指向的目录和本仓历史布局不是一回事。先决定：改配置对齐现状，还是按 base 迁移；")
                        .append("在此之前下面每一行的 `legacy location` 都只是这一条事实的重复。\n");
            }
            out.append("\n## Configured bases\n\n");
            out.append("| role | base |\n| --- | --- |\n");
            bases.forEach((role, base) -> out.append("| ").append(role).append(" | ")
                    .append(base).append(" |\n"));
            out.append("\n| role | path | owner | state | problems |\n");
            out.append("| --- | --- | --- | --- | --- |\n");
            for (Entry entry : entries) {
                out.append("| ").append(entry.kind().label())
                        .append(" | ").append(entry.relative())
                        .append(" | ").append(entry.owner())
                        .append(" | ").append(entry.inPlace() ? "in place" : "legacy location")
                        .append(" | ").append(String.join("; ", entry.problems()))
                        .append(" |\n");
            }
            if (!duplicatePhrases.isEmpty()) {
                out.append("\n## Duplicate step phrases\n\n");
                for (Duplicate duplicate : duplicatePhrases) {
                    out.append("- `").append(duplicate.phrase()).append("` → ")
                            .append(String.join(", ", duplicate.files())).append('\n');
                }
                out.append("\n重复注册在 Cucumber 注册阶段就会抛 `DuplicateStepDefinition`，")
                        .append("与用例写得对不对无关：先合并成一句，再谈步骤复用。\n");
            }
            out.append("\n## What to do\n\n");
            out.append("1. `legacy location` 的文件照旧能跑；要纳入资产，用 `pw gen --function <name>` 在标准落点生成，")
                    .append("再把旧文件里值得留的场景并过去——不要两个位置各维护一份。\n");
            out.append("2. 同一功能四类资产要能对上：feature 有故事、steps 有实现、glue 有绑定、pageObject 有元素。")
                    .append("缺哪一类就在那一类上补，不要拿通用的 `I fill \"role=...\"` 顶替业务步骤。\n");
            out.append("3. 重复短语先合并；这类问题不修，套件根本起不来，跑失败也看不出是用例的问题。\n");
            return out.toString();
        }
    }

    private static final Pattern STEP_PHRASE = Pattern.compile("@(?:Given|When|Then|And|But)\\(\\s*\"((?:[^\"\\\\]|\\\\.)*)\"");
    private static final String EDIT = "no steps class matches this feature";
    private static final String NO_FEATURE = "no feature matches this class";
    private static final String OUTSIDE = "outside the configured ";

    private AssetInventory() {}

    /**
     * 扫描四类资产。
     *
     * @param featureBase feature 根目录（调用方先用 {@link FeatureInventory#rootOf} 退到 features 根）
     * @param javaRoot    源码根，用来把 Java 资产显示成仓内相对路径
     * @param glueBase    glue 标准落点
     * @param stepsBase   steps 标准落点
     * @param pageBase    pageObject 标准落点
     * @throws IOException 目录不可读
     */
    public static Report scan(Path featureBase, Path javaRoot, Path glueBase, Path stepsBase,
                             Path pageBase) throws IOException {
        List<Entry> entries = new ArrayList<>(featureEntries(featureBase));
        List<Entry> javaEntries = new ArrayList<>();
        javaEntries.addAll(javaEntries(javaRoot, glueBase, Kind.GLUE));
        javaEntries.addAll(javaEntries(javaRoot, stepsBase, Kind.STEPS));
        javaEntries.addAll(javaEntries(javaRoot, pageBase, Kind.PAGE));
        entries.addAll(javaEntries);
        entries.sort((a, b) -> {
            int byKind = a.kind().compareTo(b.kind());
            return byKind != 0 ? byKind : a.relative().compareTo(b.relative());
        });

        List<String> featureOwners = entries.stream()
                .filter(e -> e.kind() == Kind.FEATURE)
                .map(e -> normalize(e.owner()))
                .toList();
        List<Entry> linked = new ArrayList<>();
        for (Entry entry : entries) {
            List<String> problems = new ArrayList<>(entry.problems());
            String owner = normalize(entry.owner());
            if (entry.kind() == Kind.FEATURE) {
                boolean implemented = javaEntries.stream()
                        .anyMatch(j -> j.kind() != Kind.PAGE && matches(normalize(j.owner()), owner));
                if (!implemented && !javaEntries.isEmpty()) {
                    problems.add(EDIT);
                }
            } else if (entry.kind() != Kind.PAGE) {
                boolean described = featureOwners.stream().anyMatch(f -> matches(owner, f));
                if (!described && !featureOwners.isEmpty()) {
                    problems.add(NO_FEATURE);
                }
            }
            linked.add(new Entry(entry.kind(), entry.relative(), entry.owner(), entry.inPlace(), problems));
        }
        return new Report(linked, duplicates(javaEntries, javaRoot), Map.of(
                "feature", featureBase.toAbsolutePath().normalize().toString(),
                "glue", glueBase.toAbsolutePath().normalize().toString(),
                "steps", stepsBase.toAbsolutePath().normalize().toString(),
                "pageObject", pageBase.toAbsolutePath().normalize().toString()));
    }

    private static List<Entry> featureEntries(Path featureBase) throws IOException {
        List<Entry> entries = new ArrayList<>();
        for (FeatureInventory.Entry feature : FeatureInventory.scan(featureBase).entries()) {
            entries.add(new Entry(Kind.FEATURE, feature.relative(), feature.suggestedFunction(),
                    feature.managed(), feature.problems()));
        }
        return entries;
    }

    private static List<Entry> javaEntries(Path javaRoot, Path base, Kind kind) throws IOException {
        if (!Files.isDirectory(javaRoot)) {
            return List.of();
        }
        String suffix = kind.classNameSuffix() + kind.suffix();
        Path normalizedBase = base.toAbsolutePath().normalize();
        List<Entry> entries = new ArrayList<>();
        try (Stream<Path> files = Files.walk(javaRoot)) {
            for (Path file : files.filter(Files::isRegularFile)
                    .filter(p -> p.toString().endsWith(suffix))
                    .filter(p -> !p.toString().contains("target"))
                    .sorted()
                    .toList()) {
                Path fileNamePath = file.getFileName();
                String fileName = fileNamePath == null ? file.toString() : fileNamePath.toString();
                String owner = fileName.substring(0, fileName.length() - suffix.length());
                boolean inPlace = file.toAbsolutePath().normalize().startsWith(normalizedBase);
                List<String> problems = new ArrayList<>();
                if (!inPlace) {
                    problems.add(OUTSIDE + kind.label() + " base");
                }
                entries.add(new Entry(kind, relative(javaRoot, file), owner, inPlace, problems));
            }
        }
        return entries;
    }

    private static List<Duplicate> duplicates(List<Entry> javaEntries, Path javaRoot) throws IOException {
        Map<String, List<String>> byPhrase = new LinkedHashMap<>();
        for (Entry entry : javaEntries) {
            Path file = javaRoot.resolve(entry.relative());
            if (!Files.isRegularFile(file)) {
                continue;
            }
            Matcher matcher = STEP_PHRASE.matcher(
                    JavaSource.stripComments(Files.readString(file, StandardCharsets.UTF_8)));
            while (matcher.find()) {
                byPhrase.computeIfAbsent(matcher.group(1), k -> new ArrayList<>()).add(entry.relative());
            }
        }
        List<Duplicate> duplicates = new ArrayList<>();
        byPhrase.forEach((phrase, files) -> {
            if (files.size() > 1) {
                duplicates.add(new Duplicate(phrase, files));
            }
        });
        return duplicates;
    }

    private static String relative(Path root, Path file) {
        return root.toAbsolutePath().normalize()
                .relativize(file.toAbsolutePath().normalize()).toString().replace('\\', '/');
    }

    /** 类名与功能名对不上字面量时也要能匹配：{@code LogonUsernameValidation} 对应 {@code username_validation}。 */
    private static boolean matches(String owner, String function) {
        return !owner.isEmpty() && !function.isEmpty()
                && (owner.endsWith(function) || function.endsWith(owner));
    }

    private static String normalize(String value) {
        return value.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
    }
}