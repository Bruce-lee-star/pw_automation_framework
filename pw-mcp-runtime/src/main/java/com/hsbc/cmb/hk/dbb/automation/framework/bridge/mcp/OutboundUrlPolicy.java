package com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * MCP 浏览器工具的出站目标护栏：桥侧 fail-closed，不把安全完全托付给可插拔宿主。
 *
 * <p>默认只放行 {@code http/https}，拒绝 userinfo、IP 直连（含回环与链路本地）、
 * {@code localhost} 与配置中的内部域名后缀。真实宿主仍会再做靶场校验；这里挡住的是
 * “第三方模型给出任意 URL”时最容易命中的 SSRF / 本地文件越权通道。</p>
 *
 * <p>{@code file} 不是默认能力：只有服务端显式把它加入
 * {@link McpConfig#OUTBOUND_SCHEMES_PROPERTY} 并配置 {@link McpConfig#OUTBOUND_FILE_ROOTS_PROPERTY}
 * 后才允许，且路径必须落在配置的 fixture 根下。配置只来自启动进程，客户端参数无法注入。</p>
 *
 * <p>本机测试进程可显式设置 {@link McpConfig#OUTBOUND_TEST_ALLOW_LOOPBACK_PROPERTY} 放行
 * {@code localhost} / {@code *.localhost} 与回环 IP；这仍只放行回环一类，不放行任意 IP 字面量。
 * 生产默认关闭。</p>
 */
public final class OutboundUrlPolicy {

    private static final Set<String> SUPPORTED_SCHEMES = Set.of("http", "https", "file");
    private static final Pattern IPV4_CANDIDATE = Pattern.compile("[0-9]+(?:\\.[0-9]+){0,3}");

    private OutboundUrlPolicy() {
    }

    /** 校验一个即将交给宿主打开的目标；不合法时抛出带修复方向的异常。 */
    public static void validate(String url) {
        if (url == null || url.isBlank()) {
            throw new IllegalArgumentException("outbound target is blank");
        }
        URI uri;
        try {
            uri = URI.create(url.trim());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("outbound target is malformed", e);
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!allowedSchemes().contains(scheme)) {
            throw new IllegalArgumentException("outbound scheme [" + scheme + "] is not allowed; "
                    + "configure the server-side " + McpConfig.OUTBOUND_SCHEMES_PROPERTY
                    + " only for an explicitly approved target class");
        }
        if (uri.getUserInfo() != null) {
            throw new IllegalArgumentException("userinfo is not allowed in an outbound target");
        }
        if ("file".equals(scheme)) {
            validateFileTarget(uri);
            return;
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("outbound target requires an explicit host");
        }
        String normalized = stripBrackets(host).toLowerCase(Locale.ROOT);
        boolean allowLoopback = McpConfig.outboundTestAllowLoopback();
        if (!allowLoopback && isLoopbackHostName(normalized)) {
            throw new IllegalArgumentException("loopback host names are not allowed");
        }
        if (isIpLiteral(normalized) && (!allowLoopback || !isLoopbackIpLiteral(normalized))) {
            throw new IllegalArgumentException(
                    "IP literals are not allowed (non-loopback, link-local and direct IP targets included)");
        }
        for (String suffix : McpConfig.internalHostSuffixes()) {
            String value = suffix.toLowerCase(Locale.ROOT);
            if (normalized.equals(value) || normalized.endsWith("." + value)) {
                throw new IllegalArgumentException("host matches a configured internal suffix");
            }
        }
    }

    private static void validateFileTarget(URI uri) {
        List<String> roots = McpConfig.outboundFileRoots();
        String authority = uri.getHost();
        if ((authority != null && !authority.isBlank()) || uri.getQuery() != null
                || uri.getFragment() != null) {
            throw new IllegalArgumentException("file targets must be plain local paths");
        }
        String rawPath = uri.getRawPath();
        String path = uri.getPath();
        if (path == null || path.isBlank() || roots.isEmpty()) {
            throw new IllegalArgumentException("file targets require configured fixture roots");
        }
        //  %2e%2e 会在 getPath() 里解码成 ..，必须在解码前后都拒绝，不能靠前缀比对漏过去。
        rejectDotDot(rawPath);
        rejectDotDot(path);
        String normalized = lexicalNormalize(path);
        for (String root : roots) {
            String candidate = root;
            if (!candidate.startsWith("/")) {
                candidate = "/" + candidate;
            }
            if (normalized.equals(lexicalNormalize(candidate))
                    || normalized.startsWith(lexicalNormalize(candidate) + "/")) {
                return;
            }
        }
        throw new IllegalArgumentException("file target is outside configured fixture roots");
    }

    private static void rejectDotDot(String path) {
        if (path == null) {
            return;
        }
        for (String segment : path.replace('\\', '/').split("/")) {
            if ("..".equals(segment)) {
                throw new IllegalArgumentException("file targets must not contain .. segments");
            }
        }
    }

    /** 纯词法规范化：只折叠空段与 "."，绝不解析符号链接，也不做平台相关路径转换。 */
    private static String lexicalNormalize(String path) {
        List<String> segments = new ArrayList<>();
        for (String segment : path.replace('\\', '/').split("/")) {
            if (segment.isEmpty() || ".".equals(segment)) {
                continue;
            }
            segments.add(segment);
        }
        return "/" + String.join("/", segments);
    }

    private static Set<String> allowedSchemes() {
        List<String> configured = McpConfig.outboundSchemes();
        LinkedHashSet<String> schemes = new LinkedHashSet<>();
        for (String value : configured) {
            String scheme = value.toLowerCase(Locale.ROOT);
            if (!SUPPORTED_SCHEMES.contains(scheme)) {
                throw new IllegalStateException("unsupported outbound scheme configured: " + scheme);
            }
            schemes.add(scheme);
        }
        return Set.copyOf(schemes);
    }

    private static boolean isIpLiteral(String host) {
        String value = host;
        int zone = value.indexOf('%');
        if (zone > 0) {
            value = value.substring(0, zone);
        }
        if (value.indexOf(':') >= 0) {
            return true;
        }
        if (!IPV4_CANDIDATE.matcher(value).matches()) {
            return false;
        }
        try {
            //  只传给看起来是数字地址的 host，不对普通域名做 DNS 查询。
            InetAddress.getByName(value);
            return true;
        } catch (UnknownHostException e) {
            return false;
        }
    }

    private static boolean isLoopbackHostName(String host) {
        return "localhost".equals(host) || host.endsWith(".localhost");
    }

    /** 只对已判定为 IP 字面量的 host 做解析，不对普通域名触发 DNS。 */
    private static boolean isLoopbackIpLiteral(String host) {
        String value = host;
        int zone = value.indexOf('%');
        if (zone > 0) {
            value = value.substring(0, zone);
        }
        try {
            return InetAddress.getByName(value).isLoopbackAddress();
        } catch (UnknownHostException e) {
            return false;
        }
    }

    private static String stripBrackets(String host) {
        return host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
    }
}
