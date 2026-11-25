package com.hsbc.cmb.hk.dbb.automation.framework.web.utils;

import com.hsbc.cmb.hk.dbb.automation.framework.common.utils.JsonUtils;
import com.hsbc.cmb.hk.dbb.automation.framework.common.context.LanguageState;
import com.fasterxml.jackson.core.type.TypeReference;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.text.Normalizer;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * NLS（多语言）工具。
 *
 * <p>设计要点：
 * <ol>
 *   <li>定位表达式只认「文件路径 + key」，语言类型不作为参数传入。</li>
 *   <li>当前语言由语言切换按钮调用 {@link #setLanguage(String)} 显式告知框架；
 *       未设置就调用 {@link #get(String, String)} 会抛异常，强制「切语言必须先通知框架」。</li>
 *   <li>nls 文件结构：{ 语言Key: { key: value, ... }, ... }，语言 Key 由 setLanguage 指定。</li>
 *   <li>文件路径支持 classpath 相对路径（如 "nls/login.nls.json"）或文件系统绝对路径。</li>
 *   <li><b>多文件支持</b>：一个页面对应多个 nls json 时，用 {@link #bind(String...)} 传入多个文件，
 *       运行时按声明顺序跨文件查找 key（命中即止）。例：
 *       {@code NLSUtils.bind("nls/common.nls.json", "nls/login.nls.json")}，
 *       之后 {@code bundle.get("username")} 会先在 common 找、找不到再在 login 找。
 *       单文件 {@link #bind(String)} 行为不变（缺失即抛），多文件时仅全部文件都缺失才抛。</li>
 * </ol>
 */
public final class NLSUtils {

    private static final Logger LOGGER = LoggerFactory.getLogger(NLSUtils.class);

    /**
     * 当前语言 — 进程级全局值（带写入序号，见 {@link LangValue}）。
     *
     * <p> 跨线程修正（两轮）：
     *
     * <p><b>第一轮</b>：原实现纯 {@code ThreadLocal}，在<b>响应回调线程</b>（API 响应处理回调，
     * 非测试主线程）里 {@code setLanguage} 后，测试主线程读不到（线程副本隔离）。
     * 改为「全局 + 线程级覆盖」双轨。
     *
     * <p><b>第二轮（本次修复 —— 覆盖遮蔽 bug）</b>：双轨的判定原为「线程覆盖优先，否则回退全局」，
     * 这会产生<b>陈旧值遮蔽</b>：
     * <pre>
     *   主线程   setLanguage("en")  →  global="en", 主线程 override="en"
     *   回调线程 setLanguage("zh")  →  global="zh", 回调线程 override="zh"
     *   主线程   getLanguage()      →  主线程 override="en"（陈旧）→ 返回 "en"  ❌ 应为 "zh"
     * </pre>
     * 即只要主线程曾经设置过语言，回调线程随后的设置就<b>永远</b>对主线程不可见 ——
     * 而「先设初值、再由 API 响应回调改成实际语言」恰恰是最典型的用法。
     *
     * <p>修复：为每次写入分配<b>全局单调序号</b>，{@code getLanguage()} 比较全局值与线程覆盖的
     * 序号，取<b>较新</b>者。这样既保留并发隔离能力（本线程后写仍优先生效），
     * 又保证跨线程的最新写入不会被陈旧线程副本遮蔽。
     */
    // 语言状态（globalLang / 线程级覆盖 / reset）已下沉到 core 的 {@link LanguageState}
    // （解耦 route → web）；本类仅保留 nls 文件加载/绑定（web/UI 可访问名解析范畴），
    // 语言读写经 LanguageState 委托，语义逐字一致。

    /** 缓存：filePath -> (lang -> (key -> value)) */
    private static final Map<String, Map<String, Map<String, String>>> CACHE =
            new ConcurrentHashMap<>();

    private static final TypeReference<Map<String, Map<String, String>>> LANG_TABLE_TYPE =
            new TypeReference<Map<String, Map<String, String>>>() {};

    private NLSUtils() {
    }

    /**
     * 语言切换时调用，告知框架当前显示的语言。
     * 值应取自对应 nls 文件第一层的语言 Key（如 "en"、"zh"）。
     *
     * @param lang 语言标识
     */
    public static void setLanguage(String lang) {
        LanguageState.setLanguage(lang);
    }

    public static String getLanguage() {
        return LanguageState.getLanguage();
    }

    /**
     * 清理语言状态，避免污染后续用例（委托 core {@link LanguageState#reset()}，
     * 解耦 route → web 依赖）。
     */
    public static void reset() {
        LanguageState.reset();
    }

    /**
     * 绑定一个 nls 文件，返回一个句柄。之后调用方只需传 key，
     * 文件路径只在此处出现一次。文件内容按路径缓存（仅解析一次），
     * 语言仍由 {@link #setLanguage(String)} 全局决定。
     *
     * @param filePath nls 文件完整路径（classpath 相对或文件系统绝对）
     * @return 绑定该文件的句柄
     */
    public static NlsBundle bind(String filePath) {
        return new NlsBundle(List.of(filePath));
    }

    /** 绑定多个 nls 文件：运行时按声明顺序跨文件查找 key（命中即止），适合一个页面对应多个 nls json。 */
    public static NlsBundle bind(String... filePaths) {
        return new NlsBundle(Arrays.asList(filePaths));
    }

    /** 绑定多个 nls 文件（列表形式）。 */
    public static NlsBundle bind(List<String> filePaths) {
        return new NlsBundle(filePaths);
    }

    /**
     * 绑定某个 nls 文件的句柄：调用方只需传 key，无需重复写文件路径。
     * 语言由 {@link NLSUtils#setLanguage(String)} 全局控制，与具体 bundle 无关。
     */
    public static final class NlsBundle {
        private final List<String> files;

        private NlsBundle(List<String> files) {
            this.files = List.copyOf(files);
        }

        /** 取当前语言下某个 key 的可访问名：按文件声明顺序跨文件查找，命中即止。
         *  单文件时与旧行为一致（缺失即抛）；多文件时任一文件命中即返回，全部缺失才抛（信息含所有文件）。 */
        public String get(String key) {
            if (files.size() == 1) {
                return NLSUtils.get(files.get(0), key);
            }
            StringBuilder errors = new StringBuilder();
            for (String f : files) {
                try {
                    return NLSUtils.get(f, key);
                } catch (IllegalStateException e) {
                    if (errors.length() > 0)  {errors.append("; ");} 
                    errors.append('[').append(f).append("] ").append(e.getMessage());
                }
            }
            throw new IllegalStateException("[NLS] missing key '" + key
                    + "' in any of files " + files + " -> " + errors);
        }

        /**
         * 按 key 取当前语言下的可见文本：先 {@link #get(String)} 取原始值，再经
         * {@link NLSUtils#visibleText(String)} 剥 HTML 标签 / 解码实体 / 归一化空白——正好对应
         * 浏览器渲染后的可见文本。适合与页面 {@code getText()}/{@code getValue()} 做断言比对。
         *
         * <p>方法名强调「按 key 取文本」（{@code getTextByKey}），区别于静态的
         * {@link NLSUtils#visibleText(String)}（对已有文本做归一化）——后者参数是文本值而非 key。
         *
         * @param key 功能内 key
         * @return 当前语言下、已剥 HTML 的可见文本（缺失 key 时由 {@link #get(String)} 抛异常）
         */
        public String getTextByKey(String key) {
            return NLSUtils.visibleText(get(key));
        }

        /** 返回绑定的主要文件路径（多文件时为首个） */
        public String path() {
            return files.get(0);
        }

        /** 返回绑定的全部文件路径（多文件时长度 > 1） */
        public List<String> paths() {
            return files;
        }
    }

    /**
     * 取当前语言下，指定 nls 文件中某个 key 的可访问名。
     *
     * @param filePath nls 文件完整路径（classpath 相对或文件系统绝对），如 "nls/login.nls.json"
     * @param key      功能内 key，如 "username"
     * @return 当前语言下的文本
     */
    public static String get(String filePath, String key) {
        String lang = getLanguage();
        if (lang == null || lang.isEmpty()) {
            throw new IllegalStateException(
                    "[NLS] current language not set - call setLanguage(\"xx\") first "
                            + "(e.g. right after switching language in the UI). file=" + filePath);
        }
        Map<String, Map<String, String>> byLang = load(filePath);
        Map<String, String> table = byLang.get(lang);
        if (table == null) {
            throw new IllegalStateException(
                    "[NLS] no language table '" + lang + "' in file: " + filePath);
        }
        String value = table.get(key);
        if (value == null) {
            throw new IllegalStateException(
                    "[NLS] missing key '" + key + "' for lang=" + lang + " in file: " + filePath);
        }
        return value;
    }

    /**
     * 返回 nls 文件原始结构（语言 Key → key → value），供需要在“文本值 → key”反向查表时使用
     * （如 {@code RoleElementPicker} 把拾取的 a11y name 反查对应 nls key，避免重新派生 slug）。
     * 内容按路径缓存，仅解析一次。
     *
     * @param filePath nls 文件完整路径（classpath 相对或文件系统绝对）
     * @return 语言 Key → key → value 的二维表
     */
    public static Map<String, Map<String, String>> rawTables(String filePath) {
        return load(filePath);
    }

    private static Map<String, Map<String, String>> load(String filePath) {
        return CACHE.computeIfAbsent(filePath, NLSUtils::readAndParse);
    }

    /**
     * 判断 nls 文本值是否含模板变量（形如 {@code {{deviceModel}}}、{@code {{current_username}}}）。
     * 这类值在运行时由页面注入真实值，拾取到的可见文本与 nls 原始值不一致，无法精确匹配，需走正则。
     */
    public static boolean isTemplate(String value) {
        return value != null && value.contains("{{");
    }

    /**
     * 把含模板变量的 nls 文本值编译为「跨语言/跨引擎通用」的正则源字符串（不含 {@code ^$} 锚点，
     * 由调用方决定匹配语义）。用途：
     * <ul>
     *   <li>拾取反查：注入浏览器后配合 {@code new RegExp(src).test(可见文本)} 反查 key；</li>
     *   <li>运行时定位：{@link #templatePattern(String)} 包装为 {@link Pattern} 传给 Playwright 的
     *       {@code getByText(Pattern)} / {@code getByAltText(Pattern)} 等做正则匹配。</li>
     * </ul>
     * 处理细节：
     * <ol>
     *   <li>归一化空白（\r\n→\n、&amp;nbsp;→空格、折叠）；</li>
     *   <li>剥离 HTML 标签（{@code getByText} 比对的是可见文本不含标签；{@code <br>} 转空格）；</li>
     *   <li>解码常见 HTML 实体（可见文本里是实体对应的字符，如 {@code &amp;copy;}→©）；</li>
     *   <li>转义正则元字符，但把 {@code {{var}} 占位符替换为 {@code (.*?)}（非贪婪，匹配任意真实值）。</li>
     * </ol>
     * 占位符名在各国语言里保持一致（如 {{deviceModel}}），故任意语言编译出的正则源都能还原匹配。
     */
    /**
     * 把任意 nls 文本值归一化为「页面可见文本」：
     * 归一化空白（\r\n→\n、&amp;nbsp;→空格、折叠）、
     * 剥离 HTML 标签（{@code <br>} 转空格、其余标签删除）、
     * 解码常见 HTML 实体（可见文本里是实体对应的字符，如 {@code &amp;copy;}→©）。
     *
     * <p>用途：nls 值里常内嵌 {@code <a>/<strong>/<img>} 等标签与实体（如
     * {@code tab_security_device = "保安編碼器&nbsp; <img ...>"}），
     * 但浏览器渲染后的可见文本不含标签（只有 “保安編碼器”），
     * 故拾取反查 / 运行时定位都应基于可见文本，而非原始字符串，否则必然匹配不上。
     */
    public static String visibleText(String value) {
        if (value == null)  {return "";} 
        return stripHtmlAndNormalize(value).trim();
    }

    /**
     * 中英文标点兼容归一：把 NLS 文本与页面可见文本归一到同一「半角标点」形态后再比较。
     *
     * <p>背景：同一份 NLS 文案，页面在不同浏览器/输入法/渲染路径下，中文标点可能显示为全角
     * （{@code ，。：！？（）}）或半角（{@code ,.:!?()}）；弯引号 {@code “”‘’} 与直引号
     * {@code ""''} 也常混用。若直接按原串比对（{@code getByRole(name=String, exact=true)} /
     * 反查 key / 断言），全角与半角会判定为不同文本，导致定位 0 命中或断言失败。
     *
     * <p>本方法<b>不改 NLS JSON、不改 {@link #get(String, String)} 返回的原文</b>，只在比较/建索引时调用：
     * <ol>
     *   <li>{@link Normalizer.Form#NFKC}：全角 ASCII 标点 → 半角（{@code ，→, ：→: ！→! （→(} 等）；</li>
     *   <li>显式映射 NFKC 不覆盖的 CJK 专属标点：{@code 。→. 、→, ；→; “”→" ‘’→' 《》→<>}。</li>
     * </ol>
     * 注意：这里<b>不做空白折叠</b>，避免影响 exact 匹配的分词语义（空白归一仍交给 {@link #visibleText}）。
     *
     * @param value 原始文本，可为 null
     * @return 标点归一后的文本，null 输入返回空串
     */
    public static String normalizePunctuation(String value) {
        if (value == null) {
            return "";
        }
        String t = Normalizer.normalize(value, Normalizer.Form.NFKC);
        // NFKC 不转换下列 CJK 专属标点，显式映射到常用半角形态。
        t = t.replace('。', '.').replace('、', ',').replace('；', ';')
                .replace('“', '"').replace('”', '"').replace('‘', '\'').replace('’', '\'')
                .replace('《', '<').replace('》', '>');
        return t;
    }

    /**
     * 标点不敏感的文本相等比较：两侧各自经 {@link #normalizePunctuation(String)} 归一后比较。
     * 用于「NLS 期望值 vs 页面实际文本」「AX name vs NLS value」等跨渲染路径的比对场景。
     */
    public static boolean equalsIgnoringPunctuation(String a, String b) {
        return normalizePunctuation(a).equals(normalizePunctuation(b));
    }

    /**
     * 标点不敏感的包含判断：两侧各自归一后做 {@code text.contains(part)}。
     * 供反查 key 的子串匹配（{@link #rawTables} 索引）使用。
     */
    public static boolean containsIgnoringPunctuation(String text, String part) {
        if (text == null || part == null) {
            return false;
        }
        return normalizePunctuation(text).contains(normalizePunctuation(part));
    }

    /**
     * 把 NLS 文本编译为<b>标点兼容</b>的正则源：普通字符原样转义，标点位置展开为「全角|半角」字符类。
     *
     * <p>用途：运行期 {@code getByRole(name=Pattern)} / {@code getByText(Pattern)} 定位时，页面可能显示
     * 中文全角或英文半角标点（同一份 NLS 值在不同渲染路径下形态不同）。单纯归一 NLS 值为半角会与
     * 全角页面失配；本方法让一个正则同时接受两种形态，从而 exact 语义下也能稳定命中。
     *
     * <p>字符类逐一列举而非用 NFKC 反推：全角与半角不是简单一一对应（如 {@code 。→.} 但 NFKC 不转），
     * 显式表更可控。非标点字符保持原样并做正则转义，故不会产生意外通配。
     */
    public static String punctuationInsensitiveRegexSource(String value) {
        if (value == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            String alternatives = PUNCT_VARIANTS.get(c);
            if (alternatives != null) {
                sb.append('[').append(alternatives).append(']');
            } else {
                sb.append(escapeRegexLiteral(String.valueOf(c)));
            }
        }
        return sb.toString();
    }

    /**
     * 由 NLS 原文编译<b>标点兼容</b> Pattern：原文每个标点位置展开为全/半角字符类，其余字符转义。
     *
     * @param value   NLS 原文（原样传入，不做替换/归一）
     * @param exact   true：整串锚定 {@code ^(?:…)$}；false：子串匹配
     * @return 比较时同时接受全角/半角标点的 Pattern
     */
    public static Pattern punctuationInsensitivePattern(String value, boolean exact) {
        String src = punctuationInsensitiveRegexSource(value);
        if (src.isEmpty()) {
            return Pattern.compile(exact ? "^$" : "");
        }
        return Pattern.compile(exact ? "^(?:" + src + ")$" : src);
    }

    /** 标点全/半角等价组：key 为任一形态，value 为放进字符类的全部等价字符（已转义正则元字符）。 */
    private static final Map<Character, String> PUNCT_VARIANTS = buildPunctVariants();

    private static Map<Character, String> buildPunctVariants() {
        Map<Character, String> m = new java.util.HashMap<>();
        addVariants(m, ",，、");
        addVariants(m, ".。");
        addVariants(m, ":：");
        addVariants(m, ";；");
        addVariants(m, "!！");
        addVariants(m, "?？");
        addVariants(m, "(（");
        addVariants(m, ")）");
        addVariants(m, "\"“”");
        addVariants(m, "'‘’");
        return m;
    }

    private static void addVariants(Map<Character, String> m, String variants) {
        // 放进 [] 时需转义反斜杠/]]等；这里全是普通标点，仅需处理 '-' 与 ']'（本表不含）。
        String inClass = variants;
        for (int i = 0; i < variants.length(); i++) {
            m.put(variants.charAt(i), inClass);
        }
    }

    /** 归一化 + 剥 HTML + 解码实体（不 trim，供 {@link #templateRegexSource} 复用，保持历史行为一致）。 */
    private static String stripHtmlAndNormalize(String value) {
        String t = value.replace("\r\n", "\n").replace('\u00A0', ' ');
        t = t.replaceAll("<br\\s*/?>", " ").replaceAll("<[^>]+>", " ");
        t = decodeEntities(t);
        return t.replaceAll("\\s+", " ");
    }

    /**
     * 把含模板变量的 nls 文本值编译为「跨语言/跨引擎通用」的正则源字符串（不含 {@code ^$} 锚点，
     * 由调用方决定匹配语义）。用途：
     * <ul>
     *   <li>拾取反查：注入浏览器后配合 {@code new RegExp(src).test(可见文本)} 反查 key；</li>
     *   <li>运行时定位：{@link #templatePattern(String)} 包装为 {@link Pattern} 传给 Playwright 的
     *       {@code getByText(Pattern)} / {@code getByAltText(Pattern)} 等做正则匹配。</li>
     * </ul>
     * 处理细节：
     * <ol>
     *   <li>归一化空白（\r\n→\n、&amp;nbsp;→空格、折叠）；</li>
     *   <li>剥离 HTML 标签（{@code getByText} 比对的是可见文本不含标签；{@code <br>} 转空格）；</li>
     *   <li>解码常见 HTML 实体（可见文本里是实体对应的字符，如 {@code &amp;copy;}→©）；</li>
     *   <li>转义正则元字符，但把 {@code {{var}} 占位符替换为 {@code (.*?)}（非贪婪，匹配任意真实值）。</li>
     * </ol>
     * 占位符名在各国语言里保持一致（如 {{deviceModel}}），故任意语言编译出的正则源都能还原匹配。
     */
    public static String templateRegexSource(String value) {
        if (value == null)  {return "";} 
        String t = stripHtmlAndNormalize(value);
        return escapeRegexKeepingPlaceholders(t);
    }

    /** 把含模板变量的 nls 值编译为正则 {@link Pattern}（{@link Pattern#DOTALL}，使 {@code .} 可跨换行）。 */
    public static Pattern templatePattern(String value) {
        String src = templateRegexSource(value);
        return src.isEmpty() ? Pattern.compile(Pattern.quote(value == null ? "" : value), Pattern.DOTALL)
                             : Pattern.compile(src, Pattern.DOTALL);
    }

    private static String decodeEntities(String s) {
        return s.replace("&nbsp;", " ")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&apos;", "'")
                .replace("&amp;", "&")
                .replace("&copy;", "(c)");
    }

    private static String escapeRegexKeepingPlaceholders(String t) {
        StringBuilder sb = new StringBuilder();
        int i = 0, n = t.length();
        while (i < n) {
            if (t.startsWith("{{", i)) {
                int end = t.indexOf("}}", i);
                if (end < 0) {
                    sb.append(escapeRegexLiteral(t.substring(i)));
                    break;
                }
                sb.append("(.*?)");
                i = end + 2;
            } else {
                int next = t.indexOf("{{", i);
                if (next < 0)  {next = n;} 
                sb.append(escapeRegexLiteral(t.substring(i, next)));
                i = next;
            }
        }
        return sb.toString();
    }

    private static String escapeRegexLiteral(String s) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            // 这些字符在 JS/Java 正则里都是元字符，统一转义（两边通用）
            if ("[](){}.*+?^$|\\".indexOf(c) >= 0) {
                sb.append('\\').append(c);
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static Map<String, Map<String, String>> readAndParse(String filePath) {
        Map<String, Map<String, String>> parsed = JsonUtils.fromJson(readFile(filePath), LANG_TABLE_TYPE);
        if (parsed == null) {
            throw new IllegalStateException("[NLS] failed to parse file: " + filePath);
        }
        return parsed;
    }

    private static String readFile(String filePath) {
        try (InputStream in = Thread.currentThread().getContextClassLoader().getResourceAsStream(filePath)) {
            if (in != null) {
                try {
                    return new String(in.readAllBytes(), StandardCharsets.UTF_8);
                } catch (IOException e) {
                    throw new IllegalStateException("[NLS] read failed: " + filePath, e);
                }
            }
        } catch (IOException e) {
            // classpath 资源不存在属预期（会继续尝试文件系统），但不得静默（D7-3）
            LOGGER.debug("[NLS] classpath resource not found, try filesystem next: {}", e.toString());
        }
        Path p = Paths.get(filePath);
        if (Files.exists(p)) {
            try {
                return Files.readString(p, StandardCharsets.UTF_8);
            } catch (IOException e) {
                throw new IllegalStateException("[NLS] read failed: " + filePath, e);
            }
        }
        throw new IllegalStateException("[NLS] file not found (classpath or filesystem): " + filePath);
    }
}
