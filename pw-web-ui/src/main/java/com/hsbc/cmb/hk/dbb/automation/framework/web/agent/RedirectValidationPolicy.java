package com.hsbc.cmb.hk.dbb.automation.framework.web.agent;

import com.hsbc.cmb.hk.dbb.automation.framework.common.config.ConfigReader;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Predicate;

/**
 * 每跳重定向校验策略（R3 运行期落点，fail-closed）。
 *
 * <p>与 {@link RouteTestBedHarness#rejectNonSandboxTarget(String)} 共用同一套沙箱策略：
 * file URL 必须位于显式 fixture 根目录，网络请求必须匹配完整的 HTTP(S) origin。
 * 该策略把判定从
 * "仅首跳目标"扩展到"<b>链上每一跳</b>"以及所有类别的请求 —— 包括服务端 302/307 重定向目标、
 * 子资源（CSS/JS/图片）、iframe、弹窗与下载。任何一跳命中非沙箱主机即整体拒绝，
 * 防止"首跳指向沙箱、重定向逃逸到生产"的绕过（R3 的核心威胁）。</p>
 *
 * <p><b>铁律：fail-closed</b>。允许 origin 列表为空时拒绝所有网络目标；
 * file fixture 根目录未配置时拒绝所有 file URL；
 * URL 无法解析 → 拒绝；列表项空白 → 忽略。本类为纯函数、无状态、线程安全，
 * 可由靶场路由拦截器逐请求同步调用，也可由诊断层对重定向链做离链断言。</p>
 */
public final class RedirectValidationPolicy {

    /** 完整 origin 白名单，例如 {@code https://sandbox.example.com:8443}。 */
    static final String ALLOWED_ORIGINS_KEY = "pw.agent.testbed.allowedOrigins";
    /** 本地 fixture 根目录；仅允许其真实路径下的普通文件。 */
    static final String FILE_ROOT_KEY = "pw.agent.testbed.fixtureRoot";

    private RedirectValidationPolicy() {
    }

    /**
     * 靶场重定向守卫模式。
     *
     * <ul>
     *   <li>{@link #STRICT}（默认）：在 BrowserContext 层拦截请求，拒绝未批准 origin；
     *       同时阻止 Service Worker 绕过请求路由。</li>
     *   <li>{@link #WARN}：仅用于明确接受网络风险的兼容场景，不执行出站阻断；启用时 harness 会告警。</li>
     * </ul>
     */
    public enum RedirectGuardMode {
        /** 仅在明确兼容模式下放行，企业出站由网络层兜底。 */
        WARN,
        /** 默认：硬阻断未批准 origin。 */
        STRICT
    }

    /** 靶场重定向守卫模式配置键，默认 {@link RedirectGuardMode#STRICT}。 */
    static final String REDIRECT_GUARD_KEY = "pw.agent.testbed.redirectGuard";

    /**
     * 解析当前守卫模式。仅显式配置 {@code warn} 才关闭阻断；空白/未知值一律采用严格模式。
     */
    public static RedirectGuardMode guardMode() {
        String v = ConfigReader.getProperty(REDIRECT_GUARD_KEY, "strict").trim().toLowerCase(Locale.ROOT);
        return "warn".equals(v) ? RedirectGuardMode.WARN : RedirectGuardMode.STRICT;
    }

    /**
     * 判定单个请求 URL 是否落入沙箱。
     *
     * @param url 请求 URL（可为 null / 空白）
     * @return 允许返回 {@code true}；拒绝（含解析失败 / 非沙箱 / 空白）返回 {@code false}
     */
    public static boolean isSandboxUrl(String url) {
        if (url == null || url.isBlank()) {
            return false;
        }
        try {
            URI uri = new URI(url);
            String scheme = uri.getScheme();
            if (scheme == null) {
                return false;
            }
            if ("file".equalsIgnoreCase(scheme)) {
                return isAllowedFileUrl(uri);
            }
            String origin = originKey(uri);
            return origin != null && allowedOrigins().contains(origin);
        } catch (URISyntaxException | IllegalArgumentException e) {
            return false;
        }
    }

    /** WebSocket upgrades use the same approved HTTP(S) origin as their ws/wss counterparts. */
    public static boolean isSandboxWebSocketUrl(String url) {
        if (url == null || url.isBlank()) {
            return false;
        }
        try {
            URI uri = new URI(url);
            String origin = webSocketOriginKey(uri);
            return origin != null && allowedOrigins().contains(origin);
        } catch (URISyntaxException | IllegalArgumentException e) {
            return false;
        }
    }

