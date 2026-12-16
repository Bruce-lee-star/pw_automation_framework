package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.McpConfig;
import com.hsbc.cmb.hk.dbb.automation.framework.common.security.SensitiveDataSanitizer;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * MCP 出域前的最后一道脱敏闸门。
 *
 * <p>本类不替代各适配层按工具语义做的字段裁剪，只在 JSON-RPC 帧构造完成时做兜底：
 * 对 {@code result.content[*].text}、{@code result.structuredContent} 与整个
 * {@code error} 对象（含 {@code error.message}、{@code error.data}）中的文本做
 * <b>键名遮蔽 + URL 结构化脱敏 + 验证码形态遮蔽</b>。先按字段名整体遮蔽，再做文本形态兜底，
 * 避免带 key 的查询串先被截断后残留片段。</p>
 *
 * <p>刻意不处理 {@code content[type=image].data}：图片内容由工具自身负责生成，
 * 在这里做字符串脱敏只会破坏 PNG 数据且没有任何安全收益。</p>
 */
public final class ToolResultSanitizer {

    /** 与审计侧一致的统一掩码；工具结果不引入第二套掩码形态。 */
    private static final String REDACTED = "<redacted>";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final Pattern URL = Pattern.compile(
            "(?i)\\b(?:[a-z][a-z0-9+.-]*|jdbc:[a-z]+):(?://)?[^\\s\"'<>]+");

    /**
     * POSIX 路径与接口路径同形：{@code /api/accounts}、{@code /v1/users/1}、{@code /health} 与
     * {@code /home/alice/.ssh/id_rsa} 用的是同一套语法，正则本身分不开。
     *
     * <p>早先一律遮蔽的后果是：请求行、{@code Location} 头、响应体里的 {@code url} 字段全部变成
     * {@code <redacted-path>}，接口迁移比对失去全部可比证据，而且没有任何告警。现在改为按"形状"
     * 判定——遍历段、隐藏段、已知文件系统根目录、带扩展名的末段这四类仍整段遮蔽；其余按接口路径
     * 原样保留。用户名、家目录、文件名这三类真正敏感的部分依旧被挡住。</p>
     */
    private static final Pattern POSIX_PATH = Pattern.compile(
            "(?<![A-Za-z0-9_:/])(?:/[A-Za-z0-9._~+@%:-]+)+/?");

    /** 出现在路径首段即说明这是本地文件系统，而不是远端接口路径。大小写敏感：{@code /Users} 是 macOS 根，{@code /users} 是接口。 */
    private static final Set<String> FILESYSTEM_ROOTS = Set.of(
            "Users", "home", "root", "var", "etc", "tmp", "temp", "opt", "usr", "bin", "sbin",
            "lib", "lib64", "private", "Volumes", "Library", "System", "Applications",
            "mnt", "media", "srv", "proc", "sys", "dev", "boot", "run", "snap", "nix",
            "data", "logs", "log", "workspace", "workspaces", "repo", "repos", "build",
            "target", "dist", "node_modules", "Downloads", "Desktop", "Documents", "Pictures",
            "Videos", "AppData", "ProgramData", "Windows", "cache", "caches", "gradle");

    /** 字母开头的扩展名才算文件名：{@code /api/v1.2} 里的 {@code .2} 不能当成扩展名。 */
    private static final Pattern FILE_EXTENSION = Pattern.compile("\\.[A-Za-z][A-Za-z0-9]{0,7}$");

    /** file: URL 无论一个还是三个斜杠都表明本地路径，整段遮蔽，不留路径片段。 */
    private static final Pattern FILE_URL = Pattern.compile(
            "(?i)\\bfile:(?:/{1,3})[^\\s\"'<>]+");

    /** 家目录相对路径同样暴露用户名与目录结构。 */
    private static final Pattern TILDE_PATH = Pattern.compile(
            "(?<![A-Za-z0-9_/])~/(?:[A-Za-z0-9._~+@%:-]+/?)+");

    /** 与出站拦截口径一致：回环地址即使未配置内部后缀也不得出现在出域文本中。 */
    private static final List<String> BUILTIN_INTERNAL_HOSTS =
            List.of("localhost", "127.0.0.1", "0.0.0.0");

