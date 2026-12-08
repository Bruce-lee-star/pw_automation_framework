package com.hsbc.cmb.hk.dbb.automation.framework.web.page.engine;

import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.options.LoadState;
import org.junit.Test;
import org.mockito.ArgumentCaptor;

import java.util.Arrays;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 新页等待契约（无浏览器，纯 Mockito）：显式超时必须真正下传 Playwright，
 * 且三个重载都必须在返回前等新页 LOAD 完毕（原实现超时只写在异常文案里、也不等加载）。
 */
public class PageLifecycleCoordinatorNewPageTest {

    @Test
    public void waitForNewPage_withTimeout_appliesTimeoutAndWaitsForLoad() {
        BrowserContext context = mock(BrowserContext.class);
        BasePage bp = mock(BasePage.class);
        bp.context = context;
        Page newPage = mock(Page.class);
        when(newPage.isClosed()).thenReturn(false);
        when(context.waitForPage(any(BrowserContext.WaitForPageOptions.class), any(Runnable.class)))
                .thenReturn(newPage);

        assertSame(newPage, PageLifecycleCoordinator.waitForNewPage(bp, () -> {}, 7));

        ArgumentCaptor<BrowserContext.WaitForPageOptions> pageOptions =
                ArgumentCaptor.forClass(BrowserContext.WaitForPageOptions.class);
        verify(context).waitForPage(pageOptions.capture(), any(Runnable.class));
        assertEquals("显式秒数必须落到 Playwright 的 waitForPage timeout",
                Double.valueOf(7000), pageOptions.getValue().timeout);

        ArgumentCaptor<Page.WaitForLoadStateOptions> loadOptions =
                ArgumentCaptor.forClass(Page.WaitForLoadStateOptions.class);
        verify(newPage).waitForLoadState(eq(LoadState.LOAD), loadOptions.capture());
        double loadBudgetMs = loadOptions.getValue().timeout;
        assertTrue("加载等待使用扣掉事件等待后的剩余预算", loadBudgetMs > 0 && loadBudgetMs <= 7000);
        verify(bp).setPageReference(newPage);
    }

    @Test
    public void waitForNewPage_withTimeout_fastPathStillWaitsForLoad() {
        BrowserContext context = mock(BrowserContext.class);
        BasePage bp = mock(BasePage.class);
        bp.context = context;
        Page current = mock(Page.class);
        Page newPage = mock(Page.class);
        when(context.pages()).thenReturn(Arrays.asList(current, newPage));
        when(bp.getPageRaw()).thenReturn(current);
        when(bp.isPageClosed(newPage)).thenReturn(false);
        when(newPage.isClosed()).thenReturn(false);

        assertSame(newPage, PageLifecycleCoordinator.waitForNewPage(bp, 5));

        ArgumentCaptor<Page.WaitForLoadStateOptions> loadOptions =
                ArgumentCaptor.forClass(Page.WaitForLoadStateOptions.class);
        verify(newPage).waitForLoadState(eq(LoadState.LOAD), loadOptions.capture());
        assertEquals(Double.valueOf(5000), loadOptions.getValue().timeout);
    }

    @Test
    public void waitForNewPage_withoutTimeout_usesContextDefaultAndWaitsForLoad() {
        BrowserContext context = mock(BrowserContext.class);
        BasePage bp = mock(BasePage.class);
        bp.context = context;
        Page newPage = mock(Page.class);
        when(newPage.isClosed()).thenReturn(false);
        when(context.waitForPage(any(BrowserContext.WaitForPageOptions.class), any(Runnable.class)))
                .thenReturn(newPage);

        assertSame(newPage, PageLifecycleCoordinator.waitForNewPage(bp, () -> {}));

        ArgumentCaptor<BrowserContext.WaitForPageOptions> pageOptions =
                ArgumentCaptor.forClass(BrowserContext.WaitForPageOptions.class);
        verify(context).waitForPage(pageOptions.capture(), any(Runnable.class));
        assertNull("不指定超时时不覆盖 context 默认超时", pageOptions.getValue().timeout);
        verify(newPage).waitForLoadState(eq(LoadState.LOAD), any(Page.WaitForLoadStateOptions.class));
    }
}
