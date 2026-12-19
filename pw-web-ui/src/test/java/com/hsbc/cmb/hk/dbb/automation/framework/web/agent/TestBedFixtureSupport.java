package com.hsbc.cmb.hk.dbb.automation.framework.web.agent;

import com.hsbc.cmb.hk.dbb.automation.framework.bridge.mcp.McpConfig;
import com.microsoft.playwright.BrowserType;

import java.net.URL;
import java.nio.file.Path;
import java.nio.file.Paths;

final class TestBedFixtureSupport {

    private TestBedFixtureSupport() {
    }

    static String url(Class<?> owner, String resourcePath) {
        URL resource = owner.getResource(resourcePath);
        if (resource == null) {
            throw new IllegalStateException("Test fixture is missing: " + resourcePath);
        }
        try {
            Path fixture = Paths.get(resource.toURI()).toRealPath();
            Path parent = fixture.toAbsolutePath().getParent();
            if (parent == null) {
                throw new IllegalStateException("Test fixture has no parent directory: " + resourcePath);
            }
            String root = parent.toString();
            System.setProperty(RedirectValidationPolicy.FILE_ROOT_KEY, root);
            //  同一份 fixture 同时声明给 MCP 桥：file scheme 与根目录仍由测试进程显式给出。
            System.setProperty(McpConfig.OUTBOUND_SCHEMES_PROPERTY, "http,https,file");
            System.setProperty(McpConfig.OUTBOUND_FILE_ROOTS_PROPERTY, root);
            System.setProperty(McpConfig.OUTBOUND_TEST_ALLOW_LOOPBACK_PROPERTY, "true");
            return fixture.toUri().toString();
        } catch (Exception e) {
            throw new IllegalStateException("Cannot resolve test fixture: " + resourcePath, e);
        }
    }

    /**
     * 本机浏览器启动参数：统一交给 {@link BrowserTestConfig} 按配置层解析。
     * 未配置且本机未探测到浏览器时返回 {@code null}，由用例自行 assume 跳过。
     */
    static BrowserType.LaunchOptions localBrowserOptions() {
        return BrowserTestConfig.fromSystem().launchOptions();
    }
}
