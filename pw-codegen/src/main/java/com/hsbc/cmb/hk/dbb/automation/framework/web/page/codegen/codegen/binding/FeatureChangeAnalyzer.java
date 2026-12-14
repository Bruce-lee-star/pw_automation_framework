package com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.codegen.binding;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 已存在的 feature 与本次生成结果的比对：区分"新增场景"、"行为变更"与"重复场景"。
 *
 * <h2>为什么不能只判断标题在不在</h2>
 * <p>按标题跳过只能处理一种情况：需求里多了一个场景。真实工作里更常见的是另外三种——
 * 同一个场景的步骤改了（登录从"输用户名密码点提交"变成"输用户名点下一步再点登录"）、
 * 场景被删了（需求不再描述这条路径）、同一段流程换了个标题又被写了一遍。
 * 第一种若按标题跳过，需求改了但脚本还是老的，而且测试还是绿的；第三种会让套件里出现两份
 * 一模一样、却因为标题不同而都"从未失败过"的用例。</p>
 *
 * <h2>为什么行为变更不自动改写</h2>
 * <p>改一个场景的步骤等于改这条用例的断言口径：可能原先是设计好的边界（密码错误路径），
 * 也可能是人工为了绕开环境问题写的临时步骤。自动改写两种都会冲掉，而且冲掉之后没人知道。
 * 所以默认<b>停下</b>：把逐行差异写进变更报告，让人确认；确认后再用 {@code --accept-changes}
 * 按新需求重写那一条。停下不等于什么都不写——新增场景、缺口方法照常落盘。</p>
 *
 * <h2>口径</h2>
 * <ul>
 *   <li><b>步骤同一</b>：关键字 + 文本逐行相同（忽略缩进与行尾空白）。</li>
 *   <li><b>重复</b>：步骤序列完全相同但标题不同——跳过追加，只在报告里点名两个标题。</li>
 *   <li><b>重合</b>：Given 序列与 Then 集合都相同、只有 When 不同——这是"同一前提同一期望、换了操作路径"，
 *       可能是真实变体，因此照常追加，只在报告里提示，不阻断。</li>
 *   <li><b>失效</b>：仓里存在、本次需求不再描述的场景——不删，只报告（删用例是不可逆的）。</li>
 * </ul>
 */
public final class FeatureChangeAnalyzer {

    private static final Pattern SCENARIO_LINE =
            Pattern.compile("^[ \\t]*(Scenario(?:\\s+Outline)?|Scenario\\s+Template|Example):[ \\t]*(.+)$");

    private static final Pattern STEP_LINE =
            Pattern.compile("^[ \\t]*(Given|When|Then|And|But|\\*)[ \\t]+(.*)$");

    private static final Pattern TAG_LINE =
            Pattern.compile("^[ \\t]*(@\\S+(?:[ \\t]+@\\S+)*)[ \\t]*$");

    /** Feature/Background/Rule 行：出现在它上面的标签是文件级的，不能算给第一个场景。 */
    private static final Pattern BLOCK_LINE =
            Pattern.compile("^[ \\t]*(Feature|Background|Rule):.*$");

    private FeatureChangeAnalyzer() {
    }

    /** 一个场景：标题、标签、步骤行（已规整为 {@code Keyword text}）与它在原文里的区间。 */
    public record Scenario(String title, List<String> tags, List<String> steps, int start, int end) {

        public Scenario {
            tags = List.copyOf(tags);
            steps = List.copyOf(steps);
        }

        /** 步骤序列（判"重复"用它）。 */
        public String signature() {
            return String.join("\n", steps);
        }

        /** 前提段：从第一条步骤开始、直到第一个 When/Then 之前的所有 Given/And/But。 */
        public String givenSequence() {
            StringBuilder sb = new StringBuilder();
            for (String step : steps) {
                String keyword = keywordOf(step);
                if ("When".equals(keyword) || "Then".equals(keyword)) {
                    break;
                }
                if (sb.length() > 0) {
                    sb.append('\n');
                }
                sb.append(step);
            }
            return sb.toString();
        }

        /** 期望段：所有 Then 步骤（判"只有 When 不同"用它）。 */
        public Set<String> thens() {
            Set<String> out = new LinkedHashSet<>();
            for (String step : steps) {
                if ("Then".equals(keywordOf(step))) {
                    out.add(step);
                }
            }
            return out;
        }
    }

