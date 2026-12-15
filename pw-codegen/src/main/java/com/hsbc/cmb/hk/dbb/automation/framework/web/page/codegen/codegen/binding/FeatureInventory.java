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
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 仓里<b>已有 feature 的盘点</b>：哪些已经按功能布局管理，哪些还在旧位置（因此没进资产索引），
 * 各自应该落到哪个功能/分区，哪些自身就有问题（定位符进了故事、没有 Then、标题重复）。
 *
 * <p>为什么需要它：{@code --function} 生成只看一个目标文件，{@code 5-skill-index} 只扫 step 与页面，
 * 于是"仓里早有一堆用例"这件事没人说得清——模型照着写会产出第二套平行场景，
 * 测试经理也看不出覆盖率到底在哪。盘点只读、不动文件：先给事实，再决定是采用、合并还是归档。</p>
 */
public final class FeatureInventory {

    /** 一个 feature 文件的盘点结论。 */
    public record Entry(Path file, String relative, String featureName, List<String> tags,
                        int scenarios, boolean generated, boolean managed,
                        String suggestedFunction, List<String> problems) {
        public Entry {
            tags = List.copyOf(tags);
            problems = List.copyOf(problems);
        }
    }

    /** 整仓盘点结果。 */
    public record Report(List<Entry> entries, Map<String, List<String>> duplicateTitles) {
        public Report {
            entries = List.copyOf(entries);
            duplicateTitles = Map.copyOf(duplicateTitles);
        }

        public long managed() {
            return entries.stream().filter(Entry::managed).count();
        }

        public long legacy() {
            return entries.stream().filter(e -> !e.managed() && !e.generated()).count();
        }

        public long drafts() {
            return entries.stream().filter(Entry::generated).count();
        }

        public long scenarios() {
            return entries.stream().mapToLong(Entry::scenarios).sum();
        }

        /** Markdown 报告：给人和评审看，逐文件列出处置建议。 */
        public String markdown() {
            StringBuilder out = new StringBuilder();
            out.append("# Feature inventory\n\n");
            out.append("- files: ").append(entries.size())
                    .append(" (managed ").append(managed())
                    .append(", legacy ").append(legacy())
                    .append(", generated drafts ").append(drafts()).append(")\n");
            out.append("- scenarios: ").append(scenarios()).append("\n");
            out.append("\n| file | feature | scenarios | state | suggested command | problems |\n");
            out.append("| --- | --- | --- | --- | --- | --- |\n");
            for (Entry entry : entries) {
                String state = entry.generated() ? "draft" : entry.managed() ? "managed" : "legacy";
                String command = entry.generated()
                        ? "—（草稿，先转业务词汇再落位）"
                        : "pw gen --function " + entry.suggestedFunction();
                out.append("| ").append(entry.relative())
                        .append(" | ").append(entry.featureName())
                        .append(" | ").append(entry.scenarios())
                        .append(" | ").append(state)
                        .append(" | `").append(command).append("`")
                        .append(" | ").append(String.join("; ", entry.problems()))
                        .append(" |\n");
            }
            if (!duplicateTitles.isEmpty()) {
                out.append("\n## Duplicate scenario titles\n\n");
                duplicateTitles.forEach((title, files) ->
                        out.append("- ").append(title).append(" → ").append(String.join(", ", files)).append('\n'));
            }
            out.append("\n## What to do\n\n");
            out.append("1. `legacy` 的文件不搬家也能跑；要纳入资产，用建议的 `pw gen --function <name>` 在标准落点生成，")
                    .append("生成器按场景比对，已有同名场景不会重复追加。\n");
            out.append("2. `draft`（录制草稿）不进资产索引：它是复现缺陷的中间物，转成业务词汇后再按第 1 条落位。\n");
            out.append("3. 有 `problems` 的文件先修场景本身：定位符进故事、没有 Then 的场景无法判定通过与否。\n");
            return out.toString();
        }
    }

    private static final Pattern MANAGED_NAME = Pattern.compile("^[a-z0-9_]+\\.[vV]\\d+\\.feature$");
    private static final Pattern LOCATOR = Pattern.compile("(?i)\\b(role|testid|css|xpath)\\s*=");

    private FeatureInventory() {}

    /**
     * 盘点要覆盖的范围：落点基地址通常是 {@code <features>/function}，但仓里旧用例常散在
     * {@code features/} 根或 {@code features/<area>/} 下，只看 {@code function} 就会"什么都盘点不到"。
     * 因此向上退一层到 features 根。
     */
    public static Path rootOf(Path featureBase) {
        Path name = featureBase.getFileName();
        if (name == null || !"function".equals(name.toString())) {
            return featureBase;
        }
        Path parent = featureBase.getParent();
        return parent == null ? featureBase : parent;
    }