    /**
     * 与靶场守卫模式对齐的 WebSocket connectToServer 出站策略：
     * STRICT（默认）仅放行沙箱 origin；WARN 兼容模式放行（企业出站由网络层兜底）。
     * 可注入 {@code WebSocketMockOptions.Builder#connectPolicy(Predicate)} 复用同一判据。
     */
    public static Predicate<String> webSocketConnectPolicy() {
        return url -> guardMode() != RedirectGuardMode.STRICT || isSandboxWebSocketUrl(url);
    }

    /**
     * 仅按沙箱白名单判定 WebSocket URL 的纯策略（不受 guardMode 影响，供显式严格场景使用）。
     */
    public static Predicate<String> sandboxWebSocketOnly() {
        return RedirectValidationPolicy::isSandboxWebSocketUrl;
    }

    private static boolean isAllowedFileUrl(URI uri) {
        if (uri.getRawAuthority() != null && !uri.getRawAuthority().isEmpty()) {
            return false;
        }
        String rootValue = ConfigReader.getProperty(FILE_ROOT_KEY, "").trim();
        if (rootValue.isEmpty()) {
            return false;
        }
        try {
            Path root = Path.of(rootValue).toAbsolutePath().normalize().toRealPath();
            URI filePath = new URI("file", null, uri.getPath(), null);
            Path target = Path.of(filePath).toRealPath();
            return Files.isDirectory(root) && Files.isRegularFile(target) && target.startsWith(root);
        } catch (IOException | URISyntaxException | IllegalArgumentException e) {
            return false;
        }
    }

    private static Set<String> allowedOrigins() {
        String raw = ConfigReader.getProperty(ALLOWED_ORIGINS_KEY, "");
        if (raw.isBlank()) {
            return Set.of();
        }
        Set<String> origins = new LinkedHashSet<>();
        for (String item : raw.split(",")) {
            String value = item.trim();
            if (!value.isEmpty()) {
                try {
                    URI uri = new URI(value);
                    String origin = originKey(uri);
                    if (origin == null || uri.getRawUserInfo() != null
                            || uri.getRawQuery() != null || uri.getRawFragment() != null
                            || (uri.getRawPath() != null && !uri.getRawPath().isEmpty()
                                    && !"/".equals(uri.getRawPath()))) {
                        throw new IllegalArgumentException("expected an HTTP(S) origin: " + value);
                    }
                    origins.add(origin);
                } catch (URISyntaxException e) {
                    throw new IllegalArgumentException("invalid allowed origin: " + value, e);
                }
            }
        }
        return Set.copyOf(origins);
    }

    private static String originKey(URI uri) {
        String scheme = uri.getScheme();
        if (scheme == null) {
            return null;
        }
        scheme = scheme.toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            return null;
        }
        return originKey(uri, scheme);
    }

    private static String webSocketOriginKey(URI uri) {
        String scheme = uri.getScheme();
        if (scheme == null) {
            return null;
        }
        scheme = scheme.toLowerCase(Locale.ROOT);
        if ("ws".equals(scheme)) {
            return originKey(uri, "http");
        }
        if ("wss".equals(scheme)) {
            return originKey(uri, "https");
        }
        return null;
    }

    private static String originKey(URI uri, String scheme) {
        String host = stripBrackets(uri.getHost());
        if (host == null || uri.getRawUserInfo() != null) {
            return null;
        }
        int port = uri.getPort();
        if (port == 0 || port > 65535) {
            return null;
        }
        if (port < 0) {
            port = "https".equals(scheme) ? 443 : 80;
        }
        String normalizedHost = host.toLowerCase(Locale.ROOT);
        if (normalizedHost.contains(":")) {
            normalizedHost = "[" + normalizedHost + "]";
        }
        return scheme + "://" + normalizedHost + ":" + port;
    }

    /**
     * 逐跳校验整条重定向链（index 0 = 首跳，末位 = 链尾）。
     *
     * @param redirectChain 有序的重定向链 URL 列表（首跳在前）；可为 null
     * @return 拒绝时返回首个逃逸跳的索引（≥0）；全链均落沙箱返回 {@code -1}；
     *         {@code redirectChain} 为 null 视为逃逸，返回 {@code 0}（fail-closed）
     */
    public static int firstEscapeHop(List<String> redirectChain) {
        if (redirectChain == null) {
            return 0;
        }
        for (int i = 0; i < redirectChain.size(); i++) {
            if (!isSandboxUrl(redirectChain.get(i))) {
                return i;
            }
        }
        return -1;
    }

    /** IPv6 字面量在 {@link URI#getHost()} 中带方括号，去掉以便与 allow-list / loopback 判定一致。 */
    private static String stripBrackets(String host) {
        if (host == null) {
            return null;
        }
        if (host.startsWith("[") && host.endsWith("]")) {
            return host.substring(1, host.length() - 1);
        }
        return host;
    }
}