    private static final Pattern SENSITIVE_CODE = Pattern.compile(
            "(?i)(\\b(?:otp|security\\s*code|verification\\s*code)\\b\\D{0,16}?)(\\d{6,8})");

    /** Bearer/Basic/Digest 后紧跟的独立凭据：键名规则覆盖不到，需按认证方案形态遮蔽。 */
    private static final Pattern AUTH_SCHEME = Pattern.compile(
            "(?i)\\b(bearer|basic|digest)\\s+[A-Za-z0-9+/=._-]{8,}");

    /**
     * 异常消息常带 Windows 绝对路径；URL 规则不覆盖盘符与 UNC，必须单独遮蔽。
     *
     * <p>路径段只在空格后仍是路径分隔符时才吃掉空格（如 {@code C:\Program Files\...}），
     * 空格后接自然语言立即收束（如 {@code D:/x.png then click Submit}）；括号、分号、引号、
     * 逗号与换行一律终止，避免把模型下一步指令整句吞掉。</p>
     */
    private static final String PATH_CHUNK = "[^\\s()\\[\\]{},;\"'<>|]+";

    private static final Pattern WINDOWS_PATH = Pattern.compile(
            "(?i)(?<![A-Za-z0-9_])(?:[a-z]:[\\\\/]|\\\\\\\\)"
                    + "(?:" + PATH_CHUNK + "|[ \\t]+(?=[^\\s()\\[\\]{},;\"'<>|]*[\\\\/]))+");

    /**
     * 自由文本里的敏感键值遮蔽。刻意不复用 {@code AuditRedactor}：审计侧会截断到 1000 字，
     * 工具结果必须逐字保留提示词与 StepPlan；也不把泛化的 {@code value=} 纳入键名，避免误伤合法参数。
     */
    private static final Pattern SECRET_ASSIGNMENT = Pattern.compile(
            "(?i)(?<![A-Za-z0-9_])([\"']?)(access[_-]?token|refresh[_-]?token|id[_-]?token|token"
                    + "|password|passwd|secret|authorization|auth|bearer|credential"
                    + "|api[_-]?key|x[_-]?api[_-]?key|client[_-]?secret|access[_-]?key"
                    + "|secret[_-]?key|private[_-]?key|signing[_-]?key|jwt|pin|otp"
                    + "|security[_-]?code|verification[_-]?code|session[_-]?id|cookie)"
                    + "\\1\\s*[:=]\\s*(?:\"[^\"]*\"|'[^']*'|[^\\s,;}+]+)");

    private static final Pattern USER_FIELD = Pattern.compile(
            "(?i)^(username|user|userAlias|loginId|userId|account|accountName|profile|customerId)$");

    private static final Pattern ENV_FIELD = Pattern.compile(
            "(?i)^(env|environment|site|envProfile)$");

    private static final Pattern ALIAS_ASSIGNMENT = Pattern.compile(
            "(?i)\\b(username|user|userAlias|loginId|userId|account|accountName|profile|customerId"
                    + "|env|environment|site|envProfile)\\b(\\s*[:=]\\s*)(\"[^\"]*\"|'[^']*'|[^\\s,;}]+)");

    private static final Pattern URL_HOST = Pattern.compile(
            "(?i)(://)([A-Za-z0-9-]+(?:\\.[A-Za-z0-9-]+)*)(:\\d+)?");

    private static final Pattern BARE_HOST = Pattern.compile(
            "(?i)\\b([A-Za-z0-9-]+(?:\\.[A-Za-z0-9-]+)*)\\b");

    private ToolResultSanitizer() {
    }

    /** 对完整 JSON-RPC 帧做原地脱敏，返回同一帧便于链式调用。 */
    public static JsonNode sanitize(JsonNode frame) {
        if (frame == null || !frame.isObject()) {
            return frame;
        }
        JsonNode error = frame.get("error");
        if (error != null && error.isObject()) {
            //  error.data 是 -32603 的可行动根因载体，和 message 一样属于出域文本：
            //  必须走同一套递归规则，否则同一根因会在 data 分支原样泄漏。
            sanitizeObject((ObjectNode) error);
        }
        JsonNode result = frame.get("result");
        if (result != null && result.isObject()) {
            sanitizeResult((ObjectNode) result);
        }
        return frame;
    }

