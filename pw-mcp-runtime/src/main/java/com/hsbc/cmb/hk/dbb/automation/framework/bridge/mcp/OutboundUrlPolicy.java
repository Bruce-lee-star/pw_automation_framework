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
 *
 * <p>域名本地解析失败默认拒绝（fail-closed）。只有明确配置
 * {@link McpConfig#OUTBOUND_ALLOW_UNRESOLVED_HOST_PROPERTY}、由企业代理或受控 DNS 统一解析时，
 * 才把解析失败交给下游；该开关不接受客户端参数注入。</p>
 */
public final class OutboundUrlPolicy {

    private static final Set<String> SUPPORTED_SCHEMES = Set.of("http", "https", "file");
    private static final Pattern IPV4_CANDIDATE = Pattern.compile("[0-9]+(?:\\.[0-9]+){0,3}");
    /** WHATWG 认可的 IPv4 单段写法的形状：十进制、0x 十六进制。 */
    private static final Pattern IPV4_LABEL = Pattern.compile("(?:[0-9]+|0[xX][0-9a-fA-F]+)");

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
        String normalized = normalizeHost(host);
        boolean allowLoopback = McpConfig.outboundTestAllowLoopback();
        if (!allowLoopback && isLoopbackHostName(normalized)) {
            throw new IllegalArgumentException("loopback host names are not allowed");
        }
        if (isIpLiteral(normalized) && (!allowLoopback || !isLoopbackIpLiteral(normalized))) {
            throw new IllegalArgumentException(
                    "IP literals are not allowed (non-loopback, link-local and direct IP targets included)");
        }
        //  浏览器按 WHATWG 解析 IPv4，0x 十六进制、纯整数、前导零八进制都会被折叠成同一个地址；
        //  只认十进制点分四段，等于留了一条从 "看起来是域名" 直达回环/内网的路。
        if (looksLikeIpv4Notation(normalized) && !isCanonicalDottedQuad(normalized)) {
            throw new IllegalArgumentException("ambiguous numeric host notation is not allowed: " + normalized);
        }
        for (String suffix : McpConfig.internalHostSuffixes()) {
            if (McpConfig.hostMatchesSuffix(normalized, suffix)) {
                throw new IllegalArgumentException("host matches a configured internal suffix");
            }
        }
        //  前面的判断都只看字符串：一个攻击者域名可以"名字很无辜、解析到 127.0.0.1"。
        //  这里补上解析级判断，并解析两次比对——检查与使用之间的地址翻转就是 DNS rebinding。
        if (!isIpLiteral(normalized) && !allowLoopback) {
            validateResolvedAddress(normalized);
        }
    }

    /**
     * 解析级校验：域名解析出的每个地址都不得落在内部段，且两次解析必须一致。
     *
     * <p>解析不出来时<b>不放行也不拒绝</b>——企业代理/PAC 场景下本地 DNS 常常查不到、
     * 浏览器却能连上，把"查不到"当攻击会误伤正常用例。这种情况下留给宿主与靶场把关，
     * 并在 stderr 留一条可追溯的告警。</p>
     */
    private static void validateResolvedAddress(String host) {
        InetAddress[] first;
        try {
            first = InetAddress.getAllByName(host);
        } catch (UnknownHostException e) {
            if (McpConfig.outboundAllowUnresolvedHost()) {
                McpProtocol.diagWarn("outbound host cannot be resolved locally; delegated to a trusted egress proxy: "
                        + host);
                return;
            }
            throw new IllegalArgumentException("outbound host cannot be resolved: " + host
                    + "; fail-closed by default; only a trusted egress proxy may resolve it ("
                    + McpConfig.OUTBOUND_ALLOW_UNRESOLVED_HOST_PROPERTY + ")", e);
        }
        for (InetAddress address : first) {
            if (isBlockedAddress(address)) {
                throw new IllegalArgumentException(
                        "outbound host resolves to an internal address: " + host + " -> " + address.getHostAddress());
            }
        }
        InetAddress[] second;
        try {
            second = InetAddress.getAllByName(host);
        } catch (UnknownHostException e) {
            throw new IllegalArgumentException("outbound host resolution became inconsistent: " + host, e);
        }
        if (!sameAddresses(first, second)) {
            throw new IllegalArgumentException(
                    "outbound host resolution changed during validation (possible DNS rebinding): " + host);
        }
    }

    private static boolean sameAddresses(InetAddress[] left, InetAddress[] right) {
        Set<String> first = new LinkedHashSet<>();
        for (InetAddress address : left) {
            first.add(address.getHostAddress());
        }
        Set<String> second = new LinkedHashSet<>();
        for (InetAddress address : right) {
            second.add(address.getHostAddress());
        }
        return first.equals(second);
    }

    /**
     * 是否需要拒绝这个解析结果。
     *
     * <p>{@code isSiteLocalAddress} 只覆盖 IPv4 的 10/8、172.16/12、192.168/16；IPv6 的
     * {@code fc00::/7}（唯一本地地址）它不管，所以要单独判。CGNAT 的 100.64/10 与 240/4 保留段
     * 同样既不是私网也不是回环，靠标准 API 判断会漏。</p>
     */
    private static boolean isBlockedAddress(InetAddress address) {
        if (address.isLoopbackAddress() || address.isAnyLocalAddress()
                || address.isLinkLocalAddress() || address.isSiteLocalAddress()
                || address.isMulticastAddress()) {
            return true;
        }
        byte[] raw = address.getAddress();
        if (raw.length == 4) {
            int first = raw[0] & 0xFF;
            int second = raw[1] & 0xFF;
            return first == 0
                    || (first == 100 && second >= 64 && second <= 127)
                    || (first == 192 && second == 0 && (raw[2] & 0xFF) == 0)
                    || (first == 198 && (second == 18 || second == 19))
                    || first >= 240;
        }
        return (raw[0] & 0xFE) == 0xFC;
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
        return McpConfig.hostMatchesSuffix(host, "localhost");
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

    /** 大小写与根点归一：{@code localhost.} 与 {@code LOCALHOST} 是同一台机器。 */
    private static String normalizeHost(String host) {
        String value = stripBrackets(host).toLowerCase(Locale.ROOT);
        while (value.endsWith(".")) {
            value = value.substring(0, value.length() - 1);
        }
        return value;
    }

    /** host 是否用 IPv4 的任一记法写的；只判断形状，不做 DNS。 */
    private static boolean looksLikeIpv4Notation(String host) {
        String[] labels = host.split("\\.", -1);
        if (labels.length == 0 || labels.length > 4) {
            return false;
        }
        for (String label : labels) {
            if (!IPV4_LABEL.matcher(label).matches()) {
                return false;
            }
        }
        return true;
    }

    /** 唯一放行的写法：四段、无前导零、每段 0-255。 */
    private static boolean isCanonicalDottedQuad(String host) {
        String[] labels = host.split("\\.", -1);
        if (labels.length != 4) {
            return false;
        }
        for (String label : labels) {
            if (label.isEmpty() || label.length() > 3) {
                return false;
            }
            for (int index = 0; index < label.length(); index++) {
                if (!Character.isDigit(label.charAt(index))) {
                    return false;
                }
            }
            if (label.length() > 1 && label.charAt(0) == '0') {
                return false;
            }
            if (Integer.parseInt(label) > 255) {
                return false;
            }
        }
        return true;
    }
}
