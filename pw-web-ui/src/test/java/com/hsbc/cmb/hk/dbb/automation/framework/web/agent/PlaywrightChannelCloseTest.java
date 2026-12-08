package com.hsbc.cmb.hk.dbb.automation.framework.web.agent;

import com.hsbc.cmb.hk.dbb.automation.framework.agent.channel.SnapshotBounds;
import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.Page;
import org.junit.Test;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/** 关闭必须先取得会话独占权，再按 context → browser 顺序释放。 */
public class PlaywrightChannelCloseTest {

    @Test
    public void closeRunsInsideOwnershipAndClosesContextBeforeBrowser() {
        Page page = mock(Page.class);
        Browser browser = mock(Browser.class);
        BrowserContext context = mock(BrowserContext.class);
        AtomicBoolean ownedDuringClose = new AtomicBoolean(false);
        SessionOwnership ownership = new SessionOwnership() {
            @Override
            public <T> T runExclusive(Supplier<T> action) {
                ownedDuringClose.set(true);
                return action.get();
            }
        };

        PlaywrightChannel channel = new PlaywrightChannel(
                page, browser, context, null, SnapshotBounds.DEFAULT,
                action -> 1_000L, ownership);
        channel.close();

        assertTrue("close must run inside session ownership", ownedDuringClose.get());
        org.mockito.InOrder ordered = inOrder(context, browser);
        ordered.verify(context).close();
        ordered.verify(browser).close();
    }

    @Test
    public void closeIsIdempotentAcrossRepeatedRelease() {
        Page page = mock(Page.class);
        Browser browser = mock(Browser.class);
        BrowserContext context = mock(BrowserContext.class);
        PlaywrightChannel channel = new PlaywrightChannel(
                page, browser, context, null, SnapshotBounds.DEFAULT,
                action -> 1_000L, SessionOwnership.locked());

        channel.close();
        channel.close();

        verify(context, times(1)).close();
        verify(browser, times(1)).close();
    }
}