    /** 变更类型。 */
    public enum Kind {
        /** 场景与仓里的一模一样，什么都不写。 */
        UNCHANGED,
        /** 仓里没有这个标题，追加。 */
        APPENDED,
        /** 同一标题、步骤不同：需求变了（或脚本被人改了），需要人确认。 */
        BEHAVIOR_CHANGED,
        /** 步骤序列与仓里某条完全相同、只是标题不同：跳过追加。 */
        DUPLICATE,
        /** 前提与期望相同、只有操作不同：照常追加，只报告。 */
        OVERLAP
    }

    /**
     * 一条变更。
     *
     * @param title      本次生成的场景标题
     * @param otherTitle 仓里与之相关的那条场景的标题（重复/重合时才有）
     * @param removed    仓里有、本次没有的步骤行（行为变更时）
     * @param added      本次有、仓里没有的步骤行（行为变更时）
     * @param line       仓里那条场景的起始行号（1 起）
     * @param applied    行为变更是否已按 {@code --accept-changes} 落地
     */
    public record Change(Kind kind, String title, String otherTitle,
                         List<String> removed, List<String> added, int line, boolean applied) {

        public Change {
            removed = List.copyOf(removed);
            added = List.copyOf(added);
        }

        static Change of(Kind kind, String title) {
            return new Change(kind, title, null, List.of(), List.of(), 0, false);
        }
    }

    /** 比对结论：变更清单 + 仓里已失效的场景 + 未确认的行为变更条数。 */
    public record Analysis(List<Change> changes, List<String> stale, int blocking) {

        public Analysis {
            changes = List.copyOf(changes);
            stale = List.copyOf(stale);
        }

        public boolean clean() {
            return blocking == 0;
        }

        public List<Change> of(Kind kind) {
            List<Change> out = new ArrayList<>();
            for (Change change : changes) {
                if (change.kind() == kind) {
                    out.add(change);
                }
            }
            return out;
        }
    }

    /** 比对结果：可写入的内容 + 比对结论。没有任何变更时 {@code content} 与入参逐字节相同。 */
    public record Outcome(String content, Analysis analysis) {
    }

    /**
     * 把 {@code desired} 增量并进 {@code existing}。
     *
     * @param acceptChanges 是否按新需求重写"行为变更"的那条场景；{@code false} 时该场景保持原样并阻断
     * @return 合并后的全文与比对结论；无变更时全文与 {@code existing} 完全相同
     */
    public static Outcome apply(String existing, String desired, boolean acceptChanges) {
        String base = existing == null ? "" : existing;
        String incoming = desired == null ? "" : desired;
        List<Scenario> olds = parse(base);
        List<Scenario> news = parse(incoming);
        if (incoming.isBlank() || news.isEmpty()) {
            return new Outcome(base, new Analysis(List.of(), List.of(), 0));
        }

        List<Change> changes = new ArrayList<>();
        List<int[]> replaceSpans = new ArrayList<>();
        List<String> replaceBlocks = new ArrayList<>();
        List<String> appendBlocks = new ArrayList<>();

        for (Scenario wanted : news) {
            String block = blockOf(incoming, wanted);
            Scenario same = byTitle(olds, wanted.title());
            if (same != null) {
                if (same.signature().equals(wanted.signature())) {
                    changes.add(Change.of(Kind.UNCHANGED, wanted.title()));
                    continue;
                }
                List<String> removed = minus(same.steps(), wanted.steps());
                List<String> added = minus(wanted.steps(), same.steps());
                changes.add(new Change(Kind.BEHAVIOR_CHANGED, wanted.title(), null,
                        removed, added, lineOf(base, same.start()), acceptChanges));
                if (acceptChanges) {
                    replaceSpans.add(new int[] {same.start(), same.end()});
                    replaceBlocks.add(block);
                }
                continue;
            }
            Scenario duplicate = bySignature(olds, wanted.signature());
            if (duplicate != null) {
                changes.add(new Change(Kind.DUPLICATE, wanted.title(), duplicate.title(),
                        List.of(), List.of(), lineOf(base, duplicate.start()), false));
                continue;
            }
            Scenario overlap = byGivenAndThen(olds, wanted);
            if (overlap != null) {
                changes.add(new Change(Kind.OVERLAP, wanted.title(), overlap.title(),
                        List.of(), List.of(), lineOf(base, overlap.start()), false));
            }
            appendBlocks.add(block);
            changes.add(Change.of(Kind.APPENDED, wanted.title()));
        }

        String content = base;
        if (!replaceSpans.isEmpty()) {
            StringBuilder sb = new StringBuilder(base);
            for (int i = replaceSpans.size() - 1; i >= 0; i--) {
                int[] span = replaceSpans.get(i);
                sb.replace(span[0], span[1], replaceBlocks.get(i) + "\n\n");
            }
            content = trimEnd(sb.toString());
        }
        if (!appendBlocks.isEmpty()) {
            StringBuilder out = new StringBuilder(trimEnd(content));
            if (!out.isEmpty() && out.charAt(out.length() - 1) != '\n') {
                out.append('\n');
            }
            for (String block : appendBlocks) {
                out.append('\n').append(block).append('\n');
            }
            content = out.toString();
        }

        List<String> wantedTitles = new ArrayList<>();
        news.forEach(scenario -> wantedTitles.add(scenario.title()));
        List<String> stale = new ArrayList<>();
        for (Scenario old : olds) {
            if (!wantedTitles.contains(old.title())) {
                stale.add(old.title());
            }
        }

        int blocking = 0;
        for (Change change : changes) {
            if (change.kind() == Kind.BEHAVIOR_CHANGED && !change.applied()) {
                blocking++;
            }
        }
        return new Outcome(content, new Analysis(changes, stale, blocking));
    }

