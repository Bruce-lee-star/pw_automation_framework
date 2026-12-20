package com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle;

import com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.config.PlaywrightConfigManager;
import com.microsoft.playwright.Browser;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;

public class BrowserMcpAttachLifecycleImplTest {

    @Test
    public void disabledConfigDoesNotBind() {
        RecordingBinder binder = new RecordingBinder();
        TestConfig config = new TestConfig();
        Browser browser = mock(Browser.class);

        new BrowserMcpAttachLifecycleImpl(binder, config).attachIfEnabled(browser, "chromium_headless");

        assertEquals(0, binder.bindCalls);
    }

    @Test
    public void enabledWithBlankConfigUsesThreadUniqueNamedPipeTitle() {
        RecordingBinder binder = new RecordingBinder();
        TestConfig config = new TestConfig();
        config.enabled = true;
        Browser browser = mock(Browser.class);

        new BrowserMcpAttachLifecycleImpl(binder, config).attachIfEnabled(browser, "chromium_headless_chrome");

        assertEquals(1, binder.bindCalls);
        assertSame(browser, binder.lastBrowser);
        assertTrue(binder.lastTitle.startsWith("pw-browser-" + Thread.currentThread().threadId() + "-"));
        assertTrue(binder.lastTitle.endsWith("chromium_headless_chrome"));
        assertNull(binder.lastOptions);
    }

    @Test
    public void enabledUsesConfiguredTitleAndOptions() {
        RecordingBinder binder = new RecordingBinder();
        TestConfig config = new TestConfig();
        config.enabled = true;
        config.title = "  pw-framework  ";
        config.host = " 127.0.0.1 ";
        config.port = " 9322 ";
        config.workspaceDir = " D:\\mcp-workspace ";
        Browser browser = mock(Browser.class);

        new BrowserMcpAttachLifecycleImpl(binder, config).attachIfEnabled(browser, "chromium_headless");

        assertEquals("pw-framework", binder.lastTitle);
        assertEquals("127.0.0.1", binder.lastOptions.host);
        assertEquals(Integer.valueOf(9322), binder.lastOptions.port);
        assertEquals("D:\\mcp-workspace", binder.lastOptions.workspaceDir);
    }

    @Test
    public void invalidPortIsDowngradedWithoutBinding() {
        RecordingBinder binder = new RecordingBinder();
        TestConfig config = new TestConfig();
        config.enabled = true;
        config.port = "not-a-number";
        Browser browser = mock(Browser.class);

        new BrowserMcpAttachLifecycleImpl(binder, config).attachIfEnabled(browser, "chromium_headless");

        assertEquals(0, binder.bindCalls);
    }

    @Test
    public void bindFailureIsDowngradedAndDoesNotPropagate() {
        RecordingBinder binder = new RecordingBinder();
        binder.bindFailure = new IllegalStateException("bind unavailable");
        TestConfig config = new TestConfig();
        config.enabled = true;
        Browser browser = mock(Browser.class);

        new BrowserMcpAttachLifecycleImpl(binder, config).attachIfEnabled(browser, "chromium_headless");

        assertEquals(1, binder.bindCalls);
    }

    @Test
    public void detachDelegatesToBinderAndIsIdempotentOnFailure() {
        RecordingBinder binder = new RecordingBinder();
        binder.unbindFailure = new IllegalStateException("unbind unavailable");
        Browser browser = mock(Browser.class);
        BrowserMcpAttachLifecycle lifecycle = new BrowserMcpAttachLifecycleImpl(binder, new TestConfig());

        lifecycle.detach(browser);
        lifecycle.detach(null);

        assertEquals(1, binder.unbindCalls);
        assertSame(browser, binder.lastUnbound);
    }

    private static final class RecordingBinder implements BrowserMcpBinder {
        private int bindCalls;
        private int unbindCalls;
        private Browser lastBrowser;
        private Browser lastUnbound;
        private String lastTitle;
        private Browser.BindOptions lastOptions;
        private RuntimeException bindFailure;
        private RuntimeException unbindFailure;

        @Override
        public BrowserMcpAttach.BrowserMcpBinding bind(Browser browser, String title, Browser.BindOptions options) {
            bindCalls++;
            lastBrowser = browser;
            lastTitle = title;
            lastOptions = options;
            if (bindFailure != null) {
                throw bindFailure;
            }
            return new BrowserMcpAttach.BrowserMcpBinding(title, "endpoint");
        }

        @Override
        public void unbind(Browser browser) {
            unbindCalls++;
            lastUnbound = browser;
            if (unbindFailure != null) {
                throw unbindFailure;
            }
        }
    }

    private static final class TestConfig extends PlaywrightConfigManager {
        private boolean enabled;
        private String title = "";
        private String host = "";
        private String port = "";
        private String workspaceDir = "";

        @Override
        public boolean isBrowserMcpAttachEnabled() {
            return enabled;
        }

        @Override
        public String getBrowserMcpAttachTitle() {
            return title;
        }

        @Override
        public String getBrowserMcpAttachHost() {
            return host;
        }

        @Override
        public String getBrowserMcpAttachPort() {
            return port;
        }

        @Override
        public String getBrowserMcpAttachWorkspaceDir() {
            return workspaceDir;
        }
    }
}
