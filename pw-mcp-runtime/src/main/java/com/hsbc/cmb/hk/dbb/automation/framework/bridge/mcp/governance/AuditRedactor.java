package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance;

import java.util.Locale;
import java.util.regex.Pattern;

/** 审计文本脱敏：只保留诊断价值，不把凭据或长正文写进审计。 */
public final class AuditRedactor {

    private static final int MAX_CHARS = 1000;
    /**
     * 敏感键名词表：不含 {@code value}/{@code auth} 这类通用诊断片段——它们作为键名时
     * 整值遮蔽会把 {@code value=42}、{@code author=bob} 之类有用现场一起抹掉。
     * 键名/赋值键的判定都复用这一份词表，保证 text() 与 value() 口径一致。
     */
    private static final String SECRET_KEY_WORDS =
            "token|password|passwd|secret|authorization|bearer|credential"
                    + "|api[_-]?key|client[_-]?secret|access[_-]?key|session[_-]?id"
                    + "|cookie|set[_-]?cookie";
    /**
     * 自由文本里的敏感赋值：键名可带前后缀（{@code mytoken=…}、{@code x-api-key=…}），
     * 命中时只遮蔽等号右侧的值，保留键名供诊断。
     */
    private static final Pattern SECRET_ASSIGNMENT = Pattern.compile(
            "(?i)\\b([a-z0-9_.-]*(?:" + SECRET_KEY_WORDS + ")[a-z0-9_.-]*)\\s*[:=]\\s*"
                    + "(?:\"[^\"]*\"|'[^']*'|(?:bearer|basic|digest)\\s+[^\\s,;]+|[^\\s,;]+)");
    private static final Pattern AUTH_SCHEME_TOKEN =
            Pattern.compile("(?i)\\b(bearer|basic|digest)\\s+[^\\s,;]+");
    /**
     * 键名判定：敏感词作为子串命中即可，覆盖 {@code mytoken}/{@code myApiKey} 这类带
     * 前后缀的键； Keys 不含 value/auth，因此 {@code author} 不会被误判。
     */
    private static final Pattern SECRET_KEY = Pattern.compile("(?i)(?:" + SECRET_KEY_WORDS + ")");

    private AuditRedactor() {
    }

    public static String text(String value) {
        if (value == null || value.isEmpty()) {
            return "";
        }
        String redacted = SECRET_ASSIGNMENT.matcher(value).replaceAll("$1=<redacted>");
        redacted = AUTH_SCHEME_TOKEN.matcher(redacted).replaceAll("$1=<redacted>");
        return redacted.length() <= MAX_CHARS ? redacted : redacted.substring(0, MAX_CHARS) + "…";
    }

    /** metadata 的键名本身已表明敏感时，整值替换，不做内容猜测。 */
    public static String value(String key, String value) {
        String normalized = key(key);
        if (SECRET_KEY.matcher(normalized).find()
                || com.hsbc.cmb.hk.dbb.automation.framework.common.security
                        .SensitiveDataSanitizer.isSensitiveBodyKey(key)) {
            return "<redacted>";
        }
        return text(value);
    }

    public static String key(String key) {
        if (key == null || key.isBlank()) {
            return "unknown";
        }
        String normalized = key.trim().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_.-]", "_");
        return normalized.isEmpty() ? "unknown" : normalized;
    }
}
