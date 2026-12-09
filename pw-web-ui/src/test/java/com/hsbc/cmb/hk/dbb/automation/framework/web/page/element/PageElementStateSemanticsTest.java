package com.hsbc.cmb.hk.dbb.automation.framework.web.page.element;

import com.hsbc.cmb.hk.dbb.automation.framework.web.page.engine.BasePage;
import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeNoException;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 真实浏览器语义测试：状态查询即时返回，waitForXxx 真正等待状态变化，
 * 列表 size/stream 不再因隐藏首元素而隐式等待，first/last 只返回可见元素。
 */
public class PageElementStateSemanticsTest {

    private Playwright playwright;
    private Browser browser;
    private Page page;
    private BasePage basePage;

    @Before
    public void setUp() {
        try {
            playwright = Playwright.create();
            browser = playwright.chromium().launch(new BrowserType.LaunchOptions().setHeadless(true));
            page = browser.newPage();
        } catch (Exception e) {
            assumeNoException("Playwright browser unavailable", e);
        }
        basePage = mock(BasePage.class);
        when(basePage.getPage()).thenReturn(page);
        page.setContent("""
                <ul id="items">
                  <li id="a">A</li>
                  <li id="hidden" style="display:none">H</li>
                  <li id="b">B</li>
                </ul>
                <ul id="empty"></ul>
                <input id="cb" type="checkbox">
                <button id="btn" disabled>Go</button>
                """);
    }

    @After
    public void tearDown() {
        if (browser != null) {
            browser.close();
        }
        if (playwright != null) {
            playwright.close();
        }
    }

    private PageElement element(String selector) {
        when(basePage.locatorInternal(selector)).thenReturn(page.locator(selector));
        return new PageElement(() -> page.locator(selector), selector, basePage);
    }

    @Test
    public void listSizeAndStreamAreImmediateAndCountVisibleOnly() {
        PageElementList list = new PageElementList(() -> page.locator("#items li"), "items", basePage);
        assertEquals(2, list.size());
        assertEquals(2, list.stream().count());
        assertEquals(0, new PageElementList(() -> page.locator("#empty li"), "empty", basePage).size());
        assertEquals(0, new PageElementList(() -> page.locator("#empty li"), "empty", basePage).stream().count());
    }

    @Test
    public void listWaitsOnMultiMatchDoNotStrictFail() {
        PageElementList list = new PageElementList(() -> page.locator("#items li"), "items", basePage);
        list.waitForExists(1);
        list.waitForVisible(1);
        assertEquals(2, list.allLocators().size());
    }

    @Test
    public void firstAndLastReturnVisibleElementsOnly() {
        PageElementList list = new PageElementList(() -> page.locator("#items li"), "items", basePage);
        assertEquals("A", list.first().getText());
        assertEquals("B", list.last().getText());
        assertEquals("B", list.get(1).getText());
        assertTrue(list.get(1).isVisible());
    }

    @Test
    public void stateQueriesAreImmediate() {
        assertFalse(element("#cb").isChecked());
        assertFalse(element("#hidden").isVisible());
        assertFalse(element("#missing").exists());
        assertFalse(element("#missing").isDisabled());
        assertFalse(element("#btn").isEnabled());
    }

    @Test
    public void visibleTimeoutUsesNativeWaitFor() {
        page.evaluate("setTimeout(() => { document.getElementById('hidden').style.display = 'block'; }, 300)");
        assertTrue(element("#hidden").isVisible(2));
    }

    @Test
    public void existsTimeoutUsesNativeWaitFor() {
        page.evaluate("setTimeout(() => {"
                + " const li = document.createElement('li');"
                + " li.id = 'late'; li.textContent = 'L';"
                + " document.getElementById('items').appendChild(li);"
                + " }, 300)");
        assertTrue(element("#late").exists(2));
    }

    @Test
    public void parallelStreamIsRejectedForPageBoundList() {
        PageElementList list = new PageElementList(() -> page.locator("#items li"), "items", basePage);
        assertThrows(UnsupportedOperationException.class, list::parallelStream);
    }

    @Test
    public void waitForCheckedObservesLaterStateChange() {
        page.evaluate("setTimeout(() => { document.getElementById('cb').checked = true; }, 400)");
        PageElement checkbox = element("#cb");
        assertSame(checkbox, checkbox.waitForChecked(2));
        assertTrue(checkbox.isChecked());
    }

    @Test
    public void waitForEnabledObservesLaterStateChange() {
        page.evaluate("setTimeout(() => { document.getElementById('btn').disabled = false; }, 400)");
        PageElement button = element("#btn");
        assertSame(button, button.waitForEnabled(2));
        assertTrue(button.isEnabled());
    }

    @Test
    public void waitForClickableWaitsVisibleAndEnabled() {
        page.evaluate("setTimeout(() => { document.getElementById('btn').disabled = false; }, 400)");
        PageElement button = element("#btn");
        assertSame(button, button.waitForClickable(2));
        assertTrue(button.isClickable());
    }
}
