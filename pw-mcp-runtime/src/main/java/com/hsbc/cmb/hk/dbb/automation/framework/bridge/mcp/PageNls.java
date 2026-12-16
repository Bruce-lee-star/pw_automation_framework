package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Collections;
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
 * 业务页面文案目录：<b>页面元素 → NLS key</b> 的映射来源，与 {@link McpNls}（桥自身面向模型的文案）
 * 是两份互不相干的东西。
 *
 * <p><b>为什么必须分开</b>：{@link McpNls} 的键是 {@code mcp.tool.*.desc} 这种框架自述，值是给模型看的
 * 纯文本；业务仓的键是 {@code button_next} / {@code reset_password_3} 这种页面资产，值里带
 * {@code <strong>} 标签、{@code &nbsp;} 实体、{@code {{current_username}}} 占位符。混在一份表里，
 * 一次 {@code validateNls()} 就会因为业务值不是纯文本而整体起不来；而业务表缺文件时又不该拖垮桥。
 * 所以：<b>桥文案缺键 = 启动失败；业务文案缺文件 = 工具降级并说明原因。</b></p>
 *
 * <p><b>来源</b>（全部合并，按配置顺序先到先得；目录内按文件名排序）：</p>
 * <ol>
 *   <li>{@code -Dpw.mcp.pageNls.file=a.json;b.json}——显式文件，{@code ;} 分隔；</li>
 *   <li>{@code -Dpw.mcp.pageNls.dir=d1;d2}——显式目录（递归 3 层找 {@code *.json}）；</li>
 *   <li>默认：{@code <工程根>/requirements/nls} 存在就用它（当前功能涉及的文案随需求树走），
 *       否则退到 {@code <工程根>/src/test/resources/nls}；</li>
 *   <li>{@code -Dpw.mcp.pageNls.filter=logon,footer}——只取文件名含这些片段的（按当前功能裁剪）。</li>
 * </ol>
 *
 * <p><b>宽松加载</b>：业务表是历史资产，{@code NLS_idv_logon.json} 顶层带 {@code log} 这类数据键、
 * {@code reset.json} 有仅大小写不同的键，都是真实存在且不该被删的。这里<b>跳过非语言顶层键</b>并记账，
 * 大小写不同的键按不同 key 保留（业务 key 本就区分大小写），只在"同一个 key + 同一语言、两个文件给出
 * 不同值"时记一条冲突（按配置顺序先到先得，冲突进 {@code nls op=list} 的返回，不静默）。</p>
 *
 * <p><b>取值为什么要削标签</b>：{@code snapshot} 拿到的是浏览器渲染后的可见文本，
 * 而 NLS 里存的是带标记的原文。两边直接比必然不等，所以这里为每个值准备一份"可见形态"
 * （去标签、解实体、去 {@code {{...}}}、NFKC、折叠空白），匹配只用它，原文另存供回显。</p>
 */
public final class PageNls {