    /**
     * 变更报告（Markdown，确定性输出：不含时间戳，同样输入得到同样字节）。
     *
     * @param featureName 功能名（报告标题）
     * @param featureFile 仓里那份 feature 的可读路径（相对工程根，便于定位）
     */
    public static String report(String featureName, String featureFile, Analysis analysis) {
        StringBuilder out = new StringBuilder();
        out.append("# pw gen change report — ").append(featureName).append('\n').append('\n');
        out.append("feature: ").append(featureFile).append('\n');
        out.append("unchanged: ").append(analysis.of(Kind.UNCHANGED).size())
                .append(" / appended: ").append(analysis.of(Kind.APPENDED).size())
                .append(" / behavior changed: ").append(analysis.of(Kind.BEHAVIOR_CHANGED).size())
                .append(" / duplicate skipped: ").append(analysis.of(Kind.DUPLICATE).size())
                .append(" / overlap: ").append(analysis.of(Kind.OVERLAP).size())
                .append(" / stale: ").append(analysis.stale().size())
                .append('\n');

        List<Change> changed = analysis.of(Kind.BEHAVIOR_CHANGED);
        if (!changed.isEmpty()) {
            out.append('\n').append("## behavior changed").append('\n').append('\n');
            for (Change change : changed) {
                out.append("### ").append(change.title()).append('\n').append('\n');
                out.append("- state: ").append(change.applied()
                        ? "rewritten (--accept-changes)" : "kept, needs review").append('\n');
                out.append("- at: line ").append(change.line()).append('\n');
                for (String line : change.removed()) {
                    out.append("- removed: ").append(line).append('\n');
                }
                for (String line : change.added()) {
                    out.append("+ added: ").append(line).append('\n');
                }
                out.append('\n');
            }
        }

        List<Change> duplicates = analysis.of(Kind.DUPLICATE);
        if (!duplicates.isEmpty()) {
            out.append("## duplicate scenarios (not appended)").append('\n').append('\n');
            for (Change change : duplicates) {
                out.append("- ").append(change.title()).append(" == ").append(change.otherTitle())
                        .append(" (identical steps, line ").append(change.line()).append(')').append('\n');
            }
            out.append('\n');
        }

        List<Change> overlaps = analysis.of(Kind.OVERLAP);
        if (!overlaps.isEmpty()) {
            out.append("## overlapping scenarios (appended, review naming)").append('\n').append('\n');
            for (Change change : overlaps) {
                out.append("- ").append(change.title()).append(" ~ ").append(change.otherTitle())
                        .append(" (same given and then, different when, line ").append(change.line())
                        .append(')').append('\n');
            }
            out.append('\n');
        }

        if (!analysis.stale().isEmpty()) {
            out.append("## stale scenarios (in repo, not in this requirement; not deleted)").append('\n')
                    .append('\n');
            for (String title : analysis.stale()) {
                out.append("- ").append(title).append('\n');
            }
            out.append('\n');
        }
        return out.toString();
    }

