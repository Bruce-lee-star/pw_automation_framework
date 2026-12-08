package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp;

import com.fasterxml.jackson.core.type.TypeReference;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.nls.JsonNlsCatalog;
import com.hsbc.cmb.hk.dbb.automation.framework.common.utils.JsonUtils;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * MCP 面向模型/客户端的文案来源（NLS）。
 *
 * <p><b>为什么不是 {@code NLSUtils}</b>：它在 {@code pw-web-ui}，而 web 依赖本模块，反向引用会成环；
 * 这里复用 core 的 {@link JsonNlsCatalog}（同一份 {@code {lang: {key: value}}} 结构、同一套
 * {@code visibleText} 语义），语言在实例上固定，不依赖 {@code LanguageState} 的线程级状态——
 * MCP 工具跑在 worker 线程，主线程设过的语言在那里读不到。</p>
 *
 * <p><b>文件解析顺序</b>（第一个命中的生效）：</p>
 * <ol>
 *   <li>{@code -Dpw.mcp.nls.file=<绝对路径>}——显式指定；给了但不存在就直接失败，不退回默认；</li>
 *   <li>{@code -Dpw.mcp.nls.dir=<目录>} + {@code -Dpw.mcp.nls.name=<文件名>}——目录加文件名定位到唯一文件；
 *       业务仓的文件名不固定（{@code NLS_xxx.json}、{@code reset.json} 都有），所以不设默认名，
 *       只给目录会直接报错并列出该目录里可选的 {@code *.json}；目录给的若是文件本身也直接采用；</li>
 *   <li>只给 {@code -Dpw.mcp.nls.name}——按 {@code <工程根>/src/test/resources/nls} 与
 *       {@code <工程根>/requirements/nls} 找同名文件；</li>
 *   <li>{@code <工程根>/src/test/resources/nls/mcp.nls.json}——业务仓的常规位置（用例跑在哪，文案就在哪）；</li>
 *   <li>{@code <工程根>/requirements/nls/mcp.nls.json}——文案随需求树走的放法；</li>
 *   <li>classpath {@code mcp/mcp.nls.json}——随包默认，保证零配置可启动。</li>
 * </ol>
 * <p>工程根取 {@code -Dpw.root}（与治理文件同一口径），未设置时取进程工作目录。</p>
 *
 * <p><b>语言解析顺序</b>：{@code -Dpw.mcp.nls.locale} → 系统 {@link Locale#getDefault()} 逐级回退
 * （{@code zh-HK} → {@code zh} 前缀）→ 文件里第一个语言键 → 都没有则失败。缺 key、非语言顶层键、
 * 大小写重复键都在加载期报错：给模型发 {@code !key!} 或半截文案，比启动失败更难排查。</p>
 */
public final class McpNls {

    /** 显式指定 NLS 文件（绝对路径或 classpath 相对路径）。 */
    public static final String FILE_PROPERTY = "pw.mcp.nls.file";
    /** 显式指定语言（缺省按系统 Locale 识别）。 */
    public static final String LOCALE_PROPERTY = "pw.mcp.nls.locale";
    /** 显式指定 NLS 目录（取其中 {@code mcp.nls.json}），用于业务仓的 {@code .../nls} 目录。 */
    public static final String DIR_PROPERTY = "pw.mcp.nls.dir";
    /** 目录里的文件名（默认 {@code mcp.nls.json}）：目录 + 文件名才能定位到唯一文件。 */
    public static final String NAME_PROPERTY = "pw.mcp.nls.name";

    private static final String DEFAULT_RESOURCE = "mcp/mcp.nls.json";
    private static final String FILE_NAME = "mcp.nls.json";
    private static final TypeReference<Map<String, Map<String, String>>> TABLE_TYPE =
            new TypeReference<Map<String, Map<String, String>>>() {};
    /** 语言标签：ISO 语言 + 可选地区/文字子标签，避免把 {@code log} 这类数据键当语言。 */
    private static final java.util.regex.Pattern LANGUAGE_TAG =
            java.util.regex.Pattern.compile("[a-z]{2,3}(?:[-_][A-Za-z]{2,4})?");
    private static final java.util.regex.Pattern PLACEHOLDER =
            java.util.regex.Pattern.compile("\\{([A-Za-z][A-Za-z0-9_]*)}");

    private static volatile State state;

    private McpNls() {
    }

    /** 一次加载的结果：语言、来源、文件、键表。 */
    private record State(String language, String source, String file, JsonNlsCatalog catalog,
                         List<String> available) {
    }

    /**
     * 取文案。
     *
     * @param key NLS 键，如 {@code mcp.tool.snapshot.desc}
     * @return 当前语言下的文案；缺 key 抛异常（由 catalog 给出明确文件与语言）
     */
    public static String t(String key) {
        String template = raw(key);
        requireNoPlaceholder(key, template);
        return template;
    }

    /**
     * 取带占位符的文案：{@code {max}} / {@code {default}} 这类由代码注入的值。
     *
     * <p>占位符不用 {@link java.text.MessageFormat}：后者的单引号是转义符，英文 {@code don't}
     * 会吞掉后续字符，而文案里出现撇号是常态。</p>
     *
     * @param key  NLS 键
     * @param vars 占位符名 → 值；未给出的占位符保留原样并报错，避免把半截模板发给模型
     */
    public static String t(String key, Map<String, String> vars) {
        String template = raw(key);
        if (vars == null || vars.isEmpty()) {
            requireNoPlaceholder(key, template);
            return template;
        }
        java.util.regex.Matcher m = PLACEHOLDER.matcher(template);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            String name = m.group(1);
            String value = vars.get(name);
            if (value == null) {
                throw new IllegalStateException("[mcp][nls] key '" + key + "' needs value for {" + name
                        + "}; provided=" + vars.keySet());
            }
            m.appendReplacement(out, java.util.regex.Matcher.quoteReplacement(value));
        }
        m.appendTail(out);
        requireNoPlaceholder(key, out.toString());
        return out.toString();
    }

    /** 未渲染的原文；缺 key 由 catalog 抛出（含文件与语言），这里不再兜。 */
    private static String raw(String key) {
        return current().catalog().value(key);
    }

    /** 当前生效语言（如 {@code zh-CN}）。 */
    public static String language() {
        return current().language();
    }

    /** 语言来自哪里：{@code property} / {@code locale} / {@code first-key}，供 doctor 与排查用。 */
    public static String source() {
        return current().source();
    }

    /** 实际生效的文件（绝对路径或 classpath 资源名），排查"改的不是生效的那份"时看它。 */
    public static String file() {
        return current().file();
    }

    /** 当前文件里声明的全部语言（声明顺序）。 */
    public static List<String> availableLanguages() {
        return current().available();
    }

    /** 是否含该键（启动期校验用）。 */
    public static boolean hasKey(String key) {
        return current().catalog().hasKey(key);
    }

    /**
     * 测试入口：按显式文件与语言重建状态。
     *
     * @param file  NLS 文件路径（classpath 或文件系统）；{@code null} 表示用 {@link #FILE_PROPERTY} / 默认资源
     * @param locale 语言；{@code null} 表示按 {@link #LOCALE_PROPERTY} / 系统 Locale 识别
     */
    public static synchronized void configure(String file, String locale) {
        state = load(file, locale);
    }

    /** 测试入口：丢弃已加载状态，下次按当前系统属性重新解析。 */
    public static synchronized void reset() {
        state = null;
    }

    private static State current() {
        State current = state;
        if (current != null) {
            return current;
        }
        synchronized (McpNls.class) {
            if (state == null) {
                state = load(System.getProperty(FILE_PROPERTY), System.getProperty(LOCALE_PROPERTY));
            }
            return state;
        }
    }

    private static State load(String file, String locale) {
        String path = resolveFile(file);
        String json = read(path);
        Map<String, Map<String, String>> tables = JsonUtils.fromJson(json, TABLE_TYPE);
        if (tables == null || tables.isEmpty()) {
            throw new IllegalStateException("[mcp][nls] no language tables in " + path);
        }
        List<String> available = new ArrayList<>();
        for (Map.Entry<String, Map<String, String>> languageTable : tables.entrySet()) {
            String tag = languageTable.getKey();
            if (!LANGUAGE_TAG.matcher(tag).matches() || !isKnownLanguage(tag)) {
                throw new IllegalStateException("[mcp][nls] top-level key '" + tag + "' in " + path
                        + " is not a language tag; only language tables are allowed"
                        + " (available=" + tables.keySet() + ")");
            }
            requireNoCaseCollision(path, languageTable.getValue(), tag);
            available.add(tag);
        }
        Resolved resolved = resolveLanguage(locale, available);
        JsonNlsCatalog catalog = JsonNlsCatalog.ofLanguage(resolved.language(), path);
        return new State(resolved.language(), resolved.source(), path, catalog,
                List.copyOf(available));
    }

    /**
     * 文件解析：显式指定优先，其次业务仓，最后随包默认。
     *
     * <p>业务仓才是用例的真源：case 在业务仓跑、NLS 在业务仓维护，桥不应该拿框架自带的一份去顶替它。
     * 但桥跑在框架自己的 classpath 上，看不见业务仓的 {@code src/test/resources}，只能按工程根找；
     * 工程根取 {@code -Dpw.root}（与治理文件同一口径），未设置时取进程工作目录。</p>
     *
     * @param explicit 显式路径（{@code -Dpw.mcp.nls.file} 或测试传入）；非空且不存在时直接失败，
     *                 不静默退回默认——那会把"我改的是这份"变成"生效的是另一份"
     */
    private static String resolveFile(String explicit) {
        if (explicit != null && !explicit.isBlank()) {
            String path = absolute(explicit.trim());
            if (exists(path)) {
                return path;
            }
            throw new IllegalStateException("[mcp][nls] file not found (classpath or filesystem): " + path);
        }
        String name = System.getProperty(NAME_PROPERTY);
        name = name == null || name.isBlank() ? null : name.trim();
        String dir = System.getProperty(DIR_PROPERTY);
        if (dir != null && !dir.isBlank()) {
            String trimmed = absolute(dir.trim());
            Path asPath = Path.of(trimmed);
            if (!Files.isDirectory(asPath)) {
                //  给的是文件本身：直接采用，文件名由调用方负责。
                if (exists(trimmed)) {
                    return trimmed;
                }
                throw new IllegalStateException("[mcp][nls] file not found: " + trimmed);
            }
            //  目录 + 文件名才是唯一文件。业务仓的文件名各不相同（NLS_xxx.json / reset.json 都有），
            //  所以这里不猜默认名：没给 name 就报错，并列出目录里有哪些 *.json 可选。
            if (name == null) {
                throw new IllegalStateException("[mcp][nls] " + DIR_PROPERTY + " points at a directory; "
                        + "also set -D" + NAME_PROPERTY + "=<file name> to pick one of "
                        + jsonFiles(asPath));
            }
            String path = asPath.resolve(name).toString();
            if (exists(path)) {
                return path;
            }
            throw new IllegalStateException("[mcp][nls] " + DIR_PROPERTY + "=" + dir + " has no " + name
                    + "; available=" + jsonFiles(asPath));
        }
        //  只给了文件名：按业务仓的两个常规目录找（工程根取 -Dpw.root，缺省工作目录）。
        String root = System.getProperty("pw.root");
        Path projectRoot = Path.of(root == null || root.isBlank() ? "." : root.trim()).toAbsolutePath();
        if (name != null) {
            for (Path base : List.of(projectRoot.resolve("src/test/resources/nls"),
                    projectRoot.resolve("requirements/nls"))) {
                Path candidate = base.resolve(name);
                if (Files.isRegularFile(candidate)) {
                    return candidate.toString();
                }
            }
        }
        for (Path base : List.of(projectRoot.resolve("src/test/resources/nls"),
                projectRoot.resolve("requirements/nls"))) {
            Path candidate = base.resolve(FILE_NAME);
            if (Files.isRegularFile(candidate)) {
                return candidate.toString();
            }
        }
        return DEFAULT_RESOURCE;
    }

    /** 目录里的候选文案文件，只用于报错时告诉运维"能选哪些"。 */
    private static List<String> jsonFiles(Path dir) {
        try (java.util.stream.Stream<Path> files = Files.list(dir)) {
            return files.filter(Files::isRegularFile)
                    .map(file -> file.getFileName().toString())
                    .filter(file -> file.toLowerCase(Locale.ROOT).endsWith(".json"))
                    .sorted()
                    .toList();
        } catch (Exception e) {
            return List.of();
        }
    }

    /** 相对路径按工程根（{@code -Dpw.root}，缺省为工作目录）解析，避免"按 IDE 的 cwd 猜"。 */
    private static String absolute(String path) {
        Path asPath = Path.of(path);
        if (asPath.isAbsolute()) {
            return asPath.toString();
        }
        String root = System.getProperty("pw.root");
        return Path.of(root == null || root.isBlank() ? "." : root.trim())
                .toAbsolutePath().resolve(asPath).normalize().toString();
    }

    private static boolean exists(String path) {
        try (InputStream in = Thread.currentThread().getContextClassLoader().getResourceAsStream(path)) {
            if (in != null) {
                return true;
            }
        } catch (IOException | RuntimeException resourceProbeFailure) {
            //  落到文件系统判断；异常内容可能带路径，不写进日志。
            return Files.isRegularFile(Path.of(path));
        }
        return Files.isRegularFile(Path.of(path));
    }

    /** {@code log} 这类三字母数据键也能匹配正则，再用 ISO 语言表拦一道。 */
    private static boolean isKnownLanguage(String tag) {
        String primary = tag.split("[-_]")[0].toLowerCase(Locale.ROOT);
        Set<String> known = new LinkedHashSet<>();
        for (String code : Locale.getISOLanguages()) {
            known.add(code);
        }
        return known.contains(primary);
    }

    /**
     * 仅大小写不同的键必须拒绝：JSON 解析区分大小写，但任何按不区分大小写查表的代码会静默取错值
     * （业务仓 {@code reset.json} 里就有 {@code AnyOf2NotSame} / {@code ANYOF2NOTSAME} 这种真实例子）。
     */
    private static void requireNoCaseCollision(String path, Map<String, String> table, String lang) {
        Map<String, String> seen = new LinkedHashMap<>();
        for (String key : table.keySet()) {
            String lower = key.toLowerCase(Locale.ROOT);
            String previous = seen.put(lower, key);
            if (previous != null) {
                throw new IllegalStateException("[mcp][nls] keys '" + previous + "' and '" + key
                        + "' in " + path + " differ only by case (lang=" + lang + ")");
            }
        }
    }

    private record Resolved(String language, String source) {
    }

    /** 四级解析：显式属性 → 系统 Locale 精确 → 系统 Locale 同语言 → 文件第一个语言。 */
    private static Resolved resolveLanguage(String requested, List<String> available) {
        if (requested != null && !requested.isBlank()) {
            String wanted = normalize(requested);
            if (available.contains(wanted)) {
                return new Resolved(wanted, "property");
            }
            throw new IllegalStateException("[mcp][nls] " + LOCALE_PROPERTY + "=" + requested
                    + " is not declared in the bundle; available=" + available);
        }
        Locale system = Locale.getDefault();
        String exact = system.getLanguage() + "-" + system.getCountry();
        if (system.getCountry() != null && !system.getCountry().isEmpty() && available.contains(exact)) {
            return new Resolved(exact, "locale");
        }
        String prefix = system.getLanguage().toLowerCase(Locale.ROOT) + "-";
        for (String tag : available) {
            if (tag.toLowerCase(Locale.ROOT).startsWith(prefix)) {
                return new Resolved(tag, "locale");
            }
        }
        return new Resolved(available.get(0), "first-key");
    }

    /** 把 {@code en_US} / {@code EN-us} 归一为 {@code en-US}，与文件里的标签形态对齐。 */
    private static String normalize(String tag) {
        String[] parts = tag.trim().replace('_', '-').split("-");
        StringBuilder out = new StringBuilder(parts[0].toLowerCase(Locale.ROOT));
        for (int i = 1; i < parts.length; i++) {
            out.append('-').append(parts[i].toUpperCase(Locale.ROOT));
        }
        return out.toString();
    }

    private static void requireNoPlaceholder(String key, String text) {
        java.util.regex.Matcher m = PLACEHOLDER.matcher(text);
        if (m.find()) {
            throw new IllegalStateException("[mcp][nls] key '" + key + "' still has placeholder {"
                    + m.group(1) + "} after rendering: " + text);
        }
    }

    /** classpath 优先，其次文件系统（与 {@code JsonNlsCatalog} / {@code NLSUtils} 同一口径）。 */
    private static String read(String path) {
        try (InputStream in = Thread.currentThread().getContextClassLoader().getResourceAsStream(path)) {
            if (in != null) {
                return new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
        } catch (Exception e) {
            throw new IllegalStateException("[mcp][nls] classpath read failed: " + path, e);
        }
        Path file = Paths.get(path);
        if (Files.exists(file)) {
            try {
                return Files.readString(file, StandardCharsets.UTF_8);
            } catch (Exception e) {
                throw new IllegalStateException("[mcp][nls] read failed: " + path, e);
            }
        }
        throw new IllegalStateException("[mcp][nls] file not found (classpath or filesystem): " + path);
    }
}