    private static void sanitizeResult(ObjectNode result) {
        JsonNode content = result.get("content");
        if (content != null && content.isArray()) {
            for (JsonNode block : content) {
                if (block.isObject() && "text".equals(block.path("type").asText())
                        && block.has("text")) {
                    ObjectNode textBlock = (ObjectNode) block;
                    textBlock.put("text", sanitizeText(textBlock.path("text").asText("")));
                }
            }
        }
        JsonNode structured = result.get("structuredContent");
        if (structured != null) {
            sanitizeNode(structured);
        }
    }

    private static void sanitizeNode(JsonNode node) {
        if (node.isObject()) {
            sanitizeObject((ObjectNode) node);
        } else if (node.isArray()) {
            ArrayNode array = (ArrayNode) node;
            for (int i = 0; i < array.size(); i++) {
                JsonNode child = array.get(i);
                if (child.isTextual()) {
                    array.set(i, TextNode.valueOf(sanitizeText(child.asText())));
                } else {
                    sanitizeNode(child);
                }
            }
        }
    }

    private static void sanitizeObject(ObjectNode object) {
        List<String> fields = new ArrayList<>();
        Iterator<String> names = object.fieldNames();
        while (names.hasNext()) {
            fields.add(names.next());
        }
        for (String field : fields) {
            JsonNode value = object.get(field);
            if (value == null || value.isNull()) {
                continue;
            }
            if (SensitiveDataSanitizer.isSensitiveBodyKey(field)) {
                object.put(field, REDACTED);
            } else if (value.isTextual() && (USER_FIELD.matcher(field).matches()
                    || ENV_FIELD.matcher(field).matches())) {
                object.put(field, sanitizeAlias(field, value.asText()));
            } else if (value.isTextual()) {
                object.put(field, sanitizeText(value.asText()));
            } else {
                sanitizeNode(value);
            }
        }
    }

    /** 对单段自由文本套用与最终 JSON-RPC 出域闸门相同的脱敏规则。 */
    public static String sanitizeText(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        //  JSON 文本必须按树脱敏：自由文本规则会把 query 的 "=value" 一直吃到引号之后，
        //  直接改字符串会破坏 JSON 边界。非 JSON 文本才走日志级兜底。
        JsonNode parsed = tryParseJson(text);
        if (parsed != null && (parsed.isObject() || parsed.isArray())) {
            sanitizeNode(parsed);
            try {
                return MAPPER.writeValueAsString(parsed);
            } catch (Exception e) {
                return REDACTED;
            }
        }
        String safe = maskAuthScheme(text);
        safe = WINDOWS_PATH.matcher(safe).replaceAll("<redacted-path>");
        safe = FILE_URL.matcher(safe).replaceAll("<redacted-path>");
        safe = TILDE_PATH.matcher(safe).replaceAll("<redacted-path>");
        safe = maskPosixPaths(safe);
        safe = SECRET_ASSIGNMENT.matcher(safe).replaceAll("$2=<redacted>");
        safe = maskNonAllowedAliases(safe);
        safe = maskSensitiveCodes(sanitizeUrls(safe));
        return maskInternalHosts(safe);
    }

    /** POSIX 绝对路径按形状分流：文件系统形状遮蔽，接口形状保留。 */
    private static String maskPosixPaths(String text) {
        Matcher matcher = POSIX_PATH.matcher(text);
        StringBuilder out = new StringBuilder(text.length());
        while (matcher.find()) {
            String candidate = matcher.group();
            matcher.appendReplacement(out, Matcher.quoteReplacement(
                    looksLikeFilesystemPath(candidate) ? "<redacted-path>" : candidate));
        }
        matcher.appendTail(out);
        return out.toString();
    }

    private static boolean looksLikeFilesystemPath(String path) {
        String body = path.endsWith("/") ? path.substring(0, path.length() - 1) : path;
        if (body.length() < 2) {
            return false;
        }
        if (body.contains("..")) {
            return true;
        }
        String[] segments = body.substring(1).split("/", -1);
        for (String segment : segments) {
            if (segment.startsWith(".")) {
                return true;
            }
            if (FILESYSTEM_ROOTS.contains(segment)) {
                return true;
            }
        }
        String last = segments[segments.length - 1];
        return !last.isEmpty() && FILE_EXTENSION.matcher(last).find();
    }

