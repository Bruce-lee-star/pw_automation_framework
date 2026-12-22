package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 随分发包一起走的 MCP 能力 Skill。
 *
 * <h2>为什么这些内容不再是"文档"</h2>
 * <p>工具怎么用、RouteDSL 怎么配、采集怎么读——这些决策一旦只写在 HTML 或代码注释里，就有两个必然结局：
 * 模型读不到（不在它能读的位置），或读到了过期版本（改了代码没改文档）。做成 Skill 并随包分发，
 * 就是为了让"能力边界"和"能力本身"同版本、同一次安装。</p>
 *
 * <h2>为什么校验放在这里而不是写进文档约定</h2>
 * <p>Skill 坏了不会报错，只会静默失效：frontmatter 少一个字段，客户端就不加载；新增了工具却没进使用
 * Skill，模型就会瞎猜入口。这两种故障都没有任何运行时症状，因此必须由 {@code mcp doctor} 显式断言：
 * <ul>
 *   <li>三份 Skill 都在包里，frontmatter 的 {@code name} 与目录名一致，{@code description} 非空；</li>
 *   <li>{@code mcp-tool-usage} 覆盖当前 {@code tools/list} 里的<b>每一个</b>工具名——加了工具不更新文档，
 *       体检就失败。</li>
 * </ul>
 *
 * <p>落地位置固定在 {@code <state>/skills/<name>/SKILL.md}：状态根之外不写文件，客户端要发现 Skill
 * 就把自己的技能目录指向这里（或 {@code pw skill install} 复制进仓里）。</p>
 */
public final class SkillCatalog {

    /** 随包分发的 Skill，顺序即 {@code pw skill list} 的顺序。 */
    public static final List<String> NAMES = List.of(
            "mcp-tool-usage", "route-dsl", "api-capture", "requirement-to-bdd");

    /** Skill 资源根（classpath）。 */
    public static final String RESOURCE_ROOT = "/mcp/skills/";

    /** 文件名固定为 SKILL.md：多数客户端按这个约定发现技能。 */
    public static final String FILE_NAME = "SKILL.md";

    /** 必须覆盖全部工具面的那一份。 */
    public static final String TOOL_SKILL = "mcp-tool-usage";

    private static final String FRONTMATTER = "---";

    private SkillCatalog() {
    }

    /** 一份 Skill 的正文与解析出的元数据。 */
    public record Skill(String name, String description, String body) {
    }

    /** 校验结论：{@code error} 为 null 表示通过；{@code warning} 不阻断，可能为 null。 */
    public record Verdict(Skill skill, String error, String warning) {
        public boolean ok() {
            return error == null;
        }
    }

    /** 读取全部 Skill；任何一份缺失都视为分发包残缺。 */
    public static List<Skill> all() throws IOException {
        List<Skill> skills = new ArrayList<>(NAMES.size());
        for (String name : NAMES) {
            skills.add(load(name));
        }
        return skills;
    }

    /** 按名字读取一份 Skill。 */
    public static Skill load(String name) throws IOException {
        String resource = RESOURCE_ROOT + name + "/" + FILE_NAME;
        try (InputStream stream = SkillCatalog.class.getResourceAsStream(resource)) {
            if (stream == null) {
                throw new IOException("shipped skill is missing: " + resource
                        + " (the distribution is incomplete; reinstalling will not help until it is rebuilt)");
            }
            String body = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
            Map<String, String> front = frontmatter(body);
            return new Skill(name, front.getOrDefault("description", ""), body);
        }
    }

    /**
     * 结构校验：frontmatter 是否成立、是否覆盖全部工具。
     *
     * @param skill        待校验的 Skill
     * @param exposedTools 当前 {@code tools/list} 的工具名；为空表示没拿到列表，此时跳过覆盖检查
     */
    public static Verdict verify(Skill skill, Collection<String> exposedTools) {
        Map<String, String> front = frontmatter(skill.body());
        if (front.isEmpty()) {
            return new Verdict(skill, "frontmatter is missing or not closed with '" + FRONTMATTER + "'", null);
        }
        String declared = front.get("name");
        if (!skill.name().equals(declared)) {
            return new Verdict(skill, "frontmatter name '" + declared + "' does not match the directory '"
                    + skill.name() + "' (clients key on the directory name)", null);
        }
        String description = front.get("description");
        if (description == null || description.isBlank()) {
            return new Verdict(skill, "frontmatter description is empty; the client cannot decide when to load it",
                    null);
        }
        String warning = skill.body().length() < 400
                ? "body is only " + skill.body().length() + " chars; a skill this short rarely changes behaviour"
                : null;
        if (!TOOL_SKILL.equals(skill.name()) || exposedTools == null || exposedTools.isEmpty()) {
            return new Verdict(skill, null, warning);
        }
        List<String> undocumented = new ArrayList<>();
        for (String tool : exposedTools) {
            if (tool != null && !tool.isBlank() && !mentionsTool(skill.body(), tool)) {
                undocumented.add(tool);
            }
        }
        if (!undocumented.isEmpty()) {
            return new Verdict(skill, "tools exposed but not documented in " + TOOL_SKILL + ": "
                    + String.join(", ", undocumented)
                    + " (the model would have to guess them; document or stop exposing them)", warning);
        }
        return new Verdict(skill, null, warning);
    }

