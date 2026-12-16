package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hsbc.cmb.hk.dbb.automation.framework.agent.intent.cli.SkeletonCli;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@code nls} 工具：把业务仓的页面文案表变成模型可查的映射，而不是让它去猜。
 *
 * <p><b>解决的问题</b>：生成脚本时要写"断言这一屏出现『下一頁』"，但模型手上只有渲染后的文本。
 * 它需要知道这段文本对应哪个 key（断言才走 NLS、换语言不返工），以及这个 key 属于哪个文件
 * （生成代码要 import 对的那份）。查询操作覆盖三种问法：</p>
 * <ul>
 *   <li>{@code lookup}——已知 key，要文案（含各语言原值，便于核对占位符与 HTML）；</li>
 *   <li>{@code search}——已知页面上的字，要 key（精确命中排前面，模糊的在后）；</li>
 *   <li>{@code list}——要看清这份目录由哪些文件组成、多少 key、有没有冲突与被跳过的表。</li>
 *   <li>{@code reload}——按现有启动配置重读本地文件，不改变配置或文件。</li>
 * </ul>
 *
 * <p><b>为什么是只读文本工具</b>：不碰浏览器、不写业务文件；{@code reload} 只重读已配置的本地表，
 * 不改变文件或配置。返回体按 {@code limit} 截断，
 * 避免把整张 300 键的表倒进上下文。</p>
 */
public final class NlsToolAdapter {

    public static final String OP_LOOKUP = "lookup";
    public static final String OP_SEARCH = "search";
    public static final String OP_LIST = "list";
    public static final String OP_RELOAD = "reload";

    /** 单次返回条数上限：给模型的默认值。 */
    public static final int DEFAULT_LIMIT = 20;
    /** 单次返回条数硬上限：再大就失去"查询"的意义，直接把整表塞进上下文。 */
    public static final int MAX_LIMIT = 100;

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** {@code nls} 的入口；参数缺失/非法一律抛 {@link IllegalArgumentException}（映射成 -32602）。 */
    public SkeletonToolAdapter.Outcome query(String op, String key, String text, String prefix,
                                             Integer limit) {
        String operation = op == null ? "" : op.trim().toLowerCase(java.util.Locale.ROOT);
        int size = limit == null ? DEFAULT_LIMIT : Math.max(1, Math.min(MAX_LIMIT, limit));
        if (!operation.isEmpty() && !List.of(OP_LOOKUP, OP_SEARCH, OP_LIST, OP_RELOAD).contains(operation)) {
            throw new IllegalArgumentException("op must be one of lookup, search, list, reload; got '"
                    + op + "'");
        }
        PageNls.Bundle bundle = OP_RELOAD.equals(operation) ? PageNls.reload() : PageNls.current();
        if (!bundle.available()) {
            //  不是错误：桥没配业务文案而已。给模型一条能解释给用户的话，比回 -32603 有用。
            ObjectNode payload = MAPPER.createObjectNode();
            payload.put("available", false);
            payload.put("op", operation.isEmpty() ? OP_LIST : operation);
            payload.put("hint", localOnly(PageNls.hint()));
            if (bundle.problem() != null) {
                payload.put("problem", localOnly(bundle.problem()));
            }
            if (OP_RELOAD.equals(operation)) {
                payload.put("reloaded", true);
            }
            return new SkeletonToolAdapter.Outcome(SkeletonCli.EXIT_OK, payload.toString(), "");
        }
        return switch (operation) {
            case OP_LOOKUP -> lookup(bundle, key);
            case OP_SEARCH -> search(bundle, text, size);
            case OP_RELOAD -> list(bundle, prefix, size, OP_RELOAD, true);
            case OP_LIST, "" -> list(bundle, prefix, size, OP_LIST, false);
            default -> throw new IllegalStateException("validated NLS operation was not handled: " + operation);
        };
    }

    /**
     * 诊断文案回给模型前先掐掉本机路径。
     *
     * <p>tool result 会进第三方模型的上下文，而 {@code problem}/{@code hint}/{@code skippedTables}
     * 里带的是绝对路径（{@code C:\\Users\\...\\requirements\\nls}）。这些路径对排查有帮助、对
     * 出域没帮助：保文件名与原因，路径段折成 {@code <local>}。</p>
     */
    static String localOnly(String message) {
        if (message == null || message.isEmpty()) {
            return message;
        }
        //  按空白切成 token 再判：URL 里的 /a/b 不是本机路径，折了反而看不出调用的是哪个地址。
        StringBuilder masked = new StringBuilder(message.length());
        for (String token : message.split("(?<=\\s)")) {
            masked.append(token.isBlank() || token.contains("://") ? token : maskPath(token));
        }
        return masked.toString();
    }

    /** 掐目录、留文件名：排查要的是"哪个文件出错"，不是"谁的机器"。 */
    private static String maskPath(String token) {
        String masked = token
                .replaceAll("[A-Za-z]:[\\\\/](?:[^\\\\/\\s;,)]*[\\\\/])+", "<local>/")
                .replaceAll("/(?:[^/\\s;,)]+/)+", "<local>/");
        //  剩下不带目录分隔符的裸盘符（C:\Users 这类）整段折掉。
        return masked.replaceAll("[A-Za-z]:[\\\\/][^\\s;,)]*", "<local>");
    }

