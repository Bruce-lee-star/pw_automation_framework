package com.hsbc.cmb.hk.dbb.automation.framework.web.page.element;

import com.hsbc.cmb.hk.dbb.automation.framework.web.exceptions.ElementOperationException;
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
                <ul id="solo"><li>Solo</li></ul>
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
        assertTrue("get(i) 诊断必须带索引", list.get(1).describeLocator().contains("nth=1"));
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
        assertSame(button, button.waitForEnabled(5));
        assertTrue(button.isEnabled());
    }

    @Test
    public void waitForClickableWaitsVisibleAndEnabled() {
        page.evaluate("setTimeout(() => { document.getElementById('btn').disabled = false; }, 400)");
        PageElement button = element("#btn");
        assertSame(button, button.waitForClickable(5));
        assertTrue(button.isClickable());
    }

    @Test
    public void waitForEditableObservesLaterStateChange() {
        page.evaluate("setTimeout(() => { document.getElementById('ro').readOnly = false; }, 400)");
        PageElement input = element("#ro");
        assertSame(input, input.waitForEditable(5));
        assertTrue(input.isEditable());
    }

    @Test
    public void waitForNotCheckedObservesLaterStateChange() {
        page.evaluate("setTimeout(() => { document.getElementById('cb-checked').checked = false; }, 400)");
        PageElement checkbox = element("#cb-checked");
        assertSame(checkbox, checkbox.waitForNotChecked(5));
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
    public void locatorOnEmptyGroupDoesNotThrow() {
        PageElementList hiddenOnly = new PageElementList(
                () -> page.locator("#hidden-items li"), "hidden-items", basePage);
        PageElement none = hiddenOnly.locator();
        assertFalse("空组定位不得抛错", none.exists());
        assertFalse(none.isVisible());
        assertFalse(new PageElementList(() -> page.locator("#empty li"), "empty", basePage)
                .locator().exists());
    }

    @Test
    public void locatorOnMultiMatchDefersToStrictMode() {
        PageElementList multi = new PageElementList(() -> page.locator("#items li"), "items", basePage);
        PageElement group = multi.locator();
        assertTrue("多命中在定位阶段不抛错", group.exists());
        ElementOperationException strict = assertThrows("需要单元素的动作必须由 strict 语义拦截",
                ElementOperationException.class, group::click);
        assertTrue("必须暴露 strict 违例: " + causeChain(strict),
                causeChain(strict).contains("strict mode violation"));
    }

    @Test
    public void boundedSizeAndIsEmptyFollowTheVisibleView() {
        PageElementList visible = new PageElementList(() -> page.locator("#items li"), "items", basePage);
        assertEquals(2, visible.size(1));
        assertFalse(visible.isEmpty(1));

        PageElementList hidden = new PageElementList(
                () -> page.locator("#hidden-items li"), "hidden-items", basePage);
        assertEquals("有界 size 超时返回 0", 0, hidden.size(1));
        assertTrue("有界 isEmpty 超时返回 true", hidden.isEmpty(1));
    }

    @Test
    public void groupHandlePositiveWaitsDoNotStrictFailOnMultiMatch() {
        PageElementList multi = new PageElementList(() -> page.locator("#items li"), "items", basePage);
        PageElement group = multi.locator();
        assertTrue("组句柄的可见性查询不得 strict 失败", group.isVisible());
        group.waitForVisible(1);
        group.waitForExists(1);
        group.waitForTextVisible("A", 1);
        group.waitForTextExists("B", 1);
    }

    @Test
    public void groupHandleNegativeWaitReallyWaitsThenFails() {
        PageElementList multi = new PageElementList(() -> page.locator("#items li"), "items", basePage);
        PageElement group = multi.locator();
        long started = System.currentTimeMillis();
        ElementOperationException error = assertThrows(ElementOperationException.class,
                () -> group.waitForNotVisible(1));
        long elapsed = System.currentTimeMillis() - started;
        assertTrue("反向等待必须真的消耗预算而不是 strict 立即失败: " + elapsed + "ms", elapsed >= 900);
        assertTrue("必须给出等待结论: " + error.getMessage(), error.getMessage().contains("still visible"));
    }

    @Test
    public void groupHandleNegativeWaitPassesWhenAllMembersLeave() {
        PageElementList multi = new PageElementList(() -> page.locator("#items li"), "items", basePage);
        PageElement group = multi.locator();
        page.evaluate("document.querySelectorAll('#items li').forEach(el => el.remove())");
        group.waitForNotVisible(2);
        group.waitForNotExists(2);
        assertFalse(group.exists());
        assertFalse(group.isVisible());
    }

    @Test
    public void groupHandleSingleElementStateQueryRejectsAmbiguity() {
        PageElementList multi = new PageElementList(() -> page.locator("#items li"), "items", basePage);
        IllegalStateException error = assertThrows(IllegalStateException.class, multi.locator()::isEnabled);
        assertTrue("必须显式拒绝多命中而不是任选其一: " + error.getMessage(),
                error.getMessage().contains("requires a single element"));
        IllegalStateException textError = assertThrows(IllegalStateException.class,
                () -> multi.locator().waitForText("A", 1));
        assertTrue("本元素文本等待也必须拒绝多义: " + textError.getMessage(),
                textError.getMessage().contains("requires a single element"));
    }

    @Test
    public void listWaitForExistsRequiresVisibleMembers() {
        PageElementList hiddenOnly = new PageElementList(
                () -> page.locator("#hidden-items li"), "hidden-items", basePage);
        long started = System.currentTimeMillis();
        IllegalStateException error = assertThrows("只挂载不可见的成员不满足列表存在性等待",
                IllegalStateException.class, () -> hiddenOnly.waitForExists(1));
        assertTrue("必须真的等待到超时: " + (System.currentTimeMillis() - started) + "ms",
                System.currentTimeMillis() - started >= 900);
        assertTrue("结论必须点明可见视图: " + error.getMessage(),
                error.getMessage().contains("No visible elements"));
        assertEquals("存在性等待失败后可见视图仍为空", 0, hiddenOnly.size());

        page.evaluate("document.querySelector('#hidden-items li').style.display = 'block'");
        hiddenOnly.waitForExists(2);
        assertEquals(1, hiddenOnly.size());
    }

    @Test
    public void locatorReturnsTheOnlyVisibleElement() {
        PageElementList solo = new PageElementList(() -> page.locator("#solo li"), "solo", basePage);
        assertEquals("Solo", solo.locator().getText());
    }

    @Test
    public void locatorDoesNotDriftToAnotherElementWhenSecondAppears() {
        PageElementList solo = new PageElementList(() -> page.locator("#solo li"), "solo", basePage);
        PageElement single = solo.locator();
        page.evaluate("""
                const li = document.createElement('li');
                li.textContent = 'Extra';
                document.getElementById('solo').appendChild(li);
                """);
        assertThrows(ElementOperationException.class, single::click);
    }

    private static String causeChain(Throwable error) {
        StringBuilder sb = new StringBuilder();
        for (Throwable t = error; t != null; t = t.getCause()) {
            sb.append(t.getClass().getSimpleName()).append(": ").append(t.getMessage()).append(" | ");
        }
        return sb.toString();
    }

    @Test
    public void pageClosePropagatesAsPlaywrightException() {
        PageElement checkbox = element("#cb");
        page.close();
        assertThrows(PlaywrightException.class, checkbox::isParsable);
        assertThrows(PlaywrightException.class, () -> checkbox.isChecked());
    }

    @Test
    public void nonCheckboxCheckedAssertionDoesNotSilentlyReturnFalse() {
        PageElement button = element("#btn");
        assertThrows(PlaywrightException.class, () -> button.waitForChecked(1));
    }
}
