package com.hsbc.cmb.hk.dbb.automation.framework.web.page.element;

import com.hsbc.cmb.hk.dbb.automation.framework.web.page.engine.BasePage;
import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.PlaywrightException;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.List;
import java.util.stream.Collectors;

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
                <ul id="hidden-items"><li style="display:none">X</li></ul>
                <input id="cb" type="checkbox">
                <input id="cb-checked" type="checkbox" checked>
                <input id="ro" value="draft" readonly>
                <button id="btn" disabled>Go</button>
                <button id="btn2">Open</button>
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

    @Test
    public void waitForEditableObservesLaterStateChange() {
        page.evaluate("setTimeout(() => { document.getElementById('ro').readOnly = false; }, 400)");
        PageElement input = element("#ro");
        assertSame(input, input.waitForEditable(2));
        assertTrue(input.isEditable());
    }

    @Test
    public void waitForNotCheckedObservesLaterStateChange() {
        page.evaluate("setTimeout(() => { document.getElementById('cb-checked').checked = false; }, 400)");
        PageElement checkbox = element("#cb-checked");
        assertSame(checkbox, checkbox.waitForNotChecked(2));
        assertFalse(checkbox.isChecked());
    }

    @Test
    public void waitForDisabledObservesLaterStateChange() {
        page.evaluate("setTimeout(() => { document.getElementById('btn2').disabled = true; }, 400)");
        PageElement button = element("#btn2");
        assertSame(button, button.waitForDisabled(2));
        assertTrue(button.isDisabled());
    }

    @Test
    public void allHiddenListIsEmptyImmediately() {
        PageElementList list = new PageElementList(
                () -> page.locator("#hidden-items li"), "hidden-items", basePage);
        assertEquals(0, list.size());
        assertTrue(list.isEmpty());
        assertEquals(0, list.stream().count());
    }

    @Test
    public void streamSnapshotKeepsSizeAfterDomMutation() {
        PageElementList list = new PageElementList(() -> page.locator("#items li"), "items", basePage);
        List<PageElement> snapshot = list.stream().collect(Collectors.toList());
        assertEquals(2, snapshot.size());

        page.evaluate("""
                const li = document.createElement('li');
                li.textContent = 'C';
                document.getElementById('items').appendChild(li);
                """);
        assertEquals("快照数量不随 DOM 增删变化", 2, snapshot.size());
        assertEquals("A", snapshot.get(0).getText());
    }

    @Test
    public void pageClosePropagatesAsPlaywrightException() {
        PageElement checkbox = element("#cb");
        page.close();
        assertThrows(PlaywrightException.class, () -> checkbox.isChecked());
    }

    @Test
    public void nonCheckboxCheckedAssertionDoesNotSilentlyReturnFalse() {
        PageElement button = element("#btn");
        assertThrows(PlaywrightException.class, () -> button.waitForChecked(1));
    }
}
