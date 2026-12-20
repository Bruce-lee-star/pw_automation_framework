package com.hsbc.cmb.hk.dbb.automation.framework.web.page.element;

import com.hsbc.cmb.hk.dbb.automation.framework.web.page.engine.BasePage;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.assertions.LocatorAssertions;
import com.microsoft.playwright.options.DropPayload;
import org.junit.Test;
import org.mockito.ArgumentCaptor;

import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * PageElement 新增语义单测：ARIA 快照断言（真实方法名 matchesAriaSnapshot）、
 * waitForFunction、dropData/dropFile、describe，全部以 mock Locator/LocatorAssertions 验证，
 * 不启动浏览器。
 */
public class PageElementAriaAssertionTest {

    /** 覆写既有断言 seam，钉住确实调用 PlaywrightAssertions.assertThat(locator) 得到的断言对象。 */
    private static final class AriaElement extends PageElement {
        private final LocatorAssertions assertions;

        AriaElement(BasePage bp, Locator locator, LocatorAssertions assertions) {
            super(() -> locator, "aria-element", bp);
            this.assertions = assertions;
        }

        @Override
        LocatorAssertions stateAssertions(Locator target) {
            return assertions;
        }
    }

    @Test
    public void assertMatchesAriaSnapshotUsesRealMethodNameAndTimeout() {
        BasePage bp = mock(BasePage.class);
        Locator locator = mock(Locator.class);
        LocatorAssertions assertions = mock(LocatorAssertions.class);
        String expected = "- heading \"Submit\"";

        new AriaElement(bp, locator, assertions).assertMatchesAriaSnapshot(expected, 7);

        ArgumentCaptor<LocatorAssertions.MatchesAriaSnapshotOptions> options =
                ArgumentCaptor.forClass(LocatorAssertions.MatchesAriaSnapshotOptions.class);
        verify(assertions).matchesAriaSnapshot(eq(expected), options.capture());
        assertEquals(7000.0, options.getValue().timeout, 0.0001);
    }

    @Test
    public void assertMatchesAriaSnapshotDefaultTimeoutIsPositive() {
        BasePage bp = mock(BasePage.class);
        Locator locator = mock(Locator.class);
        LocatorAssertions assertions = mock(LocatorAssertions.class);

        new AriaElement(bp, locator, assertions).assertMatchesAriaSnapshot("- button \"Go\"");

        ArgumentCaptor<LocatorAssertions.MatchesAriaSnapshotOptions> options =
                ArgumentCaptor.forClass(LocatorAssertions.MatchesAriaSnapshotOptions.class);
        verify(assertions).matchesAriaSnapshot(anyString(), options.capture());
        assertTrue("默认超时必须为正数（0 在 Playwright 表示无限等待）", options.getValue().timeout > 0);
    }

    @Test
    public void assertMatchesAriaSnapshotRejectsBlankExpectationAndZeroTimeout() {
        BasePage bp = mock(BasePage.class);
        Locator locator = mock(Locator.class);
        LocatorAssertions assertions = mock(LocatorAssertions.class);
        PageElement element = new AriaElement(bp, locator, assertions);

        assertThrows(IllegalArgumentException.class, () -> element.assertMatchesAriaSnapshot("  ", 1));
        assertThrows(IllegalArgumentException.class, () -> element.assertMatchesAriaSnapshot("- button", 0));
    }

    @Test
    public void waitForFunctionPassesExpressionArgAndTimeoutAndReturnsThis() {
        BasePage bp = mock(BasePage.class);
        Locator locator = mock(Locator.class);
        String expression = "el => el.getAttribute('data-ready') === arg";
        PageElement element = new PageElement(() -> locator, "el", bp);

        assertSame(element, element.waitForFunction(expression, "yes"));

        ArgumentCaptor<Locator.WaitForFunctionOptions> options =
                ArgumentCaptor.forClass(Locator.WaitForFunctionOptions.class);
        verify(locator).waitForFunction(eq(expression), eq("yes"), options.capture());
        assertTrue(options.getValue().timeout > 0);
    }

    @Test
    public void describeReturnsNewElementWrappingDescribedLocator() {
        BasePage bp = mock(BasePage.class);
        Locator locator = mock(Locator.class);
        Locator described = mock(Locator.class);
        when(locator.describe("Subscribe button")).thenReturn(described);
        PageElement element = new PageElement(() -> locator, "original", bp);

        PageElement result = element.describe("Subscribe button");

        assertNotSame(element, result);
        assertEquals("Subscribe button", result.getSelector());
        assertSame(described, result.locatorInternal());
        verify(locator).describe("Subscribe button");
    }

    @Test
    public void dropDataWrapsPayloadWithoutExposingDropPayload() {
        BasePage bp = mock(BasePage.class);
        Locator locator = mock(Locator.class);
        PageElement element = new PageElement(() -> locator, "drop-zone", bp);

        assertSame(element, element.dropData("text/plain", "payload"));

        ArgumentCaptor<DropPayload> payload = ArgumentCaptor.forClass(DropPayload.class);
        verify(locator).drop(payload.capture(), any(Locator.DropOptions.class));
        assertEquals(Map.of("text/plain", "payload"), payload.getValue().data);
        assertNull(payload.getValue().files);
    }

    @Test
    public void dropFileWrapsFilesWithoutExposingDropPayload() {
        BasePage bp = mock(BasePage.class);
        Locator locator = mock(Locator.class);
        PageElement element = new PageElement(() -> locator, "drop-zone", bp);
        Object files = new Object();

        assertSame(element, element.dropFile(files));

        ArgumentCaptor<DropPayload> payload = ArgumentCaptor.forClass(DropPayload.class);
        verify(locator).drop(payload.capture(), any(Locator.DropOptions.class));
        assertSame(files, payload.getValue().files);
        assertNull(payload.getValue().data);
    }
}
