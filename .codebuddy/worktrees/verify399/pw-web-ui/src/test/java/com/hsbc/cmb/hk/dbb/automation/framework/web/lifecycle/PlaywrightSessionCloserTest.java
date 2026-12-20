package com.hsbc.cmb.hk.dbb.automation.framework.web.lifecycle;

import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserContext;
import org.junit.Test;

import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;

/** MCP 关闭器只负责 context → browser，不承担业务生命周期收尾。 */
public class PlaywrightSessionCloserTest {

    @Test
    public void closesContextBeforeBrowser() {
        BrowserContext context = mock(BrowserContext.class);
        Browser browser = mock(Browser.class);

        PlaywrightSessionCloser.close(context, browser);

        var order = inOrder(context, browser);
        order.verify(context, timeout(3000)).close();
        order.verify(browser, timeout(3000)).close();
    }
}