    /**
     * 扫描 feature 根目录（跳过 {@code target} 与隐藏目录）。
     *
     * @throws IOException 目录不可读
     */
    public static Report scan(Path featureBase) throws IOException {
        if (!Files.isDirectory(featureBase)) {
            return new Report(List.of(), Map.of());
        }
        List<Entry> entries = new ArrayList<>();
        entries.addAll(walk(featureBase, ""));
        //  录制草稿通常不放在 features 里，而是同级的 agent-cases：它们也该被看见，
        //  只是标记成 draft —— "不是资产"是个结论，不该表现为"不存在"。
        Path siblingCases = featureBase.resolveSibling("agent-cases");
        if (Files.isDirectory(siblingCases)) {
            entries.addAll(walk(siblingCases, "agent-cases/"));
        }
        entries.sort((a, b) -> a.relative().compareTo(b.relative()));
        Map<String, List<String>> duplicates = new LinkedHashMap<>();
        Map<String, List<String>> byTitle = new LinkedHashMap<>();
        for (Entry entry : entries) {
            if (entry.generated()) {
                continue;
            }
            for (FeatureChangeAnalyzer.Scenario scenario : FeatureChangeAnalyzer.parse(
                    read(entry.file()))) {
                byTitle.computeIfAbsent(scenario.title().toLowerCase(Locale.ROOT), k -> new ArrayList<>())
                        .add(entry.relative());
            }
        }
        byTitle.forEach((title, files) -> {
            if (files.size() > 1) {
                duplicates.put(title, files);
            }
        });
        return new Report(entries, duplicates);
    }

    private static List<Entry> walk(Path base, String prefix) throws IOException {
        List<Entry> entries = new ArrayList<>();
        try (Stream<Path> files = Files.walk(base)) {
            for (Path file : files.filter(Files::isRegularFile)
                    .filter(p -> p.toString().endsWith(".feature"))
                    .filter(p -> !p.toString().contains("target"))
                    .sorted()
                    .toList()) {
                entries.add(entry(base, file, prefix));
            }
        }
        return entries;
    }

    private static Entry entry(Path featureBase, Path file, String prefix) throws IOException {
        String text = read(file);
        String relative = prefix + featureBase.toAbsolutePath().normalize()
                .relativize(file.toAbsolutePath().normalize()).toString().replace('\\', '/');
        List<FeatureChangeAnalyzer.Scenario> scenarios = FeatureChangeAnalyzer.parse(text);
        String featureName = featureName(text);
        List<String> problems = new ArrayList<>();
        boolean generated = text.contains("GENERATED BY");
        //  录制草稿本来就带定位符与地址：那是中间物，不是"场景写歪了"，不进问题清单
        if (!generated) {
            for (FeatureChangeAnalyzer.Scenario scenario : scenarios) {
                boolean hasThen = scenario.steps().stream().anyMatch(s -> s.startsWith("Then "));
                if (!hasThen) {
                    problems.add("scenario without Then: " + scenario.title());
                }
                if (scenario.steps().stream().anyMatch(s -> LOCATOR.matcher(s).find())) {
                    problems.add("locator in scenario text: " + scenario.title());
                }
            }
        }
        Path fileNamePath = file.getFileName();
        String fileName = fileNamePath == null ? file.toString() : fileNamePath.toString();
        boolean managed = MANAGED_NAME.matcher(fileName).matches();
        return new Entry(file, relative, featureName, scenarios.isEmpty() ? List.of()
                : List.copyOf(scenarios.get(0).tags()), scenarios.size(), generated, managed,
                suggestFunction(fileName), problems);
    }

    /** 文件名 → 建议功能名（去掉版本后缀与非标识符字符）。 */
    static String suggestFunction(String fileName) {
        String stem = fileName.endsWith(".feature")
                ? fileName.substring(0, fileName.length() - ".feature".length()) : fileName;
        stem = stem.replaceAll("(?i)\\.v\\d+$", "");
        String normalized = stem.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_]+", "_")
                .replaceAll("^_+|_+$", "");
        return normalized.isEmpty() ? "feature" : normalized;
    }

    private static String featureName(String text) {
        for (String line : text.split("\n", -1)) {
            String trimmed = line.strip();
            if (trimmed.startsWith("Feature:")) {
                return trimmed.substring("Feature:".length()).strip();
            }
        }
        return "";
    }

    private static String read(Path file) throws IOException {
        return Files.readString(file, StandardCharsets.UTF_8);
    }
}