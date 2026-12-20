package com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.browser;

import com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.BrowserMcpAttachLifecycle;
import com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.PlaywrightRuntime;
import com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.context.ContextRegistryImpl;
import com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.page.PageRegistryImpl;
import com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle.state.PlaywrightRuntimeState;
import com.microsoft.playwright.Browser;
import org.junit.After;
import org.junit.Test;
import org.mockito.InOrder;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class BrowserMcpAttachCleanupWiringTest {

    @After
    public void restoreRuntime() {
        PlaywrightRuntime.resetInstance();
    }

    @Test
    public void closeBrowserInstanceDetachesMcpBeforeClosingBrowser() {
        BrowserMcpAttachLifecycle lifecycle = mock(BrowserMcpAttachLifecycle.class);
        BrowserCleanupImpl cleanup = new BrowserCleanupImpl(lifecycle);
        installRuntime(cleanup);
        Browser browser = mock(Browser.class);
        when(browser.isConnected()).thenReturn(true);

        cleanup.closeBrowserInstance(browser);

        InOrder order = inOrder(lifecycle, browser);
        order.verify(lifecycle).detach(browser);
        order.verify(browser).close(any(Browser.CloseOptions.class));
    }

    private static void installRuntime(BrowserCleanupImpl cleanup) {
        PlaywrightRuntime.setInstance(new PlaywrightRuntime(
                BrowserRegistryImpl.INSTANCE,
                ContextRegistryImpl.INSTANCE,
                PageRegistryImpl.INSTANCE,
                BrowserStartupImpl.INSTANCE,
                BrowserRestartImpl.INSTANCE,
                cleanup,
                PlaywrightRuntimeState.INSTANCE));
    }
}