    /** 解析 feature 里的所有场景（标签行算在它所属场景的区间里）。 */
    public static List<Scenario> parse(String feature) {
        List<Scenario> out = new ArrayList<>();
        if (feature == null || feature.isBlank()) {
            return out;
        }
        String[] lines = feature.split("\n", -1);
        int[] starts = new int[lines.length];
        int offset = 0;
        for (int i = 0; i < lines.length; i++) {
            starts[i] = offset;
            offset += lines[i].length() + 1;
        }

        String title = null;
        List<String> tags = new ArrayList<>();
        List<String> steps = new ArrayList<>();
        int blockStart = -1;
        List<String> pendingTags = new ArrayList<>();
        int pendingTagStart = -1;

        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            if (BLOCK_LINE.matcher(line).matches()) {
                //  文件级标签（写在 Feature 之前）不属于任何场景
                pendingTags = new ArrayList<>();
                pendingTagStart = -1;
                continue;
            }
            Matcher scenario = SCENARIO_LINE.matcher(line);
            if (scenario.matches()) {
                if (title != null) {
                    out.add(new Scenario(title, tags, steps, blockStart, starts[i]));
                }
                title = scenario.group(2).trim();
                tags = pendingTags;
                steps = new ArrayList<>();
                blockStart = pendingTagStart >= 0 ? pendingTagStart : starts[i];
                pendingTags = new ArrayList<>();
                pendingTagStart = -1;
                continue;
            }
            Matcher tag = TAG_LINE.matcher(line);
            if (tag.matches()) {
                pendingTags.addAll(List.of(tag.group(1).split("\\s+")));
                if (pendingTagStart < 0) {
                    pendingTagStart = starts[i];
                }
                continue;
            }
            Matcher step = STEP_LINE.matcher(line);
            if (step.matches() && title != null) {
                steps.add(step.group(1) + " " + step.group(2).strip());
            }
        }
        if (title != null) {
            out.add(new Scenario(title, tags, steps, blockStart, feature.length()));
        }
        return out;
    }

    private static String blockOf(String source, Scenario scenario) {
        //  只去尾部空白：块开头是场景（或它上面那行标签）的行首，左侧缩进属于它，
        //  用 strip() 会把 "  Scenario:" 变成顶格，追加出来的文件与既有格式不一致。
        return source.substring(scenario.start(), Math.min(scenario.end(), source.length())).stripTrailing();
    }

    private static Scenario byTitle(List<Scenario> scenarios, String title) {
        for (Scenario scenario : scenarios) {
            if (scenario.title().equals(title)) {
                return scenario;
            }
        }
        return null;
    }

    private static Scenario bySignature(List<Scenario> scenarios, String signature) {
        for (Scenario scenario : scenarios) {
            if (scenario.signature().equals(signature)) {
                return scenario;
            }
        }
        return null;
    }

    private static Scenario byGivenAndThen(List<Scenario> scenarios, Scenario wanted) {
        String given = wanted.givenSequence();
        Set<String> thens = wanted.thens();
        if (thens.isEmpty() || given.isBlank()) {
            return null;
        }
        for (Scenario scenario : scenarios) {
            if (scenario.title().equals(wanted.title())) {
                continue;
            }
            if (scenario.givenSequence().equals(given) && scenario.thens().equals(thens)) {
                return scenario;
            }
        }
        return null;
    }

    /** {@code from} 里不在 {@code other} 的行（保序、去重）——用来出"删了哪几行、加了哪几行"。 */
    private static List<String> minus(List<String> from, List<String> other) {
        Set<String> keep = new LinkedHashSet<>(other);
        Set<String> out = new LinkedHashSet<>();
        for (String line : from) {
            if (!keep.contains(line)) {
                out.add(line);
            }
        }
        return new ArrayList<>(out);
    }

    private static String keywordOf(String step) {
        int space = step.indexOf(' ');
        return space < 0 ? step : step.substring(0, space);
    }

    private static int lineOf(String source, int offset) {
        int line = 1;
        for (int i = 0; i < offset && i < source.length(); i++) {
            if (source.charAt(i) == '\n') {
                line++;
            }
        }
        return line;
    }

    private static String trimEnd(String text) {
        int end = text.length();
        while (end > 0 && Character.isWhitespace(text.charAt(end - 1))) {
            end--;
        }
        return text.substring(0, end) + (end == 0 ? "" : "\n");
    }
}