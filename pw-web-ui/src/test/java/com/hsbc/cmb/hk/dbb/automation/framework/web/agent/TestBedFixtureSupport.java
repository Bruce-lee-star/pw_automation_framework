package com.hsbc.cmb.hk.dbb.automation.framework.web.agent;

import com.microsoft.playwright.BrowserType;

import java.net.URL;
import java.nio.file.Files;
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
            System.setProperty(RedirectValidationPolicy.FILE_ROOT_KEY, fixture.getParent().toString());
            return fixture.toUri().toString();
        } catch (Exception e) {
            throw new IllegalStateException("Cannot resolve test fixture: " + resourcePath, e);
        }
    }

    /**
     * 本机浏览器启动参数：优先 Chrome、其次 Edge，都没有时返回 {@code null}
     * （交给框架配置回退自带 chromium，由用例自行 assume 跳过）。
     */
    static BrowserType.LaunchOptions localBrowserOptions() {
        BrowserType.LaunchOptions options = new BrowserType.LaunchOptions().setHeadless(true);
        String chrome = firstExisting(
                "C:/Program Files/Google/Chrome/Application/chrome.exe",
                "C:/Program Files (x86)/Google/Chrome/Application/chrome.exe");
        if (chrome != null) {
            return options.setChannel("chrome").setExecutablePath(Path.of(chrome));
        }
        String edge = firstExisting(
                "C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe",
                "C:/Program Files/Microsoft/Edge/Application/msedge.exe");
        if (edge != null) {
            return options.setChannel("msedge").setExecutablePath(Path.of(edge));
        }
        return null;
    }

    private static String firstExisting(String... paths) {
        for (String path : paths) {
            if (Files.isRegularFile(Path.of(path))) {
                return path;
            }
        }
        return null;
    }
}
