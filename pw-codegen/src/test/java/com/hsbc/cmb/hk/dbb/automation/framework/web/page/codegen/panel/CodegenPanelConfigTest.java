package com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.panel;

import com.sun.net.httpserver.HttpContext;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpPrincipal;
import com.sun.net.httpserver.Headers;
import org.junit.After;
import org.junit.Assert;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.stream.Stream;

/**
 * 面板浏览器来源契约：复用框架主浏览器的 channel / 可执行路径；Firefox/WebKit 不支持 CDP，
 * 不再套用 Chromium 的启动配置（面板由 {@code CodegenPanelManager.open} 直接拒绝）。
 */
public class CodegenPanelConfigTest {

    private static final String TYPE = "playwright.browser.type";
    private static final String CHANNEL = "playwright.browser.channel";
    private static final String CHROME_EXE = "playwright.browser.chrome.executablePath";
    private static final String EDGE_EXE = "playwright.browser.edge.executablePath";

    private String prevType;
    private String prevChannel;
    private String prevChrome;
    private String prevEdge;

    @Before
    public void remember() {
        prevType = System.getProperty(TYPE);
        prevChannel = System.getProperty(CHANNEL);
        prevChrome = System.getProperty(CHROME_EXE);
        prevEdge = System.getProperty(EDGE_EXE);
    }

    @After
    public void restore() {
        restore(TYPE, prevType);
        restore(CHANNEL, prevChannel);
        restore(CHROME_EXE, prevChrome);
        restore(EDGE_EXE, prevEdge);
    }

    @Test
    public void chromiumUsesFrameworkChannelAndExecutablePath() {
        System.setProperty(TYPE, "chromium");
        System.setProperty(CHANNEL, "chrome");
        System.setProperty(CHROME_EXE, "C:/chrome.exe");

        CodegenPanelConfig cfg = CodegenPanelConfig.fromSystem();

        Assert.assertEquals("chromium", cfg.browserType());
        Assert.assertEquals("chrome", cfg.browserChannel());
        Assert.assertEquals("C:/chrome.exe", cfg.browserExecutablePath());
    }

    @Test
    public void edgeUsesEdgeExecutablePath() {
        System.setProperty(TYPE, "chromium");
        System.setProperty(CHANNEL, "msedge");
        System.setProperty(EDGE_EXE, "C:/msedge.exe");

        CodegenPanelConfig cfg = CodegenPanelConfig.fromSystem();

        Assert.assertEquals("msedge", cfg.browserChannel());
        Assert.assertEquals("C:/msedge.exe", cfg.browserExecutablePath());
    }

    @Test
    public void firefoxAndWebkitClearChromiumOptions() {
        System.setProperty(TYPE, "firefox");
        System.setProperty(CHANNEL, "chrome");
        System.setProperty(CHROME_EXE, "C:/chrome.exe");

        CodegenPanelConfig cfg = CodegenPanelConfig.fromSystem();

        Assert.assertEquals("firefox", cfg.browserType());
        Assert.assertNull(cfg.browserChannel());
        Assert.assertNull(cfg.browserExecutablePath());
    }

    /** effective browser 是唯一权威：配置文件仍写 chromium 时，也不能给 firefox 面板套 Chromium 配置。 */
    @Test
    public void effectiveFirefoxBrowserTypeIsRejectedEvenWhenConfigSaysChromium() {
        System.setProperty(TYPE, "chromium");
        System.setProperty(CHANNEL, "chrome");
        System.setProperty(CHROME_EXE, "C:/chrome.exe");

        CodegenPanelConfig cfg = CodegenPanelConfig.fromEffectiveBrowser("firefox");

        Assert.assertEquals("firefox", cfg.browserType());
        Assert.assertFalse(CodegenPanelConfig.isChromiumFamily(cfg.browserType()));
        Assert.assertNull(cfg.browserChannel());
        Assert.assertNull(cfg.browserExecutablePath());
    }

