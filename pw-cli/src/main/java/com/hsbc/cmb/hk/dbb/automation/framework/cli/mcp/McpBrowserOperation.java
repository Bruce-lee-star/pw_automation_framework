package com.hsbc.cmb.hk.dbb.automation.framework.cli.mcp;

import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpDistributionException;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpIdeConfigEditor;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpProjectConfig;
import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.distribution.McpProjectHome;
import com.hsbc.cmb.hk.dbb.automation.framework.cli.PwCli;

import java.io.IOException;
import java.io.PrintStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * {@code pw mcp browser on --origin ...}：把「打开浏览器靶场」这件事封装成一条命令。
 *
 * <p>存在两个互不兼容的白名单：骨架来源要 {@code host:port}，靶场要 {@code https://host:port}。
 * 与其让人记住这条约束，不如让命令生成一份独立配置 + 独立 server 条目，互不干扰。</p>
 */
public final class McpBrowserOperation {


    /** IDE 里浏览器链路的 server key。 */
    public static final String BROWSER_SERVER_KEY = "pw-browser";

    private McpBrowserOperation() {
    }

    /** 生成浏览器档配置并挂上第二条 server。 */
    public static int enable(McpRequest request, PrintStream out) throws IOException {
        Path base = McpProjectHome.configFile(request.repoRoot());
        if (!Files.isRegularFile(base)) {
            throw McpDistributionException.environment(
                    "missing " + base + ": run pw mcp setup first, then enable the browser profile");
        }
        String origin = normalizeOrigin(request.origin());
        McpProjectConfig baseConfig = McpProjectConfig.parse(base);
        McpProjectConfig browserConfig = new McpProjectConfig(
                McpProjectConfig.CURRENT_SCHEMA, baseConfig.version(), baseConfig.checksum(),
                new McpProjectConfig.Browser(true), List.of(origin), baseConfig.governance(),
                new McpProjectConfig.Audit("audit-browser"),
                new McpProjectConfig.Approval("approvals-browser", List.of("write"), "ide-runtime"),
                baseConfig.aliases(), baseConfig.redaction());

        Path browserPath = McpProjectHome.browserConfigFile(request.repoRoot());
        //  先做 IDE 只读预检：非稳定 pw-browser 且未给 --force 时，不得先覆盖浏览器档配置。
        McpIdeConfigEditor.rejectNonStableServer(McpProjectHome.clientConfigFile(request.repoRoot()),
                BROWSER_SERVER_KEY, browserPath.toAbsolutePath().normalize().toString(), request.force());
        browserConfig.write(browserPath);

        out.println("Browser profile ready: " + browserPath);
        out.println("  origins=" + origin + " (target allowlist, keep only this one)");
        out.println("  audit=" + browserConfig.audit().dir() + ", approval=" + browserConfig.approval().dir());
        if ("none".equalsIgnoreCase(request.ide())) {
            // The definition still gets written: the browser profile is only usable once the client
            // knows about the second server, and the repository must stay free of client files.
            Path clientConfig = McpPrintOperation.writeClientDefinition(request, out);
            out.println("Client config: " + clientConfig.toAbsolutePath().normalize()
                    + " - includes " + BROWSER_SERVER_KEY + "; re-import it in your client");
        } else {
            Path clientConfig = McpProjectHome.clientConfigFile(request.repoRoot());
            McpIdeConfigEditor.MergeResult merge = McpIdeConfigEditor.mergeServer(
                    clientConfig, BROWSER_SERVER_KEY,
                    browserPath.toAbsolutePath().normalize().toString(), request.force(), request.portable());
            out.println("Client config: " + clientConfig.toAbsolutePath().normalize() + " - " + merge.detail());
            out.println("next: restart the " + BROWSER_SERVER_KEY + " server in your client, then let it open the page");
        }
        return PwCli.EXIT_OK;
    }

    /**
     * 规范化靶场 origin：只接受 {@code http(s)://host[:port]}。
     *
     * <p>拒绝路径、查询串、通配符与 userinfo——白名单按 origin 精确匹配，带路径的值永远匹配不上，
     * 只会让人误以为"配了但没生效"。</p>
     */
    static String normalizeOrigin(String raw) {
        String value = raw == null ? "" : raw.trim();
        if (value.isEmpty()) {
            throw McpDistributionException.usage(
                    "browser on requires --origin, e.g. --origin https://sit.example.com:8443");
        }
        if (value.contains("*") || value.contains(" ")) {
            throw McpDistributionException.usage("origin must not contain wildcards or spaces: " + value);
        }
        URI uri;
        try {
            uri = new URI(value);
        } catch (URISyntaxException e) {
            throw McpDistributionException.usage("origin is not a valid URI: " + value);
        }
        String scheme = uri.getScheme();
        if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
            throw McpDistributionException.usage("origin must start with http:// or https://: " + value);
        }
        if (uri.getHost() == null || uri.getHost().isBlank()) {
            throw McpDistributionException.usage("origin has no host: " + value);
        }
        if (uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null) {
            throw McpDistributionException.usage("origin must not carry user info, query or fragment: " + value);
        }
        String path = uri.getRawPath();
        if (path != null && !path.isEmpty() && !"/".equals(path)) {
            throw McpDistributionException.usage("origin must not carry a path (allowlist matches scheme+host+port): " + value);
        }
        int port = uri.getPort();
        if (port > 65535) {
            throw McpDistributionException.usage("origin has an invalid port: " + value);
        }
        String schemeLower = scheme.toLowerCase(java.util.Locale.ROOT);
        String host = uri.getHost().toLowerCase(java.util.Locale.ROOT);
        return port == -1 ? schemeLower + "://" + host : schemeLower + "://" + host + ":" + port;
    }
}