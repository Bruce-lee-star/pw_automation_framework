package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.McpToolCatalog;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 暴露面策略：把"哪些能力允许出现在 {@code tools/list}"从注释变成可执行检查。
 *
 * <p><b>为什么要这项检查：</b>工具面一旦扩张，风险不在单个工具写得好不好，而在"没人发现它被加进来了"。
 * 以前这条边界只写在 {@code McpToolCatalog} 的类注释里（{@code impact} 不暴露、不传路径类参数、
 * 页面工具永不单独注册），注释不会失败，所以新加一个工具就能悄悄穿过门禁。这里把它落成三组断言：
 * 禁止面（人工执行链与源码面）、参数面（文件系统形状的参数名）、身份面（不可信输入只能走固定入口），
 * 外加"未分类新工具"告警。</p>
 *
 * <p><b>内置基线 + 外部覆盖：</b>默认规则编译进 jar，任何人装完即生效；外部覆盖文件只能
 * <b>加严或扩展</b>，不能放宽安全底线——{@link #FORBIDDEN_TOOLS} 永远生效，{@code extraTools}
 * 只能为"确实是稳定、只读或已治理"的新工具开白，不能把 {@code impact} 洗白。</p>
 *
 * <p><b>覆盖文件位置：</b>优先 {@code -Dpw.mcp.exposure.file} / {@code PW_MCP_EXPOSURE_FILE}，
 * 否则读状态目录下的 {@code exposure.json}（有就合并，没有就用内置基线）。文件里出现未知键直接报错，
 * 避免"写错一个字母就静默失效"。</p>
 */
public final class McpExposurePolicy {

    /** 覆盖文件的显式路径：属性优先于环境变量。 */
    public static final String FILE_PROPERTY = "pw.mcp.exposure.file";
    public static final String FILE_ENV = "PW_MCP_EXPOSURE_FILE";

    /** 状态目录下的约定文件名，与 config.json / mcp.json 同级，用户不需要记路径。 */
    public static final String FILE_NAME = "exposure.json";

    /** 覆盖文件当前版本；升级语义时递增，旧版本按原语义读。 */
    public static final int SCHEMA_VERSION = 1;

    /**
     * 绝不允许出现在 {@code tools/list} 里的名字：{@code impact} 会把源码片段与任意绝对路径交给
     * 第三方模型，其余名字属于人工执行链（approve/gen/run/flow/cases/init/setup/doctor/version）。
     * 让模型能自己批自己、自己改安装态，治理就只剩一层说明文字。
     *
     * <p>匹配按<b>首词</b>而不是整体相等：整体相等只能挡住"原样照抄"的名字，加一个
     * {@code impact_v2}、{@code gen_cases}、{@code run_flow} 就既不在禁止面里，也只换来一条
     * 可被忽略的 WARN。禁止面的全部意义恰恰是"没人发现它被加进来"，所以必须按词根挡。</p>
     */
    static final Set<String> FORBIDDEN_TOOLS = Set.of(
            "impact", "approve", "gen", "run", "flow", "cases", "init", "setup", "doctor", "version");

    /**
     * 逐条评审过、确认安全的例外：首词命中禁止面但语义无害的名字。
     * {@code run_plan} 是"按已审计划逐步执行页面动作"，与 CLI 的 {@code run}（跑任意外部命令）无关。
     */
    static final Set<String> FORBIDDEN_ALLOWLIST = Set.of("run_plan");

    /** 页面自述的工具名属于不可信输入，只允许经由这两个固定身份访问。 */
    static final Set<String> UNTRUSTED_TOOLS = Set.of("list_webmcp_tools", "call_webmcp_tool");

    /**
     * 入参名分词后命中这些词根即视为把文件系统面暴露给了模型。
     *
     * <p>刻意只留 {@code path/file/dir/folder} 四个根：{@code sources}、{@code features} 这类词
     * 会把合法参数 {@code feature}、{@code source} 判成"文件系统面"，而带文件的复合名
     * （{@code sourceFiles}、{@code featureFiles}）本来就由 {@code file} 词根挡住。</p>
     */
    static final List<String> PATH_LIKE = List.of(
            "path", "file", "dir", "folder");

    /** 嵌套 schema 的展开深度上限：挡住恶意/畸形的自引用结构。 */
    private static final int MAX_SCHEMA_DEPTH = 8;

    private static final Set<String> ALLOWED_KEYS = Set.of(
            "schema", "extraTools", "denyTools", "denyParams", "expectTools");

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private McpExposurePolicy() {
    }

    /**
     * 生效策略：内置规则 + 覆盖文件的增量。
     *
     * @param extraTools  允许超出内置基线的新工具名（必须已评审）
     * @param denyTools   追加禁止的工具名（加严）
     * @param denyParams  追加禁止的参数名片段（加严）
     * @param expectTools 必须存在的工具名（回归保护：工具被误删会立即报错）
     * @param source      覆盖文件路径；{@code null} 表示只用内置基线
     */
    public record Policy(Set<String> extraTools, Set<String> denyTools, Set<String> denyParams,
                         Set<String> expectTools, Path source) {

        public Policy {
            extraTools = extraTools == null ? Set.of() : Set.copyOf(extraTools);
            denyTools = denyTools == null ? Set.of() : Set.copyOf(denyTools);
            denyParams = denyParams == null ? Set.of() : Set.copyOf(denyParams);
            expectTools = expectTools == null ? Set.of() : Set.copyOf(expectTools);
        }

        /** 是否来自外部文件（用于诊断里说明"基线从哪来"）。 */
        public boolean external() {
            return source != null;
        }

        /** 诊断里的一行摘要：一眼看出有没有外部覆盖、覆盖了几条。 */
        public String describe() {
            if (!external()) {
                return "built-in baseline";
            }
            List<String> parts = new ArrayList<>();
            if (!extraTools.isEmpty()) {
                parts.add(extraTools.size() + " extra");
            }
            if (!denyTools.isEmpty()) {
                parts.add(denyTools.size() + " denied");
            }
            if (!denyParams.isEmpty()) {
                parts.add(denyParams.size() + " denied params");
            }
            if (!expectTools.isEmpty()) {
                parts.add(expectTools.size() + " expected");
            }
            return "built-in baseline + " + (parts.isEmpty() ? "empty override" : String.join(", ", parts))
                    + " from " + source;
        }
    }

    /** 单条结论；只承载"级别 + 说明"，由 doctor 决定怎么打印。 */
    public record Finding(McpDoctor.Level level, String message) {
    }

    /**
     * 工具面体检结果：按风险分三组，便于"看一眼就知道模型能干什么"。
     */
    public record Report(List<String> readOnly, List<String> write, List<String> untrusted,
                         List<Finding> findings) {

        public Report {
            readOnly = readOnly == null ? List.of() : List.copyOf(readOnly);
            write = write == null ? List.of() : List.copyOf(write);
            untrusted = untrusted == null ? List.of() : List.copyOf(untrusted);
            findings = findings == null ? List.of() : List.copyOf(findings);
        }

        public boolean hasError() {
            return findings.stream().anyMatch(finding -> finding.level() == McpDoctor.Level.ERROR);
        }

        /** 本次体检的最坏级别：让摘要行与随后的明细不会互相打脸。 */
        public McpDoctor.Level highest() {
            if (hasError()) {
                return McpDoctor.Level.ERROR;
            }
            return findings.stream().anyMatch(finding -> finding.level() == McpDoctor.Level.WARN)
                    ? McpDoctor.Level.WARN
                    : McpDoctor.Level.OK;
        }

        /** 一行摘要：组内数量 + 策略来源，随后逐条打印 findings。 */
        public String summary(Policy policy) {
            return readOnly.size() + " read-only, " + write.size() + " write, "
                    + untrusted.size() + " untrusted; " + policy.describe();
        }
    }

    /** 只含内置基线的策略：覆盖文件不存在时的默认值。 */
    public static Policy builtIn() {
        return new Policy(Set.of(), Set.of(), Set.of(), Set.of(), null);
    }

    /**
     * 载入生效策略。
     *
     * @param stateRoot 状态目录（{@code ~/.pw/projects/<repo>-<hash>}）；
     *                  为 {@code null} 时不探测默认文件
     */
    public static Policy load(Path stateRoot) throws IOException {
        String raw = firstNonBlank(System.getProperty(FILE_PROPERTY), System.getenv(FILE_ENV));
        if (raw != null) {
            Path explicit = Path.of(raw).toAbsolutePath().normalize();
            if (!Files.isRegularFile(explicit)) {
                throw new IOException("exposure policy file not found: " + explicit);
            }
            return parse(explicit);
        }
        if (stateRoot == null) {
            return builtIn();
        }
        Path implicit = stateRoot.resolve(FILE_NAME);
        return Files.isRegularFile(implicit) ? parse(implicit) : builtIn();
    }

    /** 解析覆盖文件；未知键与非法名字一律失败，不静默忽略。 */
    public static Policy parse(Path file) throws IOException {
        JsonNode root;
        try {
            root = MAPPER.readTree(Files.readString(file, StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new IOException("cannot read exposure policy " + file + ": " + e.getMessage(), e);
        }
        if (root == null || !root.isObject()) {
            throw new IOException("exposure policy must be a JSON object: " + file);
        }
        for (String key : iterable(root.fieldNames())) {
            if (!ALLOWED_KEYS.contains(key)) {
                throw new IOException("unknown key '" + key + "' in " + file
                        + "; allowed: " + ALLOWED_KEYS);
            }
        }
        JsonNode schemaNode = root.get("schema");
        //  缺省仍按当前版本兼容旧文件；一旦显式给出就必须经 McpJsonInts 无损解析为当前版本。
        if (schemaNode != null && !Integer.valueOf(SCHEMA_VERSION).equals(McpJsonInts.of(schemaNode))) {
            throw new IOException("unsupported exposure policy schema " + schemaNode.asText()
                    + " in " + file + "; this build understands " + SCHEMA_VERSION);
        }
        return new Policy(
                names(root, "extraTools", file),
                names(root, "denyTools", file),
                names(root, "denyParams", file),
                names(root, "expectTools", file),
                file.toAbsolutePath().normalize());
    }

    /**
     * 对真实 {@code tools/list} 做体检。
     *
     * @param tools {@code tools/list} 的 {@code result.tools} 数组
     */
    public static Report evaluate(JsonNode tools, Policy policy) {
        Policy effective = policy == null ? builtIn() : policy;
        List<String> readOnly = new ArrayList<>();
        List<String> write = new ArrayList<>();
        List<String> untrusted = new ArrayList<>();
        List<Finding> findings = new ArrayList<>();
        Set<String> present = new LinkedHashSet<>();

        if (tools == null || !tools.isArray()) {
            findings.add(new Finding(McpDoctor.Level.ERROR, "tools/list is not an array"));
            return new Report(readOnly, write, untrusted, findings);
        }
        if (tools.isEmpty()) {
            //  空目录不是"最小暴露"，是装配坏了：连 prompt/check 都没有，客户端会以为服务没起来。
            findings.add(new Finding(McpDoctor.Level.ERROR,
                    "tools/list is empty: the server exposes no tool at all (broken assembly?)"));
            return new Report(readOnly, write, untrusted, findings);
        }

        for (JsonNode tool : tools) {
            String name = tool.path("name").asText("");
            if (name.isBlank()) {
                findings.add(new Finding(McpDoctor.Level.ERROR, "a tool without a name is exposed"));
                continue;
            }
            present.add(name);
            boolean readOnlyHint = tool.path("annotations").path("readOnlyHint").asBoolean(false);

            String forbidden = forbiddenHit(name);
            if (forbidden != null) {
                findings.add(new Finding(McpDoctor.Level.ERROR,
                        "forbidden tool is exposed: " + name + " (matches '" + forbidden + "';"
                                + " manual-execution chain or source-code surface must stay local)"));
            } else if (effective.denyTools().contains(name)) {
                findings.add(new Finding(McpDoctor.Level.ERROR,
                        "tool denied by the exposure policy: " + name));
            }

            if (UNTRUSTED_TOOLS.contains(name)) {
                untrusted.add(name);
            } else if (readOnlyHint) {
                readOnly.add(name);
            } else {
                write.add(name);
            }

            if (!McpToolCatalog.isExposed(name) && !effective.extraTools().contains(name)) {
                findings.add(new Finding(McpDoctor.Level.WARN,
                        "tool is not in the built-in baseline: " + name
                                + " (review it, then list it in exposure.json extraTools)"));
            }

            for (String parameter : parameters(tool)) {
                String denied = matchDenied(parameter, effective.denyParams());
                if (denied != null) {
                    findings.add(new Finding(McpDoctor.Level.ERROR,
                            "tool " + name + " exposes a filesystem-shaped parameter '" + parameter
                                    + "' (matches '" + denied + "')"));
                }
            }
        }

        for (String expected : effective.expectTools()) {
            if (!present.contains(expected)) {
                findings.add(new Finding(McpDoctor.Level.ERROR,
                        "expected tool is missing: " + expected + " (exposure regressed)"));
            }
        }
        return new Report(readOnly, write, untrusted, findings);
    }

    /** 工具的入参名集合：递归展开嵌套对象、数组元素与 $defs，键名用点路径表示。 */
    private static Set<String> parameters(JsonNode tool) {
        Set<String> names = new LinkedHashSet<>();
        collectParameters(tool.path("inputSchema"), "", names, 0);
        return names;
    }

    /**
     * 递归收集 schema 里的属性名。
     *
     * <p>只扫第一层 {@code properties} 是可以被一句话绕过的：把 {@code path} 包进
     * {@code {"config": {"type":"object","properties":{"path":...}}}}、放进数组 {@code items}
     * 或 {@code $defs} 里，门禁就看不见了——而"不暴露文件系统面"正是 doctor 判 ERROR 的依据。</p>
     */
    private static void collectParameters(JsonNode schema, String prefix, Set<String> names, int depth) {
        if (schema == null || !schema.isObject() || depth > MAX_SCHEMA_DEPTH) {
            return;
        }
        JsonNode properties = schema.path("properties");
        if (properties.isObject()) {
            properties.fields().forEachRemaining(entry -> {
                String name = prefix + entry.getKey();
                names.add(name);
                collectParameters(entry.getValue(), name + ".", names, depth + 1);
            });
        }
        collectParameters(schema.path("items"), prefix, names, depth + 1);
        for (String key : List.of("$defs", "definitions")) {
            JsonNode definitions = schema.path(key);
            if (definitions.isObject()) {
                definitions.fields().forEachRemaining(entry ->
                        collectParameters(entry.getValue(), prefix, names, depth + 1));
            }
        }
        JsonNode additional = schema.path("additionalProperties");
        if (additional.isObject()) {
            collectParameters(additional, prefix, names, depth + 1);
        }
        for (String key : List.of("anyOf", "oneOf", "allOf")) {
            JsonNode variants = schema.path(key);
            if (variants.isArray()) {
                variants.forEach(variant -> collectParameters(variant, prefix, names, depth + 1));
            }
        }
    }

    /** 首词命中禁止面即返回命中的词根；{@link #FORBIDDEN_ALLOWLIST} 里的名字永不放行给禁止面。 */
    private static String forbiddenHit(String name) {
        if (FORBIDDEN_ALLOWLIST.contains(name)) {
            return null;
        }
        List<String> parts = words(name);
        if (parts.isEmpty()) {
            return null;
        }
        String head = parts.get(0);
        for (String root : FORBIDDEN_TOOLS) {
            if (head.equals(root)) {
                return root;
            }
        }
        return null;
    }

    /**
     * 命中内置或外部的禁止词就返回命中的那个词。
     *
     * <p>先按 camelCase / snake_case 分词，再做词根匹配：{@code filePath}、{@code filename}、
     * {@code sourceFiles} 会命中 {@code file}，但 {@code profile} / {@code envProfile} 不会。
     * 旧实现直接 {@code contains("file")}，任何带 {@code profile} 的工具都会被误判 ERROR。</p>
     */
    private static String matchDenied(String parameter, Set<String> extra) {
        List<String> words = words(parameter);
        for (String token : PATH_LIKE) {
            if (matchesWords(words, token)) {
                return token;
            }
        }
        for (String token : extra) {
            if (matchesWords(words, token)) {
                return token;
            }
        }
        return null;
    }

    /** 把 camelCase / snake_case / kebab-case 参数名拆成小写词；连续大写保持在一个词里。 */
    private static List<String> words(String value) {
        List<String> result = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        String raw = value == null ? "" : value;
        for (int i = 0; i < raw.length(); i++) {
            char ch = raw.charAt(i);
            if (ch == '_' || ch == '-' || ch == '.') {
                flushWord(result, current);
                continue;
            }
            if (Character.isUpperCase(ch) && current.length() > 0
                    && !Character.isUpperCase(raw.charAt(i - 1))) {
                flushWord(result, current);
            }
            current.append(Character.toLowerCase(ch));
        }
        flushWord(result, current);
        return result;
    }

    private static void flushWord(List<String> result, StringBuilder current) {
        if (current.length() > 0) {
            result.add(current.toString());
            current.setLength(0);
        }
    }

    private static boolean matchesWords(List<String> words, String token) {
        List<String> tokenWords = words(lower(token));
        if (tokenWords.isEmpty()) {
            return false;
        }
        for (String word : words) {
            for (String tokenWord : tokenWords) {
                if (word.equals(tokenWord)
                        || word.startsWith(tokenWord)
                        //  反向前缀只服务于"短词根 vs 完整词"（dir → directory）；
                        //  放宽到"差一个字也算"会把 feature 判成 features（假阳性，见 PATH_LIKE 注释）。
                        || (word.length() >= 3 && tokenWord.length() - word.length() >= 2
                            && tokenWord.startsWith(word))) {
                    return true;
                }
            }
        }
        return false;
    }

    private static String lower(String value) {
        return value.toLowerCase(Locale.ROOT);
    }

    /** 读取字符串数组；非数组、非字符串、非法名字都直接失败。 */
    private static Set<String> names(JsonNode root, String field, Path file) throws IOException {
        JsonNode node = root.get(field);
        if (node == null) {
            return Set.of();
        }
        if (!node.isArray()) {
            throw new IOException("'" + field + "' must be an array of strings in " + file);
        }
        Set<String> values = new LinkedHashSet<>();
        for (JsonNode item : node) {
            String value = item.asText("");
            if (!value.matches("[a-z][a-z0-9_]*")) {
                throw new IOException("'" + field + "' contains an invalid name '" + value
                        + "' in " + file + "; use lower_snake_case");
            }
            values.add(value);
        }
        return values;
    }

    private static String firstNonBlank(String first, String second) {
        if (first != null && !first.isBlank()) {
            return first;
        }
        return second == null || second.isBlank() ? null : second;
    }

    /** 把 Jackson 的迭代器包成可 for-each 的视图，避免在 lambda 里抛出受检异常。 */
    private static Iterable<String> iterable(java.util.Iterator<String> iterator) {
        return () -> iterator;
    }
}