    /** effective browser 覆盖配置文件：channel/executablePath 必须按 effective type 解析。 */
    @Test
    public void effectiveBrowserTypeWinsOverConfigFileForChannelSelection() {
        System.setProperty(TYPE, "firefox");
        System.setProperty(CHANNEL, "chrome");
        System.setProperty(CHROME_EXE, "C:/chrome.exe");

        CodegenPanelConfig chromium = CodegenPanelConfig.fromEffectiveBrowser("chromium");
        Assert.assertEquals("chromium", chromium.browserType());
        Assert.assertEquals("chrome", chromium.browserChannel());
        Assert.assertEquals("C:/chrome.exe", chromium.browserExecutablePath());

        CodegenPanelConfig firefox = CodegenPanelConfig.fromEffectiveBrowser("firefox");
        Assert.assertEquals("firefox", firefox.browserType());
        Assert.assertNull(firefox.browserChannel());
        Assert.assertNull(firefox.browserExecutablePath());
    }

    @Test
    public void isChromiumFamilyRecognizesVariants() {
        Assert.assertTrue(CodegenPanelConfig.isChromiumFamily(null));
        Assert.assertTrue(CodegenPanelConfig.isChromiumFamily("chromium"));
        Assert.assertTrue(CodegenPanelConfig.isChromiumFamily("chrome"));
        Assert.assertTrue(CodegenPanelConfig.isChromiumFamily("msedge"));
        Assert.assertFalse(CodegenPanelConfig.isChromiumFamily("firefox"));
        Assert.assertFalse(CodegenPanelConfig.isChromiumFamily("webkit"));
    }

    /** 面板打开路径基于 effective browser 拒绝 CDP 不可用浏览器，而不是配置文件里的 chromium。 */
    @Test
    public void panelOpenRejectsEffectiveFirefoxEvenWhenConfigSaysChromium() {
        System.setProperty(TYPE, "chromium");
        try {
            CodegenPanelManager.instance().open(null, null, null, "firefox");
            Assert.fail("effective browser=firefox 必须明确拒绝启动 Chromium 面板");
        } catch (IllegalStateException expected) {
            Assert.assertTrue("异常须说明 effective browser，不得只报配置文件值",
                    expected.getMessage() != null && expected.getMessage().contains("firefox"));
        }
    }

