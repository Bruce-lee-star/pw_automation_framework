package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance;

import java.util.Locale;
import java.util.regex.Pattern;

/** 审计文本脱敏：只保留诊断价值，不把凭据或长正文写进审计。 */
public final class AuditRedactor {

    private static final int MAX_CHARS = 1000;
    private static final String SENSITIVE_WORDS =
            "token|password|passwd|secret|authorization|auth|bearer|credential"
                    + "|api[_-]?key|client[_-]?secret|access[_-]?key|value"
                    + "|session[_-]?id|cookie|set-cookie";
    private static final Pattern SECRET_ASSIGNMENT = Pattern.compile(
            "(?i)\\b(" + SENSITIVE_WORDS + ")\\s*[:=]\\s*"
                    + "(?:\"[^\"]*\"|'[^']*'|(?:bearer|basic|digest)\\s+[^\\s,;]+|[^\\s,;]+)");
    private static final Pattern AUTH_SCHEME_TOKEN =
            Pattern.compile("(?i)\\b(bearer|basic|digest)\\s+[^\\s,;]+");
    private static final Pattern SECRET_KEY = Pattern.compile("(?i)(" + SENSITIVE_WORDS + ")");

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
        if (key != null && SECRET_KEY.matcher(key).find()) {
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