    private static String sanitizeAlias(String field, String value) {
        Set<String> allowed = USER_FIELD.matcher(field).matches()
                ? McpConfig.userAliases()
                : Set.copyOf(McpConfig.envProfileAliases());
        if (allowed.isEmpty()) {
            return value;
        }
        return allowed.contains(value.trim()) ? value : REDACTED;
    }

    private static String maskNonAllowedAliases(String text) {
        Matcher matcher = ALIAS_ASSIGNMENT.matcher(text);
        StringBuilder out = new StringBuilder(text.length());
        while (matcher.find()) {
            Set<String> allowed = USER_FIELD.matcher(matcher.group(1)).matches()
                    ? McpConfig.userAliases()
                    : Set.copyOf(McpConfig.envProfileAliases());
            String original = matcher.group(0);
            if (allowed.isEmpty() || allowed.contains(unquote(matcher.group(3)))) {
                matcher.appendReplacement(out, Matcher.quoteReplacement(original));
            } else {
                matcher.appendReplacement(out,
                        Matcher.quoteReplacement(matcher.group(1) + matcher.group(2) + REDACTED));
            }
        }
        matcher.appendTail(out);
        return out.toString();
    }

    private static String unquote(String value) {
        if (value == null || value.length() < 2) {
            return value;
        }
        char first = value.charAt(0);
        char last = value.charAt(value.length() - 1);
        if ((first == '"' && last == '"') || (first == '\'' && last == '\'')) {
            return value.substring(1, value.length() - 1);
        }
        return value;
    }

    private static String maskInternalHosts(String text) {
        List<String> hosts = new ArrayList<>(McpConfig.internalHostSuffixes());
        hosts.addAll(BUILTIN_INTERNAL_HOSTS);
        String safe = text;
        for (String host : hosts) {
            safe = maskUrlHost(safe, host);
            safe = maskBareHost(safe, host);
        }
        return safe;
    }

    private static String maskUrlHost(String text, String suffix) {
        Matcher matcher = URL_HOST.matcher(text);
        StringBuilder out = new StringBuilder(text.length());
        while (matcher.find()) {
            String original = matcher.group(0);
            if (isInternalHost(matcher.group(2), suffix)) {
                String port = matcher.group(3) == null ? "" : matcher.group(3);
                original = matcher.group(1) + REDACTED + port;
            }
            matcher.appendReplacement(out, Matcher.quoteReplacement(original));
        }
        matcher.appendTail(out);
        return out.toString();
    }

    private static String maskBareHost(String text, String suffix) {
        Matcher matcher = BARE_HOST.matcher(text);
        StringBuilder out = new StringBuilder(text.length());
        while (matcher.find()) {
            String original = matcher.group(0);
            if (isInternalHost(original, suffix)) {
                original = REDACTED;
            }
            matcher.appendReplacement(out, Matcher.quoteReplacement(original));
        }
        matcher.appendTail(out);
        return out.toString();
    }

    private static boolean isInternalHost(String host, String suffix) {
        return McpConfig.hostMatchesSuffix(host, suffix);
    }

    private static String maskAuthScheme(String text) {
        Matcher matcher = AUTH_SCHEME.matcher(text);
        StringBuilder out = new StringBuilder(text.length());
        while (matcher.find()) {
            String replacement = matcher.group(1) + " <redacted>";
            matcher.appendReplacement(out, Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(out);
        return out.toString();
    }

    private static JsonNode tryParseJson(String text) {
        try {
            return MAPPER.readTree(text);
        } catch (Exception e) {
            return null;
        }
    }

    private static String sanitizeUrls(String text) {
        Matcher matcher = URL.matcher(text);
        StringBuilder out = new StringBuilder(text.length());
        while (matcher.find()) {
            String sanitized = SensitiveDataSanitizer.sanitizeUrl(matcher.group());
            matcher.appendReplacement(out, Matcher.quoteReplacement(sanitized));
        }
        matcher.appendTail(out);
        return out.toString();
    }

    private static String maskSensitiveCodes(String text) {
        Matcher matcher = SENSITIVE_CODE.matcher(text);
        StringBuilder out = new StringBuilder(text.length());
        while (matcher.find()) {
            matcher.appendReplacement(out,
                    Matcher.quoteReplacement(matcher.group(1) + REDACTED));
        }
        matcher.appendTail(out);
        return out.toString();
    }
}
