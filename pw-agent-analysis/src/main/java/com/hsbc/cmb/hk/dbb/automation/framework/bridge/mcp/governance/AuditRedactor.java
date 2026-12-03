package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.governance;

import java.util.Locale;
import java.util.regex.Pattern;

/** 审计文本脱敏：只保留诊断价值，不把凭据或长正文写进审计。 */
public final class AuditRedactor {

    private static final int MAX_CHARS = 1000;
    private static final Pattern SECRET_ASSIGNMENT = Pattern.compile(
            "(?i)\\b(token|password|passwd|secret|authorization|api[_-]?key|client[_-]?secret)\\s*[:=]\\s*[^\\s,;}\"']+");
    private static final Pattern SECRET_KEY = Pattern.compile(
            "(?i)(token|password|passwd|secret|authorization|api[_-]?key|client[_-]?secret)");

    private AuditRedactor() {
    }

    public static String text(String value) {
        if (value == null || value.isEmpty()) {
            return "";
        }
        String redacted = SECRET_ASSIGNMENT.matcher(value).replaceAll("$1=<redacted>");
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
