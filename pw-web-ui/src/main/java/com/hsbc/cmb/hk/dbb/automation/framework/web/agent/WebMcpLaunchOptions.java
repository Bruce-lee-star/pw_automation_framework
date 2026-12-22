package com.hsbc.cmb.hk.dbb.automation.framework.web.agent;

import com.microsoft.playwright.BrowserType;

import java.util.ArrayList;
import java.util.List;

/**
 * WebMCP 启动开关：<b>只有显式开启</b>时才给 Chromium 追加 {@code --enable-features=WebMCP}。
 *
 * <p>WebMCP 是浏览器实验特性，开启后页面可以注册工具并让驱动调用其脚本；默认必须关闭，
 * 避免回归执行的浏览器暴露额外页面能力面。开启方式（服务端、MCP client 无法自行开启）：</p>
 * <ul>
 *   <li>JVM 参数 {@code -Dpw.agent.webmcp.enabled=true}</li>
 *   <li>环境变量 {@code PW_AGENT_WEBMCP_ENABLED=true}</li>
 * </ul>
 *
 * <p>取值只认 {@code true}（忽略大小写）；其余值（含 {@code 1} / {@code yes}）都不开启，
 * 保持 fail-closed 的单一解释。</p>
 */
public final class WebMcpLaunchOptions {

    /** 开启 WebMCP 的系统属性名。 */
    public static final String ENABLED_PROPERTY = "pw.agent.webmcp.enabled";
    /** 开启 WebMCP 的环境变量名。 */
    public static final String ENABLED_ENV = "PW_AGENT_WEBMCP_ENABLED";

    private static final String FEATURE = "WebMCP";
    private static final String ENABLE_FEATURES_PREFIX = "--enable-features=";

    private WebMcpLaunchOptions() {
    }

    /** 是否显式开启（系统属性优先于环境变量）。 */
    public static boolean enabled() {
        String raw = System.getProperty(ENABLED_PROPERTY);
        if (raw == null || raw.isBlank()) {
            raw = System.getenv(ENABLED_ENV);
        }
        return raw != null && "true".equalsIgnoreCase(raw.trim());
    }

    /**
     * 开启时把 {@code WebMCP} 合并进启动参数（已有 {@code --enable-features} 则追加到同一 flag，
     * 避免重复 flag 的合并语义差异）；未开启时原样返回，绝不隐式修改调用方配置。
     *
     * @param options 原启动参数；{@code null} 原样返回
     */
    public static BrowserType.LaunchOptions apply(BrowserType.LaunchOptions options) {
        if (options == null || !enabled()) {
            return options;
        }
        List<String> args = options.args == null ? new ArrayList<>() : new ArrayList<>(options.args);
        List<String> features = new ArrayList<>();
        boolean hasWebMcp = false;
        int firstFlag = -1;
        for (int i = 0; i < args.size(); i++) {
            String arg = args.get(i);
            if (arg == null || !arg.startsWith(ENABLE_FEATURES_PREFIX)) {
                continue;
            }
            if (firstFlag < 0) {
                firstFlag = i;
            }
            for (String raw : arg.substring(ENABLE_FEATURES_PREFIX.length()).split(",")) {
                String feature = raw.trim();
                if (feature.isEmpty()) {
                    continue;
                }
                if (FEATURE.equalsIgnoreCase(feature)) {
                    if (!hasWebMcp) {
                        features.add(FEATURE);
                        hasWebMcp = true;
                    }
                } else if (!features.contains(feature)) {
                    features.add(feature);
                }
            }
            args.remove(i);
            i--;
        }
        if (!hasWebMcp) {
            features.add(FEATURE);
        }
        String merged = ENABLE_FEATURES_PREFIX + String.join(",", features);
        if (firstFlag < 0) {
            args.add(merged);
        } else {
            args.add(firstFlag, merged);
        }
        return options.setArgs(args);
    }
}