    /** O4：三栏一次推送，后台 tab 只缓存不渲染。 */
    @Test
    public void codePushIsBatchedAndOnlyActiveTabRenders() throws Exception {
        String js;
        try (InputStream in = getClass().getClassLoader().getResourceAsStream("codegen/panel.js")) {
            Assert.assertNotNull("panel.js must be on test classpath", in);
            js = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }

        Assert.assertTrue("必须有批量推送入口", js.contains("window.__onCodeBatch"));
        Assert.assertTrue("命令入队必须主动唤醒 Java，而非纯定时轮询",
                js.contains("window.__codegenCmdWake()"));
        Assert.assertTrue("后台 tab 只改选中块，不 setValue",
                js.contains("if (tab === activeTab) renderCodeArea(tab);"));
        Assert.assertTrue("切回 tab 时必须补渲染", js.contains("function activateTab(tab)")
                && js.contains("renderCodeArea(tab);"));

        String html;
        try (InputStream in = getClass().getClassLoader().getResourceAsStream("codegen/panel.html")) {
            Assert.assertNotNull("panel.html must be on test classpath", in);
            html = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        Assert.assertTrue("P2-04：面板需按类型分别设置 dialog 策略",
                html.contains("sel-dialog-alert") && html.contains("sel-dialog-confirm")
                        && html.contains("sel-dialog-prompt"));
        Assert.assertTrue("按类型策略需合并成一次命令发送",
                js.contains("send('dialogPolicy', ['alert', 'confirm', 'prompt']"));
    }

    /** 面板 HTTP server 不得跟随 serveDir 内的符号链接读取目录外文件。 */
    @Test
    public void panelServerRejectsSymlinkedResource() throws Exception {
        Path serveDir = Files.createTempDirectory("panel-serve-");
        Path outsideDir = Files.createTempDirectory("panel-outside-");
        try {
            Path secret = outsideDir.resolve("secret.txt");
            Files.writeString(secret, "SHOULD_NOT_LEAK");
            Path link = serveDir.resolve("leak.txt");
            createSymlinkOrSkip(link, secret);

            FakeExchange exchange = new FakeExchange(URI.create("/leak.txt"));
            Method method = CodegenPanelManager.class.getDeclaredMethod(
                    "servePanelFile", HttpExchange.class, Path.class);
            method.setAccessible(true);

            method.invoke(null, exchange, serveDir);

            Assert.assertEquals(404, exchange.status);
            Assert.assertEquals(-1L, exchange.responseLength);
            Assert.assertFalse("拒绝路径不得读取响应体，更不得回显文件", exchange.bodyRequested);
        } finally {
            deleteTree(serveDir);
            deleteTree(outsideDir);
        }
    }

    /** 固定目录导出不得通过已存在的符号链接写穿到 serveDir 之外。 */
    @Test
    public void panelExportDoesNotWriteThroughSymlink() throws Exception {
        Path exportDir = Files.createTempDirectory("panel-export-");
        Path outsideDir = Files.createTempDirectory("panel-export-outside-");
        try {
            Path outside = outsideDir.resolve("panel.html");
            Files.writeString(outside, "ORIGINAL");
            Path target = exportDir.resolve("panel.html");
            createSymlinkOrSkip(target, outside);

            Method export = PanelResource.class.getDeclaredMethod("export", String.class, Path.class);
            export.setAccessible(true);
            export.invoke(null, "panel.html", target);

            Assert.assertEquals("符号链接指向的目录外文件不得被覆盖", "ORIGINAL", Files.readString(outside));
            Assert.assertFalse("导出目标必须替换为真实文件，不得保留符号链接", Files.isSymbolicLink(target));
            String expected;
            try (InputStream in = getClass().getClassLoader().getResourceAsStream("codegen/panel.html")) {
                Assert.assertNotNull(in);
                expected = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
            Assert.assertEquals(expected, Files.readString(target));
        } finally {
            deleteTree(exportDir);
            deleteTree(outsideDir);
        }
    }

    private static void createSymlinkOrSkip(Path link, Path target) {
        try {
            Files.createSymbolicLink(link, target);
        } catch (Exception e) {
            Assume.assumeNoException("当前环境不允许创建符号链接，跳过", e);
        }
    }

    private static void deleteTree(Path root) throws Exception {
        if (root == null || !Files.exists(root)) return;
        try (Stream<Path> paths = Files.walk(root)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        }
    }

    /** 最小 HttpExchange 替身：只记录 servePanelFile 是否发送 404 与是否触碰响应体。 */
    private static final class FakeExchange extends HttpExchange {
        private final URI uri;
        private final Headers headers = new Headers();
        private final ByteArrayOutputStream body = new ByteArrayOutputStream();
        private int status = -1;
        private long responseLength = -2L;
        private boolean bodyRequested;

        private FakeExchange(URI uri) {
            this.uri = uri;
        }

        @Override public Headers getRequestHeaders() { return headers; }
        @Override public Headers getResponseHeaders() { return headers; }
        @Override public URI getRequestURI() { return uri; }
        @Override public String getRequestMethod() { return "GET"; }
        @Override public HttpContext getHttpContext() { return null; }
        @Override public void close() { }
        @Override public InputStream getRequestBody() { return new ByteArrayInputStream(new byte[0]); }
        @Override public OutputStream getResponseBody() {
            bodyRequested = true;
            return body;
        }
        @Override public void sendResponseHeaders(int code, long length) {
            this.status = code;
            this.responseLength = length;
        }
        @Override public InetSocketAddress getRemoteAddress() { return new InetSocketAddress("127.0.0.1", 0); }
        @Override public int getResponseCode() { return status; }
        @Override public InetSocketAddress getLocalAddress() { return new InetSocketAddress("127.0.0.1", 0); }
        @Override public String getProtocol() { return "HTTP/1.1"; }
        @Override public Object getAttribute(String name) { return null; }
        @Override public void setAttribute(String name, Object value) { }
        @Override public void setStreams(InputStream in, OutputStream out) { }
        @Override public HttpPrincipal getPrincipal() { return null; }
    }

    private static void restore(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }
}
