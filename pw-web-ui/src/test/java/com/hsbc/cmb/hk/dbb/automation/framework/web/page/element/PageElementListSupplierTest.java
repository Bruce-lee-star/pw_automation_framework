package com.hsbc.cmb.hk.dbb.automation.framework.web.page.element;

import com.hsbc.cmb.hk.dbb.automation.framework.web.page.engine.BasePage;
import com.microsoft.playwright.Locator;
import org.junit.Test;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link PageElementList} 动态定位器路径单测（无浏览器，纯 Mockito）。
 *
 * <p>角色定位等多元素集合没有 CSS/XPath 选择器，只能由 supplier 动态构建 Locator：
 * 每次操作都重新解析（语言切换 / Page 重建后自动生效），且不得回退到选择器解析。
 * 同时回归保护既有「选择器路径」行为不变。
 */
public class PageElementListSupplierTest {

    private static Locator mockListLocator(int count) {
        Locator locator = mock(Locator.class);
        Locator visible = mock(Locator.class);
        Locator first = mock(Locator.class);
        Locator last = mock(Locator.class);
        when(locator.visible()).thenReturn(visible);
        when(locator.count()).thenReturn(count);
        when(visible.count()).thenReturn(count);
        when(visible.first()).thenReturn(first);
        when(visible.last()).thenReturn(last);
        return locator;
    }

    @Test
    public void dynamicLocator_usesSupplierForEveryOperation_andSkipsSelectorResolution() {
        Locator locator = mockListLocator(3);
        AtomicInteger builds = new AtomicInteger();
        BasePage bp = mock(BasePage.class);

        PageElementList list = new PageElementList(() -> {
            builds.incrementAndGet();
            return locator;
        }, "role=LISTITEM[no-name]", bp);

        assertEquals(3, list.size());
        assertEquals("role=LISTITEM[no-name]", list.getSelector());
        assertEquals("每次操作须经 supplier 重新构建（懒解析契约）", 1, builds.get());
        verify(bp, never()).locatorInternal(anyString());
    }

    @Test
    public void dynamicLocator_get_returnsElementBoundToDescription() {
        Locator locator = mockListLocator(2);
        BasePage bp = mock(BasePage.class);

        PageElementList list = new PageElementList(() -> locator, "role=BUTTON[name:Submit]", bp);

        PageElement first = list.get(0);
        assertNotNull(first);
        assertEquals("role=BUTTON[name:Submit] >> nth=0", first.getSelector());
        assertNotNull(first.getPage());
    }

    @Test
    public void nullSupplier_orBlankDescription_throwsIllegalArgumentException() {
        BasePage bp = mock(BasePage.class);
        Supplier<Locator> nullSupplier = null;

        assertThrows(IllegalArgumentException.class,
                () -> new PageElementList(nullSupplier, "role=BUTTON[no-name]", bp));
        assertThrows(IllegalArgumentException.class,
                () -> new PageElementList(() -> mock(Locator.class), "   ", bp));
    }

    @Test
    public void selectorConstructor_stillResolvesBySelector() {
        Locator locator = mockListLocator(1);
        BasePage bp = mock(BasePage.class);
        when(bp.locatorInternal("#items")).thenReturn(locator);

        PageElementList list = new PageElementList("#items", bp);

        assertEquals(1, list.size());
        verify(bp).locatorInternal("#items");
        verify(locator.visible()).count();
    }

    /**
     * 回归：角色/NLS 动态定位的列表，其 {@code get(i)} 索引元素必须复用父列表的
     * {@code Supplier<Locator>}，绝不能把描述串（如 {@code "role=BUTTON[name:Submit]"}）当 CSS 选择器解析。
     * 否则 for-each 遍历列表逐个 {@code isVisible()} 时定位器失效 ⇒ 断言恒失败。
     */
    @Test
    public void supplierList_indexedElement_usesSupplierNotSelectorFallback() {
        Locator locator = mockListLocator(2);
        Locator visible = mock(Locator.class);
        Locator nth0 = mock(Locator.class);
        when(locator.visible()).thenReturn(visible);
        when(visible.count()).thenReturn(2);
        when(visible.nth(0)).thenReturn(nth0);
        when(nth0.isVisible()).thenReturn(true);

        BasePage bp = mock(BasePage.class);
        PageElementList list = new PageElementList(() -> locator, "role=BUTTON[name:Submit]", bp);

        assertTrue("indexed element must resolve via supplier and be visible", list.get(0).isVisible());
        // 关键回归点：索引元素不得回退到 page.locatorInternal(descriptionString)
        verify(bp, never()).locatorInternal(anyString());
    }

    // ==================== 遍历只做一次可见数量探针 ====================
    /** 每次遍历只触发一次即时 visible().count()，不得随元素数量线性增长。 */
    private static void assertSingleCountProbe(Consumer<PageElementList> traversal) {
        Locator locator = mock(Locator.class);
        Locator visible = mock(Locator.class);
        when(locator.visible()).thenReturn(visible);
        when(visible.count()).thenReturn(3);
        PageElementList list = new PageElementList(() -> locator, "role=LISTITEM", mock(BasePage.class));

        traversal.accept(list);

        verify(visible, times(1)).count();
        verify(locator, never()).count();
    }

    /** first/last 只返回可见元素：只做一次 visible().count() 探针。 */
    private static void assertSingleVisibleProbe(Consumer<PageElementList> traversal) {
        Locator locator = mock(Locator.class);
        Locator visible = mock(Locator.class);
        when(locator.visible()).thenReturn(visible);
        when(visible.count()).thenReturn(3);
        when(visible.first()).thenReturn(mock(Locator.class));
        when(visible.last()).thenReturn(mock(Locator.class));
        PageElementList list = new PageElementList(() -> locator, "role=LISTITEM", mock(BasePage.class));

        traversal.accept(list);

        verify(visible, times(1)).count();
        verify(locator, never()).count();
    }

    @Test
    public void iterator_traversal_reusesSingleSizeProbe() {
        assertSingleCountProbe(list -> {
            AtomicInteger seen = new AtomicInteger();
            for (PageElement element : list) {
                assertNotNull(element);
                seen.incrementAndGet();
            }
            assertEquals(3, seen.get());
        });
    }

    @Test
    public void first_reusesSingleVisibleProbe() {
        assertSingleVisibleProbe(list -> assertNotNull(list.first()));
    }

    @Test
    public void last_reusesSingleVisibleProbe() {
        assertSingleVisibleProbe(list -> assertNotNull(list.last()));
    }
}
