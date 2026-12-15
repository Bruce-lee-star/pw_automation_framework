package com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.codegen.binding;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 已存在的 feature 与本次生成结果的比对，并把仓里的场景<strong>收敛到需求最新状态</strong>。
 *
 * <h2>为什么不能只判断标题在不在</h2>
 * <p>按标题跳过只能处理一种情况：需求里多了一个场景。真实工作里更常见的是另外三种——
 * 同一个场景的步骤改了（登录从"输用户名密码点提交"变成"输用户名点下一步再点登录"）、
 * 场景被删了（需求不再描述这条路径）、同一段流程换了个标题又被写了一遍。
 * 第一种若按标题跳过，需求改了但脚本还是老的，而且测试还是绿的；第三种会让套件里出现两份
 * 一模一样、却因为标题不同而都"从未失败过"的用例。</p>
 *
 * <h2>为什么默认改写、而不是默认停下</h2>
 * <p>"停下等人确认"只能当预检（{@code --check}）用：默认停下的话，仓里的脚本永远追不上需求，
 * 每次生成都红、每次都要人工点一下，人就会开始忽略红灯——这是治理失效的起点。
 * 所以默认<b>收敛</b>：按新需求改写那一条场景，旧内容归档、差异进报告，仓里始终是更新后的代码。
 * 覆盖带来的唯一真损失（人工在原场景里补的步骤/断言）用"归档 + 逐行 diff"兜住：
 * 想回退随时能从归档里取回，而不是靠记忆。</p>
 *
 * <h2>五种情况</h2>
 * <ul>
 *   <li><b>新增</b>：追加到文件尾，已有场景一行不动。</li>
 *   <li><b>步骤变了</b>：默认就地改写该场景（{@code rewriteChanged=false} 时保留并阻断，供预检用）。</li>
 *   <li><b>重复</b>（步骤序列完全相同、标题不同）：不再追加第二份，报告里点名两个标题。</li>
 *   <li><b>重合</b>（Given 与 Then 相同、只有 When 不同）：照常追加，只提示命名重复。</li>
 *   <li><b>失效</b>（仓里有、本次需求不再描述）：打 {@code @stale} 标签并报告，<b>不删</b>；
 *       删用例不可逆，而 {@code @stale} 可以被 CI 的 tag 排除规则直接接住。</li>
 * </ul>
 *
 * <p>标签处理还包括反向：原本 {@code @stale} 的场景这次重新被需求描述时，标签会被摘掉。</p>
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

    /** 失效标签：CI 侧按 tag 排除，不需要删场景也不会跑到它。 */
    public static final String STALE_TAG = "@stale";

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

        public boolean stale() {
            return tags.contains(STALE_TAG);
        }
    }

    /** 变更类型。 */
    public enum Kind {
        /** 场景与仓里的一模一样，什么都不写。 */
        UNCHANGED,
        /** 仓里没有这个标题，追加。 */
        APPENDED,
        /** 同一标题、步骤不同：需求变了。 */
        BEHAVIOR_CHANGED,
        /** 步骤序列与仓里某条完全相同、只是标题不同：跳过追加。 */
        DUPLICATE,
        /** 前提与期望相同、只有操作不同：照常追加，只报告。 */
        OVERLAP,
        /** 仓里有、本次需求不再描述：打 {@code @stale}，不删。 */
        STALE
    }

    /**
     * 一条变更。
     *
     * @param title      本次生成的场景标题（失效场景为仓里那条的标题）
     * @param otherTitle 仓里与之相关的那条场景的标题（重复/重合时才有）
     * @param removed    仓里有、本次没有的步骤行（行为变更时）
     * @param added      本次有、仓里没有的步骤行（行为变更时）
     * @param previous   被替换下来的完整旧块（行为变更且已改写时才有，供归档与回退）
     * @param line       仓里那条场景的起始行号（1 起）
     * @param applied    行为变更是否已落地（改写）；失效场景恒为 {@code false}
     */
    public record Change(Kind kind, String title, String otherTitle,
                         List<String> removed, List<String> added, String previous,
                         int line, boolean applied) {

        public Change {
            removed = List.copyOf(removed);
            added = List.copyOf(added);
        }

        static Change of(Kind kind, String title) {
            return new Change(kind, title, null, List.of(), List.of(), "", 0, false);
        }
    }

    /** 比对结论。 */
    public record Analysis(List<Change> changes, List<String> stale, int blocking) {

        public Analysis {
            changes = List.copyOf(changes);
            stale = List.copyOf(stale);
        }

        /** 没有需要人处理的变更。 */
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

        /** 本次与仓里有多少条场景不一致（新增 + 行为变更 + 失效）；预检用它判断"仓里是否落后"。 */
        public int outOfSync() {
            return of(Kind.APPENDED).size() + of(Kind.BEHAVIOR_CHANGED).size() + stale.size();
        }
    }

    /** 比对结果：可写入的内容 + 结论。没有任何变更时 {@code content} 与入参逐字节相同。 */
    public record Outcome(String content, Analysis analysis) {
    }

    /** 一条落在原文上的编辑：替换 {@code [start, end)}；插入时 {@code end == start}。 */
    private record Edit(int start, int end, String text) {
    }

    /**
     * 把 {@code desired} 增量并进 {@code existing}。
     *
     * @param rewriteChanged {@code true}（默认口径）：步骤变了就按新需求改写那一条；
     *                       {@code false}：保留原场景并阻断（预检 {@code --check} 用）
     */
    public static Outcome apply(String existing, String desired, boolean rewriteChanged) {
        return apply(existing, desired, rewriteChanged, false);
    }

    /**
     * 同上，并可<b>删除</b>已被需求剔除的场景（{@code pruneStale}）。
     *
     * <p>默认不删：删用例不可逆，而 {@code @stale} 已经能让 CI 排除它。真正要清账时（比如版本收口）
     * 由人显式 {@code --prune-stale}，删除动作因此永远是一次明确的决定，而不是生成器的默认行为。</p>
     */
    public static Outcome apply(String existing, String desired, boolean rewriteChanged, boolean pruneStale) {
        String base = existing == null ? "" : existing;
        String incoming = desired == null ? "" : desired;
        //  统一按 LF 分析（偏移量才可信），写回时恢复原来的换行风格：
        //  否则一次生成会把整份 CRLF 文件变成 LF，review 时看不出一行真正改了哪里。
        boolean crlf = base.contains("\r\n");
        base = base.replace("\r\n", "\n");
        incoming = incoming.replace("\r\n", "\n");
        List<Scenario> olds = parse(base);
        List<Scenario> news = parse(incoming);
        if (incoming.isBlank() || news.isEmpty()) {
            return new Outcome(existing == null ? "" : existing, new Analysis(List.of(), List.of(), 0));
        }

        List<Change> changes = new ArrayList<>();
        List<Edit> edits = new ArrayList<>();
        List<String> appendBlocks = new ArrayList<>();
        //  被本次需求"覆盖"的仓内场景：按标题命中，或按步骤序列判定为重复。
        //  重复也算覆盖——同一段步骤换个标题写，说明它仍在需求里，不能反过来被标成失效。
        List<String> covered = new ArrayList<>();

        for (Scenario wanted : news) {
            String block = blockOf(incoming, wanted);
            Scenario same = byTitle(olds, wanted.title());
            if (same != null) {
                covered.add(same.title());
                retag(base, same, edits);
                if (same.signature().equals(wanted.signature())) {
                    changes.add(Change.of(Kind.UNCHANGED, wanted.title()));
                    continue;
                }
                List<String> removed = minus(same.steps(), wanted.steps());
                List<String> added = minus(wanted.steps(), same.steps());
                String previous = blockOf(base, same);
                //  需求文本里通常不带标签，但仓里那条的 @smoke / @v2 是别人筛选用例的依据：
                //  改写步骤不该顺手把标签洗掉，否则"改了实现"变成"这条用例不再进冒烟集"。
                if (wanted.tags().isEmpty() && !same.tags().isEmpty()) {
                    block = indentOf(base, same.start()) + String.join(" ", same.tags()) + "\n" + block;
                }
                changes.add(new Change(Kind.BEHAVIOR_CHANGED, wanted.title(), null,
                        removed, added, previous, lineOf(base, same.start()), rewriteChanged));
                if (rewriteChanged) {
                    //  保持原有块间距：旧块前半段到下一个场景之间通常已经带了空行，
                    //  这里只补新块自己的换行，否则改写一次就多出一个空行，diff 越滚越大。
                    String tail = base.substring(same.start(), Math.min(same.end(), base.length()));
                    String gap = tail.endsWith("\n\n") ? "\n\n" : "\n";
                    edits.add(new Edit(same.start(), same.end(), block + gap));
                }
                continue;
            }
            Scenario duplicate = bySignature(olds, wanted.signature());
            if (duplicate != null) {
                covered.add(duplicate.title());
                changes.add(new Change(Kind.DUPLICATE, wanted.title(), duplicate.title(),
                        List.of(), List.of(), "", lineOf(base, duplicate.start()), false));
                continue;
            }
            Scenario overlap = byGivenAndThen(olds, wanted);
            if (overlap != null) {
                changes.add(new Change(Kind.OVERLAP, wanted.title(), overlap.title(),
                        List.of(), List.of(), "", lineOf(base, overlap.start()), false));
            }
            appendBlocks.add(block);
            changes.add(Change.of(Kind.APPENDED, wanted.title()));
        }

        List<String> wantedTitles = new ArrayList<>();
        news.forEach(scenario -> wantedTitles.add(scenario.title()));
        List<String> stale = new ArrayList<>();
        for (Scenario old : olds) {
            if (wantedTitles.contains(old.title()) || covered.contains(old.title())) {
                continue;
            }
            stale.add(old.title());
            if (pruneStale) {
                edits.add(new Edit(old.start(), old.end(), ""));
                changes.add(new Change(Kind.STALE, old.title(), null, List.of(),
                        List.of("deleted"), blockOf(base, old), lineOf(base, old.start()), true));
                continue;
            }
            if (!old.stale()) {
                markStale(base, old, edits);
            }
            changes.add(new Change(Kind.STALE, old.title(), null, List.of(),
                    List.of("stale"), blockOf(base, old), lineOf(base, old.start()), false));
        }

        String content = applyEdits(base, edits);
        if (pruneStale && !edits.isEmpty()) {
            //  删掉整块会留下多余空行：收成场景之间一个空行，避免每次清理都产生一堆无意义 diff
            content = content.replaceAll("\n{3,}", "\n\n");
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

        int blocking = 0;
        for (Change change : changes) {
            if (change.kind() == Kind.BEHAVIOR_CHANGED && !change.applied()) {
                blocking++;
            }
        }
        return new Outcome(crlf ? content.replace("\n", "\r\n") : content,
                new Analysis(changes, stale, blocking));
    }

    /**
     * 变更报告（Markdown，确定性输出：不含时间戳，同样输入得到同样字节）。
     *
     * @param featureName 功能名（报告标题）
     * @param featureFile 仓里那份 feature 的可读路径
     * @param previousDir 旧块归档目录（可读路径）；为空表示不归档
     */
    public static String report(String featureName, String featureFile, Analysis analysis, String previousDir) {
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
        if (previousDir != null && !previousDir.isBlank() && !analysis.of(Kind.BEHAVIOR_CHANGED).isEmpty()) {
            out.append("previous blocks archived under: ").append(previousDir).append('\n');
        }

        List<Change> changed = analysis.of(Kind.BEHAVIOR_CHANGED);
        if (!changed.isEmpty()) {
            out.append('\n').append("## behavior changed").append('\n').append('\n');
            for (Change change : changed) {
                out.append("### ").append(change.title()).append('\n').append('\n');
                out.append("- state: ").append(change.applied()
                        ? "rewritten to the current requirement (previous block archived)" : "kept, needs review")
                        .append('\n');
                out.append("- at: line ").append(change.line()).append('\n');
                for (String line : change.removed()) {
                    out.append("- removed: ").append(line).append('\n');
                }
                for (String line : change.added()) {
                    out.append("+ added: ").append(line).append('\n');
                }
                if (change.removed().isEmpty() && change.added().isEmpty()) {
                    //  行集合相同、只有顺序不同：差集是空的，但不能让报告看起来"什么都没变"
                    out.append("- steps reordered (same lines, different order)").append('\n');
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
            out.append("## stale scenarios (tagged ").append(STALE_TAG)
                    .append(", not deleted; exclude them by tag or pass --prune-stale)").append('\n').append('\n');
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
            //  Windows 上人写/IDE 保存的 feature 常带 CRLF：行尾的 \r 会让标题多一个不可见字符，
            //  于是"同名场景"匹配不上、每次都追加一份。这里统一去掉，匹配只看内容。
            String line = lines[i].endsWith("\r") ? lines[i].substring(0, lines[i].length() - 1) : lines[i];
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

    /** 场景块原文；只去尾部空白（块开头的缩进属于它，用 strip() 会顶格，追加出来与既有格式不一致）。 */
    public static String blockOf(String source, Scenario scenario) {
        return source.substring(scenario.start(), Math.min(scenario.end(), source.length())).stripTrailing();
    }

    /** 失效场景：已有标签行就追加到那一行，没有就按场景缩进新插一行。 */
    private static void markStale(String base, Scenario scenario, List<Edit> edits) {
        if (!scenario.tags().isEmpty()) {
            int[] line = lineBounds(base, scenario.start());
            edits.add(new Edit(line[1], line[1], " " + STALE_TAG));
            return;
        }
        String indent = indentOf(base, scenario.start());
        edits.add(new Edit(scenario.start(), scenario.start(), indent + STALE_TAG + "\n"));
    }

    /** 场景重新被需求描述时摘掉 {@code @stale}，否则"复活"的用例会被 CI 的排除规则一直跳过。 */
    private static void retag(String base, Scenario scenario, List<Edit> edits) {
        if (!scenario.stale()) {
            return;
        }
        int[] line = lineBounds(base, scenario.start());
        List<String> kept = new ArrayList<>();
        for (String tag : base.substring(line[0], line[1]).trim().split("\\s+")) {
            if (!tag.isBlank() && !STALE_TAG.equals(tag)) {
                kept.add(tag);
            }
        }
        if (kept.isEmpty()) {
            //  整行原来只有 @stale：连同换行一起删掉，避免留下空行把标签与场景拆开
            int end = line[1] < base.length() ? line[1] + 1 : line[1];
            edits.add(new Edit(line[0], end, ""));
            return;
        }
        edits.add(new Edit(line[0], line[1], indentOf(base, scenario.start()) + String.join(" ", kept)));
    }

    private static String applyEdits(String base, List<Edit> edits) {
        if (edits.isEmpty()) {
            return base;
        }
        List<Edit> ordered = new ArrayList<>(edits);
        ordered.sort(Comparator.comparingInt(Edit::start).reversed());
        StringBuilder sb = new StringBuilder(base);
        for (Edit edit : ordered) {
            sb.replace(edit.start(), edit.end(), edit.text());
        }
        return sb.toString();
    }

    /** 包含 {@code offset} 的那一行：返回 [行首, 行尾（不含换行）]。 */
    private static int[] lineBounds(String source, int offset) {
        int start = source.lastIndexOf('\n', Math.max(offset - 1, 0)) + 1;
        if (offset == 0) {
            start = 0;
        }
        int end = source.indexOf('\n', offset);
        return new int[] {start, end < 0 ? source.length() : end};
    }

    private static String indentOf(String source, int offset) {
        int[] line = lineBounds(source, offset);
        StringBuilder indent = new StringBuilder();
        for (int i = line[0]; i < line[1]; i++) {
            char c = source.charAt(i);
            if (c == ' ' || c == '\t') {
                indent.append(c);
            } else {
                break;
            }
        }
        return indent.toString();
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