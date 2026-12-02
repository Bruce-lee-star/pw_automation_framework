package com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle;

import com.microsoft.playwright.Browser;
import com.microsoft.playwright.options.BindResult;
import org.junit.Test;
import org.mockito.ArgumentCaptor;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class BrowserMcpAttachTest {

    @Test
    public void bindCopiesOptionsAndExposesEndpoint() {
        Browser browser = connectedBrowser();
        BindResult result = bindResult("ws://127.0.0.1:9322/mcp");
        when(browser.bind(eq("pw-framework"), any(Browser.BindOptions.class))).thenReturn(result);
        Browser.BindOptions options = new Browser.BindOptions()
                .setHost(" 127.0.0.1 ")
                .setPort(9322)
                .setWorkspaceDir(" D:\\mcp-workspace ");

        BrowserMcpAttach.BrowserMcpBinding binding =
                BrowserMcpAttach.bind(browser, "  pw-framework  ", options);

        assertEquals("pw-framework", binding.title());
        assertEquals("ws://127.0.0.1:9322/mcp", binding.endpoint());
        ArgumentCaptor<Browser.BindOptions> captor = ArgumentCaptor.forClass(Browser.BindOptions.class);
        verify(browser).bind(eq("pw-framework"), captor.capture());
        assertEquals("127.0.0.1", captor.getValue().host);
        assertEquals(Integer.valueOf(9322), captor.getValue().port);
        assertEquals("D:\\mcp-workspace", captor.getValue().workspaceDir);
        assertSame(binding, BrowserMcpAttach.currentBinding(browser));
        assertTrue(BrowserMcpAttach.isBound(browser));

        // 调用方事后改入参不得影响已传入 Playwright 的 options
        options.setPort(9999);
        assertEquals(Integer.valueOf(9322), captor.getValue().port);
    }

    @Test
    public void bindWithoutOptionsUsesNamedPipe() {
        Browser browser = connectedBrowser();
        BindResult result = bindResult("\\\\.\\pipe\\pw-framework");
        when(browser.bind(eq("pw-framework"), isNull())).thenReturn(result);

        BrowserMcpAttach.BrowserMcpBinding binding = BrowserMcpAttach.bind(browser, "pw-framework", null);

        assertEquals("\\\\.\\pipe\\pw-framework", binding.endpoint());
        verify(browser).bind("pw-framework", null);
    }

    @Test
    public void bindRejectsBlankTitleAndDisconnectedBrowser() {
        Browser browser = connectedBrowser();
        assertThrows(IllegalArgumentException.class, () -> BrowserMcpAttach.bind(browser, "  ", null));

        Browser disconnected = mock(Browser.class);
        when(disconnected.isConnected()).thenReturn(false);
        assertThrows(IllegalStateException.class, () -> BrowserMcpAttach.bind(disconnected, "pw", null));
        verify(browser, never()).bind(any(), any());
    }

    @Test
    public void bindRejectsSecondBindingUntilUnbind() {
        Browser browser = connectedBrowser();
        when(browser.bind(eq("pw-framework"), isNull())).thenReturn(bindResult("pipe-1"));
        BrowserMcpAttach.bind(browser, "pw-framework", null);

        assertThrows(IllegalStateException.class,
                () -> BrowserMcpAttach.bind(browser, "pw-framework", null));
        verify(browser, times(1)).bind(eq("pw-framework"), isNull());

        BrowserMcpAttach.unbind(browser);
        verify(browser).unbind();
        assertFalse(BrowserMcpAttach.isBound(browser));
        assertNull(BrowserMcpAttach.currentBinding(browser));

        when(browser.bind(eq("pw-framework"), isNull())).thenReturn(bindResult("pipe-2"));
        assertEquals("pipe-2", BrowserMcpAttach.bind(browser, "pw-framework", null).endpoint());
    }

    @Test
    public void unbindIsIdempotentAndSkipsDisconnectedBrowser() {
        Browser browser = connectedBrowser();
        BrowserMcpAttach.unbind(browser);
        verify(browser, never()).unbind();

        when(browser.bind(eq("pw"), isNull())).thenReturn(bindResult("pipe"));
        BrowserMcpAttach.bind(browser, "pw", null);
        when(browser.isConnected()).thenReturn(false);
        BrowserMcpAttach.unbind(browser);
        BrowserMcpAttach.unbind(browser);
        verify(browser, never()).unbind();
        assertFalse(BrowserMcpAttach.isBound(browser));
    }

    private static Browser connectedBrowser() {
        Browser browser = mock(Browser.class);
        when(browser.isConnected()).thenReturn(true);
        return browser;
    }

    private static BindResult bindResult(String endpoint) {
        BindResult result = new BindResult();
        result.endpoint = endpoint;
        return result;
    }
}
