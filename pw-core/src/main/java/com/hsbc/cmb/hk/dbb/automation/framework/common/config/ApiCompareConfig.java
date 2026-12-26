package com.hsbc.cmb.hk.dbb.automation.framework.common.config;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * API Baseline/Target 对比配置门面。
 *
 * <p>只新增 {@code api.compare.target.base-uri} 一个公开配置键；基地址继续复用现有默认
 * Host 语义（{@code FULL_HOST_URL} 优先，否则 {@code api.base.uri.default}）。</p>
 */
public final class ApiCompareConfig {

    /** 现有默认 Host 覆盖键（由 ApiHostResolver/ConfigReader 读取，未登记 ConfigRegistry）。 */
    public static final String FULL_HOST_URL_KEY = "FULL_HOST_URL";

    /** 内部迁移忽略路径键（架构约定不登记 ConfigRegistry，由 ConfigReader 读取）。 */
    public static final String MIGRATION_IGNORE_PATHS_KEY = "api.migration.ignore.paths";

    private ApiCompareConfig() {
    }

    public static boolean enabled() {
        return !targetBaseUri().isEmpty();
    }

    /** 编排器注入的轮次环境变量；不是配置键。 */
    public static final String PHASE_ENV = "PW_API_COMPARE_PHASE";

    /**
     * 迁移证据采集是否激活：配置了对比目标地址（用户意图）或处于编排器注入的对比轮次。
     * 不再需要单独的开关配置；默认不配置时零采集开销。
     */
    public static boolean captureActive() {
        if (enabled()) {
            return true;
        }
        String phase = System.getenv(PHASE_ENV);
        return phase != null && !phase.isBlank();
    }

    public static String targetBaseUri() {
        return trimToEmpty(ConfigRegistry.API_COMPARE_TARGET_BASE_URI.stringValue());
    }

    public static String baselineBaseUri() {
        String override = trimToEmpty(ConfigReader.getProperty(FULL_HOST_URL_KEY));
        if (!override.isEmpty()) {
            return override;
        }
        return trimToEmpty(ConfigRegistry.API_API_BASE_URI_DEFAULT.stringValue());
    }

    /**
     * 全局脱敏字段/路径配置（逗号分隔）。
     *
     * <p>条目为裸字段名时匹配任意层级同名字段；包含 {@code .} 或 {@code [} 时按路径匹配，
     * 可带 {@code request.body.} / {@code response.body.} / {@code request.headers.} 等作用域前缀。</p>
     */
    public static List<String> redactRules() {
        return csv(ConfigRegistry.API_COMPARE_REDACT.stringValue());
    }

    /**
     * 全局忽略路径（逗号分隔，大小写不敏感；裸字段名匹配任意层级）。
     *
     * <p>命中差异归 {@code IGNORED}，仅在报告列字段名与来源，不影响裁决；
     * 例如 {@code api.migration.ignore.paths=date} 忽略 HTTP {@code Date} 响应头。</p>
     */
    public static List<String> ignorePaths() {
        return csv(ConfigReader.getProperty(MIGRATION_IGNORE_PATHS_KEY));
    }

    private static List<String> csv(String raw) {
        String value = trimToEmpty(raw);
        if (value.isEmpty()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (String item : value.split(",")) {
            String trimmed = item.trim();
            if (!trimmed.isEmpty()) {
                out.add(trimmed);
            }
        }
        return List.copyOf(out);
    }

    /**
     * 规范化并校验 base URI：只允许 http/https，拒绝 query/fragment/userinfo。
     *
     * @param raw 原始配置值
     * @return 去掉末尾斜杠后的 base URI
     * @throws IllegalArgumentException 非法 URI
     */
    public static String normalizeBaseUri(String raw) {
        String value = trimToEmpty(raw);
        if (value.isEmpty()) {
            throw new IllegalArgumentException("base URI must not be blank");
        }
        URI uri;
        try {
            uri = new URI(value);
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException("invalid base URI: " + value, e);
        }
        String scheme = uri.getScheme();
        if (scheme == null || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))) {
            throw new IllegalArgumentException("base URI must use http or https: " + value);
        }
        if (uri.getHost() == null || uri.getHost().isBlank()) {
            throw new IllegalArgumentException("base URI must include host: " + value);
        }
        if (uri.getRawQuery() != null || uri.getRawFragment() != null || uri.getRawUserInfo() != null) {
            throw new IllegalArgumentException("base URI must not contain userinfo, query or fragment: " + value);
        }
        scheme = scheme.toLowerCase(Locale.ROOT);
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        int port = uri.getPort();
        boolean defaultPort = ("http".equals(scheme) && port == 80)
                || ("https".equals(scheme) && port == 443);
        if (defaultPort) {
            port = -1;
        }
        String rawPath = uri.getRawPath() == null ? "" : uri.getRawPath();
        while (rawPath.endsWith("/") && !rawPath.isEmpty()) {
            rawPath = rawPath.substring(0, rawPath.length() - 1);
        }
        String authorityHost = host.indexOf(':') >= 0 && !host.startsWith("[")
                ? "[" + host + "]" : host;
        String authority = port >= 0 ? authorityHost + ":" + port : authorityHost;
        return scheme + "://" + authority + rawPath;
    }

    private static String trimToEmpty(String value) {
        return value == null ? "" : value.trim();
    }

    /**
     * 同址判定：scheme/host 大小写归一、默认端口等价、末尾斜杠等价；
     * path 保持大小写敏感（URL path 大小写通常语义不同）。
     */
    public static boolean sameBaseUri(String left, String right) {
        return normalizeBaseUri(left).equals(normalizeBaseUri(right));
    }
}