    /** 显式业务文案文件（{@code ;} 分隔）。 */
    public static final String FILE_PROPERTY = "pw.mcp.pageNls.file";
    /** 显式业务文案目录（{@code ;} 分隔，递归 3 层）。 */
    public static final String DIR_PROPERTY = "pw.mcp.pageNls.dir";
    /** 只要文件名含这些片段（{@code ,} 或 {@code ;} 分隔），按当前功能裁剪。 */
    public static final String FILTER_PROPERTY = "pw.mcp.pageNls.filter";
    /** 页面语言；缺省跟随 {@link McpNls#language()}，再缺省取文件第一个语言键。 */
    public static final String LOCALE_PROPERTY = "pw.mcp.pageNls.locale";

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Pattern TAGS = Pattern.compile("<[^>]+>", Pattern.DOTALL);
    /**
     * 块级标签换空格、行内标签直接删：渲染结果就是这样。
     *
     * <p>全换成空格会得到"保安編碼 （６位）"（多一个空格，与页面文本对不上）；全删则会把
     * {@code <li>One</li><li>Two</li>} 粘成 {@code OneTwo}。所以按标签性质分开处理。</p>
     */
    private static final Pattern BLOCK_TAGS = Pattern.compile(
            "(?i)</?(?:br|p|div|li|ul|ol|dl|dt|dd|td|th|tr|table|thead|tbody|h[1-6]|section|article"
                    + "|header|footer|nav|form|fieldset|figure)\\b[^>]*>", Pattern.DOTALL);
    private static final Pattern BRACED = Pattern.compile("\\{\\{[^{}]*}}");
    private static final Pattern ENTITY =
            Pattern.compile("&(?:#(\\d{1,7})|#[xX]([0-9a-fA-F]{1,6})|([a-zA-Z][a-zA-Z0-9]{1,9}));");
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");
    private static final long MAX_NLS_FILE_BYTES = 10L * 1024 * 1024;
    private static final Set<String> KNOWN_LANGUAGE_CODES = knownLanguageCodes();
    private static final Pattern LANGUAGE_TAG = Pattern.compile("[a-z]{2,3}(?:[-_][A-Za-z]{2,4})?");
    private static final Map<String, String> NAMED_ENTITIES = Map.ofEntries(
            Map.entry("nbsp", " "), Map.entry("amp", "&"), Map.entry("lt", "<"),
            Map.entry("gt", ">"), Map.entry("quot", "\""), Map.entry("apos", "'"),
            Map.entry("copy", "©"), Map.entry("reg", "®"), Map.entry("trade", "™"),
            Map.entry("hellip", "…"), Map.entry("mdash", "—"), Map.entry("ndash", "–"),
            Map.entry("lsquo", "‘"), Map.entry("rsquo", "’"),
            Map.entry("ldquo", "“"), Map.entry("rdquo", "”"),
            Map.entry("laquo", "«"), Map.entry("raquo", "»"), Map.entry("middot", "·"));

    private record State(Bundle bundle, Map<String, Map<String, List<String>>> languageKeys,
                         Map<String, List<String>> allLanguageKeys) {
    }

    private static volatile State state;

    private PageNls() {
    }

    /**
     * 一条页面文案：一个 key 的全部语言。
     *
     * @param key     NLS 键
     * @param file    来源文件（绝对路径），排查"这条是哪个文件定义的"
     * @param raw     原值（含标记与占位符），按语言
     * @param visible 可见形态（去标签/解实体/去占位符/NFKC/折叠空白），按语言
     *
     * <p>{@code raw}/{@code visible} 的防御性复制只做在构造器里：访问器直接返回那份不可变视图。
     * 以前每次调用都复制一遍整张表，{@code search()} 在内层循环里调它，一次查询就能复制上千次。</p>
     */
    public record Entry(String key, String file, Map<String, String> raw, Map<String, String> visible) {