    private SkeletonToolAdapter.Outcome lookup(PageNls.Bundle bundle, String key) {
        if (key == null || key.isBlank()) {
            throw new IllegalArgumentException("key is required when op=lookup");
        }
        PageNls.Entry entry = bundle.byKey(key.trim());
        ObjectNode payload = MAPPER.createObjectNode();
        payload.put("available", true);
        payload.put("op", OP_LOOKUP);
        payload.put("language", bundle.language());
        if (entry == null) {
            payload.put("found", false);
            List<String> near = new ArrayList<>();
            String lower = key.trim().toLowerCase(java.util.Locale.ROOT);
            for (PageNls.Entry candidate : bundle.entries()) {
                if (candidate.key().toLowerCase(java.util.Locale.ROOT).contains(lower)) {
                    near.add(candidate.key());
                }
                if (near.size() >= 10) {
                    break;
                }
            }
            ArrayNode suggestions = MAPPER.createArrayNode();
            near.forEach(suggestions::add);
            payload.set("similarKeys", suggestions);
            return new SkeletonToolAdapter.Outcome(SkeletonCli.EXIT_OK, payload.toString(), "");
        }
        payload.put("found", true);
        payload.put("key", entry.key());
        payload.put("file", fileName(entry.file()));
        payload.put("text", entry.visible(bundle.language()));
        payload.set("values", toNode(entry.visible()));
        //  原值与可见值不同才回：{@code <strong>} / {@code &nbsp;} 只影响回显，不影响断言
        if (!entry.raw().equals(entry.visible())) {
            payload.set("raw", toNode(entry.raw()));
        }
        payload.put("assertWith", McpNls.t("mcp.nls.assertWith"));
        return new SkeletonToolAdapter.Outcome(SkeletonCli.EXIT_OK, payload.toString(), "");
    }

    private SkeletonToolAdapter.Outcome search(PageNls.Bundle bundle, String text, int limit) {
        if (text == null || text.isBlank()) {
            throw new IllegalArgumentException("text is required when op=search");
        }
        List<PageNls.Entry> matches = PageNls.search(text, limit);
        ObjectNode payload = MAPPER.createObjectNode();
        payload.put("available", true);
        payload.put("op", OP_SEARCH);
        payload.put("language", bundle.language());
        payload.put("query", text.trim());
        payload.put("returned", matches.size());
        ArrayNode nodes = MAPPER.createArrayNode();
        String normalizedQuery = PageNls.visible(text);
        for (PageNls.Entry entry : matches) {
            ObjectNode node = MAPPER.createObjectNode();
            node.put("key", entry.key());
            node.put("text", entry.visible(bundle.language()));
            node.put("file", fileName(entry.file()));
            node.put("exact", entry.visible().containsValue(normalizedQuery));
            nodes.add(node);
        }
        payload.set("matches", nodes);
        if (matches.isEmpty()) {
            payload.put("hint", McpNls.t("mcp.nls.searchNoMatch",
                    Map.of("property", PageNls.FILTER_PROPERTY)));
        } else if (matches.size() == 1) {
            payload.put("uniqueKey", matches.get(0).key());
        }
        return new SkeletonToolAdapter.Outcome(SkeletonCli.EXIT_OK, payload.toString(), "");
    }

    private SkeletonToolAdapter.Outcome list(PageNls.Bundle bundle, String prefix, int limit,
                                             String operation, boolean reloaded) {
        ObjectNode payload = MAPPER.createObjectNode();
        payload.put("available", true);
        payload.put("op", operation);
        if (reloaded) {
            payload.put("reloaded", true);
        }
        payload.put("language", bundle.language());
        payload.put("keys", bundle.entries().size());
        ArrayNode languages = MAPPER.createArrayNode();
        bundle.languages().forEach(languages::add);
        payload.set("languages", languages);

        Map<String, Integer> perFile = new LinkedHashMap<>();
        for (PageNls.Entry entry : bundle.entries()) {
            perFile.merge(fileName(entry.file()), 1, Integer::sum);
        }
        ArrayNode files = MAPPER.createArrayNode();
        perFile.forEach((file, count) -> {
            ObjectNode node = MAPPER.createObjectNode();
            node.put("file", file);
            node.put("keys", count);
            files.add(node);
        });
        payload.set("files", files);

        String wanted = prefix == null ? "" : prefix.trim();
        ArrayNode keys = MAPPER.createArrayNode();
        int matched = 0;
        for (PageNls.Entry entry : bundle.entries()) {
            if (!wanted.isEmpty() && !entry.key().startsWith(wanted)) {
                continue;
            }
            matched++;
            if (keys.size() < limit) {
                keys.add(entry.key());
            }
        }
        payload.put("matched", matched);
        payload.put("returned", keys.size());
        payload.set("sample", keys);
        if (matched > keys.size()) {
            payload.put("truncatedForMcp", true);
        }
        //  加载期的诊断必须能被模型看到：跳过的表（如 NLS_idv_logon.json 的 log）
        //  与同键不同值的冲突，都是"查不到 key"的真实原因。
        if (!bundle.skipped().isEmpty()) {
            ArrayNode skipped = MAPPER.createArrayNode();
            bundle.skipped().forEach(entry -> skipped.add(localOnly(entry)));
            payload.set("skippedTables", skipped);
        }
        if (!bundle.conflicts().isEmpty()) {
            ArrayNode conflicts = MAPPER.createArrayNode();
            bundle.conflicts().forEach(entry -> conflicts.add(localOnly(entry)));
            payload.set("conflicts", conflicts);
        }
        if (bundle.problem() != null) {
            payload.put("problem", localOnly(bundle.problem()));
        }
        return new SkeletonToolAdapter.Outcome(SkeletonCli.EXIT_OK, payload.toString(), "");
    }

    private static ObjectNode toNode(Map<String, String> values) {
        ObjectNode node = MAPPER.createObjectNode();
        values.forEach(node::put);
        return node;
    }

    private static String fileName(String path) {
        try {
            Path name = Path.of(path).getFileName();
            return name == null ? path : name.toString();
        } catch (RuntimeException e) {
            return path;
        }
    }
}