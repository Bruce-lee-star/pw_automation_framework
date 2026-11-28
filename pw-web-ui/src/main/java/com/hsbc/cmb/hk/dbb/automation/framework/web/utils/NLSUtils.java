package com.hsbc.cmb.hk.dbb.automation.framework.web.utils;

import com.hsbc.cmb.hk.dbb.automation.framework.common.utils.JsonUtils;
import com.hsbc.cmb.hk.dbb.automation.framework.common.context.LanguageState;
import com.fasterxml.jackson.core.type.TypeReference;

import org.hamcrest.BaseMatcher;
import org.hamcrest.Description;
import org.hamcrest.Matcher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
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
     * 文本相等判断（比较时统一文本形态）：两侧各自 {@link #normalizeText(String)} 后比较，
     * 与断言用的 {@link #matchesText(String)} 同一口径——生成器用它决定「等值 / 包含」哪条断言。
     */
    public static boolean isSameText(String a, String b) {
        return normalizeText(a).equals(normalizeText(b));
    }

    /**
     * 比较用的<b>唯一归一入口</b>：把「页面实际文本」与「NLS 文件文本」拉到同一形态。
     *
     * <p>页面展示与 NLS 源文件的差异有四类，全部在这里抹平：
     * <ol>
     *   <li><b>标点全/半角</b>：同一份 NLS 在中/英文环境下可能渲染成 {@code ，。：！？（）} 或
     *       {@code ,.:!?()}；NFKC 覆盖全角 ASCII，CJK 专属字符（句号 {@code 。}、顿号 {@code 、}、
     *       分号 {@code ；}）显式映射到半角；</li>
     *   <li><b>引号/括号的书写风格</b>：同一段文案可能写成 {@code 「」}、{@code 『』}、{@code “”}、
     *       {@code ""}；书名号/角引号/法式引号 {@code 《》〈〉«»‹›} 同理；破折号 {@code –—−}
     *       统一为连字符。导航路径（如 {@code 「更多」>「設定」>「重設密碼」}）在不同渲染/不同词条
     *       写法下经常混用这几套符号；</li>
     *   <li><b>空白</b>：NLS 值里的 {@code &nbsp;}、多行模板、DOM 分节点拼接与隐藏说明文本前的空格，
     *       会让页面文本多出空白；这里折叠全部空白、去掉首尾空白，并去掉符号两侧的空白
     *       （{@code "「更多」 > 「設定」"}、{@code "Privacy and Security ,"}）。规则与
     *       {@link TextNormalizer} 共用，避免两处各写一份；</li>
     *   <li><b>零宽字符</b>：与 {@link TextNormalizer} 同一口径——可断行的零宽字符按空格，
     *       其余格式控制字符删除。</li>
     * </ol>
     * 公共部分直接复用 {@link TextNormalizer#normalize(String)}（与 {@code getText()} 同一管道），
     * 本方法只额外处理 NLS 侧特有的「剥 HTML/解实体」与「NFKC 不覆盖的 CJK 标点 / 引号括号风格」。
     * 归一不改变返回给业务代码的原文，只用于比较；也不改 NLS JSON。
     *
     * @param value 任意文本（可为 null）
     * @return 可直接比较的归一文本；null 返回空串
     */
    public static String normalizeText(String value) {
        if (value == null) {
            return "";
        }
        // 1) NLS 侧特有：剥 HTML / 解实体；随后走与 getText() 相同的标准化管道。
        String t = TextNormalizer.normalize(visibleText(value));
        // 2) NFKC 不转换的 CJK 标点、弯引号/方括号/尖括号风格与破折号，统一到半角形态。
        return t.replace('。', '.').replace('、', ',').replace('；', ';')
                .replace('“', '"').replace('”', '"').replace('‘', '\'').replace('’', '\'')
                .replace('「', '"').replace('」', '"').replace('『', '"').replace('』', '"')
                .replace('《', '<').replace('》', '>').replace('〈', '<').replace('〉', '>')
                .replace('«', '<').replace('»', '>').replace('‹', '<').replace('›', '>')
                .replace('【', '[').replace('】', ']')
                .replace('–', '-').replace('—', '-').replace('−', '-');
    }

    /**
     * 由 NLS 原文编译<b>定位用</b> {@link Pattern}（未加 {@code ^$} 锚点，锚定交给
     * {@code RoleLocatorFactory.resolvePattern}）：先 {@link #normalizeText(String)} 归一，
     * 再把符号位置展开为「全角/半角/不同书写风格」等价组、空白展开为 {@code \s+}，其余字符转义。
     *
     * <p>等价组两侧允许空白（{@code \s*}）：Playwright 比对的是<b>未归一</b>的可访问名，
     * DOM 分节点拼接会带上空格（{@code "「更多」 › 「設定」"}），而归一刻意把符号两侧的空白去掉，
     * 故正则需要把它们再放回来，才能与断言侧「能定位到 ⇔ 能断言过」保持一致。
     *
     * <p>定位走的是 Playwright 的 {@code setName(Pattern)} / {@code getByText(Pattern)}，
     * 只能给正则、给不了 Hamcrest matcher，故与断言用 {@link #matchesText(String)} 分开：
     * 两者共用同一份 {@link #normalizeText(String)} 归一。
     *
     * @param value NLS 原文（可为 null）
     * @return 对全/半角标点、符号书写风格与空白差异均容忍的 Pattern（未锚定）
     */
    public static Pattern textPattern(String value) {
        String normalized = normalizeText(value);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < normalized.length(); i++) {
            char c = normalized.charAt(i);
            if (Character.isWhitespace(c)) {
                sb.append("\\s+");
                continue;
            }
            String variants = equivalentForms(c);
            if (variants == null) {
                sb.append(escapeRegexLiteral(String.valueOf(c)));
                continue;
            }
            sb.append("\\s*(?:");
            for (int j = 0; j < variants.length(); j++) {
                if (j > 0) {
                    sb.append('|');
                }
                sb.append(escapeRegexLiteral(String.valueOf(variants.charAt(j))));
            }
            sb.append(")\\s*");
        }
        return Pattern.compile(sb.toString());
    }

    /**
     * 归一后的半角符号 → 等价的全部书写形态（含自身），供 {@link #textPattern(String)} 展开。
     * 覆盖标点全/半角、引号与括号风格（{@code 「」『』} ↔ {@code ""}、{@code 《》«»} ↔ {@code <>}、
     * {@code 【】} ↔ {@code []}）、破折号 ↔ 连字符，以及路径/层级分隔符 {@code / \ |} 的全角形态
     * （{@code ／ ＼ ｜}，面包屑 {@code "設定／密碼"} 这类写法）；非符号返回 {@code null}。
     */
    private static String equivalentForms(char c) {
        switch (c) {
            case ',':   return ",，、";
            case '.':   return ".。";
            case ':':   return ":：";
            case ';':   return ";；";
            case '!':   return "!！";
            case '?':   return "?？";
            case '(':   return "(（";
            case ')':   return ")）";
            case '"':   return "\"“”「」『』";
            case '\'':  return "'‘’";
            case '<':   return "<《〈«‹";
            case '>':   return ">》〉»›";
            case '[':   return "[【";
            case ']':   return "]】";
            case '-':   return "-–—−";
            case '%':   return "%％";
            case '/':   return "/／";
            case '\\':  return "\\＼";
            case '|':   return "|｜";
            default:    return null;
        }
    }

    /**
     * 断言「页面文本 == 期望文本」：
     * <pre>{@code
     * assertThat(page.title.getText(), matchesText(NLS.getTextByKey("title_username_page")));
     * }</pre>
     *
     * <p>比较前两侧都经 {@link #normalizeText(String)}：忽略标点全/半角、空白差异；并额外容忍
     * <b>元素内隐藏说明文本</b>（{@code accessHidden} / {@code visHidden*} 这类给读屏器的补充说明，
     * 视觉隐藏但仍在渲染树与 AX 树里）——浏览器 {@code getText()} 会把它以空白拼在可见文本旁边，例如
     * {@code "Privacy and Security Privacy and Security. This link will open in a new window."}。
     * 断言按「可见文本」语义判定：期望文本以空白为界出现在实际文本的<b>首部或尾部</b>即视为一致
     * （见 {@link #isVisibleTextOf(String, String)}）。</p>
     *
     * @param expected 期望文本（通常来自 {@code NLS.getTextByKey(key)}）
     * @return Hamcrest matcher；失败信息给出页面原文与归一后的实际值
     */
    public static Matcher<String> matchesText(String expected) {
        String want = normalizeText(expected);
        return new BaseMatcher<String>() {
            @Override
            public boolean matches(Object item) {
                return isVisibleTextOf(normalizeText(item == null ? null : String.valueOf(item)), want);
            }

            @Override
            public void describeTo(Description description) {
                description.appendText("text equal to ").appendValue(want)
                        .appendText(" (normalized; ignores punctuation, whitespace and hidden a11y text"
                                + " before or after the visible part)");
            }

            @Override
            public void describeMismatch(Object item, Description description) {
                describeActual(item, description);
            }
        };
    }

    /**
     * 「{@code want} 就是 {@code got} 的可见文本」判据：整串相等，或隐藏说明文本只挂在首部/尾部。
     *
     * <p>读屏器补充说明在元素内的位置由业务 DOM 决定，两种都真实存在：
     * <ul>
     *   <li>尾部：{@code "Privacy and Security Privacy and Security. This link will open in a new window."}；</li>
     *   <li>首部：{@code "This link will open in a new window. Privacy and Security"}
     *       （{@code <span class="sr-only">} 写在可见文本之前）。</li>
     * </ul>
     * 故 {@code want} 前面或后面以空白为界即视为一致。但<b>不接受</b>夹在中间
     * （{@code "This link Privacy and Security opens in a new window"}）——那是「期望文本只是实际文本的一段」，
     * 属 {@link #containsText(String)} 的模糊语义，按相等判定会放过真实的文案差异；首尾各挂一段说明的
     * 极少数形态同理，由 {@code containsText} 兜底。
     *
     * <p>两侧入参都已过 {@link #normalizeText(String)}：空白已折叠为单个半角空格，
     * 故判界用 {@code ' '} 即可。
     */
    private static boolean isVisibleTextOf(String got, String want) {
        if (got.equals(want)) {
            return true;
        }
        if (want.isEmpty() || got.length() <= want.length()) {
            return false;
        }
        // 尾部隐藏说明：可见文本 + 空白 + a11y 说明
        if (got.startsWith(want) && got.charAt(want.length()) == ' ') {
            return true;
        }
        // 首部隐藏说明：a11y 说明 + 空白 + 可见文本
        int start = got.length() - want.length();
        return got.endsWith(want) && got.charAt(start - 1) == ' ';
    }

    /**
     * 断言「页面文本包含期望文本」：用于页面会追加动态前后缀的场景（如 {@code "Continue (3)"}）。
     * 两侧同样经 {@link #normalizeText(String)} 归一，因此标点全/半角、空白、以及隐藏说明文本
     * 拼在前后都不会影响判定。
     *
     * <pre>{@code
     * assertThat(page.greeting.getText(), containsText(NLS.getTextByKey("welcome")));
     * }</pre>
     */
    public static Matcher<String> containsText(String expected) {
        String want = normalizeText(expected);
        return new BaseMatcher<String>() {
            @Override
            public boolean matches(Object item) {
                String got = normalizeText(item == null ? null : String.valueOf(item));
                return want.isEmpty() || got.contains(want);
            }

            @Override
            public void describeTo(Description description) {
                description.appendText("text containing ").appendValue(want)
                        .appendText(" (normalized; ignores punctuation and whitespace)");
            }

            @Override
            public void describeMismatch(Object item, Description description) {
                describeActual(item, description);
            }
        };
    }

    /**
     * 失败信息：先给页面原文，再给归一值（两者相同则不重复）。
     *
     * <p>原文是排查「为什么没匹配上」的一手证据——多出来的空格、零宽字符、被 {@code getText()} 拼上的
     * 隐藏说明文本，只有在原文里才看得见；只给归一值会把差异抹平，误判成「看起来一样却不相等」。
     */
    private static void describeActual(Object item, Description description) {
        String raw = item == null ? null : String.valueOf(item);
        String normalized = normalizeText(raw);
        description.appendText("was ").appendValue(raw);
        if (raw != null && !normalized.equals(raw)) {
            description.appendText(" (normalized: ").appendValue(normalized).appendText(")");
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