        public Entry {
            //  保留插入顺序（visible/raw 的兜底取第一条），但切断外部可变引用。
            raw = raw == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(raw));
            visible = visible == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(visible));
        }

        /** 原值与可见形态只在这个只读包装里交出去：底层已在构造器复制过，这里不再复制一遍。 */
        @Override
        public Map<String, String> raw() {
            return Collections.unmodifiableMap(raw);
        }

        @Override
        public Map<String, String> visible() {
            return Collections.unmodifiableMap(visible);
        }

        /** 当前页面语言下的可见文案；该语言缺这条时退回第一条（与 {@code NLSUtils} 的兜底同向）。 */        public String visible(String language) {
            String value = visible.get(language);
            if (value != null) {
                return value;
            }
            return visible.values().stream().findFirst().orElse("");
        }

        public String raw(String language) {
            String value = raw.get(language);
            return value != null ? value : raw.values().stream().findFirst().orElse("");
        }
    }

    /**
     * 一次加载的结果。
     *
     * @param entries   按文件顺序、文件内原顺序排列
     * @param files     生效的文件（绝对路径）
     * @param skipped   被跳过的非语言数据或超限文件及原因
     * @param conflicts 同 key 同语言不同值，形如 {@code button_next@en-US: a.json vs b.json}
     * @param languages 声明过的语言（并集，按首次出现顺序）
     * @param language  当前页面语言
     */
    public record Bundle(List<Entry> entries, List<Path> files, List<String> skipped,
                         List<String> conflicts, List<String> languages, String language,
                         String problem) {

        public Bundle {
            entries = entries == null ? List.of() : List.copyOf(entries);
            files = files == null ? List.of() : List.copyOf(files);
            skipped = skipped == null ? List.of() : List.copyOf(skipped);
            conflicts = conflicts == null ? List.of() : List.copyOf(conflicts);
            languages = languages == null ? List.of() : List.copyOf(languages);
        }

        @Override
        public List<Entry> entries() {
            return List.copyOf(entries);
        }

        @Override
        public List<Path> files() {
            return List.copyOf(files);
        }

        @Override
        public List<String> skipped() {
            return List.copyOf(skipped);
        }

        @Override
        public List<String> conflicts() {
            return List.copyOf(conflicts);
        }

        @Override
        public List<String> languages() {
            return List.copyOf(languages);
        }

        public boolean available() {
            return !entries.isEmpty();
        }

        /** 同 key 多次定义时取第一条（来源配置顺序优先，目录内文件名排序）。 */
        public Entry byKey(String key) {
            for (Entry entry : entries) {
                if (entry.key().equals(key)) {
                    return entry;
                }
            }
            return null;
        }
    }

    /** 当前生效的业务文案（懒加载；没有文件时返回空表而不是抛异常）。 */
    public static Bundle current() {
        return currentState().bundle();
    }

    private static State currentState() {
        State current = state;
        if (current != null) {
            return current;
        }
        synchronized (PageNls.class) {
            if (state == null) {
                try {
                    state = createState(load());
                } catch (RuntimeException e) {
                    state = createState(emptyBundle(firstLine(e)));
                }
            }
            return state;
        }
    }

    private static Bundle emptyBundle(String problem) {
        return new Bundle(List.of(), List.of(), List.of(), List.of(), List.of(), "", problem);
    }

    private static State createState(Bundle bundle) {
        Map<String, Map<String, LinkedHashSet<String>>> mutableByLanguage = new LinkedHashMap<>();
        Map<String, LinkedHashSet<String>> mutableAll = new LinkedHashMap<>();
        for (Entry entry : bundle.entries()) {
            entry.visible().forEach((language, value) -> {
                if (value.isEmpty()) {
                    return;
                }
                mutableByLanguage.computeIfAbsent(language, ignored -> new LinkedHashMap<>())
                        .computeIfAbsent(value, ignored -> new LinkedHashSet<>()).add(entry.key());
                mutableAll.computeIfAbsent(value, ignored -> new LinkedHashSet<>()).add(entry.key());
            });
        }
        Map<String, Map<String, List<String>>> byLanguage = new LinkedHashMap<>();
        mutableByLanguage.forEach((language, values) -> byLanguage.put(language, freezeIndex(values)));
        return new State(bundle, Map.copyOf(byLanguage), freezeIndex(mutableAll));
    }

    private static Map<String, List<String>> freezeIndex(Map<String, LinkedHashSet<String>> index) {
        Map<String, List<String>> frozen = new LinkedHashMap<>();
        index.forEach((value, keys) -> frozen.put(value, List.copyOf(keys)));
        return Collections.unmodifiableMap(frozen);
    }

    /** 显式重读磁盘中的业务文案，不写文件或改变启动配置。 */
    public static synchronized Bundle reload() {
        try {
            state = createState(load());
        } catch (RuntimeException e) {
            state = createState(emptyBundle(firstLine(e)));
        }
        return state.bundle();
    }

    private static String firstLine(Throwable error) {
        String message = error.getMessage();
        if (message == null || message.isBlank()) {
            return error.getClass().getSimpleName();
        }
        int newline = message.indexOf('\n');
        return newline < 0 ? message : message.substring(0, newline);
    }

    /** 测试入口：按显式文件重建（{@code ;} 分隔，允许为空）。 */
    public static synchronized void configure(String files, String language) {
        if (language != null && !language.isBlank()) {
            System.setProperty(LOCALE_PROPERTY, language);
        }
        if (files == null || files.isBlank()) {
            System.clearProperty(FILE_PROPERTY);
            state = createState(load());
            return;
        }
        System.setProperty(FILE_PROPERTY, files);
        state = createState(load());
    }

    /** 测试入口：丢弃已加载状态。 */
    public static synchronized void reset() {
        state = null;
    }

    /** 按 key 反查一条（含各语言可见文案），没有则 {@code null}。 */
    public static Entry lookup(String key) {
        return key == null || key.isBlank() ? null : current().byKey(key.trim());
    }

    /**
     * 按可见文本反查：先精确（可见形态相等），再包含。返回顺序即"先精确后模糊"。
     *
     * @param text  页面看到的文本（可为截断后的片段）
     * @param limit 上限，避免把整张表塞进上下文
     */
    public static List<Entry> search(String text, int limit) {
        String wanted = visible(text);
        if (wanted.isEmpty()) {
            return List.of();
        }
        String lowerWanted = wanted.toLowerCase(Locale.ROOT);
        List<Entry> exact = new ArrayList<>();
        List<Entry> partial = new ArrayList<>();
        for (Entry entry : current().entries()) {
            boolean hit = false;
            boolean contains = false;
            for (String value : entry.visible().values()) {
                if (value.isEmpty()) {
                    continue;
                }
                if (value.equals(wanted)) {
                    hit = true;
                    break;
                }
                contains |= value.toLowerCase(Locale.ROOT).contains(lowerWanted);
            }
            if (hit) {
                exact.add(entry);
            } else if (contains) {
                partial.add(entry);
            }
        }
        List<Entry> merged = new ArrayList<>(exact);
        for (Entry entry : partial) {
            if (merged.size() >= limit) {
                break;
            }
            merged.add(entry);
        }
        return merged.size() <= limit ? merged : List.copyOf(merged.subList(0, limit));
    }

    /**
     * 当前语言唯一命中时返回 key；当前语言无命中时，仅在跨语言唯一命中时返回 key，否则 {@code null}。
     *
     * <p>{@code snapshot} 的元素标注只认唯一：{@code Cancel} / {@code Continue} 在业务表里被多个功能
     * 各自定义（{@code reset_password_4}、{@code button_continue}…），当前语言自身多义时不给猜测结果；
     * 当前语言唯一命中优先于其它语言的同文案。当前语言无命中时才跨语言兜底，且仍只认唯一 key。</p>
     */
    public static String uniqueKeyFor(String text) {
        String wanted = visible(text);
        if (wanted.isEmpty()) {
            return null;
        }
        State current = currentState();
        List<String> localized = current.languageKeys()
                .getOrDefault(current.bundle().language(), Map.of()).get(wanted);
        if (localized != null) {
            return localized.size() == 1 ? localized.get(0) : null;
        }
        List<String> anyLanguage = current.allLanguageKeys().get(wanted);
        return anyLanguage != null && anyLanguage.size() == 1 ? anyLanguage.get(0) : null;
    }

    /** 当前页面语言。 */
    public static String language() {
        return current().language();
    }

    /** 启动横幅用的一行摘要，不抛异常。 */
    public static String describe() {
        Bundle current = current();
        if (!current.available()) {
            return "pageNls=none (" + hint() + ")";
        }
        return "pageNls=" + current.language() + " files=" + current.files().size()
                + " keys=" + current.entries().size()
                + (current.conflicts().isEmpty() ? "" : " conflicts=" + current.conflicts().size())
                + (current.problem() == null ? "" : " problem=(" + current.problem() + ")")
                + " first=" + current.files().get(0).getFileName();
    }

    /**
     * 空表时告诉人"为什么空、下一步配什么"。
     *
     * <p>四种空法要分开说：显式配的路径不存在（{@code pw setup} 默认写入 {@code requirements/nls}，
     * 业务仓还没建就是这种）、指了目录但里面没 json、指了文件但文件里没有语言表、什么都没配。</p>
     */
    public static String hint() {
        String problem = current().problem();
        if (problem != null) {
            return problem + "; create it, or fix -D" + DIR_PROPERTY + " / -D" + FILE_PROPERTY;
        }
        String dir = System.getProperty(DIR_PROPERTY);
        if (dir != null && !dir.isBlank()) {
            return "no *.json under " + dir.trim() + "; put the feature's NLS files there"
                    + " or set -D" + FILE_PROPERTY + "=<file>";
        }
        String file = System.getProperty(FILE_PROPERTY);
        if (file != null && !file.isBlank()) {
            return "no language tables in " + file.trim()
                    + "; a bundle must be {\"en-US\": {key: text}, ...}";
        }
        return "no page text bundle is loaded; start the bridge with -D" + DIR_PROPERTY
                + "=<requirements/nls or src/test/resources/nls>";
    }

    // ---------------------------------------------------------------- 加载

    /**
     * 只读观测入口：按显式来源与语言加载一份，<b>不改全局状态</b>，供 {@code pw doctor} 用。
     *
     * <p>预检要回答"IDE 桥实际会看到什么"，所以必须走与运行时同一套解析；但它不能污染进程状态
     * （doctor 与桥是两个进程，也不该因为一次预检改变后续读到的表）。</p>
     *
     * @param root      工程根（解析相对路径）
     * @param dirsSpec  {@code ;} 分隔的目录；{@code null}/空表示按默认优先级找
     * @param filesSpec {@code ;} 分隔的文件；非空时优先于目录
     * @param language  期望语言；{@code null} 表示跟随桥文案语言
     */
    public static Bundle inspect(Path root, String dirsSpec, String filesSpec, String language) {
        return inspect(root, dirsSpec, filesSpec, System.getProperty(FILTER_PROPERTY), language);
    }

    public static Bundle inspect(Path root, String dirsSpec, String filesSpec,
                                 String filterSpec, String language) {
        return load(root, filesSpec, dirsSpec, filterSpec, language);
    }

    private static Bundle load() {
        String root = System.getProperty("pw.root");
        Path projectRoot = Path.of(root == null || root.isBlank() ? "." : root.trim()).toAbsolutePath();
        return load(projectRoot, System.getProperty(FILE_PROPERTY), System.getProperty(DIR_PROPERTY),
                System.getProperty(FILTER_PROPERTY), System.getProperty(LOCALE_PROPERTY));
    }

    private static Bundle load(Path root, String filesSpec, String dirsSpec, String filterSpec,
                               String languageSpec) {
        Resolution resolution = resolveFiles(root, filesSpec, dirsSpec, filterSpec);
        List<Path> files = resolution.files();
        String problem = resolution.problem();
        List<String> skipped = new ArrayList<>();
        List<String> conflicts = new ArrayList<>();
        List<String> languages = new ArrayList<>();
        //  先按 key 聚合再成型：同一 key 的各语言必须落到同一条 Entry，否则 byKey 只会碰运气命中某个语言
        Map<String, Map<String, String>> raws = new LinkedHashMap<>();
        Map<String, Map<String, String>> visibles = new LinkedHashMap<>();
        Map<String, String> origin = new LinkedHashMap<>();
        Map<String, String> defined = new LinkedHashMap<>();
        for (Path file : files) {
            JsonNode table;
            try {
                table = readTree(file);
            } catch (NlsFileTooLargeException e) {
                skipped.add(file.getFileName() + ":" + e.getMessage());
                continue;
            }
            if (table == null || !table.isObject()) {
                skipped.add(file.getFileName() + ":not-an-object");
                continue;
            }
            var fields = table.fields();
            while (fields.hasNext()) {
                var field = fields.next();
                String tag = field.getKey();
                if (!LANGUAGE_TAG.matcher(tag).matches() || !isKnownLanguage(tag)
                        || !field.getValue().isObject()) {
                    //  log 这类数据表、以及非对象值：跳过并记账，不让一份历史资产废掉整张目录
                    skipped.add(file.getFileName() + ":" + tag);
                    continue;
                }
                String language = normalizeLanguage(tag);
                if (!languages.contains(language)) {
                    languages.add(language);
                }
                var values = field.getValue().fields();
                while (values.hasNext()) {
                    var value = values.next();
                    if (!value.getValue().isValueNode() || value.getValue().isNull()) {
                        continue;
                    }
                    String key = value.getKey();
                    String text = value.getValue().asText();
                    String slot = key + "@" + language;
                    String previousFile = defined.get(slot);
                    if (previousFile != null) {
                        //  同 key 同语言第二次出现：只看可见形态会把"<b>Next</b> 与 Next"当成同值，
                        //  于是后一份原文被静默丢弃、也不记冲突——改了原值却查不出是谁覆盖了谁。
                        String previousVisible = visibles.get(key).get(language);
                        String previousRaw = raws.get(key).get(language);
                        String currentVisible = visible(text);
                        if (!previousVisible.equals(currentVisible) || !previousRaw.equals(text)) {
                            conflicts.add(slot + ": " + Path.of(previousFile).getFileName() + " vs "
                                    + file.getFileName());
                        }
                        continue;
                    }
                    defined.put(slot, file.toString());
                    raws.computeIfAbsent(key, ignored -> new LinkedHashMap<>()).put(language, text);
                    visibles.computeIfAbsent(key, ignored -> new LinkedHashMap<>())
                            .put(language, visible(text));
                    origin.putIfAbsent(key, file.toString());
                }
            }
        }
        List<Entry> entries = new ArrayList<>(raws.size());
        for (Map.Entry<String, Map<String, String>> raw : raws.entrySet()) {
            String key = raw.getKey();
            entries.add(new Entry(key, origin.get(key),
                    Map.copyOf(raw.getValue()), Map.copyOf(visibles.get(key))));
        }
        return new Bundle(List.copyOf(entries), List.copyOf(files), List.copyOf(skipped),
                List.copyOf(conflicts), List.copyOf(languages), resolveLanguage(languages, languageSpec),
                problem);
    }

    /**
     * 文件解析：显式文件 → 显式目录 → {@code requirements/nls} → {@code src/test/resources/nls}。
     *
     * <p><b>显式配置指错了不 fatal</b>：业务表是数据不是契约，配错目录最多让 {@code nls} 少一份数据，
     * 不该让整个 IDE 桥起不来（现在 {@code pw setup} 会默认把 {@code requirements/nls} 写进脚本，
     * 而那个目录很可能还没建）。错在哪写进 {@link Resolution#problem()}，由 stderr 横幅、
     * {@code nls op=list} 与 {@code pw doctor} 三处同时暴露。</p>
     */
    private record Resolution(List<Path> files, String problem) {
    }

    private static final class NlsFileTooLargeException extends IllegalStateException {
        private NlsFileTooLargeException(Path file) {
            super("file exceeds " + (MAX_NLS_FILE_BYTES / (1024 * 1024))
                    + " MiB limit: " + file);
        }
    }

    private static Resolution resolveFiles(Path root, String filesSpec, String dirsSpec,
                                           String filterSpec) {
        List<Path> files = splitPaths(filesSpec);
        if (!files.isEmpty()) {
            List<Path> resolved = new ArrayList<>();
            List<String> missing = new ArrayList<>();
            for (Path path : files) {
                Path absolute = absolute(root, path);
                if (Files.isRegularFile(absolute)) {
                    resolved.add(absolute);
                } else {
                    missing.add(absolute.toString());
                }
            }
            return new Resolution(filter(resolved, filterSpec), missing.isEmpty() ? null
                    : "file not found: " + String.join(", ", missing));
        }
        List<Path> dirs = splitPaths(dirsSpec);
        if (!dirs.isEmpty()) {
            List<Path> resolved = new ArrayList<>();
            List<String> missing = new ArrayList<>();
            for (Path dir : dirs) {
                Path absolute = absolute(root, dir);
                if (!Files.isDirectory(absolute)) {
                    missing.add(absolute.toString());
                } else {
                    resolved.addAll(jsonUnder(absolute));
                }
            }
            String problem = missing.isEmpty() ? null
                    : "directory not found: " + String.join(", ", missing);
            return new Resolution(filter(resolved, filterSpec), problem);
        }
        for (Path base : defaultDirs(root)) {
            List<Path> found = jsonUnder(base);
            if (!found.isEmpty()) {
                return new Resolution(filter(found, filterSpec), null);
            }
        }
        return new Resolution(List.of(), null);
    }

    private static List<Path> defaultDirs(Path root) {
        return List.of(root.resolve("requirements/nls"), root.resolve("src/test/resources/nls"));
    }

    private static List<Path> filter(List<Path> files, String filterSpec) {
        List<String> tokens = new ArrayList<>();
        String filter = filterSpec;
        if (filter != null && !filter.isBlank()) {
            for (String token : filter.split("[,;]")) {
                if (!token.isBlank()) {
                    tokens.add(token.trim().toLowerCase(Locale.ROOT));
                }
            }
        }
        List<Path> kept = new ArrayList<>();
        for (Path file : files) {
            if (tokens.isEmpty()) {
                kept.add(file);
                continue;
            }
            Path fileName = file.getFileName();
            if (fileName == null) {
                continue;
            }
            String name = fileName.toString().toLowerCase(Locale.ROOT);
            for (String token : tokens) {
                if (name.contains(token)) {
                    kept.add(file);
                    break;
                }
            }
        }
        return kept;
    }

    private static List<Path> jsonUnder(Path dir) {
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        try (Stream<Path> stream = Files.walk(dir, 3)) {
            return stream.filter(Files::isRegularFile)
                    .filter(file -> file.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".json"))
                    .filter(file -> !file.getFileName().toString().startsWith("."))
                    .sorted(Comparator.comparing(Path::toString))
                    .toList();
        } catch (IOException e) {
            throw new IllegalStateException("[mcp][pageNls] cannot list " + dir + ": " + e.getMessage(), e);
        }
    }

    private static List<Path> splitPaths(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        List<Path> paths = new ArrayList<>();
        for (String part : raw.split(";")) {
            if (!part.isBlank()) {
                paths.add(Path.of(part.trim()));
            }
        }
        return paths;
    }

    private static Path absolute(Path root, Path path) {
        if (path.isAbsolute()) {
            return path.normalize();
        }
        return root.toAbsolutePath().resolve(path).normalize();
    }

    private static JsonNode readTree(Path file) {
        try (InputStream input = Files.newInputStream(file)) {
            byte[] content = input.readNBytes((int) MAX_NLS_FILE_BYTES + 1);
            if (content.length > MAX_NLS_FILE_BYTES) {
                throw new NlsFileTooLargeException(file);
            }
            String json = new String(content, StandardCharsets.UTF_8);
            //  UTF-8 BOM：Windows 编辑器很容易带，Jackson 读到会直接报错
            if (!json.isEmpty() && json.charAt(0) == '\uFEFF') {
                json = json.substring(1);
            }
            return MAPPER.readTree(json);
        } catch (IOException e) {
            throw new IllegalStateException("[mcp][pageNls] cannot read " + file + ": " + e.getMessage(), e);
        }
    }

    private static String resolveLanguage(List<String> languages, String languageSpec) {
        if (languages.isEmpty()) {
            return "";
        }
        String requested = languageSpec;
        if (requested != null && !requested.isBlank()) {
            String wanted = normalizeLanguage(requested);
            if (languages.contains(wanted)) {
                return wanted;
            }
            String prefix = wanted.split("-")[0].toLowerCase(Locale.ROOT) + "-";
            for (String tag : languages) {
                if (tag.toLowerCase(Locale.ROOT).startsWith(prefix)) {
                    return tag;
                }
            }
        }
        String bridge = McpNls.language();
        if (languages.contains(bridge)) {
            return bridge;
        }
        return languages.get(0);
    }

    private static boolean isKnownLanguage(String tag) {
        String primary = tag.split("[-_]")[0].toLowerCase(Locale.ROOT);
        return KNOWN_LANGUAGE_CODES.contains(primary);
    }

    private static Set<String> knownLanguageCodes() {
        Set<String> known = new LinkedHashSet<>(List.of(Locale.getISOLanguages()));
        for (Locale locale : Locale.getAvailableLocales()) {
            String language = locale.getLanguage();
            if (language != null && !language.isBlank()) {
                known.add(language.toLowerCase(Locale.ROOT));
            }
            try {
                String iso3 = locale.getISO3Language();
                if (iso3 != null && !iso3.isBlank()) {
                    known.add(iso3.toLowerCase(Locale.ROOT));
                }
            } catch (java.util.MissingResourceException ignored) {
                continue;
            }
        }
        return Set.copyOf(known);
    }

    private static String normalizeLanguage(String tag) {
        String[] parts = tag.trim().replace('_', '-').split("-");
        StringBuilder out = new StringBuilder(parts[0].toLowerCase(Locale.ROOT));
        for (int i = 1; i < parts.length; i++) {
            out.append('-').append(parts[i].toUpperCase(Locale.ROOT));
        }
        return out.toString();
    }

    // ---------------------------------------------------------------- 文本归一

    /**
     * 可见形态：页面上真正显示的那串。
     *
     * <p>去标签（{@code <a class=…>…</a>}）、解实体（{@code &nbsp;} {@code &copy;}）、
     * 去 {@code {{var}}}（运行期才注入，快照里是具体值，不该参与匹配）、NFKC（全角→半角）、
     * 折叠空白。断言侧 {@code NLSUtils.normalizeText} 还会再处理中英文标点，这里不重复那一套——
     * 本类只负责"把带标记的模板变成页面上看得见的字"。</p>
     */
    public static String visible(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        String text = BLOCK_TAGS.matcher(raw).replaceAll(" ");
        text = TAGS.matcher(text).replaceAll("");
        text = BRACED.matcher(text).replaceAll(" ");
        text = decodeEntities(text);
        text = Normalizer.normalize(text, Normalizer.Form.NFKC);
        return WHITESPACE.matcher(text).replaceAll(" ").trim();
    }

    private static String decodeEntities(String text) {
        if (text.indexOf('&') < 0) {
            return text;
        }
        Matcher matcher = ENTITY.matcher(text);
        StringBuilder out = new StringBuilder();
        while (matcher.find()) {
            String replacement = matcher.group(1) != null
                    ? codePoint(Integer.parseInt(matcher.group(1)))
                    : matcher.group(2) != null
                    ? codePoint(Integer.parseInt(matcher.group(2), 16))
                    : NAMED_ENTITIES.getOrDefault(matcher.group(3).toLowerCase(Locale.ROOT), matcher.group(0));
            matcher.appendReplacement(out, Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(out);
        return out.toString();
    }

    private static String codePoint(int value) {
        return value <= 0 || value > Character.MAX_CODE_POINT ? "" : new String(Character.toChars(value));
    }
}