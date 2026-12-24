package com.hsbc.cmb.hk.dbb.automation.framework.report.event;

import com.hsbc.cmb.hk.dbb.automation.framework.common.reporting.ApiCallEvidence;
import com.hsbc.cmb.hk.dbb.automation.framework.common.reporting.ApiOperationRecord;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 脱敏闸门——证据入总线的唯一入口（R3）。
 *
 * <p>三条不变式的第一条：<b>证据入 bus 必经 ScrubGate</b>，调用方无法绕过；
 * 写盘与推送因此共用同一份脱敏后数据，单点修补、两个出口一致。
 *
 * <p>规则（方案 v3 §6）：
 * <ol>
 *   <li>URL query 敏感参数名（token/sig/signature/key/secret/password/pwd/code/state）值 → {@link #MASK}；</li>
 *   <li>敏感头名（Authorization/Cookie/Set-Cookie/X-Api-Key/X-CSRF-Token/Proxy-Authorization）值 → {@link #MASK}；</li>
 *   <li>模式匹配：{@code Bearer <token>}、JWT（{@code eyJ…}）、{@code sk-…}、长 base64 串 → {@link #MASK}；</li>
 *   <li>行长<b>不设上限</b>：只脱敏、不截断——排障要求看到全量现场，任何裁剪都可能丢关键线索；</li>
 *   <li>body 永不内联：sha256 摘要 + 脱敏后 256B 预览（摘要预览是安全设计，非数据截断）。</li>
 * </ol>
 *
 * <p>规则集可配置扩展（{@code pw.report.scrub.extra-patterns}，逗号分隔正则）；
 * 漏网新模式进风险表跟踪。
 */
public final class ScrubGate {

    /**
     * 报告里统一的掩码文本：敏感值、query/header 值、超长行的省略尾部一律用它。
     *
     * <p>刻意<b>不</b>再用框架内部占位词 / 截断词：它们会混在数据值里被读者误当成
     * 业务内容或调试残留。所有出口（HTML / JSON / CSV / 日志）共用这一个字面量，
     * 展示层无需任何翻译。
     */
    public static final String MASK = "*****";

    /** 敏感值（Bearer / JWT / sk- / 长 base64 / 扩展模式）整段替换后的占位符。 */
    public static final String PATTERN_MASK = MASK;

    /** 敏感 query 参数 / 敏感头值替换后的占位符。 */
    public static final String MASK_MARKER = MASK;

    /** body 预览超过 {@code previewBytes} 时追加的截断标记（UTF-8 边界安全）。 */
    public static final String TRUNCATION_MARKER = MASK;

    private static final byte[] MARKER_BYTES = TRUNCATION_MARKER.getBytes(StandardCharsets.UTF_8);

    /** query 参数名敏感词（大小写不敏感，contains 匹配）。 */
    private static final List<String> SENSITIVE_PARAM_TOKENS = List.of(
            "token", "sig", "signature", "key", "secret", "password", "pwd", "code", "state");

    /** 敏感头名（完整匹配，大小写不敏感）。 */
    private static final List<String> SENSITIVE_HEADERS = List.of(
            "authorization", "proxy-authorization", "cookie", "set-cookie",
            "x-api-key", "x-csrf-token", "x-auth-token", "x-xsrf-token");

    private static final Pattern URL_PATTERN = Pattern.compile("https?://[^\\s\"'<>\\\\]+");
    /** 相对路径 query（{@code GET /api/users?token=x}）——无 scheme 的请求行同样要脱敏。 */
    private static final Pattern RELATIVE_URL_PATTERN =
            Pattern.compile("/[^\\s\"'<>\\\\?]*\\?[^\\s\"'<>\\\\]+");
    /** 敏感头：值吃到最后（行尾或逗号分隔的下一个头）——只吃第一个 token 会漏后半截。 */
    private static final Pattern HEADER_PATTERN = Pattern.compile(
            "(?i)\\b(authorization|proxy-authorization|cookie|set-cookie|x-api-key|x-csrf-token|x-auth-token|x-xsrf-token)"
                    + "\\s*[:=]\\s*(\"[^\"]*\"|'[^']*'|[^,\\n]+)");
    private static final Pattern BEARER_PATTERN = Pattern.compile("(?i)\\bbearer\\s+[A-Za-z0-9\\-._~+/]+=*");
    private static final Pattern JWT_PATTERN = Pattern.compile("\\beyJ[A-Za-z0-9_-]{4,}\\.[A-Za-z0-9_-]{4,}\\.[A-Za-z0-9_-]+");
    private static final Pattern SK_KEY_PATTERN = Pattern.compile("\\bsk-[A-Za-z0-9]{16,}\\b");
    /**
     * 长 base64 串（≥40 字符，含常见填充）——签名/密钥的常见泄漏形态。
     * <p>白名单：纯小写 hex（traceId/requestId，0-9a-f）和纯数字长串不打码，
     * 避免排查时丢信息；真正的密钥通常含大写字母或 +/= 符号。
     */
    private static final Pattern BASE64_PATTERN = Pattern.compile(
            "\\b(?!(?:[0-9a-f]{40,}|[0-9]{40,})\\b)[A-Za-z0-9+/]{40,}={0,2}\\b");

    private final List<Pattern> extraPatterns;
    private final int previewBytes;

    public ScrubGate(List<Pattern> extraPatterns, int previewBytes) {
        this.extraPatterns = extraPatterns == null ? List.of() : List.copyOf(extraPatterns);
        this.previewBytes = Math.max(32, previewBytes);
    }

    /** 默认配置（256B body 预览；行长不设上限）。 */
    public static ScrubGate defaults() {
        return new ScrubGate(List.of(), 256);
    }

    /**
     * 脱敏单行文本（<b>不截断</b>）。null 安全（→ 空串）。
     *
     * <p>顺序固定：URL query → 敏感头 → 模式匹配（Bearer/JWT/sk-/base64/扩展）。
     * URL 先行保证 query 里的 token 先被参数名规则吃掉，避免被 base64 规则误伤成掩码
     * （两种结果都安全，但参数名规则信息量更高）。行长不设上限——脱敏后原样返回。</p>
     */
    public String scrubLine(String raw) {
        return scrubText(raw);
    }

    /**
     * 脱敏实现（{@link #scrubLine(String)} 与展示层 {@code scrub(...)} 共用）。
     *
     * <p>全部脱敏规则都在此，不绕过闸门、不做任何长度裁剪：展示层调用时绝不改变已入库数据的信息量。
     * null / 空串安全返回空串；同规则、同幂等。
     */
    public String scrubText(String raw) {
        return scrubText(raw, ApiRedactionRules.NONE);
    }

    private String scrubText(String raw, ApiRedactionRules rules) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        String s = scrubUrls(raw, rules);
        s = scrubHeaders(s);
        return applyPatternsOutsideUrls(s);
    }

    /**
     * 模式规则只作用于 URL <b>之外</b> 的文本。
     *
     * <p>原因：{@link #BASE64_PATTERN} 的字母表含 {@code /}，{@code http://h:8899/api/a/b/...}
     * 里 "host+path" 一旦够 40 字符就会被当成 base64 整段吃掉，把 URL 变成
     * {@code http://127.0.0.1:*****}——排障时丢掉真实端点，且 query 掩码还看不出被吃。
     * URL 本身已由 {@link #scrubUrls(String)} 处理过（query 按名掩码），这里保持原样。</p>
     */
    private String applyPatternsOutsideUrls(String s) {
        Matcher m = URL_PATTERN.matcher(s);
        StringBuilder out = new StringBuilder(s.length());
        int last = 0;
        while (m.find()) {
            out.append(applyPatterns(s.substring(last, m.start())));
            out.append(m.group());
            last = m.end();
        }
        out.append(applyPatterns(s.substring(last)));
        return out.toString();
    }

    /** 堆栈脱敏——断言消息里也可能带 token/URL，与 scrubLine 同规则同上限。 */
    public String scrubStackTrace(String stack) {
        return scrubLine(stack);
    }

    /**
     * 结构化 REST 记录的脱敏（{@code apiRequests} 入 bus 的唯一入口）——返回<b>新实例</b>，
     * 绝不改写调用方持有的 DTO。
     *
     * <p>规则与字符串链路同源：URL query 经 {@link #scrubText(String)} 内的
     * {@link #scrubUrl(String)} 按名掩码；敏感头按 {@link #SENSITIVE_HEADERS} 大小写不敏感
     * <b>全匹配</b>掩码；query/form 参数经 {@link #isSensitiveParam(String)} 按名掩码；
     * cookies / responseCookies 一律掩码（值本身即会话凭据）；body / error 走现有文本规则；
     * proxyHost / proxySchema / entityName 也走文本规则。kind / method / status /
     * responseCode / elapsedMs / proxyPort 是结构元数据，原样保留。幂等：对已脱敏记录再跑一次
     * 结果相同（掩码文本不再触发任何模式）。
     *
     * @param record 原始结构化记录；{@code null} 安全返回 {@code null}
     * @return 脱敏后的新记录
     */
    public ApiOperationRecord scrub(ApiOperationRecord record) {
        if (record == null) {
            return null;
        }
        return ApiOperationRecord.builder()
                .kind(record.getKind())
                .entityName(scrubText(record.getEntityName()))
                .method(record.getMethod())
                .baseUri(scrubText(record.getBaseUri()))
                .basePath(scrubText(record.getBasePath()))
                .endpoint(scrubText(record.getEndpoint()))
                .url(scrubText(record.getUrl()))
                .status(record.getStatus())
                .error(scrubText(record.getError()))
                .proxyHost(scrubText(record.getProxyHost()))
                .proxySchema(scrubText(record.getProxySchema()))
                .proxyPort(record.getProxyPort())
                .responseCode(record.getResponseCode())
                .elapsedMs(record.getElapsedMs())
                .requestBody(scrubText(record.getRequestBody()))
                .responseBody(scrubText(record.getResponseBody()))
                .pathParams(scrubParamMap(record.getPathParams(), false, false))
                .queryParams(scrubParamMap(record.getQueryParams(), true, false))
                .formParams(scrubParamMap(record.getFormParams(), true, false))
                .cookies(scrubParamMap(record.getCookies(), false, true))
                .requestHeaders(scrubHeaderMap(record.getRequestHeaders()))
                .responseHeaders(scrubHeaderMap(record.getResponseHeaders()))
                .responseCookies(scrubParamMap(record.getResponseCookies(), false, true))
                .build();
    }

    /**
     * 迁移证据脱敏（{@code ApiCallEvidence} 重载）。
     *
     * <p>与 {@link #scrub(ApiOperationRecord)} <b>共用同一张规则表</b>：敏感头按名整值掩码、
     * query/form 按名掩码、cookies / responseCookies 整值掩码、body / error 走文本规则。
     * 差异只有两点：正文是<b>完整原文</b>（不是 512 字符预览），以及保留
     * {@code cookieAttributes} 结构位（值已掩码，属性名集合仍在，供结构比较）。</p>
     *
     * <p>{@code caseId} / {@code stepId} / {@code occurrenceIndex} / {@code method} /
     * {@code responseCode} / {@code elapsedMs} 是结构元数据，原样保留。</p>
     *
     * @param evidence 原始证据；{@code null} 安全返回 {@code null}
     * @return 脱敏后的新证据
     */
    public ApiCallEvidence scrub(ApiCallEvidence evidence) {
        if (evidence == null) {
            return null;
        }
        ApiRedactionRules rules = ApiRedactionRules.forEvidence(evidence.getComparisonPolicy());
        return evidence.toBuilder()
                .entityName(scrubText(evidence.getEntityName(), rules))
                .baseUri(scrubText(evidence.getBaseUri(), rules))
                .basePath(scrubText(evidence.getBasePath(), rules))
                .endpoint(scrubText(evidence.getEndpoint(), rules))
                .url(scrubText(evidence.getUrl(), rules))
                .error(scrubText(evidence.getError(), rules))
                .proxyHost(scrubText(evidence.getProxyHost(), rules))
                .proxySchema(scrubText(evidence.getProxySchema(), rules))
                .requestHeaders(scrubHeaderMap(evidence.getRequestHeaders(), rules, false))
                .responseHeaders(scrubHeaderMap(evidence.getResponseHeaders(), rules, true))
                .pathParams(scrubParamMap(evidence.getPathParams(), false, false, rules, MapKind.PATH, false))
                .queryParams(scrubParamMap(evidence.getQueryParams(), true, false, rules, MapKind.QUERY, false))
                .formParams(scrubParamMap(evidence.getFormParams(), true, false, rules, MapKind.FORM, false))
                .cookies(scrubParamMap(evidence.getCookies(), false, true, rules, MapKind.COOKIES, false))
                .responseCookies(scrubParamMap(evidence.getResponseCookies(), false, true, rules,
                        MapKind.COOKIES, true))
                .requestBody(scrubText(rules.redactBody(evidence.getRequestBody(), false), rules))
                .responseBody(scrubText(rules.redactBody(evidence.getResponseBody(), true), rules))
                .build();
    }

    private enum MapKind { QUERY, FORM, PATH, COOKIES }

    /** Map 值脱敏：maskAll 用于 cookie，maskByName 用于 query/form 敏感参数名。 */
    private Map<String, String> scrubParamMap(Map<String, String> source,
                                              boolean maskByName, boolean maskAll) {
        return scrubParamMap(source, maskByName, maskAll, ApiRedactionRules.NONE, MapKind.PATH, false);
    }

    private Map<String, String> scrubParamMap(Map<String, String> source,
                                              boolean maskByName, boolean maskAll,
                                              ApiRedactionRules rules, MapKind kind, boolean response) {
        if (source == null || source.isEmpty()) {
            return Map.of();
        }
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : source.entrySet()) {
            String name = entry.getKey();
            boolean configured = switch (kind) {
                case QUERY -> rules.redactsQuery(name);
                case FORM -> rules.redactsForm(name);
                case PATH -> rules.redactsPathParam(name);
                case COOKIES -> rules.redactsCookie(name, response);
            };
            String value = maskAll || (maskByName && isSensitiveParam(name)) || configured
                    ? MASK : scrubText(entry.getValue(), rules);
            out.put(String.valueOf(name), value);
        }
        return out;
    }

    /** 头名大小写不敏感全匹配 {@link #SENSITIVE_HEADERS}；非敏感头值仍过文本规则。 */
    private Map<String, String> scrubHeaderMap(Map<String, String> source) {
        return scrubHeaderMap(source, ApiRedactionRules.NONE, false);
    }

    private Map<String, String> scrubHeaderMap(Map<String, String> source,
                                               ApiRedactionRules rules, boolean response) {
        if (source == null || source.isEmpty()) {
            return Map.of();
        }
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : source.entrySet()) {
            String name = entry.getKey();
            boolean mask = isSensitiveHeader(name) || rules.redactsHeader(name, response);
            out.put(String.valueOf(name), mask ? MASK : scrubText(entry.getValue(), rules));
        }
        return out;
    }

    private static boolean isSensitiveHeader(String name) {
        if (name == null) {
            return false;
        }
        String lower = name.toLowerCase(Locale.ROOT);
        for (String header : SENSITIVE_HEADERS) {
            if (lower.equals(header)) {
                return true;
            }
        }
        return false;
    }

    /** body 摘要：永不内联，hash + 脱敏后预览。 */
    public BodyDigest digestBody(byte[] body) {
        if (body == null || body.length == 0) {
            return BodyDigest.EMPTY;
        }
        String hash = sha256(body);
        String preview = truncateUtf8(scrubLine(new String(body, StandardCharsets.UTF_8)), previewBytes);
        return new BodyDigest(hash, preview);
    }

    // ---------------------------------------------------------------- internals

    private String scrubUrls(String s, ApiRedactionRules rules) {
        Matcher m = URL_PATTERN.matcher(s);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            m.appendReplacement(sb, Matcher.quoteReplacement(scrubUrl(m.group(), rules)));
        }
        m.appendTail(sb);
        // 相对路径 query 二次过一遍（对已脱敏的绝对 URL 幂等）
        Matcher rm = RELATIVE_URL_PATTERN.matcher(sb);
        StringBuilder sb2 = new StringBuilder();
        while (rm.find()) {
            rm.appendReplacement(sb2, Matcher.quoteReplacement(scrubUrl(rm.group(), rules)));
        }
        rm.appendTail(sb2);
        return sb2.toString();
    }

    private String scrubUrl(String url, ApiRedactionRules rules) {
        int q = url.indexOf('?');
        if (q < 0 || q == url.length() - 1) {
            return url;
        }
        String head = url.substring(0, q + 1);
        String query = url.substring(q + 1);
        StringBuilder out = new StringBuilder(head);
        boolean first = true;
        for (String pair : query.split("&", -1)) {
            if (!first) {
                out.append('&');
            }
            first = false;
            int eq = pair.indexOf('=');
            if (eq < 0) {
                out.append(pair);
                continue;
            }
            String k = pair.substring(0, eq);
            String v = pair.substring(eq + 1);
            out.append(k).append('=');
            out.append(isSensitiveParam(k) || rules.redactsQuery(k) ? MASK_MARKER : v);
        }
        return out.toString();
    }

    private boolean isSensitiveParam(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        for (String token : SENSITIVE_PARAM_TOKENS) {
            if (n.contains(token)) {
                return true;
            }
        }
        return false;
    }

    private String scrubHeaders(String s) {
        Matcher m = HEADER_PATTERN.matcher(s);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String name = m.group(1);
            String replacement = name + ": " + MASK_MARKER;
            m.appendReplacement(sb, Matcher.quoteReplacement(replacement));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private String applyPatterns(String s) {
        String r = BEARER_PATTERN.matcher(s).replaceAll(PATTERN_MASK);
        r = JWT_PATTERN.matcher(r).replaceAll(PATTERN_MASK);
        r = SK_KEY_PATTERN.matcher(r).replaceAll(PATTERN_MASK);
        r = BASE64_PATTERN.matcher(r).replaceAll(PATTERN_MASK);
        for (Pattern extra : extraPatterns) {
            r = extra.matcher(r).replaceAll(PATTERN_MASK);
        }
        return r;
    }

    /**
     * UTF-8 边界安全截断：不把多字节字符切成乱码；超限时追加 {@link #MASK} 标记。
     */
    static String truncateUtf8(String s, int maxBytes) {
        byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
        if (bytes.length <= maxBytes) {
            return s;
        }
        int limit = maxBytes - MARKER_BYTES.length;
        if (limit <= 0) {
            limit = maxBytes;
        }
        int cut = limit;
        while (cut > 0 && (bytes[cut] & 0xC0) == 0x80) {
            cut--; // 回退到字符边界（不落在 continuation byte 上）
        }
        String out = new String(bytes, 0, cut, StandardCharsets.UTF_8);
        return limit == maxBytes ? out : out + TRUNCATION_MARKER;
    }

    private static String sha256(byte[] body) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(body);
            StringBuilder sb = new StringBuilder("sha256:");
            for (int i = 0; i < 8; i++) {
                sb.append(Character.forDigit((digest[i] >> 4) & 0xF, 16));
                sb.append(Character.forDigit(digest[i] & 0xF, 16));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            // SHA-256 是 JDK 强制算法；真到这里说明 JDK 被裁剪，退化为长度摘要
            return "sha256:unavailable(len=" + body.length + ")";
        }
    }
}
