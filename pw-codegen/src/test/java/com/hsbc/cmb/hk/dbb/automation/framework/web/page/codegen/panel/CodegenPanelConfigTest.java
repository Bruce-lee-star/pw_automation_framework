package com.hsbc.cmb.hk.dbb.automation.framework.web.page.codegen.panel;

import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;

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

    @Test
    public void isChromiumFamilyRecognizesVariants() {
        Assert.assertTrue(CodegenPanelConfig.isChromiumFamily(null));
        Assert.assertTrue(CodegenPanelConfig.isChromiumFamily("chromium"));
        Assert.assertTrue(CodegenPanelConfig.isChromiumFamily("chrome"));
        Assert.assertTrue(CodegenPanelConfig.isChromiumFamily("msedge"));
        Assert.assertFalse(CodegenPanelConfig.isChromiumFamily("firefox"));
        Assert.assertFalse(CodegenPanelConfig.isChromiumFamily("webkit"));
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

    private static void restore(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }
}
