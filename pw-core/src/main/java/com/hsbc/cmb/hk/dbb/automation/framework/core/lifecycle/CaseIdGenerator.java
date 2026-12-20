package com.hsbc.cmb.hk.dbb.automation.framework.core.lifecycle;

import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.OptionalLong;

/**
 * caseId 的唯一生成口径（L2）。
 *
 * <p>格式沿用既有报告身份：{@code yyyyMMdd-HHmmss-<SHA-256 hex>}，因此 BDD 迁移到 L2
 * 后产物文件名与重试去重语义不变。冲突后缀（-2/-3）仍由消费层分配，不属于身份生成。</p>
 */
public final class CaseIdGenerator {

    private static final int MAX_SLUG_LEN = 60;
    private static final int MAX_TOKEN_DEPTH = 8;
    private static final DateTimeFormatter DIRECTORY_TIMESTAMP =
            DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.ROOT);

    private CaseIdGenerator() {
    }

    /** BDD 身份：feature 文件名 + 行号 + 场景名。 */
    public static String bdd(String featureUri, int line, String scenarioName) {
        return bdd(featureUri, line, scenarioName, ZonedDateTime.now());
    }

    public static String bdd(String featureUri, int line, String scenarioName, ZonedDateTime timestamp) {
        String identity = featurePath(featureUri) + ":" + line + ":" + scenarioName;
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

    /**
     * 稳定逻辑键：BDD 用例由 feature 文件名 + 行号 + 场景名确定，跨轮执行不变。
     *
     * <p>不含时间戳、runId、engine；引擎/范式差异用前缀区分，参数化场景由调用方提供稳定参数标识。</p>
     */
    public static String logicalBdd(String featureUri, int line, String scenarioName) {
        return "BDD|" + escape(featurePath(featureUri)) + "|" + line + "|" + escape(text(scenarioName));
    }

    /** 稳定逻辑键：TDD 用例由类名 + 方法名 + 稳定参数标识确定。 */
    public static String logicalTdd(String className, String methodName, String parameterSuffix) {
        String param = parameterSuffix == null ? "" : parameterSuffix.trim();
        return "TDD|" + escape(text(className)) + "|" + escape(text(methodName)) + "|" + escape(param);
    }

    /** 缺省兜底：调用方没有 line / 参数信息时，按范式 + feature + scenario 生成逻辑键。 */
    public static String logical(CaseKind kind, String feature, String scenario) {
        String prefix = kind == CaseKind.BDD ? "BDD" : "TDD";
        return prefix + "|" + escape(text(feature)) + "|" + escape(text(scenario));
    }

    /**
     * 参数化用例的稳定后缀：只输出摘要，绝不把原始参数值写进 logicalCaseKey。
     *
     * <p>每个参数先按位置做带长度的类型编码，消除 {@code ["a-b","c"] / ["a","b-c"]} 与
     * {@code null / "null"} 这类碰撞；不可反射的 JDK 值对象改用显式 {@code toString()}
     * 稳定契约，未覆写 {@code toString()} 时仍只用类名，避免默认身份 hash / 时间戳
     * 跨轮漂移。runner 有 invocation index 时仍优先用 index。</p>
     */
    public static String stableParameterSuffix(Object[] parameters) {
        if (parameters == null || parameters.length == 0) {
            return "";
        }
        StringBuilder raw = new StringBuilder().append(parameters.length).append(';');
        for (int i = 0; i < parameters.length; i++) {
            String token = stableToken(parameters[i]);
            raw.append(i).append('|').append(token.length()).append('|').append(token).append(';');
        }
        return "p" + HexFormat.of().formatHex(digest(raw.toString())).substring(0, 16);
    }

    public static String stableParameterSuffix(List<?> parameters) {
        return stableParameterSuffix(parameters == null ? null : parameters.toArray());
    }

    private static String stableToken(Object value) {
        return stableToken(value, 0);
    }

    /**
     * 结构编码：数组 / Collection / Map / Optional / record / POJO 都按字段与位置递归编码，
     * 不再退化成类名，避免多行复杂参数落进同一个 logicalKey。JDK 模块内不可反射的类
     * 改用显式 {@code toString()} 编码；最终仍只进入摘要，不泄漏原值。
     */
    private static String stableToken(Object value, int depth) {
        if (value == null) {
            return "N";
        }
        if (depth >= MAX_TOKEN_DEPTH) {
            return "D:" + value.getClass().getName();
        }
        if (value instanceof String s) {
            return "S" + s.length() + ":" + s;
        }
        if (value instanceof Enum<?> e) {
            return "E:" + e.getDeclaringClass().getName() + ":" + e.name();
        }
        if (value instanceof Optional<?> optional) {
            return optional.isPresent() ? "P:" + stableToken(optional.get(), depth + 1) : "P:empty";
        }
        if (value instanceof OptionalInt optionalInt) {
            return optionalInt.isPresent() ? "PI:" + optionalInt.getAsInt() : "PI:empty";
        }
        if (value instanceof OptionalLong optionalLong) {
            return optionalLong.isPresent() ? "PL:" + optionalLong.getAsLong() : "PL:empty";
        }
        if (value instanceof OptionalDouble optionalDouble) {
            return optionalDouble.isPresent() ? "PD:" + optionalDouble.getAsDouble() : "PD:empty";
        }
        if (value instanceof Number || value instanceof Boolean || value instanceof Character
                || value instanceof java.time.temporal.TemporalAccessor || value instanceof java.util.UUID) {
            return "V:" + value.getClass().getName() + ":" + value;
        }
        if (value instanceof Map<?, ?> map) {
            List<String> entries = new ArrayList<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                entries.add(stableToken(entry.getKey(), depth + 1)
                        + "=" + stableToken(entry.getValue(), depth + 1));
            }
            entries.sort(Comparator.naturalOrder());
            return "M" + map.size() + "[" + String.join(",", entries) + "]";
        }
        if (value instanceof List<?> list) {
            List<String> tokens = new ArrayList<>();
            for (Object item : list) {
                tokens.add(stableToken(item, depth + 1));
            }
            return "L" + list.size() + "[" + String.join(",", tokens) + "]";
        }
        if (value instanceof Collection<?> collection) {
            List<String> tokens = new ArrayList<>();
            for (Object item : collection) {
                tokens.add(stableToken(item, depth + 1));
            }
            tokens.sort(Comparator.naturalOrder());
            return "C" + collection.size() + "[" + String.join(",", tokens) + "]";
        }
        Class<?> type = value.getClass();
        if (type.isArray()) {
            int length = Array.getLength(value);
            List<String> tokens = new ArrayList<>();
            for (int i = 0; i < length; i++) {
                tokens.add(stableToken(Array.get(value, i), depth + 1));
            }
            return "A" + length + "[" + String.join(",", tokens) + "]";
        }
        List<Field> fields = Arrays.stream(type.getDeclaredFields())
                .filter(field -> !Modifier.isStatic(field.getModifiers()) && !field.isSynthetic())
                .sorted(Comparator.comparing(Field::getName))
                .toList();
        if (fields.isEmpty()) {
            return "O:" + type.getName();
        }
        StringBuilder encoded = new StringBuilder(type.isRecord() ? "R:" : "O:")
                .append(type.getName()).append('{');
        try {
            for (Field field : fields) {
                field.setAccessible(true);
                encoded.append(field.getName()).append('=')
                        .append(stableToken(field.get(value), depth + 1)).append(';');
            }
            return encoded.append('}').toString();
        } catch (Throwable t) {
            return stableFallback(value, type);
        }
    }

    /**
     * JDK 模块内类拒绝 setAccessible 时的兜底：显式 toString 视为稳定值契约；
     * 仍使用 Object 默认 toString（含身份 hash）时只保留类名，维持跨轮稳定。
     */
    private static String stableFallback(Object value, Class<?> type) {
        if (usesObjectToString(type)) {
            return "O:" + type.getName();
        }
        try {
            String rendered = value.toString();
            String identity = type.getName() + "@" + Integer.toHexString(System.identityHashCode(value));
            if (rendered == null || rendered.isEmpty() || identity.equals(rendered)) {
                return "O:" + type.getName();
            }
            return "T:" + type.getName() + ":" + rendered.length() + ":" + rendered;
        } catch (Throwable t) {
            return "O:" + type.getName();
        }
    }

    private static boolean usesObjectToString(Class<?> type) {
        try {
            return type.getMethod("toString").getDeclaringClass() == Object.class;
        } catch (Throwable t) {
            return true;
        }
    }

    private static byte[] digest(String raw) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required by the Java runtime", e);
        }
    }

    /** 分隔符转义：避免用例名中的 {@code |} / {@code \} 破坏逻辑键结构。 */
    private static String escape(String value) {
        return text(value).trim().replace("\\", "\\\\").replace("|", "\\|");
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

    /** feature 完整相对路径（保留目录层级，去掉 scheme / 协议前缀 / 前导斜杠）。 */
    public static String featurePath(String featureUri) {
        if (featureUri == null || featureUri.isBlank()) {
            return "feature";
        }
        String s = featureUri.strip().replace('\\', '/');
        int scheme = s.indexOf(':');
        if (scheme >= 0) {
            s = s.substring(scheme + 1);
        }
        while (s.startsWith("/")) {
            s = s.substring(1);
        }
        int query = s.indexOf('?');
        if (query >= 0) {
            s = s.substring(0, query);
        }
        int fragment = s.indexOf('#');
        if (fragment >= 0) {
            s = s.substring(0, fragment);
        }
        return s.isEmpty() ? "feature" : s;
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