    /**
     * 工具名是否被当成工具提及，而不是恰好作为某个参数名/单词的一部分出现。
     *
     * <p>子串匹配会把 {@code snapshotId} 当成 {@code snapshot} 已被文档化：新增工具不写说明，
     * 覆盖检查仍然通过——而这正是这条断言唯一存在的理由。因此只认两种形态：反引号内的
     * 独立工具名，或以该工具名开头的小节标题。</p>
     */
    static boolean mentionsTool(String body, String tool) {
        if (body == null || tool == null || tool.isBlank()) {
            return false;
        }
        if (body.contains("`" + tool + "`")) {
            return true;
        }
        for (String line : body.split("\\R")) {
            String trimmed = line.trim();
            for (String prefix : new String[]{"## ", "### "}) {
                if (trimmed.startsWith(prefix + tool) && boundary(trimmed, prefix.length() + tool.length())) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean boundary(String text, int index) {
        if (index >= text.length()) {
            return true;
        }
        char next = text.charAt(index);
        return !Character.isLetterOrDigit(next) && next != '_';
    }

    /**
     * 把全部 Skill 落到 {@code dir} 下（{@code dir/<name>/SKILL.md}）。
     *
     * @return 写入的份数；内容相同的文件不重写，返回值只统计真正变化的文件
     */
    public static int materialize(Path dir) throws IOException {
        Objects.requireNonNull(dir, "dir");
        McpFiles.requireNoSymlink(dir);
        int written = 0;
        for (Skill skill : all()) {
            Path skillDir = dir.resolve(skill.name());
            Path target = skillDir.resolve(FILE_NAME);
            //  --force 也不穿越链接：先判定再读/写，避免写到目标目录之外或从外面读一份假副本。
            McpFiles.requireNoSymlink(skillDir);
            McpFiles.requireNoSymlink(target);
            byte[] desired = skill.body().getBytes(StandardCharsets.UTF_8);
            if (McpFiles.safeIsRegularFile(target)
                    && java.util.Arrays.equals(Files.readAllBytes(target), desired)) {
                continue;
            }
            Files.createDirectories(skillDir);
            //  走原子写：半份 SKILL.md 会被客户端当成"语法错误"静默丢弃，症状是模型忽然不认识入口。
            McpFiles.atomicWrite(target, skill.body());
            written++;
        }
        pruneRetired(dir);
        return written;
    }

    /**
     * 清掉已经不在 {@link #NAMES} 里的旧 Skill 目录。
     *
     * <p>只增不删会让被下线的能力说明书永久留在状态根里，客户端照旧加载它：模型看到的是
     * 一份已经不存在的能力清单。判定用 frontmatter 的 {@code name} 与目录名一致，
     * 避免误删用户自己放在同一目录下的技能。</p>
     */
    private static void pruneRetired(Path dir) throws IOException {
        if (!McpFiles.safeIsDirectory(dir)) {
            return;
        }
        List<Path> children;
        try (var stream = Files.list(dir)) {
            children = stream.filter(McpFiles::safeIsDirectory).toList();
        }
        for (Path child : children) {
            Path fileName = child.getFileName();
            if (fileName == null) {
                continue;
            }
            String name = fileName.toString();
            if (NAMES.contains(name)) {
                continue;
            }
            Path file = child.resolve(FILE_NAME);
            if (!McpFiles.safeIsRegularFile(file)) {
                continue;
            }
            String body = Files.readString(file, StandardCharsets.UTF_8);
            if (!name.equals(frontmatter(body).get("name"))) {
                continue;
            }
            Files.deleteIfExists(file);
            try (var remaining = Files.list(child)) {
                if (remaining.findAny().isEmpty()) {
                    Files.deleteIfExists(child);
                }
            }
        }
    }

    /** 解析 frontmatter 的 {@code key: value} 行；没有成对分隔符时返回空表。 */
    static Map<String, String> frontmatter(String body) {
        if (body == null) {
            return Map.of();
        }
        String text = body.startsWith("\uFEFF") ? body.substring(1) : body;
        String[] lines = text.split("\\R", -1);
        if (lines.length == 0 || !FRONTMATTER.equals(lines[0].trim())) {
            return Map.of();
        }
        Map<String, String> values = new LinkedHashMap<>();
        boolean closed = false;
        for (int index = 1; index < lines.length; index++) {
            String line = lines[index].trim();
            if (FRONTMATTER.equals(line)) {
                closed = true;
                break;
            }
            int colon = line.indexOf(':');
            if (colon <= 0) {
                continue;
            }
            String key = line.substring(0, colon).trim();
            String value = line.substring(colon + 1).trim();
            if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
                value = value.substring(1, value.length() - 1);
            }
            values.put(key, value);
        }
        return closed ? values : Map.of();
    }
}