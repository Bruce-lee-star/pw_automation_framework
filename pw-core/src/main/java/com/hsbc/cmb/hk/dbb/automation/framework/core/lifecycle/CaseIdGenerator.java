package com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.Locale;

/**
 * caseId 的唯一生成口径（L2）。
 *
 * <p>格式沿用既有报告身份：{@code yyyyMMdd-HHmmss-<SHA-256 hex>}，因此 BDD 迁移到 L2
 * 后产物文件名与重试去重语义不变。冲突后缀（-2/-3）仍由消费层分配，不属于身份生成。</p>
 */
public final class CaseIdGenerator {

    private static final int MAX_SLUG_LEN = 60;
    private static final DateTimeFormatter DIRECTORY_TIMESTAMP =
            DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.ROOT);

    private CaseIdGenerator() {
    }

    /** BDD 身份：feature 文件名 + 行号 + 场景名。 */
    public static String bdd(String featureUri, int line, String scenarioName) {
        return bdd(featureUri, line, scenarioName, ZonedDateTime.now());
    }

    public static String bdd(String featureUri, int line, String scenarioName, ZonedDateTime timestamp) {
        String identity = featureBaseName(featureUri) + ":" + line + ":" + scenarioName;
        return timestampedId(identity, timestamp);
    }

    /** TDD 身份：类名#方法名[参数索引]；参数段可为空。 */
    public static String tdd(String className, String methodName) {
        return tdd(className, methodName, null);
    }

    public static String tdd(String className, String methodName, String parameterSuffix) {
        return tdd(className, methodName, parameterSuffix, ZonedDateTime.now());
    }

    public static String tdd(String className, String methodName, String parameterSuffix,
                             ZonedDateTime timestamp) {
        StringBuilder raw = new StringBuilder(text(className))
                .append('#')
                .append(text(methodName));
        if (parameterSuffix != null && !parameterSuffix.isBlank()) {
            raw.append('[').append(parameterSuffix.trim()).append(']');
        }
        return timestampedId(raw.toString(), timestamp);
    }

    public static String timestampedId(String rawId) {
        return timestampedId(rawId, ZonedDateTime.now());
    }

    public static String timestampedId(String rawId, ZonedDateTime timestamp) {
        ZonedDateTime effective = timestamp == null ? ZonedDateTime.now() : timestamp;
        return timestampedId(rawId, effective.format(DIRECTORY_TIMESTAMP));
    }

    private static String timestampedId(String rawId, String timestamp) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(text(rawId).getBytes(StandardCharsets.UTF_8));
            return timestamp + "-" + HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required by the Java runtime", e);
        }
    }

    /** feature 文件名去目录与扩展名，兼容正斜杠、反斜杠与 scheme。 */
    public static String featureBaseName(String featureUri) {
        if (featureUri == null || featureUri.isBlank()) {
            return "feature";
        }
        String s = featureUri.strip().replace('\\', '/');
        int scheme = s.indexOf(':');
        if (scheme >= 0) {
            s = s.substring(scheme + 1);
        }
        int slash = s.lastIndexOf('/');
        if (slash >= 0) {
            s = s.substring(slash + 1);
        }
        int dot = s.lastIndexOf('.');
        if (dot > 0) {
            s = s.substring(0, dot);
        }
        return s.isEmpty() ? "feature" : s;
    }

    /** slug 化：小写 + 折叠 + 限长。 */
    public static String slug(String raw) {
        if (raw == null || raw.isBlank()) {
            return "unnamed";
        }
        String s = raw.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-");
        s = s.replaceAll("^-+", "").replaceAll("-+$", "");
        if (s.length() > MAX_SLUG_LEN) {
            s = s.substring(0, MAX_SLUG_LEN).replaceAll("-+$", "");
        }
        return s.isEmpty() ? "unnamed" : s;
    }

    private static String text(String value) {
        return value == null ? "" : value;
    }
}
